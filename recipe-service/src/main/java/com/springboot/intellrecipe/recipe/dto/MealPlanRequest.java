package com.springboot.intellrecipe.recipe.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 智能食谱规划请求。
 * <ul>
 *   <li>生成：只需 date（缺省今天）</li>
 *   <li>换一道：date + mealType + excludeDishNames（该餐不想再看到的菜名，含被点的那道）
 *       + keepDishNames（该餐其它菜名）+ keepDishes（该餐其它菜的原样明细，服务端固定保留、只重算剩余食材）</li>
 * </ul>
 */
@Data
public class MealPlanRequest {
    /** 规划日期 yyyy-MM-dd，缺省为今天 */
    private String date;
    /** 换菜时指定餐次 0早 1午 2晚 3加餐 */
    private Integer mealType;
    /** 换菜：要排除的菜名（已试过 / 不满意的） */
    private List<String> excludeDishNames;
    /** 换菜：尽量保留的其它菜名 */
    private List<String> keepDishNames;
    /** 换菜：原样保留的其它菜（前端把当前方案里未点击换菜的菜品传回） */
    private List<KeepDish> keepDishes;
    /** 是否允许使用 AI 配餐（默认 true；false 则用模板合成） */
    private Boolean useAi;

    @Data
    public static class KeepDish {
        private String name;
        private Long recipeId;
        private String description;
        private String cuisineType;
        private String tasteProfile;
        private String source;
        private List<String> steps = new ArrayList<String>();
        private List<KeepItem> items = new ArrayList<KeepItem>();
    }

    @Data
    public static class KeepItem {
        private Long ingredientId;
        private String name;
        private Double grams;
        private String role;
    }
}
