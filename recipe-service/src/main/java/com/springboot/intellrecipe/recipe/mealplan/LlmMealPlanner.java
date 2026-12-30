package com.springboot.intellrecipe.recipe.mealplan;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.springboot.intellrecipe.recipe.client.DeepSeekClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DeepSeek 智能配餐：让模型根据"本餐记录的 2~3 种食材 + 热量目标 + 口味偏好"自由组合菜品
 * （可以加少量辅料、把一种主料按克数拆到两道菜、适当减少主料克数）。
 *
 * <p>职责边界：<b>模型只负责创意与做法，克数与热量由服务端校验/配平</b>：
 * <ol>
 *   <li>食材 id 必须真实存在、不能是忌口食材；</li>
 *   <li>记录食材用量合计必须在记录的 70%~115%（"适当增减"的硬边界）；</li>
 *   <li>辅料/调料不能喧宾夺主（非记录食材热量 ≤ 目标的 20%）；</li>
 *   <li>热量偏离目标 > 6% 时自动等比缩放克数；缩放后仍不达标 → 返回 null 由模板合成兜底。</li>
 * </ol>
 */
@Slf4j
@Component
public class LlmMealPlanner {

    @Resource
    private DeepSeekClient deepSeekClient;

    @Value("${intellrecipe.llm.meal-plan-enabled:true}")
    private boolean enabled;

    public static class Context {
        public int mealType;
        public String mealName;
        public List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>();
        public double targetCalories;
        public List<MealComposer.Ing> catalog = new ArrayList<MealComposer.Ing>();
        public MealComposer.Pref pref = new MealComposer.Pref();
        /** 向量库召回的同口味菜品（作为参考，不是必须） */
        public List<Map<String, Object>> referenceDishes = new ArrayList<Map<String, Object>>();
        public List<String> excludeNames = new ArrayList<String>();
        public List<String> keepDishNames = new ArrayList<String>();
        /** 本次最多生成几道菜（换一道时剩余食材只够做 1 道，传 1） */
        public int maxDishes;
    }

    public boolean isAvailable() {
        return enabled && deepSeekClient.isConfigured();
    }

    public String modelName() {
        return "deepseek-chat";
    }

    /**
     * 调 DeepSeek 生成一餐菜品；任何解析/校验失败返回 null（调用方回退到模板合成）。
     */
    public List<MealComposer.Dish> plan(Context ctx) {
        if (!isAvailable()) return null;
        try {
            String system = "你是一名注册营养师兼家常菜厨师，擅长根据用户已有的食材设计可执行的一日三餐。"
                    + "你只输出严格 JSON，不输出任何解释文字。";
            String user = buildPrompt(ctx);
            String resp = deepSeekClient.chatRaw(system, user, 0.5, 1400, true);
            String content = extractContent(resp);
            if (content == null) return null;
            content = stripFence(content);
            JSONObject root = JSONUtil.parseObj(content);
            JSONArray arr = root.getJSONArray("dishes");
            if (arr == null || arr.isEmpty()) return null;
            List<MealComposer.Dish> dishes = parseAndNormalize(arr, ctx);
            if (dishes == null || dishes.isEmpty()) {
                log.warn("[LLM] 输出未通过校验，原始内容：{}",
                        content.length() > 700 ? content.substring(0, 700) : content);
                return null;
            }
            log.info("[LLM] 本餐 {} 生成 {} 道菜，目标 {} kcal → 方案 {} kcal", ctx.mealType, dishes.size(),
                    Math.round(ctx.targetCalories), Math.round(sumCalories(dishes)));
            return dishes;
        } catch (Exception e) {
            log.warn("[LLM] 配餐失败，回退模板合成：{}", e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ Prompt

    private String buildPrompt(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("请为用户的「").append(ctx.mealName).append("」设计菜品。\n\n");
        sb.append("【本餐记录食材（精确到克）】\n");
        for (MealComposer.Ing r : ctx.records) {
            sb.append("- ").append(r.name).append(" ").append(trim(r.grams)).append("g（")
                    .append(trim(Math.round(r.kcalPer100g))).append(" kcal/100g）\n");
        }
        sb.append("【本餐热量目标（= 记录食材热量合计）】").append(Math.round(ctx.targetCalories)).append(" kcal\n");
        sb.append("【用户口味偏好】");
        sb.append("菜系 ").append(joinOr(ctx.pref.cuisines, "不限"))
                .append("；口味 ").append(joinOr(ctx.pref.tastes, "不限"))
                .append("；健康目标 ").append(ctx.pref.healthGoal == null || ctx.pref.healthGoal.isEmpty() ? "均衡" : ctx.pref.healthGoal)
                .append("；忌口 ").append(joinOr(ctx.pref.avoid, "无")).append("\n");
        if (ctx.referenceDishes != null && !ctx.referenceDishes.isEmpty()) {
            sb.append("【向量库按口味偏好召回的参考菜品（可借鉴做法，不必照搬）】");
            for (Map<String, Object> d : ctx.referenceDishes) {
                sb.append(d.get("name")).append("(").append(d.get("tasteProfile")).append(") ");
            }
            sb.append("\n");
        }
        if (ctx.keepDishNames != null && !ctx.keepDishNames.isEmpty()) {
            sb.append("【请尽量保留的其它菜】").append(String.join("、", ctx.keepDishNames)).append("\n");
        }
        if (ctx.excludeNames != null && !ctx.excludeNames.isEmpty()) {
            sb.append("【用户不想再看到的菜（不要使用这些菜名）】").append(String.join("、", ctx.excludeNames)).append("\n");
        }
        sb.append("\n【可用食材清单（只能从这里选 ingredientId）】\n");
        for (MealComposer.Ing c : ctx.catalog) {
            if (MealComposer.SEASONING.contains(c.name) && c.kcalPer100g > 300) continue; // 油类不进清单，避免乱加
            sb.append(c.id).append("=").append(c.name).append(" ")
                    .append(trim(Math.round(c.kcalPer100g))).append("kcal ");
        }
        sb.append("\n\n【配餐要求】\n");
        int n = ctx.records.size();
        if (ctx.maxDishes == 1) {
            sb.append("1. 本次只设计 1 道菜（这些食材是上一版方案里被换掉那一道的原料，其它菜已经保留）：")
                    .append("所有记录食材都放进这一道菜，不要再拆成多道。\n");
        } else {
            sb.append("1. 记录食材 ").append(n).append(" 种：").append(n <= 2 ? "设计 1 道菜即可" : "拆成 2 道菜")
                    .append("；同一种食材可以按克数拆分到两道菜里（例如 猪肉 200g → 猪肉炒豆芽用 120g + 猪肉烧豆腐用 80g）。\n");
        }
        sb.append("2. 可以额外加入少量辅料（蔬菜/豆腐等，每种 ≤100g，辅料+调料的总热量不超过目标的 10%）和少量调味料；\n");
        sb.append("3. 记录食材的总用量可较记录减少不超过 15%，但每种记录食材都必须出现至少一次；忌口食材绝对不能出现；\n");
        sb.append("4. 方案总热量必须接近目标热量（误差 ≤ 5%）。克数请认真算：热量 = 克数/100 × 每100g热量；\n");
        sb.append("5. 菜名要像真实家常菜（如“猪肉炒豆芽”“猪肉烧豆腐”“青椒炒蛋”），结合用户口味；每道菜 4~6 步做法；\n");
        sb.append("6. 只输出 JSON，格式：{\"dishes\":[{\"name\":\"菜名\",\"description\":\"一句话描述\",")
                .append("\"cuisineType\":\"菜系\",\"tasteProfile\":\"口味1,口味2\",")
                .append("\"ingredients\":[{\"ingredientId\":60008,\"grams\":120}],\"steps\":[\"步骤1\",\"步骤2\"]}]}");
        return sb.toString();
    }

    // ------------------------------------------------------------------ 解析与校验

    private List<MealComposer.Dish> parseAndNormalize(JSONArray arr, Context ctx) {
        Map<Long, MealComposer.Ing> byId = new HashMap<Long, MealComposer.Ing>();
        for (MealComposer.Ing c : ctx.catalog) byId.put(c.id, c);
        Map<Long, Double> recordGrams = new LinkedHashMap<Long, Double>();
        Set<String> recordNames = new HashSet<String>();
        for (MealComposer.Ing r : ctx.records) {
            recordGrams.put(r.id, r.grams);
            recordNames.add(r.name);
        }
        Set<String> avoidNames = new HashSet<String>(ctx.pref.avoid);
        Set<String> excludeNames = new HashSet<String>(ctx.excludeNames == null
                ? new ArrayList<String>() : ctx.excludeNames);

        if (arr.size() > 3) {
            log.warn("[LLM] 一次返回了 {} 道菜，超过上限", arr.size());
            return null;
        }
        List<MealComposer.Dish> dishes = new ArrayList<MealComposer.Dish>();
        for (int i = 0; i < arr.size(); i++) {
            JSONObject dj = arr.getJSONObject(i);
            if (dj == null) return null;
            String name = dj.getStr("name");
            if (name == null || name.trim().isEmpty()) return null;
            name = name.trim();
            if (excludeNames.contains(name)) {
                log.warn("[LLM] 返回了被排除的菜名 {}", name);
                return null;
            }
            JSONArray ings = dj.getJSONArray("ingredients");
            if (ings == null || ings.isEmpty() || ings.size() > 12) {
                log.warn("[LLM] 菜品 {} 的食材数量不合法（{} 项）", name, ings == null ? 0 : ings.size());
                return null;
            }

            MealComposer.Dish dish = new MealComposer.Dish();
            dish.name = name;
            dish.description = dj.getStr("description", "");
            dish.cuisineType = dj.getStr("cuisineType", ctx.pref.cuisineLabel());
            dish.tasteProfile = dj.getStr("tasteProfile", ctx.pref.tasteLabel());
            dish.source = "AI 定制";
            JSONArray steps = dj.getJSONArray("steps");
            if (steps != null) {
                for (int s = 0; s < steps.size() && s < 10; s++) {
                    String st = steps.getStr(s);
                    if (st != null && !st.trim().isEmpty()) dish.steps.add(st.trim());
                }
            }
            Set<Long> seen = new HashSet<Long>();
            for (int j = 0; j < ings.size(); j++) {
                JSONObject ij = ings.getJSONObject(j);
                if (ij == null) return null;
                Long ingId = ij.getLong("ingredientId");
                Double grams = ij.getDouble("grams");
                if (ingId == null || grams == null || grams <= 0 || grams > 800) return null;
                MealComposer.Ing ing = byId.get(ingId);
                if (ing == null) {
                    log.warn("[LLM] 使用了不存在的食材 id={}", ingId);
                    return null;
                }
                if (avoidNames.contains(ing.name)) {
                    log.warn("[LLM] 使用了忌口食材 {}", ing.name);
                    return null;
                }
                if (!seen.add(ingId)) return null; // 同一道菜里食材重复
                String role;
                if (recordNames.contains(ing.name)) role = "main";
                else if (MealComposer.SEASONING.contains(ing.name)) role = "seasoning";
                else role = "aux";
                dish.items.add(new MealComposer.DishItem(ing, round1(grams), role));
            }
            dishes.add(dish);
        }
        if (dishes.isEmpty()) return null;

        // ---------- 校验 1：记录食材用量比例 ----------
        Map<Long, Double> used = new LinkedHashMap<Long, Double>();
        for (Long id : recordGrams.keySet()) used.put(id, 0d);
        for (MealComposer.Dish d : dishes) {
            for (MealComposer.DishItem it : d.items) {
                if (used.containsKey(it.ing.id)) {
                    used.put(it.ing.id, used.get(it.ing.id) + it.grams);
                }
            }
        }
        for (Map.Entry<Long, Double> e : recordGrams.entrySet()) {
            double ratio = e.getValue() <= 0 ? 1 : used.get(e.getKey()) / e.getValue();
            if (ratio < 0.70 || ratio > 1.15) {
                log.warn("[LLM] 记录食材用量比例越界 id={} ratio={}", e.getKey(), ratio);
                return null;
            }
        }

        // ---------- 校验 2：辅料不能喧宾夺主 ----------
        double auxCal = 0;
        Map<Long, Double> auxGrams = new HashMap<Long, Double>();
        for (MealComposer.Dish d : dishes) {
            for (MealComposer.DishItem it : d.items) {
                if ("aux".equals(it.role) || "seasoning".equals(it.role)) {
                    auxCal += it.calories();
                    if ("aux".equals(it.role)) {
                        double g = auxGrams.containsKey(it.ing.id) ? auxGrams.get(it.ing.id) : 0;
                        auxGrams.put(it.ing.id, g + it.grams);
                    }
                }
            }
        }
        for (Double g : auxGrams.values()) {
            if (g > 180) {
                log.warn("[LLM] 辅料过多 {}", g);
                return null;
            }
        }
        if (ctx.targetCalories > 0 && auxCal > ctx.targetCalories * 0.20 + 30) {
            log.warn("[LLM] 辅料热量占比过高 auxCal={} target={}", auxCal, ctx.targetCalories);
            return null;
        }

        // ---------- 校验 3：热量配平（偏离 > 6% 等比缩放；缩放后仍越界则回退） ----------
        double planCal = sumCalories(dishes);
        if (ctx.targetCalories > 0 && planCal > 0) {
            double diff = planCal / ctx.targetCalories;
            if (diff > 1.06 || diff < 0.94) {
                double scale = ctx.targetCalories / planCal;
                if (scale < 0.80) scale = 0.80;
                if (scale > 1.25) scale = 1.25;
                for (MealComposer.Dish d : dishes) {
                    for (MealComposer.DishItem it : d.items) {
                        it.grams = round1(it.grams * scale);
                    }
                }
            }
            planCal = sumCalories(dishes);
            double finalDiff = Math.abs(planCal / ctx.targetCalories - 1.0);
            if (finalDiff > 0.09) {
                log.warn("[LLM] 热量误差过大 plan={} target={}", planCal, ctx.targetCalories);
                return null;
            }
            // 缩放后重新检查记录食材比例
            Map<Long, Double> used2 = new HashMap<Long, Double>();
            for (MealComposer.Dish d : dishes) {
                for (MealComposer.DishItem it : d.items) {
                    if (recordGrams.containsKey(it.ing.id)) {
                        double old = used2.containsKey(it.ing.id) ? used2.get(it.ing.id) : 0;
                        used2.put(it.ing.id, old + it.grams);
                    }
                }
            }
            for (Map.Entry<Long, Double> e : recordGrams.entrySet()) {
                double ratio = e.getValue() <= 0 ? 1 : (used2.containsKey(e.getKey()) ? used2.get(e.getKey()) : 0) / e.getValue();
                if (ratio < 0.65 || ratio > 1.20) {
                    log.warn("[LLM] 缩放后记录食材比例越界 id={} ratio={}", e.getKey(), ratio);
                    return null;
                }
            }
        }
        // 去掉空步骤兜底
        for (MealComposer.Dish d : dishes) {
            if (d.steps.isEmpty()) {
                d.steps.add("按配比表称重备料");
                d.steps.add("热锅下料翻炒至熟，调味出锅");
            }
        }
        return dishes;
    }

    // ------------------------------------------------------------------ 工具

    private String extractContent(String resp) {
        if (resp == null) return null;
        JSONObject json = JSONUtil.parseObj(resp);
        JSONArray choices = json.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) return null;
        JSONObject msg = choices.getJSONObject(0).getJSONObject("message");
        return msg == null ? null : msg.getStr("content");
    }

    private static String stripFence(String content) {
        String c = content.trim();
        if (c.startsWith("```")) {
            int first = c.indexOf('\n');
            if (first > 0) c = c.substring(first + 1);
            if (c.endsWith("```")) c = c.substring(0, c.length() - 3);
            c = c.trim();
        }
        return c;
    }

    public static double sumCalories(List<MealComposer.Dish> dishes) {
        double c = 0;
        for (MealComposer.Dish d : dishes) c += d.calories();
        return c;
    }

    private static String trim(double v) {
        if (Math.abs(v - Math.round(v)) < 1e-6) return String.valueOf(Math.round(v));
        return String.valueOf(Math.round(v * 10) / 10.0);
    }

    private static String joinOr(List<String> list, String fallback) {
        if (list == null || list.isEmpty()) return fallback;
        return String.join("、", list);
    }

    private static double round1(double v) {
        return Math.round(v * 10d) / 10d;
    }
}
