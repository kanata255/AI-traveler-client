package com.example.demo.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.demo.entity.Poem;
import com.example.demo.mapper.PoemMapper;
import com.example.demo.service.PoemService;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class PoemServiceImpl extends ServiceImpl<PoemMapper, Poem> implements PoemService {

    @Override
    public Page<Poem> pagePoems(long current, long size, String title) {
        LambdaQueryWrapper<Poem> wrapper = new LambdaQueryWrapper<>();
        // title 非空时做模糊查询
        wrapper.like(StringUtils.hasText(title), Poem::getTitle, title)
                .orderByAsc(Poem::getId);
        return this.page(new Page<>(current, size), wrapper);
    }

    @Override
    public Poem getPoemById(Integer id) {
        return this.getById(id);
    }
}