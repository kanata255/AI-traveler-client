package com.example.demo.controller.DemoController;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.demo.common.Result;
import com.example.demo.entity.Course;
import com.example.demo.mapper.CourseMapper;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/courses")
public class DemoController {

    private final CourseMapper courseMapper;

    public DemoController(CourseMapper courseMapper) {
        this.courseMapper = courseMapper;
    }

    // ============================================================
    // GET：获取课程数据
    // 无参数：GET http://localhost:8080/courses              → 返回全部
    // 有参数：GET http://localhost:8080/courses?name=Java    → 按名称模糊匹配
    // ============================================================
    @GetMapping
    public Result<List<Course>> getCourses(
            @RequestParam(required = false) String name,
            @RequestParam(required = false) BigDecimal minScore,
            @RequestParam(required = false) BigDecimal maxScore) {

        QueryWrapper<Course> wrapper = new QueryWrapper<>();
        if (name != null && !name.isBlank()) {
            wrapper.like("name", name);
        }
        if (minScore != null) {
            wrapper.ge("score", minScore);
        }
        if (maxScore != null) {
            wrapper.le("score", maxScore);
        }
        wrapper.orderByAsc("id");

        // ① 查询
        List<Course> list = courseMapper.selectList(wrapper);

        // ② 输出一次
        System.out.println("查询结果共 " + list.size() + " 条：");
        list.forEach(course ->
                System.out.println("id=" + course.getId()
                        + ", name=" + course.getName()
                        + ", score=" + course.getScore()));

        // ③ 返回
        return Result.success(list);
    }

    // ============================================================
    // POST：新增课程
    // POST http://localhost:8080/courses
    // Body: {"name":"Python","score":95.5}
    // ============================================================
    @PostMapping
    public Result<Course> addCourse(@RequestBody Course course) {
        if (course.getName() == null || course.getName().isBlank()) {
            return Result.error(400, "课程名称不能为空");
        }
        if (course.getScore() == null) {
            course.setScore(BigDecimal.ZERO);
        }
        course.setId(null); // 防止前端传 id 干扰自增

        int rows = courseMapper.insert(course);
        if (rows <= 0) {
            return Result.error("新增失败");
        }
        return Result.success(course);
    }

    // ============================================================
    // PUT：根据 ID 修改课程
    // PUT http://localhost:8080/courses/1
    // Body: {"name":"Java高级","score":99.0}
    // ============================================================
    @PutMapping("/{id}")
    public Result<Course> updateCourse(@PathVariable Long id,
                                       @RequestBody Course course) {
        Course existing = courseMapper.selectById(id);
        if (existing == null) {
            return Result.error(404, "要修改的课程不存在, id=" + id);
        }

        course.setId(id);
        int rows = courseMapper.updateById(course);
        if (rows <= 0) {
            return Result.error("修改失败");
        }
        return Result.success(course);
    }
}