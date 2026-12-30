package com.springboot.intellrecipe.common.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("product")
public class Product implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long merchantId;

    /** 对应食材 ID（平台自营模式：一个食材恰好一个商品，由 uk_product_ingredient 约束） */
    private Long ingredientId;

    private String name;

    private BigDecimal price;

    private String image;

    private String description;

    private BigDecimal weight;

    /** 最低起购克数（菜市场模式：如猪肉 200g、蔬菜 100g、调味料 20g） */
    private Integer minGrams;

    /** 称重步长（克）：购买克数向上取整到步长 */
    private Integer stepGrams;

    private String unit;

    private Integer status;

    /** 总库存（含已被未支付订单锁定的部分） */
    private Integer stock;

    /** 已锁定库存：下单未支付时占用，支付时转为真实扣减，取消时归还 */
    private Integer lockStock;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}
