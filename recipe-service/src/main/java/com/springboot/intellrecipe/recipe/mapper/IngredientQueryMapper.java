package com.springboot.intellrecipe.recipe.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.springboot.intellrecipe.common.entity.Ingredient;
import org.apache.ibatis.annotations.Mapper;

/**
 * 食材只读投影：取名称、图片、每 100g 热量（食谱热量的计算依据）。
 */
@Mapper
public interface IngredientQueryMapper extends BaseMapper<Ingredient> {
}
