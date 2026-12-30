package com.springboot.intellrecipe.recipe.mealplan;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 确定性食谱合成器单测：拆分、加配、热量守恒、忌口过滤、可复现。
 */
class MealComposerTest {

    private static List<MealComposer.Ing> catalog() {
        List<MealComposer.Ing> c = new ArrayList<MealComposer.Ing>();
        c.add(new MealComposer.Ing(60008, "五花肉", 395, 0));
        c.add(new MealComposer.Ing(60012, "北豆腐", 81, 0));
        c.add(new MealComposer.Ing(60037, "绿豆芽", 18, 0));
        c.add(new MealComposer.Ing(60004, "青椒", 22, 0));
        c.add(new MealComposer.Ing(60030, "洋葱", 40, 0));
        c.add(new MealComposer.Ing(60029, "胡萝卜", 41, 0));
        c.add(new MealComposer.Ing(60005, "大蒜", 126, 0));
        c.add(new MealComposer.Ing(60038, "小米辣", 40, 0));
        c.add(new MealComposer.Ing(60007, "小葱", 27, 0));
        c.add(new MealComposer.Ing(60006, "生姜", 41, 0));
        c.add(new MealComposer.Ing(60020, "花生油", 884, 0));
        return c;
    }

    private static MealComposer.Pref pref(boolean spicy) {
        MealComposer.Pref p = new MealComposer.Pref();
        p.cuisines = new ArrayList<String>(Arrays.asList("家常菜"));
        p.tastes = new ArrayList<String>(spicy ? Arrays.asList("辣") : Arrays.asList("清淡"));
        p.healthGoal = "减脂";
        return p;
    }

    private static double targetCal(List<MealComposer.Ing> records) {
        double c = 0;
        for (MealComposer.Ing r : records) c += r.kcalPer100g * r.grams / 100.0;
        return c;
    }

    @Test
    void 三种食材拆成两道菜且热量守恒() {
        // 记录：五花肉 200g + 北豆腐 200g + 绿豆芽 150g
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>(Arrays.asList(
                new MealComposer.Ing(60008, "五花肉", 395, 200),
                new MealComposer.Ing(60012, "北豆腐", 81, 200),
                new MealComposer.Ing(60037, "绿豆芽", 18, 150)));
        double target = targetCal(records); // 790 + 162 + 27 = 979
        List<MealComposer.Dish> dishes = MealComposer.compose(records, catalog(), pref(true), new MealComposer.Options());
        assertEquals(2, dishes.size(), "3 种记录食材应拆成 2 道菜");

        double plan = 0;
        for (MealComposer.Dish d : dishes) plan += d.calories();
        assertTrue(Math.abs(plan / target - 1.0) < 0.03,
                "方案热量应与记录热量基本一致: plan=" + plan + " target=" + target);

        // 五花肉被拆分到两道菜
        int porkDishes = 0;
        double porkTotal = 0;
        for (MealComposer.Dish d : dishes) {
            for (MealComposer.DishItem it : d.items) {
                if (it.ing.id == 60008) {
                    porkDishes++;
                    porkTotal += it.grams;
                }
            }
        }
        assertEquals(2, porkDishes, "五花肉应按克数拆分到两道菜");
        assertTrue(porkTotal <= 200.0, "主料不应超过记录克数");
        assertTrue(porkTotal >= 200.0 * 0.75, "主料减少不超过 25%: " + porkTotal);

        // 每道菜都有加配的辅料（非记录食材）
        for (MealComposer.Dish d : dishes) {
            boolean hasAux = false;
            for (MealComposer.DishItem it : d.items) {
                if ("aux".equals(it.role)) hasAux = true;
            }
            assertTrue(hasAux, d.name + " 应加入少量辅料");
        }
        // 菜名是合理解释的
        System.out.println("dishes=" + dishes.get(0).name + " / " + dishes.get(1).name);
    }

    @Test
    void 只有一种猪肉时加配青椒并保持热量() {
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>(Arrays.asList(
                new MealComposer.Ing(60008, "五花肉", 395, 200)));
        double target = targetCal(records); // 790
        List<MealComposer.Dish> dishes = MealComposer.compose(records, catalog(), pref(true), new MealComposer.Options());
        assertEquals(1, dishes.size());
        assertTrue(Math.abs(dishes.get(0).calories() / target - 1.0) < 0.03);
        boolean hasAux = false;
        for (MealComposer.DishItem it : dishes.get(0).items) if ("aux".equals(it.role)) hasAux = true;
        assertTrue(hasAux);
        System.out.println("single dish=" + dishes.get(0).name);
    }

    @Test
    void 忌口食材被硬过滤() {
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>(Arrays.asList(
                new MealComposer.Ing(60008, "五花肉", 395, 200),
                new MealComposer.Ing(60012, "北豆腐", 81, 200),
                new MealComposer.Ing(60037, "绿豆芽", 18, 150)));
        MealComposer.Pref p = pref(true);
        p.avoid = new ArrayList<String>(Arrays.asList("北豆腐"));
        List<MealComposer.Dish> dishes = MealComposer.compose(records, catalog(), p, new MealComposer.Options());
        for (MealComposer.Dish d : dishes) {
            for (MealComposer.DishItem it : d.items) {
                assertTrue(it.ing.id != 60012, "忌口食材不应出现");
            }
        }
    }

    @Test
    void 换菜排除名单生效() {
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>(Arrays.asList(
                new MealComposer.Ing(60008, "五花肉", 395, 200),
                new MealComposer.Ing(60012, "北豆腐", 81, 200),
                new MealComposer.Ing(60037, "绿豆芽", 18, 150)));
        List<MealComposer.Dish> first = MealComposer.compose(records, catalog(), pref(true), new MealComposer.Options());
        MealComposer.Options opt = new MealComposer.Options();
        opt.excludeNames = new HashSet<String>(Arrays.asList(first.get(0).name));
        List<MealComposer.Dish> second = MealComposer.compose(records, catalog(), pref(true), opt);
        assertNotNull(second.get(0).name);
        assertTrue(!opt.excludeNames.contains(second.get(0).name), "排除的菜不应再次出现: " + second.get(0).name);
    }

    @Test
    void 确定性可复现() {
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>(Arrays.asList(
                new MealComposer.Ing(60008, "五花肉", 395, 200),
                new MealComposer.Ing(60012, "北豆腐", 81, 200),
                new MealComposer.Ing(60037, "绿豆芽", 18, 150)));
        List<MealComposer.Dish> a = MealComposer.compose(records, catalog(), pref(true), new MealComposer.Options());
        List<MealComposer.Dish> b = MealComposer.compose(records, catalog(), pref(true), new MealComposer.Options());
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).name, b.get(i).name);
            assertEquals(a.get(i).calories(), b.get(i).calories(), 1e-6);
            assertEquals(a.get(i).items.size(), b.get(i).items.size());
        }
    }

    @Test
    void 向量相似度对口味有区分度() {
        com.springboot.intellrecipe.recipe.vector.EmbeddingService e = new com.springboot.intellrecipe.recipe.vector.EmbeddingService();
        float[] spicyPref = e.embed("偏好菜系：川菜、家常菜。口味：辣、鲜。健康目标：减脂。");
        float[] lightPref = e.embed("偏好菜系：粤菜。口味：清淡。");
        String spicyDish = "香辣猪肉炒豆芽 川菜 辣,鲜 五花肉 绿豆芽 小米辣";
        String lightDish = "白灼虾仁 粤菜 清淡,鲜 虾仁 生姜 小葱";
        double s1 = com.springboot.intellrecipe.recipe.vector.EmbeddingService.cosine(spicyPref, e.embed(spicyDish));
        double s2 = com.springboot.intellrecipe.recipe.vector.EmbeddingService.cosine(lightPref, e.embed(spicyDish));
        assertTrue(s1 > s2, "辣偏好应更匹配香辣菜: s1=" + s1 + " s2=" + s2);
        Map<String, Double> m = new HashMap<String, Double>();
        m.put("x", s1);
        assertTrue(m.get("x") > 0);
    }
}
