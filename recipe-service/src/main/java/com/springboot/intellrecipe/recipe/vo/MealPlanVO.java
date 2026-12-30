package com.springboot.intellrecipe.recipe.vo;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 智能食谱规划结果（生成 / 换一道 返回同一结构）。
 *
 * <p>v2（菜市场模式 + AI 自由配餐）：
 * <ul>
 *   <li>每餐按记录热量为"预设目标"，菜品可加少量辅料、把同一主料按克数拆分到多道菜；</li>
 *   <li>采购清单按"需买克数 → 最低起购/步长归一 → 实付克数"给出，直接按克加购。</li>
 * </ul>
 */
@Data
public class MealPlanVO {

    private String date;
    private Boolean empty;
    private String message;

    /** 用户口味偏好（来自向量库 / preference_memory 的同一份文本） */
    private PrefVO preference;

    /** AI 配餐是否可用（DeepSeek key 已配置） */
    private Boolean aiEnabled;
    /** deepseek / template */
    private String aiEngine;

    /** 向量库后端：qdrant / memory-fallback / memory */
    private String vectorBackend;

    private List<MealVO> meals = new ArrayList<MealVO>();
    private TotalsVO totals = new TotalsVO();
    private List<CartItemVO> cartItems = new ArrayList<CartItemVO>();
    /** 提示（AI 兜底、忌口过滤等） */
    private List<String> notices = new ArrayList<String>();

    @Data
    public static class PrefVO {
        private List<String> cuisines = new ArrayList<String>();
        private List<String> tastes = new ArrayList<String>();
        private List<String> avoidIngredients = new ArrayList<String>();
        private String healthGoal;
        private Integer dailyCalorieTarget;
        /** 写入向量库的口味偏好文本 */
        private String preferenceText;
    }

    @Data
    public static class MealVO {
        private Integer mealType;
        private String mealName;

        /** 本餐记录食材明细（克） */
        private List<RecordVO> records = new ArrayList<RecordVO>();
        /** 本餐菜品 */
        private List<DishVO> dishes = new ArrayList<DishVO>();
        /** 菜谱记录之外的加配食材（辅料/调味料） */
        private List<AddedVO> addedIngredients = new ArrayList<AddedVO>();
        /** 记录食材的实际使用情况（拆分到多道菜后合计） */
        private List<UsageVO> recordUsage = new ArrayList<UsageVO>();

        private BigDecimal targetCalories = BigDecimal.ZERO;
        private BigDecimal planCalories = BigDecimal.ZERO;
        /** 方案热量相对记录热量偏差（%）：正=超出，负=偏少 */
        private BigDecimal calorieDiffPct = BigDecimal.ZERO;
        private BigDecimal recordGrams = BigDecimal.ZERO;
        private BigDecimal planGrams = BigDecimal.ZERO;
        /** AI 定制 / 菜谱库 / 模板合成 */
        private String source;
        private String tip;
    }

    @Data
    public static class RecordVO {
        private Long ingredientId;
        private String name;
        private BigDecimal grams;
        private BigDecimal calories;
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
        /** AI 定制 / 菜谱库 / 模板合成 */
        private String source;
        private BigDecimal calories;
        /** 与用户口味偏好向量的余弦相似度（向量库口径，0~1） */
        private BigDecimal prefScore;
        private List<String> steps = new ArrayList<String>();
        private List<DishIngredientVO> ingredients = new ArrayList<DishIngredientVO>();
    }

    @Data
    public static class DishIngredientVO {
        private Long ingredientId;
        private String name;
        private BigDecimal grams;
        /** main=记录主料（可拆分到多道菜） / aux=加配辅料 / seasoning=调味料 */
        private String role;
        private Boolean inTarget;
        private BigDecimal calories;
        private Long productId;
        private String productName;
        private String image;
    }

    @Data
    public static class AddedVO {
        private Long ingredientId;
        private String name;
        private BigDecimal grams;
        private BigDecimal calories;
        private String role;
        private String productName;
    }

    @Data
    public static class UsageVO {
        private Long ingredientId;
        private String name;
        private BigDecimal recordGrams;
        private BigDecimal usedGrams;
        /** 使用量 / 记录量（%） */
        private BigDecimal pct;
    }

    @Data
    public static class TotalsVO {
        private BigDecimal targetCalories = BigDecimal.ZERO;
        private BigDecimal planCalories = BigDecimal.ZERO;
        private BigDecimal calorieDiffPct = BigDecimal.ZERO;
        private BigDecimal targetGrams = BigDecimal.ZERO;
        private BigDecimal planGrams = BigDecimal.ZERO;
        private Integer dishCount = 0;
        private Integer addedIngredientCount = 0;
        private Integer recordKinds = 0;
        private Integer usedKinds = 0;
        private Integer cartItemCount = 0;
        private BigDecimal needGramsTotal = BigDecimal.ZERO;
        private BigDecimal buyGramsTotal = BigDecimal.ZERO;
        private BigDecimal cartTotalPrice = BigDecimal.ZERO;
    }

    @Data
    public static class CartItemVO {
        private Long ingredientId;
        private String name;
        private String image;
        private Long productId;
        private String productName;
        /** 方案需要多少克 */
        private BigDecimal needGrams;
        /** 实际要买多少克（≥ 最低起购，且向上取整到步长） */
        private BigDecimal buyGrams;
        private Integer minGrams;
        private Integer stepGrams;
        /** 是否触发最低起购 */
        private Boolean minApplied;
        /** 单价：元/100g */
        private BigDecimal pricePer100g;
        /** 小计 = pricePer100g * buyGrams / 100 */
        private BigDecimal subtotal;
        /** record=记录食材 / added=加配食材 */
        private String source;
    }
}
