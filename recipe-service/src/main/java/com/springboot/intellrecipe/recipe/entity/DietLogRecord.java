package com.springboot.intellrecipe.recipe.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * diet_log 的只读投影（同库直连，避免为一次只读补全引入跨服务 RPC）。
 * 写路径仍归 diet-service。
 */
@Data
@TableName("diet_log")
public class DietLogRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private Long ingredientId;
    private String ingredientName;
    private BigDecimal caloriesPer100g;
    private BigDecimal grams;
    private Integer mealType;
    private LocalDate logDate;
    private LocalDateTime createTime;
}
