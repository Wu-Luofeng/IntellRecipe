package com.springboot.intellrecipe.recipe.mealplan;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MealPlanPlanner 纯算法单测（不依赖 Spring / 数据库）。
 * 食材 id 对应 seed：60001 鸡蛋 / 60002 西红柿 / 60007 小葱 / 60012 北豆腐 / 60021 盐 / 60039 豆瓣酱。
 */
public class MealPlanPlannerTest {

    private static final long EGG = 60001L;
    private static final long TOMATO = 60002L;
    private static final long SCALLION = 60007L;
    private static final long TOFU = 60012L;
    private static final long SALT = 60021L;
    private static final long DOUBAN = 60039L;
    private static final long RICE = 60015L;

    private static MealPlanPlanner.Dish dish(long id, String cuisine, String taste, long[] ingIds, double[] amounts) {
        List<MealPlanPlanner.DishIngredient> list = new ArrayList<MealPlanPlanner.DishIngredient>();
        for (int i = 0; i < ingIds.length; i++) {
            list.add(new MealPlanPlanner.DishIngredient(ingIds[i], amounts[i]));
        }
        return new MealPlanPlanner.Dish(id, cuisine, taste, list);
    }

    /** 对应 seed 里的西红柿炒蛋：西红柿 200 / 鸡蛋 100 / 小葱 5 / 盐 5 */
    private static MealPlanPlanner.Dish tomatoEgg() {
        return dish(2, "家常菜", "清淡,鲜",
                new long[]{TOMATO, EGG, SCALLION, SALT}, new double[]{200, 100, 5, 5});
    }

    /** 麻婆豆腐：北豆腐 300 / 豆瓣酱 30 */
    private static MealPlanPlanner.Dish mapoTofu() {
        return dish(3, "川菜", "辣,麻,鲜", new long[]{TOFU, DOUBAN}, new double[]{300, 30});
    }

    private static Map<Long, Double> targets(Object... kv) {
        Map<Long, Double> m = new HashMap<Long, Double>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((Long) kv[i], ((Number) kv[i + 1]).doubleValue());
        }
        return m;
    }

    private static MealPlanPlanner.Pref noPref() {
        return new MealPlanPlanner.Pref(null, null, null);
    }

    @Test
    public void perfectRatioPicksScaleOneAndCoversAll() {
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(tomatoEgg(), mapoTofu());
        MealPlanPlanner.Pick pick = MealPlanPlanner.chooseOne(dishes, targets(TOMATO, 200, EGG, 100),
                noPref(), Collections.<Long>emptySet());

        assertNotNull(pick);
        assertEquals(2L, pick.dish.id);
        assertEquals(1.0, pick.scale, 1e-9);
        assertEquals(300.0, pick.covered, 0.01);
        assertEquals(0.0, pick.overflow, 0.01);
    }

    @Test
    public void mismatchRatioCapsOverflowAndFitsAsMuchAsPossible() {
        // 记录 西红柿300 + 鸡蛋200（比例 3:2），菜是 2:1，无解 → 最优 s=1.5：西300全中，蛋150只中150，不溢出
        List<MealPlanPlanner.Dish> dishes = Collections.singletonList(tomatoEgg());
        MealPlanPlanner.Pick pick = MealPlanPlanner.chooseOne(dishes, targets(TOMATO, 300, EGG, 200),
                noPref(), Collections.<Long>emptySet());

        assertNotNull(pick);
        assertEquals(1.5, pick.scale, 1e-9);
        // 西红柿 300 全覆盖 + 鸡蛋 150 = 450；鸡蛋还剩 50g 走直采
        assertEquals(450.0, pick.covered, 0.01);
        assertEquals(0.0, pick.overflow, 0.01);
    }

    @Test
    public void noIngredientHitReturnsNullSoMealFallsBackToDirectPurchase() {
        // 记录只有大米（没有菜谱含大米）→ 没有任何菜覆盖 → null，由调用方走全直采
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(tomatoEgg(), mapoTofu());
        MealPlanPlanner.Pick pick = MealPlanPlanner.chooseOne(dishes, targets(RICE, 200),
                noPref(), Collections.<Long>emptySet());
        assertNull(pick);
    }

    @Test
    public void avoidedIngredientFiltersWholeDish() {
        // 记录里既有 鸡蛋+西红柿，也有 北豆腐；忌口鸡蛋 → 西红柿炒蛋整道被排除，只能选麻婆豆腐
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(tomatoEgg(), mapoTofu());
        MealPlanPlanner.Pref pref = new MealPlanPlanner.Pref(
                null, null, new HashSet<Long>(Collections.singletonList(EGG)));

        MealPlanPlanner.Pick pick = MealPlanPlanner.chooseOne(dishes,
                targets(TOMATO, 200, EGG, 100, TOFU, 300), pref, Collections.<Long>emptySet());

        assertNotNull(pick);
        assertEquals(3L, pick.dish.id);
        assertEquals(1.0, pick.scale, 1e-9);
    }

    @Test
    public void excludedDishesSwitchToNextBest() {
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(tomatoEgg(), mapoTofu());
        Map<Long, Double> t = targets(TOMATO, 200, EGG, 100, TOFU, 300);

        MealPlanPlanner.Pick first = MealPlanPlanner.chooseOne(dishes, t, noPref(), Collections.<Long>emptySet());
        assertNotNull(first);
        // 「换一道」：排除刚选的这道
        MealPlanPlanner.Pick second = MealPlanPlanner.chooseOne(dishes, t, noPref(),
                new HashSet<Long>(Collections.singletonList(first.dish.id)));
        assertNotNull(second);
        assertTrue(second.dish.id != first.dish.id);
        // 全部排除后无菜可选
        MealPlanPlanner.Pick third = MealPlanPlanner.chooseOne(dishes, t, noPref(),
                new HashSet<Long>(Arrays.asList(tomatoEgg().id, mapoTofu().id)));
        assertNull(third);
    }

    @Test
    public void preferenceBreaksTieWithoutOverridingMatch() {
        // 两道菜覆盖率完全一致（都只含北豆腐 300，标准份 300），一道川菜（偏好命中），一道家常菜
        MealPlanPlanner.Dish sichuan = dish(11, "川菜", "辣", new long[]{TOFU}, new double[]{300});
        MealPlanPlanner.Dish home = dish(12, "家常菜", "清淡", new long[]{TOFU}, new double[]{300});
        // 故意让川菜排后面，验证偏好能把它翻上来
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(home, sichuan);
        MealPlanPlanner.Pref pref = new MealPlanPlanner.Pref(
                new HashSet<String>(Collections.singletonList("川菜")),
                new HashSet<String>(Collections.singletonList("辣")),
                Collections.<Long>emptySet());

        MealPlanPlanner.Pick pick = MealPlanPlanner.chooseOne(dishes, targets(TOFU, 300), pref,
                Collections.<Long>emptySet());
        assertNotNull(pick);
        assertEquals(11L, pick.dish.id);
    }

    @Test
    public void determinismSameInputSameOutput() {
        List<MealPlanPlanner.Dish> dishes = Arrays.asList(mapoTofu(), tomatoEgg());
        Map<Long, Double> t = targets(TOMATO, 150, EGG, 120, TOFU, 260);
        MealPlanPlanner.Pick a = MealPlanPlanner.chooseOne(dishes, t, noPref(), Collections.<Long>emptySet());
        MealPlanPlanner.Pick b = MealPlanPlanner.chooseOne(dishes, t, noPref(), Collections.<Long>emptySet());
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(a.dish.id, b.dish.id);
        assertEquals(a.scale, b.scale, 0.0);
    }
}
