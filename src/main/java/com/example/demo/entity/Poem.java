package com.example.demo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 诗词表实体
 */
@Data
@TableName("poems")
public class Poem {

    @TableId(value = "id", type = IdType.AUTO)
    private Integer id;

    /** 诗词标题 */
    private String title;
}