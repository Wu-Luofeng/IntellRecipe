package com.springboot.intellrecipe.recipe.vo;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 智能食谱规划结果（一次生成 / 一次换菜 都返回同一结构，前端整页刷新）。
 */
@Data
public class MealPlanVO {

    /** 规划日期 yyyy-MM-dd */
    private String date;

    /** true = 当天没有饮食记录，无法规划（message 里带提示） */
    private Boolean empty;

    private String message;

    /** 用户偏好快照（前端展示"已按你的偏好：川菜 / 辣"） */
    private PrefVO preference;

    /** 按餐次（早餐/午餐/晚餐/加餐）组织的方案 */
    private List<MealVO> meals = new ArrayList<MealVO>();

    /** 全日汇总 */
    private TotalsVO totals = new TotalsVO();

    /** 采购清单（可直接加购） */
    private List<CartItemVO> cartItems = new ArrayList<CartItemVO>();

    @Data
    public static class PrefVO {
        private List<String> cuisines = new ArrayList<String>();
        private List<String> tastes = new ArrayList<String>();
        private List<String> avoidIngredients = new ArrayList<String>();
        private String healthGoal;
        private Integer dailyCalorieTarget;
    }

    @Data
    public static class MealVO {
        private Integer mealType;
        private String mealName;

        /** 本餐菜品（0 道 = 该餐食材没有匹配的菜，全部直采） */
        private List<DishVO> dishes = new ArrayList<DishVO>();

        /** 本餐直采补足项：菜谱没覆盖到 / 覆盖不足的食材，按记录克数补足 */
        private List<DirectVO> directs = new ArrayList<DirectVO>();

        /** 本餐记录总量（克） */
        private BigDecimal targetGrams = BigDecimal.ZERO;
        /** 本餐菜品 + 直采的实际总量（克） */
        private BigDecimal planGrams = BigDecimal.ZERO;
        /** 本餐记录热量（千卡） */
        private BigDecimal targetCalories = BigDecimal.ZERO;
        /** 本餐方案热量（千卡）= 菜品 + 直采 */
        private BigDecimal planCalories = BigDecimal.ZERO;
        /** 菜谱覆盖率（%）：菜谱吃到的记录克数 / 记录总克数 */
        private BigDecimal coveragePct = BigDecimal.ZERO;
        /** 提示语（无匹配菜谱时给出解释） */
        private String tip;
    }

    @Data
    public static class DishVO {
        private Long dishId;
        private String name;
        private String description;
        private String cuisineType;
        private String tasteProfile;
        private String image;
        private Integer cookingTime;
        private Integer difficulty;
        /** 相对标准份的缩放倍数（0.30 ~ 3.00） */
        private BigDecimal scale;
        /** 本菜热量（千卡） */
        private BigDecimal calories;
        private List<String> steps = new ArrayList<String>();
        /** 本菜配料（已按缩放倍数换算成实际克数） */
        private List<DishIngredientVO> ingredients = new ArrayList<DishIngredientVO>();
        /** 本菜对本餐记录食材的覆盖说明，例如「覆盖 鸡蛋 150g、西红柿 200g」 */
        private String matchDesc;
    }

    @Data
    public static class DishIngredientVO {
        private Long ingredientId;
        private String name;
        private String unit;
        /** 标准份用量（recipe_ingredient.amount） */
        private BigDecimal baseGrams;
        /** 方案用量 = baseGrams * scale */
        private BigDecimal grams;
        private BigDecimal calories;
        /** 是否属于本餐的记录食材 */
        private Boolean inTarget;
        /** 记录量（inTarget=true 时有值） */
        private BigDecimal targetGrams;
        private Long productId;
        private String productName;
        private String image;
    }

    @Data
    public static class DirectVO {
        private Long ingredientId;
        private String name;
        private String image;
        /** 直采克数（= 记录量 - 菜品已覆盖量） */
        private BigDecimal grams;
        private BigDecimal calories;
        private BigDecimal targetGrams;
        private Long productId;
        private String productName;
    }

    @Data
    public static class TotalsVO {
        /** 记录总克数 */
        private BigDecimal targetGrams = BigDecimal.ZERO;
        /** 方案总克数（菜品用量 + 直采） */
        private BigDecimal planGrams = BigDecimal.ZERO;
        /** 记录总热量 */
        private BigDecimal targetCalories = BigDecimal.ZERO;
        /** 方案总热量 */
        private BigDecimal planCalories = BigDecimal.ZERO;
        /** 菜谱覆盖率（%） */
        private BigDecimal coveragePct = BigDecimal.ZERO;
        /** 超量偏差（%）：菜品超出记录的克数 / 记录总克数 */
        private BigDecimal deviationPct = BigDecimal.ZERO;
        private Integer targetIngredientCount = 0;
        private Integer coveredIngredientCount = 0;
        private Integer dishCount = 0;
        private Integer cartItemCount = 0;
        private BigDecimal cartTotalPrice = BigDecimal.ZERO;
    }

    @Data
    public static class CartItemVO {
        private Long ingredientId;
        private String name;
        private String image;
        private Long productId;
        private String productName;
        /** 需要量（克） */
        private BigDecimal grams;
        /** 商品规格（克/份） */
        private BigDecimal specGrams;
        /** 应购份数 = ceil(grams / specGrams) */
        private Integer quantity;
        /** 单价（元/份） */
        private BigDecimal price;
        /** 小计（元） */
        private BigDecimal subtotal;
        /** dish=菜品引入 / direct=直采补足 / dish+direct=两者都有 / condiment=菜谱调料（记录外引入） */
        private String source;
    }
}
