package com.springboot.intellrecipe.item.dto;

import lombok.Data;

import java.io.Serializable;

@Data
public class AddCartDTO implements Serializable {
    private Long productId;
    /** 旧模式：份数 */
    private Integer quantity;
    /** 菜市场模式：购买克数（优先生效；不足最低起购按最低起购计，向上取整到步长） */
    private Integer grams;
}