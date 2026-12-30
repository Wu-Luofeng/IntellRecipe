package com.springboot.intellrecipe.recipe.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.springboot.intellrecipe.common.entity.Product;
import org.apache.ibatis.annotations.Mapper;

/**
 * 商品只读投影：平台自营后 ingredient ↔ product 一对一，用于把方案克数换算成可购 SKU。
 * 写路径仍归 item-service。
 */
@Mapper
public interface ProductQueryMapper extends BaseMapper<Product> {
}
