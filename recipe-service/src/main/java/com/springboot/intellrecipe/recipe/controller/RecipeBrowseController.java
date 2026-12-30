package com.springboot.intellrecipe.recipe.controller;

import cn.hutool.json.JSONUtil;
import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.entity.Ingredient;
import com.springboot.intellrecipe.recipe.entity.Recipe;
import com.springboot.intellrecipe.recipe.mapper.RecipeMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 菜谱 / 食材公开浏览接口（不走登录拦截，未登录也能逛菜谱）。
 *
 * <ul>
 *   <li>GET /recipe/browse/list    —— 菜谱分页检索：按菜名、食材名（成分）、菜系、口味、食材ID</li>
 *   <li>GET /recipe/browse/{id}    —— 菜谱详情（配料克数 + 步骤 + 同菜系推荐）</li>
 * </ul>
 */
@RestController
@RequestMapping("/recipe/browse")
public class RecipeBrowseController {

    @Resource
    private RecipeMapper recipeMapper;

    @GetMapping("/list")
    public Result<?> list(@RequestParam(required = false) String keyword,
                          @RequestParam(required = false) String cuisine,
                          @RequestParam(required = false) String taste,
                          @RequestParam(required = false) Long ingredientId,
                          @RequestParam(defaultValue = "1") Integer page,
                          @RequestParam(defaultValue = "12") Integer size) {
        String kw = trim(keyword);
        String cui = trim(cuisine);
        String ta = trim(taste);
        int p = page == null || page < 1 ? 1 : page;
        int s = size == null || size < 1 ? 12 : Math.min(size, 60);

        long total = recipeMapper.countBrowse(kw, cui, ta, ingredientId);
        List<Recipe> rows = total == 0
                ? Collections.<Recipe>emptyList()
                : recipeMapper.selectBrowse(kw, cui, ta, ingredientId, (p - 1) * s, s);

        // 批量补齐食材标签（列表页展示「主料：五花肉、青蒜」）
        Map<Long, List<Map<String, Object>>> ingMap = new LinkedHashMap<Long, List<Map<String, Object>>>();
        List<Long> ids = new ArrayList<Long>();
        for (Recipe r : rows) ids.add(r.getId());
        if (!ids.isEmpty()) {
            for (Map<String, Object> m : recipeMapper.selectRecipeIngredients(ids)) {
                Long rid = ((Number) m.get("recipeId")).longValue();
                List<Map<String, Object>> list = ingMap.get(rid);
                if (list == null) {
                    list = new ArrayList<Map<String, Object>>();
                    ingMap.put(rid, list);
                }
                list.add(m);
            }
        }

        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (Recipe r : rows) {
            Map<String, Object> vo = new LinkedHashMap<String, Object>();
            vo.put("id", r.getId());
            vo.put("name", r.getName());
            vo.put("description", r.getDescription());
            vo.put("cuisineType", r.getCuisineType());
            vo.put("tasteProfile", r.getTasteProfile());
            vo.put("calories", r.getCalories());
            vo.put("cookingTime", r.getCookingTime());
            vo.put("difficulty", r.getDifficulty());
            vo.put("image", r.getImage());
            List<Map<String, Object>> ings = ingMap.get(r.getId());
            List<String> top = new ArrayList<String>();
            if (ings != null) {
                for (Map<String, Object> m : ings) {
                    if (top.size() >= 5) break;
                    top.add(String.valueOf(m.get("name")));
                }
            }
            vo.put("ingredientNames", top);
            list.add(vo);
        }

        // 搜成分名时，把命中的食材也返回（前端展示「食材：豆腐 → 查看详情」）
        List<Map<String, Object>> matchedIngredients = new ArrayList<Map<String, Object>>();
        if (kw != null && !kw.isEmpty()) {
            List<Ingredient> matched = recipeMapper.searchIngredientsByName(kw);
            if (matched != null) {
                for (Ingredient i : matched) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("id", i.getId());
                    m.put("name", i.getName());
                    m.put("image", i.getImage());
                    m.put("nutritionValue", i.getNutritionValue());
                    matchedIngredients.add(m);
                }
            }
        }

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("total", total);
        data.put("page", p);
        data.put("size", s);
        data.put("hasMore", (long) p * s < total);
        data.put("list", list);
        data.put("matchedIngredients", matchedIngredients);
        data.put("cuisines", recipeMapper.countByCuisine());
        return Result.ok(data);
    }

    @GetMapping("/{id}")
    public Result<?> detail(@PathVariable Long id) {
        if (id == null || id <= 0) return Result.fail("参数错误");
        Recipe r = recipeMapper.selectById(id);
        if (r == null || (r.getDeleted() != null && r.getDeleted() == 1)) {
            return Result.fail("菜谱不存在");
        }
        Map<String, Object> vo = new LinkedHashMap<String, Object>();
        vo.put("id", r.getId());
        vo.put("name", r.getName());
        vo.put("description", r.getDescription());
        vo.put("cuisineType", r.getCuisineType());
        vo.put("tasteProfile", r.getTasteProfile());
        vo.put("calories", r.getCalories());
        vo.put("cookingTime", r.getCookingTime());
        vo.put("difficulty", r.getDifficulty());
        vo.put("image", r.getImage());

        // 步骤：库里存 JSON 数组字符串
        List<String> steps = new ArrayList<String>();
        if (r.getSteps() != null && !r.getSteps().isEmpty()) {
            try {
                steps = JSONUtil.toList(r.getSteps(), String.class);
            } catch (Exception e) {
                steps.add(r.getSteps());
            }
        }
        vo.put("steps", steps);

        // 配料：名称、克数、每100g热量与折算热量
        List<Map<String, Object>> ings = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> raw = recipeMapper.selectRecipeIngredients(Collections.singletonList(id));
        if (raw != null) {
            for (Map<String, Object> m : raw) {
                Map<String, Object> it = new LinkedHashMap<String, Object>();
                it.put("ingredientId", ((Number) m.get("ingredientId")).longValue());
                it.put("name", m.get("name"));
                it.put("image", m.get("image"));
                BigDecimal amount = toDecimal(m.get("amount"));
                BigDecimal kcal100 = toDecimal(m.get("caloriesPer100g"));
                it.put("amount", amount);
                it.put("unit", m.get("unit") == null ? "克" : m.get("unit"));
                it.put("caloriesPer100g", kcal100);
                it.put("calories", amount.multiply(kcal100).divide(new BigDecimal("100"), 0, RoundingMode.HALF_UP));
                ings.add(it);
            }
        }
        vo.put("ingredients", ings);

        // 同菜系推荐
        List<Map<String, Object>> related = new ArrayList<Map<String, Object>>();
        if (r.getCuisineType() != null && !r.getCuisineType().isEmpty()) {
            List<Recipe> sim = recipeMapper.selectSimilar(r.getCuisineType(), r.getId(),
                    r.getCalories() == null ? 0 : r.getCalories(), 4);
            if (sim != null) {
                for (Recipe x : sim) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("id", x.getId());
                    m.put("name", x.getName());
                    m.put("cuisineType", x.getCuisineType());
                    m.put("calories", x.getCalories());
                    m.put("image", x.getImage());
                    related.add(m);
                }
            }
        }
        vo.put("related", related);
        return Result.ok(vo);
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static BigDecimal toDecimal(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal) return (BigDecimal) o;
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}
