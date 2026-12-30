package com.springboot.intellrecipe.recipe.dto;

import lombok.Data;

import java.util.List;

/**
 * 智能食谱规划请求。
 * <ul>
 *   <li>生成：只需 date（缺省今天）</li>
 *   <li>换一道：date + mealType + replaceIndex + pinDishIds（该餐保留的其它菜，按原顺序）
 *       + excludeDishIds（该餐已试过的菜，含被替换掉的这道）</li>
 * </ul>
 */
@Data
public class MealPlanRequest {
    /** 规划日期 yyyy-MM-dd，缺省为今天 */
    private String date;
    /** 换菜时指定餐次 0早 1午 2晚 3加餐 */
    private Integer mealType;
    /** 换菜时要排除的菜品 id（已试过 / 不满意的） */
    private List<Long> excludeDishIds;
    /** 换菜时要保留的其它菜品 id（按原展示顺序），只重算被替换的位置 */
    private List<Long> pinDishIds;
    /** 被替换菜品在该餐菜品列表中的下标（新菜会放回这个位置） */
    private Integer replaceIndex;
}
