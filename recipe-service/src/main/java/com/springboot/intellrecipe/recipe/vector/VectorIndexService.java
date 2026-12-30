package com.springboot.intellrecipe.recipe.vector;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.springboot.intellrecipe.common.entity.Ingredient;
import com.springboot.intellrecipe.recipe.entity.Recipe;
import com.springboot.intellrecipe.recipe.entity.RecipeIngredient;
import com.springboot.intellrecipe.recipe.entity.UserPreference;
import com.springboot.intellrecipe.recipe.mapper.IngredientQueryMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeIngredientMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeMapper;
import com.springboot.intellrecipe.recipe.mapper.UserPreferenceMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量索引业务层：把「菜品画像」与「用户口味偏好」写入 Qdrant，并提供语义召回。
 *
 * <ul>
 *   <li>dish_profile：每道菜一条向量（菜名+描述+菜系+口味+食材），用于按用户偏好做相似菜品召回；</li>
 *   <li>preference_memory：每个用户一条偏好向量（菜系+口味+忌口+健康目标），
 *       生成食谱时用它去检索最契合的菜品，并把用户偏好文本落库为可检索的"口味记忆"。</li>
 * </ul>
 */
@Slf4j
@Service
public class VectorIndexService {

    public static final String COL_DISH = "dish_profile";
    public static final String COL_PREF = "preference_memory";

    @Resource
    private QdrantClient qdrant;
    @Resource
    private EmbeddingService embedder;
    @Resource
    private RecipeMapper recipeMapper;
    @Resource
    private RecipeIngredientMapper recipeIngredientMapper;
    @Resource
    private IngredientQueryMapper ingredientMapper;
    @Resource
    private UserPreferenceMapper preferenceMapper;

    // ------------------------------------------------------------------ 文本拼装

    /** 菜品画像文本 */
    public static String dishText(Recipe r, List<String> ingredientNames) {
        StringBuilder sb = new StringBuilder();
        sb.append(r.getName() == null ? "" : r.getName()).append(' ');
        if (r.getDescription() != null) sb.append(r.getDescription()).append(' ');
        if (r.getCuisineType() != null) sb.append(r.getCuisineType()).append(' ');
        if (r.getTasteProfile() != null) sb.append(r.getTasteProfile()).append(' ');
        if (ingredientNames != null) {
            for (String n : ingredientNames) sb.append(n).append(' ');
        }
        return sb.toString();
    }

    /** 用户口味偏好文本（这就是写入向量库的"口味偏好内容"） */
    public static String preferenceText(UserPreference p) {
        if (p == null) {
            return "均衡饮食 家常菜 清淡";
        }
        StringBuilder sb = new StringBuilder();
        List<String> cuisines = splitJsonArray(p.getCuisinePreference());
        List<String> tastes = splitJsonArray(p.getTastePreference());
        List<String> avoid = splitJsonArray(p.getAvoidIngredients());
        if (!cuisines.isEmpty()) sb.append("偏好菜系：").append(String.join("、", cuisines)).append("。");
        if (!tastes.isEmpty()) sb.append("口味：").append(String.join("、", tastes)).append("。");
        if (p.getHealthGoal() != null && !p.getHealthGoal().trim().isEmpty()) {
            sb.append("健康目标：").append(p.getHealthGoal().trim()).append("。");
        }
        if (!avoid.isEmpty()) sb.append("忌口：").append(String.join("、", avoid)).append("。");
        if (sb.length() == 0) {
            sb.append("均衡饮食 家常菜");
        }
        return sb.toString();
    }

    /** 解析 ["川菜","家常菜"] 或普通字符串；以 ! 开头的项（dislike）保持原样（调用方过滤） */
    public static List<String> splitJsonArray(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String t = raw.trim();
        if (t.startsWith("[")) {
            try {
                JSONArray arr = JSONUtil.parseArray(t);
                for (int i = 0; i < arr.size(); i++) {
                    String s = arr.getStr(i);
                    if (s != null && !s.trim().isEmpty()) out.add(s.trim());
                }
                return out;
            } catch (Exception ignore) {
                // 非法 JSON 按普通字符串处理
            }
        }
        for (String s : t.split("[,，、]")) {
            if (!s.trim().isEmpty()) out.add(s.trim());
        }
        return out;
    }

    // ------------------------------------------------------------------ 索引

    /** 全量重建菜品向量（返回菜品条数） */
    public int indexAllDishes() {
        qdrant.ensureCollection(COL_DISH, EmbeddingService.DIM);
        List<Recipe> recipes = recipeMapper.selectList(new LambdaQueryWrapper<Recipe>().eq(Recipe::getStatus, 1));
        Map<Long, List<String>> namesByRecipe = loadIngredientNamesByRecipe();
        int n = 0;
        for (Recipe r : recipes) {
            String text = dishText(r, namesByRecipe.get(r.getId()));
            float[] vec = embedder.embed(text);
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("dishId", r.getId());
            payload.put("name", r.getName());
            payload.put("cuisineType", r.getCuisineType());
            payload.put("tasteProfile", r.getTasteProfile());
            payload.put("calories", r.getCalories());
            payload.put("text", text);
            qdrant.upsert(COL_DISH, r.getId(), vec, payload);
            n++;
        }
        log.info("[vector] 菜品向量索引完成，共 {} 条，backend={}", n, qdrant.info().get("backend"));
        return n;
    }

    /** 写入/更新一个用户的偏好向量（"口味偏好记忆"） */
    public void upsertPreference(Long userId, UserPreference pref) {
        if (userId == null) return;
        qdrant.ensureCollection(COL_PREF, EmbeddingService.DIM);
        String text = preferenceText(pref);
        float[] vec = embedder.embed(text);
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("userId", userId);
        payload.put("text", text);
        if (pref != null) {
            payload.put("healthGoal", pref.getHealthGoal());
            payload.put("dailyCalorieTarget", pref.getDailyCalorieTarget());
        }
        qdrant.upsert(COL_PREF, userId, vec, payload);
    }

    /** 给所有已有偏好的用户补建偏好向量 */
    public int indexAllPreferences() {
        qdrant.ensureCollection(COL_PREF, EmbeddingService.DIM);
        List<UserPreference> prefs = preferenceMapper.selectList(null);
        for (UserPreference p : prefs) {
            if (p.getUserId() != null) upsertPreference(p.getUserId(), p);
        }
        return prefs.size();
    }

    /** 手动重建全部索引（菜品 + 偏好） */
    public Map<String, Object> reindexAll() {
        qdrant.recreateCollection(COL_DISH, EmbeddingService.DIM);
        qdrant.recreateCollection(COL_PREF, EmbeddingService.DIM);
        int dishes = indexAllDishes();
        int prefs = indexAllPreferences();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("dishes", dishes);
        out.put("preferences", prefs);
        out.put("backend", qdrant.info().get("backend"));
        return out;
    }

    // ------------------------------------------------------------------ 检索

    /** 用偏好文本召回最相似的菜品（dishId → 相似度，按相似度降序） */
    public Map<Long, Double> searchDishScores(String prefText, int limit) {
        Map<Long, Double> scores = new LinkedHashMap<Long, Double>();
        float[] vec = embedder.embed(prefText);
        List<QdrantClient.Scored> hits = qdrant.search(COL_DISH, vec, limit, null, null);
        for (QdrantClient.Scored h : hits) {
            long dishId = h.id;
            if (h.payload != null && h.payload.containsKey("dishId")) {
                dishId = h.payload.getLong("dishId", h.id);
            }
            scores.put(dishId, round4(h.score));
        }
        return scores;
    }

    /** 语义推荐菜品（按任意文本，如"我想吃点辣的减脂菜"） */
    public List<Map<String, Object>> recommendDishes(String text, int limit) {
        float[] vec = embedder.embed(text);
        List<QdrantClient.Scored> hits = qdrant.search(COL_DISH, vec, limit, null, null);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (QdrantClient.Scored h : hits) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("dishId", h.payload == null ? h.id : h.payload.getLong("dishId", h.id));
            item.put("name", h.payload == null ? null : h.payload.getStr("name"));
            item.put("cuisineType", h.payload == null ? null : h.payload.getStr("cuisineType"));
            item.put("tasteProfile", h.payload == null ? null : h.payload.getStr("tasteProfile"));
            item.put("calories", h.payload == null ? null : h.payload.get("calories"));
            item.put("score", round4(h.score));
            out.add(item);
        }
        return out;
    }

    /** 某个用户的口味偏好向量（已写入向量库的"记忆"） */
    public UserPreference getPreference(Long userId) {
        return preferenceMapper.selectOne(new LambdaQueryWrapper<UserPreference>()
                .eq(UserPreference::getUserId, userId).last("limit 1"));
    }

    /** 单条菜品文本与偏好向量的相似度（用于 AI 合成菜的口味匹配分展示） */
    public double similarity(String prefText, String dishText) {
        return round4(EmbeddingService.cosine(embedder.embed(prefText), embedder.embed(dishText)));
    }

    /** 向量库状态（供 /recipe/vector/status 展示与验收） */
    public Map<String, Object> status() {
        boolean ping = qdrant.ping();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.putAll(qdrant.info());
        out.put("qdrantPing", ping);
        out.put("dim", EmbeddingService.DIM);
        Map<String, Object> collections = new LinkedHashMap<String, Object>();
        collections.put(COL_DISH, qdrant.memoryCount(COL_DISH));
        collections.put(COL_PREF, qdrant.memoryCount(COL_PREF));
        out.put("points", collections);
        return out;
    }

    private Map<Long, List<String>> loadIngredientNamesByRecipe() {
        Map<Long, String> ingName = new HashMap<Long, String>();
        for (Ingredient i : ingredientMapper.selectList(null)) {
            ingName.put(i.getId(), i.getName());
        }
        Map<Long, List<String>> out = new HashMap<Long, List<String>>();
        for (RecipeIngredient ri : recipeIngredientMapper.selectList(null)) {
            List<String> list = out.get(ri.getRecipeId());
            if (list == null) {
                list = new ArrayList<String>();
                out.put(ri.getRecipeId(), list);
            }
            String n = ingName.get(ri.getIngredientId());
            if (n != null) list.add(n);
        }
        return out;
    }

    private static double round4(double v) {
        return Math.round(v * 10000d) / 10000d;
    }
}
