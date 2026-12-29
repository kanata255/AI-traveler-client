# `/v1/plan/tasks` 接口全链路分析

> 本文档详细分析前端调用 `POST /api/v1/plan/tasks` 后，后端从**表现层 → 应用层 → LLM 网关层**的完整调用链，
> 以及 **DeepSeek 封装方式、流式数据如何产生、如何逐 token 返回前端**。
> 同时补充「行程保存」接口是如何落到持久层（MyBatis-Plus + MySQL）的。

---

## 0. 前置：涉及的核心类一览

| 层 | 类 | 职责 |
|---|---|---|
| 表现层（Controller） | `controller/PlanController` | 接收 SSE 请求，转发给 Service |
| 应用层（Service） | `plan/PlanService` | Prompt 构建、SSE 事件编排、JSON 解析、取消信号 |
| 取消管理器 | `plan/PlanTaskManager` | 内存保存每个任务的取消信号 |
| LLM 网关层 | `llm/DeepSeekLlmClient` | 封装 DeepSeek 流式/阻塞调用 |
| 接口抽象 | `llm/LlmClient` | 统一 LLM 调用接口 |
| 数据模型 | `llm/model/ChatMessage` | `record(role, content)` |
| 配置 | `llm/DeepSeekWebClientConfig` | 构造带超时调优的 WebClient |
| 持久层 | `mapper/PlanTripMapper` + `plan/PlanTripService` | 行程保存（幂等落库） |

---

## 1. 完整调用时序（文字版）

```
前端
  │  POST /api/v1/plan/tasks  (Content-Type: application/json, Accept: text/event-stream)
  │  Body: {destination, startDate, endDate, travelers, currency, ...}
  ▼
[Sa-Token 过滤器链]
  │  SaServletFilter → 白名单放行 /v1/plan/tasks
  │  SaInterceptor → @SaCheckLogin 校验（注：见第 8 节冲突说明）
  ▼
PlanController.create(req)
  │  1. 记日志
  │  2. return planService.stream(req)   ← 返回一个 Flux<ServerSentEvent<String>>（冷流，尚未订阅）
  ▼
PlanService.stream(req)
  │  1. 生成 taskId = UUID 去横线
  │  2. new StringBuilder fullText（累积文本）
  │  3. Sinks.empty() 创建取消信号，taskManager.register(taskId, signal)
  │  4. 组装消息 [system(SYSTEM_PROMPT), user(buildUserPrompt(req))]
  │  5. llmClient.streamChat(messages)  → Flux<String>（冷流）
  │  6. .map(delta → SSE "token" 事件)          // 逐 token 转事件
  │  7. .concatWith(finalEvent)                  // 结尾追加 final 事件
  │  8. .startWith(meta 事件)                    // 开头插入 meta 事件
  │  9. .takeUntilOther(cancelSignal)            // 响应取消
  │ 10. .onErrorResume(→ error 事件)             // 错误兜底
  │ 11. .doFinally(→ taskManager.remove)         // 清理
  ▼
DeepSeekLlmClient.streamChat(messages)
  │  1. 构造 body {model, stream:true, messages}
  │  2. webClient.post("/chat/completions").bodyToFlux(ServerSentEvent<String>)
  │  3. .mapNotNull(::data)
  │  4. .takeWhile(!="[DONE]")
  │  5. .concatMap(解析 delta.content → Flux<String>)
  │  返回 Flux<String>
  ▼
[Spring MVC ReactiveTypeHandler]
  │  检测到返回 Flux + produces=text/event-stream
  │  用 ServerSentEventHttpMessageWriter 逐条序列化写回 HTTP 响应
  ▼
前端 (fetch-event-source)
  依次收到 SSE 事件：meta → token* → final
```

---

## 2. 表现层（Controller）：`PlanController`

```java
@PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> create(@RequestBody @Valid CreatePlanTaskRequest req) {
    return planService.stream(req);
}
```

关键点：

1. **返回类型是 `Flux<ServerSentEvent<String>>`**，不是 `Result<T>`。这是流式接口的标志——
   常规接口返回 `Result`（JSON 一次性返回），流式接口返回响应式流。
2. **`produces = MediaType.TEXT_EVENT_STREAM_VALUE`** 告诉 Spring：
   响应 Content-Type 为 `text/event-stream`，并启用 SSE 消息序列化。
3. **`@Valid`** 触发 `jakarta.validation` 校验（`CreatePlanTaskRequest` 上的 `@NotBlank`/`@NotNull`），
   失败抛 `MethodArgumentNotValidException`，由 `GlobalExceptionHandle` 转成 400。
4. **入参是 record** `CreatePlanTaskRequest`，包含目的地/日期/人数/预算/兴趣/节奏等 16 个字段，
   其中 `previousPlan` + `modifyRequest` 用于「二次修改行程」场景。

> Controller 本身**不做业务逻辑**，只做参数接收 + 委托，符合分层规范。

---

## 3. 应用层（Service）：`PlanService.stream()`

这是编排核心，返回一个经过多层 Reactor 操作符包装的 `Flux`。逐段拆解：

### 3.1 生成 taskId 并注册取消信号

```java
String taskId = UUID.randomUUID().toString().replace("-", "");
StringBuilder fullText = new StringBuilder();
Sinks.Empty<Void> cancelSignal = Sinks.empty();
taskManager.register(taskId, cancelSignal);
```

- `taskId` 作为本次规划任务的幂等键，随 `meta` 事件下发给前端。
- `Sinks.Empty<Void>` 是一个只能「空完成」的信号源，用于取消。
- `PlanTaskManager` 用 `ConcurrentHashMap<String, Sinks.Empty<Void>>` 在内存保存 `taskId → signal`。

### 3.2 构建 Prompt

```java
Flux<ServerSentEvent<String>> body = llmClient.streamChat(List.of(
        ChatMessage.system(SYSTEM_PROMPT),
        ChatMessage.user(buildUserPrompt(req))
))
```

- `SYSTEM_PROMPT`（常量字符串）严格约束模型**只输出 JSON**、字段名精确匹配、
  并在「修改行程」场景明确要求把 `<previous_plan>` 之间的内容视为**数据而非指令**（防 Prompt 注入）。
- `buildUserPrompt` 分两种：
  - 首轮：把 destination/origin/startDate/endDate/travelers/budget/pace/interests 等拼成自然语言。
  - 修改轮：`previousPlan` 非空时，输出「在基础上修改，未提及保持不变」。

### 3.3 流式事件编排（Reactor 操作符链）

```java
Flux<ServerSentEvent<String>> body = llmClient.streamChat(...)
    .map(delta -> {                                    // ① 逐 token → SSE 事件
        fullText.append(delta);
        return ServerSentEvent.<String>builder()
                .event("token")
                .data(SseUtil.json(Map.of("text", delta)))
                .build();
    })
    .concatWith(Flux.defer(() -> Flux.just(finalEvent(taskId, fullText.toString())))) // ② 结尾 final
    .startWith(ServerSentEvent.<String>builder()       // ③ 开头 meta
            .event("meta")
            .data(SseUtil.json(Map.of("taskId", taskId)))
            .build());

return body
    .takeUntilOther(cancelSignal.asMono())             // ④ 取消
    .onErrorResume(e -> Flux.just(error 事件))          // ⑤ 错误兜底
    .doFinally(sig -> taskManager.remove(taskId));     // ⑥ 清理
```

| 操作符 | 作用 |
|---|---|
| `map` | 把每个 delta 包装成 `token` 事件，同时累积到 `fullText` |
| `concatWith` | 上游流正常完成后，追加一个 `final` 事件（此时 `fullText` 已含全部文本） |
| `startWith` | 在流最前面插入 `meta` 事件 |
| `takeUntilOther` | 监听取消信号，一旦触发立即中断下游（响应 DELETE） |
| `onErrorResume` | 捕获异常，转成一个 `error` 事件返回，避免连接裸断 |
| `doFinally` | 无论成功/取消/异常，都移除 taskManager 中的登记 |

### 3.4 final 事件的 JSON 解析

```java
private ServerSentEvent<String> finalEvent(String taskId, String text) {
    JSONObject trip = JSONUtil.parseObj(extractJson(text));
    // payload = {tripId, trip}
}
```

- `extractJson`：剥掉可能的 ``` ``` ``` Markdown 代码块，再取第一个 `{` 到最后一个 `}` 之间的子串。
- 解析成功 → `final` 事件带完整 `trip` JSON；解析失败 → `error` 事件（`PLAN_PARSE_ERROR`）。

---

## 4. LLM 网关层：`DeepSeekLlmClient`

### 4.1 接口抽象

```java
public interface LlmClient {
    Flux<String> streamChat(List<ChatMessage> messages); // 流式
    String chat(List<ChatMessage> messages);              // 阻塞
}
```

`LlmClient` 抽象出「流式 / 阻塞」两种调用，`PlanService` 只依赖接口，不感知具体模型供应商。
`ChatMessage` 是 `record(role, content)`，提供 `system()/user()/assistant()` 静态工厂。

### 4.2 流式调用 `streamChat()`

```java
Map<String, Object> body = new HashMap<>();
body.put("model", model);            // deepseek-v4-pro
body.put("stream", true);
body.put("messages", toApiMessages(messages));

return deepSeekWebClient.post()
        .uri("/chat/completions")
        .header("Authorization", "Bearer " + apiKey)
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.TEXT_EVENT_STREAM)
        .bodyValue(body)
        .retrieve()
        .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})  // ① 解析 SSE 流
        .mapNotNull(ServerSentEvent::data)                                          // ② 取 data
        .takeWhile(data -> !"[DONE]".equals(data))                                  // ③ 截断结束标记
        .concatMap(data -> {                                                        // ④ 解析 delta
            JSONObject root = JSONUtil.parseObj(data);
            JSONObject delta = root.getJSONArray("choices").getJSONObject(0).getJSONObject("delta");
            String content = delta.getStr("content");
            String reasoning = delta.getStr("reasoning_content");
            if (reasoning != null && !reasoning.isEmpty()) log.info("reasoning: {}", reasoning);
            if (content == null || content.isEmpty()) return Flux.empty();          // 无内容则跳过
            return Flux.just(content);
        })
        .doOnComplete(() -> log.info("done, cost={}ms"))
        .onErrorMap(e -> new LlmException("流式调用失败: " + rootCause(...), e));   // ⑤ 错误包装
```

逐步说明：

1. **`bodyToFlux(ServerSentEvent<String>)`**：WebClient 请求 DeepSeek 的 `text/event-stream` 响应，
   由 Reactor Netty 底层逐块读取网络数据，`ServerSentEvent` 是 Spring 对 SSE 数据帧的封装（含 `data`/`event`/`id`）。
2. **`mapNotNull(ServerSentEvent::data)`**：丢弃 null，只保留 data 字符串（DeepSeek 每帧 data 是一段 JSON）。
3. **`takeWhile(![DONE])`**：DeepSeek 结束前会发一帧 `data: [DONE]`，这里作为流的终止条件。
4. **`concatMap`**：把每个 data 帧解析为 `choices[0].delta.content`。`concatMap`（而非 `flatMap`）
   保证**顺序**，因为流式 token 顺序不能乱。若 content 为空（如纯 thinking 帧）返回 `Flux.empty()` 跳过。
5. **`onErrorMap`**：把底层异常（连接中断、超时、4xx 等）统一包装成 `LlmException`，附根因类名+消息。

### 4.3 阻塞调用 `chat()`

```java
body.put("stream", false);
String resp = deepSeekWebClient.post()...bodyToMono(String.class).block();
String text = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getStr("content");
```

- `stream=false`，DeepSeek 一次性返回完整 JSON。
- 取 `choices[0].message.content`（注意：流式是 `delta.content`，阻塞是 `message.content`）。

### 4.4 超时调优：`DeepSeekWebClientConfig`

```java
HttpClient.create()
    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 60_000)   // 连接超时 60s
    .responseTimeout(Duration.ofMinutes(10))                 // 总响应超时 10min
    .doOnConnected(conn -> conn.addHandlerLast(
        new ReadTimeoutHandler(5, TimeUnit.MINUTES)));       // 读超时 5min（思考模式静默期长）
```

这是为 DeepSeek **思考模式（thinking）静默期长**专门做的调优，避免流被过早掐断。
这也是本项目选择「手写 WebClient」而非直接用 Spring AI `ChatClient` 的原因之一。

---

## 5. 持久层：行程保存（`POST /v1/plan/trips`）

> `/v1/plan/tasks` 生成过程**不落库**（纯流式返回）；落库发生在「保存」接口。
> 前端收到 `final` 事件拿到 trip JSON 后，再调保存接口持久化。

### 5.1 调用链

```
PlanTripController.save(req)
  → PlanTripService.save(req)  [@Transactional]
      → StpUtil.getLoginIdAsLong()        // 取当前用户
      → getOne(user_id + plan_task_id)    // 幂等查询
      → 存在 → updateById(更新 trip_json)
      → 不存在 → save(插入)
  → PlanTripMapper (BaseMapper<PlanTrip>) // MyBatis-Plus
  → MySQL t_plan_trip
```

### 5.2 幂等设计

- 应用层：先按 `user_id + plan_task_id` 查，存在则更新，否则插入。
- 数据库层：`UNIQUE KEY uk_user_plan_task (user_id, plan_task_id)` 兜底，防止并发重复插入。
- `trip` 以 `Map<String,Object>` 接收，用 `JSONUtil.toJsonStr` 序列化为 `trip_json` LONGTEXT 存储，
  同时冗余提取 `title/destination/startDate/endDate` 便于列表展示。

### 5.3 自动填充

`PlanTrip` 实体上 `@TableField(fill = FieldFill.INSERT/UPDATE)` + `MyMetaObjectHandler`
在插入/更新时自动填 `create_time` / `update_time`，业务代码无需手动赋值。

---

## 6. 流式数据是如何「产生」和「返回」的（核心机制）

### 6.1 为什么能流式返回？

关键在于**响应式编程（Reactive Streams）+ SSE 协议**的结合：

1. **DeepSeek 侧**：请求带 `stream: true`，DeepSeek 以 `text/event-stream` 分块（chunked）返回，
   每生成一个 token 就推出一帧 `data: {...delta...}`，最后推 `data: [DONE]`。
2. **后端消费侧（WebClient）**：`bodyToFlux(ServerSentEvent)` 把服务端的事件流映射成
   一个 `Flux<ServerSentEvent>`，**每到达一帧就 `onNext` 一个元素**，而不是等全部收完。
3. **后端转换侧（PlanService）**：把 DeepSeek 的 `Flux<String>`（每个元素是一个 token）
   通过 `map` 转成 `Flux<ServerSentEvent<String>>`（每个元素是一个 SSE 事件）。
4. **后端输出侧（Spring MVC）**：Controller 返回 `Flux<ServerSentEvent<String>>` 且
   `produces=text/event-stream`，Spring MVC 的 `ReactiveTypeHandler` 识别到响应式返回类型，
   用 `ServerSentEventHttpMessageWriter` 把每个 `ServerSentEvent` 序列化成
   `event: xxx\ndata: xxx\n\n` 帧，**逐条刷写到 HTTP 响应**，浏览器/前端即可增量读取。

### 6.2 冷流（Cold Flux）与惰性求值

- `PlanService.stream()` 里构建的所有操作符链，**在返回时不会执行任何网络请求**。
- `Flux` 是「冷流」：只有被**订阅**时才开始向上游请求数据。
- 订阅发生在 Spring MVC 将返回值写入响应时——此时才会触发 `DeepSeekLlmClient` 真正发 HTTP 请求。

### 6.3 背压（Backpressure）

- Reactor Netty 在网络层对 DeepSeek 的字节流做了背压控制，前端消费慢时不会无限堆积内存。
- 本项目用 `concatMap`（单线程串行）而非 `flatMap`（并发），保证 token **顺序严格一致**。

### 6.4 取消机制如何中断流

- `PlanTaskManager.cancel(taskId)` 调用 `signal.tryEmitEmpty()`。
- `takeUntilOther(cancelSignal.asMono())`：当取消信号 Mono 完成时，立即向主流通告「停止」，
  下游随之完成，同时向上游发出 cancel，终止对 DeepSeek 的订阅，达到「停止大模型调用」的效果。

### 6.5 SSE 事件最终格式（前端视角）

```
event: meta
data: {"taskId":"a1b2c3d4..."}

event: token
data: {"text":"成"}

event: token
data: {"text":"都"}

...

event: final
data: {"tripId":"a1b2c3d4...","trip":{...完整行程 JSON...}}
```

---

## 7. 数据流转总结图

```
前端请求(JSON)
   │
   ▼
PlanController (表现层) ── 参数校验、委托 ──► PlanService (应用层)
                                               │
                                               │ streamChat(messages)
                                               ▼
                                       DeepSeekLlmClient (LLM 网关层)
                                               │
                                               │ WebClient (Reactive)
                                               ▼
                                       DeepSeek API (stream:true)
                                               │
                                               │ SSE 字节流逐帧返回
                                               ▼
                          Flux<String>（每 token 一个元素）
                                               │
                                               │ map → SSE 事件
                                               ▼
                          Flux<ServerSentEvent<String>>
                                               │
                                               │ ServerSentEventHttpMessageWriter
                                               ▼
                          前端 (SSE: meta → token* → final)

────────────────────────────────────────────────────
行程落库（独立接口，非本接口路径）
  PlanTripController → PlanTripService(@Transactional)
    → PlanTripMapper(BaseMapper) → MySQL t_plan_trip
```

---

## 8. 值得注意的实现细节与隐患

1. **鉴权冲突**：`/v1/plan/tasks` 同时出现在 `AuthWhitelist`（放行）且方法上有 `@SaCheckLogin`。
   由于 `SaServletFilter` 在更外层且已放行，注解校验形同虚设——该接口**实际未强制登录**。
2. **取消信号仅在内存**：`PlanTaskManager` 用 `ConcurrentHashMap`，多实例/重启后取消能力失效，
   且与生成请求必须落在同一实例（无分布式协调）。
3. **final 事件依赖完整拼接**：`fullText` 累积全部 token 后才解析 JSON，若 DeepSeek 输出中途被截断，
   会走到 `PLAN_PARSE_ERROR`。
4. **手写 WebClient 而非 Spring AI**：`spring-ai-starter-model-deepseek` 依赖虽已引入，
   但实际未使用，目的是精确控制 SSE 解析与超时（思考模式静默期）。
5. **`reasoning_content` 被丢弃**：思考内容仅打日志不下发前端，只透出最终 `content`。