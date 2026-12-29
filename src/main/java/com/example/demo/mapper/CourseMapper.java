package com.example.demo.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.demo.entity.Course;
import org.apache.ibatis.annotations.Mapper;
import org.springframework.util.StringUtils;

import java.util.List;

@Mapper
public interface CourseMapper extends BaseMapper<Course> {
    default List<Course> selectByNameLike(String name) {
        return selectList(new LambdaQueryWrapper<Course>()
                .like(StringUtils.hasText(name), Course::getName, name)
                .orderByAsc(Course::getId));
        // 继承 BaseMapper 即拥有 CRUD 方法，无需写任何 SQL
    }
}