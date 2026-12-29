package com.example.demo.controller.DemoController;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.demo.common.Result;
import com.example.demo.entity.Poem;
import com.example.demo.service.PoemService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

@Tag(name = "诗词查询")
@RestController
@RequestMapping("/demo/poems")
public class PoemController {

    @Resource
    private PoemService poemService;

    @Operation(summary = "分页查询诗词，支持标题模糊搜索")
    @GetMapping
    public Result<Page<Poem>> page(
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size,
            @RequestParam(required = false) String title) {
        return Result.success(poemService.pagePoems(current, size, title));
    }

    @Operation(summary = "根据ID查询诗词")
    @GetMapping("/{id}")
    public Result<Poem> detail(@PathVariable Integer id) {
        return Result.success(poemService.getPoemById(id));
    }
}