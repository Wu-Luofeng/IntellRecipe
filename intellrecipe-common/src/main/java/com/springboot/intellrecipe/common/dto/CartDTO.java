package com.springboot.intellrecipe.common.dto;

import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;

@Data
public class CartDTO implements Serializable {
    private Long id;
    private Long userId;
    private Long productId;
    private Long merchantId;
    private String productName;
    private String productImage;
    private BigDecimal productPrice;
    private Integer quantity;
    /** 购买克数（菜市场模式） */
    private Integer grams;
    /** 最低起购克数 */
    private Integer minGrams;
    /** 称重步长（克） */
    private Integer stepGrams;
    private Integer selected;
    /** 小计金额：按克模式 = productPrice(元/100g) * grams / 100 */
    private BigDecimal subtotal;
}