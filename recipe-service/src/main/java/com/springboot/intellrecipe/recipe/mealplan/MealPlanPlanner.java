package com.springboot.intellrecipe.recipe.mealplan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智能食谱规划核心算法（纯函数，不依赖 Spring / 数据库，可直接单测）。
 *
 * <p>问题：给定一餐的「记录食材 → 克数」目标向量 T，和菜品库里的候选菜（每道菜由
 * recipe_ingredient 给出标准份配料向量 p），选出一道菜并给出缩放倍数 s，使
 * 「菜按配比缩放后吃到的记录量」尽量多且「超出记录的量」尽量少。
 *
 * <p>目标函数（对固定菜品，s ∈ [MIN_SCALE, MAX_SCALE] 网格搜索）：
 * <pre>
 *   covered(s)  = Σ_i min(s * p_i, T_i)     // 吃到的记录量，越多越好
 *   overflow(s) = Σ_i max(0, s * p_i - T_i) // 超出记录的量，越多越浪费
 *   score(s)    = covered(s) - OVERFLOW_PENALTY * overflow(s)
 * </pre>
 * 再叠加一个**上限 15%** 的口味偏好加分，保证口味偏好不会盖过食材匹配：
 * <pre>
 *   bonus = PREF_WEIGHT * ΣT * prefRatio(dish)   // prefRatio ∈ [0, 1]
 * </pre>
 *
 * <p>确定性：候选按 id 升序、比较用严格大于（并列保留 id 小的），同输入必同输出 ——
 * 这是「换一道菜只影响该餐、不影响其它餐」的前提。
 */
public final class MealPlanPlanner {

    /** 缩放下限：一份标准配方的 30%，再少就没有「吃这道菜」的意义了 */
    public static final double MIN_SCALE = 0.3;
    /** 缩放上限：标准配方的 3 倍（大食量/大分量记录） */
    public static final double MAX_SCALE = 3.0;
    /** 缩放网格步长：0.05，对应 200g 标准份时 10g 的粒度 */
    public static final double SCALE_STEP = 0.05;
    /** 超量惩罚系数：多出 1g 相当于少覆盖 0.6g 的得分 */
    public static final double OVERFLOW_PENALTY = 0.6;
    /** 口味偏好在总分里的最大占比 */
    public static final double PREF_WEIGHT = 0.15;

    private MealPlanPlanner() {
    }

    public static final class DishIngredient {
        public final long ingredientId;
        public final double amount;

        public DishIngredient(long ingredientId, double amount) {
            this.ingredientId = ingredientId;
            this.amount = amount;
        }
    }

    public static final class Dish {
        public final long id;
        public final String cuisineType;
        public final String tasteProfile;
        public final List<DishIngredient> ingredients;

        public Dish(long id, String cuisineType, String tasteProfile, List<DishIngredient> ingredients) {
            this.id = id;
            this.cuisineType = cuisineType;
            this.tasteProfile = tasteProfile;
            this.ingredients = ingredients == null ? Collections.<DishIngredient>emptyList() : ingredients;
        }
    }

    /** 用户偏好：菜系 / 口味 / 忌口 */
    public static final class Pref {
        public final Set<String> cuisines;
        public final Set<String> tastes;
        public final Set<Long> avoidIngredientIds;

        public Pref(Set<String> cuisines, Set<String> tastes, Set<Long> avoidIngredientIds) {
            this.cuisines = cuisines == null ? new HashSet<String>() : cuisines;
            this.tastes = tastes == null ? new HashSet<String>() : tastes;
            this.avoidIngredientIds = avoidIngredientIds == null ? new HashSet<Long>() : avoidIngredientIds;
        }
    }

    public static final class Pick {
        public final Dish dish;
        public final double scale;
        public final double covered;
        public final double overflow;
        /** 含口味偏好加分的总分（用于跨菜比较） */
        public final double score;
        /** 不含偏好加分的原始分 = covered - OVERFLOW_PENALTY * overflow（用于"第二道菜是否值得加"） */
        public final double raw;

        public Pick(Dish dish, double scale, double covered, double overflow, double score, double raw) {
            this.dish = dish;
            this.scale = scale;
            this.covered = covered;
            this.overflow = overflow;
            this.score = score;
            this.raw = raw;
        }
    }

    /**
     * 为一餐选一道菜并确定缩放倍数。
     *
     * @param candidates       全部上架菜品（内部按 id 升序排序，保证确定性）
     * @param targets          本餐的目标：食材 id → 克数
     * @param pref             用户偏好（忌口是硬过滤，菜系/口味是软加分）
     * @param excludedDishIds  本轮要排除的菜（「换一道」时传入已试过的菜）
     * @return 最优选择；若没有任何菜能覆盖到目标食材，返回 null（该餐全走直采）
     */
    /**
     * 为一餐选一道菜并确定缩放倍数。
     *
     * @param candidates       全部上架菜品（内部按 id 升序排序，保证确定性）
     * @param capacities       本餐目标容量：食材 id → 克数（已含 0，表示该食材已被前一道菜吃满）
     * @param pref             用户偏好（忌口是硬过滤，菜系/口味是软加分）
     * @param excludedDishIds  本轮要排除的菜（「换一道」时传入已试过的菜 / 已选中的菜）
     * @return 最优选择；若没有任何菜能覆盖到目标食材，返回 null（该餐全走直采）
     */
    public static Pick chooseOne(List<Dish> candidates, Map<Long, Double> capacities, Pref pref,
                                 Set<Long> excludedDishIds) {
        if (candidates == null || candidates.isEmpty() || capacities == null || capacities.isEmpty()) {
            return null;
        }
        Set<Long> excluded = excludedDishIds == null ? Collections.<Long>emptySet() : excludedDishIds;
        Pref p = pref == null ? new Pref(null, null, null) : pref;

        double totalCapacity = 0;
        for (Double v : capacities.values()) {
            if (v != null && v > 0) totalCapacity += v;
        }
        if (totalCapacity <= 0) return null;

        List<Dish> sorted = new ArrayList<Dish>(candidates);
        Collections.sort(sorted, (a, b) -> Long.compare(a.id, b.id));

        Pick best = null;
        for (Dish dish : sorted) {
            if (excluded.contains(dish.id)) continue;
            if (containsAvoid(dish, p)) continue;
            Pick evaluated = evaluate(dish, capacities);
            if (evaluated == null) continue; // 没能覆盖任何目标食材 → 这道菜对这餐没意义

            double score = evaluated.raw + PREF_WEIGHT * totalCapacity * prefRatio(dish, p);
            Pick withPref = new Pick(dish, evaluated.scale, evaluated.covered, evaluated.overflow, score, evaluated.raw);
            if (best == null || score > best.score + 1e-9) {
                best = withPref;
            }
        }
        return best;
    }

    /**
     * 固定一道菜，求它在给定目标容量下的最优缩放倍数。
     * 用于「换一道」时固定保留其它菜、以及多菜顺序选菜。
     */
    public static Pick evaluate(Dish dish, Map<Long, Double> capacities) {
        if (dish == null || capacities == null || capacities.isEmpty()) return null;
        double bestScale = 1.0;
        double bestRaw = Double.NEGATIVE_INFINITY;
        double bestCovered = 0;
        double bestOverflow = 0;
        for (double s = MIN_SCALE; s <= MAX_SCALE + 1e-9; s += SCALE_STEP) {
            double covered = 0;
            double overflow = 0;
            for (DishIngredient di : dish.ingredients) {
                Double t = capacities.get(di.ingredientId);
                if (t == null) continue;
                double v = s * di.amount;
                if (v <= t) {
                    covered += v;
                } else {
                    covered += t;
                    overflow += v - t;
                }
            }
            double raw = covered - OVERFLOW_PENALTY * overflow;
            // 并列时取更接近标准份（s=1）的，避免无意义地放大/缩小
            if (raw > bestRaw + 1e-9
                    || (Math.abs(raw - bestRaw) <= 1e-9 && Math.abs(s - 1.0) < Math.abs(bestScale - 1.0))) {
                bestRaw = raw;
                bestScale = s;
                bestCovered = covered;
                bestOverflow = overflow;
            }
        }
        if (bestCovered <= 1e-6) return null;
        return new Pick(dish, round2(bestScale), bestCovered, bestOverflow, bestRaw, bestRaw);
    }

    /** 忌口硬过滤：菜里含任一忌口食材就整道排除 */
    public static boolean containsAvoid(Dish dish, Pref pref) {
        if (pref == null || pref.avoidIngredientIds.isEmpty()) return false;
        for (DishIngredient di : dish.ingredients) {
            if (pref.avoidIngredientIds.contains(di.ingredientId)) return true;
        }
        return false;
    }

    /**
     * 口味偏好命中度 ∈ [0,1]：菜系命中 0.7，每个口味命中 0.15（最多两个）。
     * 用包含匹配是因为库里的 taste_profile 是「辣,香,鲜」这类拼串。
     */
    public static double prefRatio(Dish dish, Pref pref) {
        if (pref == null) return 0;
        double ratio = 0;
        if (dish.cuisineType != null) {
            for (String c : pref.cuisines) {
                if (c != null && !c.trim().isEmpty() && dish.cuisineType.contains(c.trim())) {
                    ratio += 0.7;
                    break;
                }
            }
        }
        if (dish.tasteProfile != null) {
            int hit = 0;
            for (String t : pref.tastes) {
                if (t == null || t.trim().isEmpty()) continue;
                if (dish.tasteProfile.contains(t.trim())) {
                    hit++;
                    if (hit >= 2) break;
                }
            }
            ratio += 0.15 * hit;
        }
        return Math.min(1.0, ratio);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
