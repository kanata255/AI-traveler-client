package com.example.demo.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.IService;
import com.example.demo.entity.Poem;

public interface PoemService extends IService<Poem> {

    /** 分页查询，title 可为空做模糊匹配 */
    Page<Poem> pagePoems(long current, long size, String title);

    /** 按 id 查询 */
    Poem getPoemById(Integer id);
}