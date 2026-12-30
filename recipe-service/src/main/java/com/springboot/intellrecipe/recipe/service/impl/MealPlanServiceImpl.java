package com.springboot.intellrecipe.recipe.service.impl;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.springboot.intellrecipe.common.entity.Ingredient;
import com.springboot.intellrecipe.common.entity.Product;
import com.springboot.intellrecipe.recipe.dto.MealPlanRequest;
import com.springboot.intellrecipe.recipe.entity.DietLogRecord;
import com.springboot.intellrecipe.recipe.entity.Recipe;
import com.springboot.intellrecipe.recipe.entity.RecipeIngredient;
import com.springboot.intellrecipe.recipe.entity.UserPreference;
import com.springboot.intellrecipe.recipe.mealplan.LlmMealPlanner;
import com.springboot.intellrecipe.recipe.mealplan.MealComposer;
import com.springboot.intellrecipe.recipe.mapper.DietLogRecordMapper;
import com.springboot.intellrecipe.recipe.mapper.IngredientQueryMapper;
import com.springboot.intellrecipe.recipe.mapper.ProductQueryMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeIngredientMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeMapper;
import com.springboot.intellrecipe.recipe.mapper.UserPreferenceMapper;
import com.springboot.intellrecipe.recipe.service.MealPlanService;
import com.springboot.intellrecipe.recipe.vector.QdrantClient;
import com.springboot.intellrecipe.recipe.vector.VectorIndexService;
import com.springboot.intellrecipe.recipe.vo.MealPlanVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 智能食谱规划 v2（记录 → 食谱 → 按克下单）。
 *
 * <pre>
 *   diet_log(当天记录) ──▶ 每餐记录食材（2~3 种，精确到克）→ 目标热量 = 记录热量
 *   VectorIndexService  ──▶ 用偏好文本从 Qdrant 召回同口味菜品（参考菜 / 菜谱库加分）
 *   LlmMealPlanner(DeepSeek) ──▶ 自由配餐：可加少量辅料、同食材拆两菜、主料略减重
 *          └─ 不可用 / 输出不合法 / 超时 ──▶ MealComposer（确定性：拆分 + 加配 + 热量配平）
 *   菜品食材合计 ──▶ 采购清单：需买克数 → 最低起购/步长归一 → 实付克数（按克加购）
 * </pre>
 */
@Slf4j
@Service
public class MealPlanServiceImpl implements MealPlanService {

    private static final String[] MEAL_NAMES = {"早餐", "午餐", "晚餐", "加餐"};
    private static final int MAX_CACHE = 400;

    @Resource
    private DietLogRecordMapper dietLogRecordMapper;
    @Resource
    private IngredientQueryMapper ingredientQueryMapper;
    @Resource
    private RecipeMapper recipeMapper;
    @Resource
    private RecipeIngredientMapper recipeIngredientMapper;
    @Resource
    private UserPreferenceMapper userPreferenceMapper;
    @Resource
    private ProductQueryMapper productQueryMapper;
    @Resource
    private VectorIndexService vectorIndexService;
    @Resource
    private LlmMealPlanner llmMealPlanner;
    @Resource
    private QdrantClient qdrantClient;

    /** LLM 结果缓存：同用户同餐同记录同偏好同排除集 → 复用（换菜只重算目标餐） */
    private final Map<String, List<MealComposer.Dish>> llmCache = new ConcurrentHashMap<String, List<MealComposer.Dish>>();
    private final ExecutorService llmExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "llm-meal-plan");
        t.setDaemon(true);
        return t;
    });

    @Override
    public MealPlanVO generate(Long userId, MealPlanRequest req) {
        LocalDate date = parseDate(req == null ? null : req.getDate());
        boolean useAi = req == null || req.getUseAi() == null || req.getUseAi();
        boolean llmAvailable = llmMealPlanner.isAvailable();
        boolean aiAvailable = useAi && llmAvailable;

        MealPlanVO vo = new MealPlanVO();
        vo.setDate(date.toString());
        vo.setAiEnabled(aiAvailable);
        vo.setAiEngine(llmAvailable ? "deepseek" : "template");
        vo.setVectorBackend(String.valueOf(qdrantClient.info().get("backend")));

        // ---------- 1. 当天记录 + 偏好 ----------
        List<DietLogRecord> logs = dietLogRecordMapper.selectList(new LambdaQueryWrapper<DietLogRecord>()
                .eq(DietLogRecord::getUserId, userId)
                .eq(DietLogRecord::getLogDate, date)
                .orderByAsc(DietLogRecord::getId));
        UserPreference prefEntity = userPreferenceMapper.selectByUserId(userId);
        String prefText = VectorIndexService.preferenceText(prefEntity);
        MealComposer.Pref composerPref = buildComposerPref(prefEntity);
        vo.setPreference(buildPrefVO(composerPref, prefEntity, prefText));

        if (logs == null || logs.isEmpty()) {
            vo.setEmpty(true);
            vo.setMessage("这一天还没有饮食记录，请先在「今日食谱」里记下每餐吃了什么、多少克");
            return vo;
        }

        // ---------- 2. 基础数据 ----------
        Map<Long, Ingredient> ingredientMap = new HashMap<Long, Ingredient>();
        List<MealComposer.Ing> catalog = new ArrayList<MealComposer.Ing>();
        for (Ingredient ing : ingredientQueryMapper.selectList(null)) {
            ingredientMap.put(ing.getId(), ing);
            double kcal = ing.getCaloriesPer100g() == null ? 0d : ing.getCaloriesPer100g().doubleValue();
            catalog.add(new MealComposer.Ing(ing.getId(), ing.getName(), kcal, 0));
        }
        Map<Long, Product> productByIngredient = loadProductsByIngredient();

        Map<Integer, LinkedHashMap<Long, Double>> targetsByMeal = new TreeMap<Integer, LinkedHashMap<Long, Double>>();
        for (DietLogRecord log : logs) {
            if (log.getIngredientId() == null || log.getGrams() == null) continue;
            int mt = log.getMealType() == null ? 0 : log.getMealType();
            LinkedHashMap<Long, Double> m = targetsByMeal.get(mt);
            if (m == null) {
                m = new LinkedHashMap<Long, Double>();
                targetsByMeal.put(mt, m);
            }
            Double old = m.get(log.getIngredientId());
            m.put(log.getIngredientId(), (old == null ? 0d : old) + log.getGrams().doubleValue());
        }
        if (targetsByMeal.isEmpty()) {
            vo.setEmpty(true);
            vo.setMessage("这一天的记录里没有有效的食材，请重新记录");
            return vo;
        }

        // ---------- 3. 向量库：按口味偏好召回同口味菜品 ----------
        Map<Long, Double> recipeScores;
        List<Map<String, Object>> refDishes;
        try {
            recipeScores = vectorIndexService.searchDishScores(prefText, 12);
            refDishes = vectorIndexService.recommendDishes(prefText, 5);
        } catch (Exception e) {
            log.warn("[vector] 召回失败，跳过偏好加权：{}", e.getMessage());
            recipeScores = Collections.emptyMap();
            refDishes = Collections.emptyList();
        }
        List<MealComposer.LibraryDish> library = loadLibrary(ingredientMap);
        Map<Long, Recipe> recipeMap = new HashMap<Long, Recipe>();
        for (Recipe r : recipeMapper.selectList(new LambdaQueryWrapper<Recipe>().eq(Recipe::getStatus, 1))) {
            recipeMap.put(r.getId(), r);
        }

        boolean targeted = req != null && req.getMealType() != null;
        Set<String> excludeNames = new HashSet<String>();
        if (targeted && req.getExcludeDishNames() != null) {
            excludeNames.addAll(req.getExcludeDishNames());
        }
        List<String> keepNames = targeted && req.getKeepDishNames() != null
                ? req.getKeepDishNames() : Collections.<String>emptyList();
        List<MealPlanRequest.KeepDish> keepDishes = targeted && req.getKeepDishes() != null
                ? req.getKeepDishes() : Collections.<MealPlanRequest.KeepDish>emptyList();

        // ---------- 4. 逐餐组装草稿，AI 配餐并发提交 ----------
        List<MealDraft> drafts = new ArrayList<MealDraft>();
        Map<Integer, Future<List<MealComposer.Dish>>> futures = new HashMap<Integer, Future<List<MealComposer.Dish>>>();
        for (Map.Entry<Integer, LinkedHashMap<Long, Double>> entry : targetsByMeal.entrySet()) {
            MealDraft draft = new MealDraft();
            draft.mealType = entry.getKey();
            draft.mealName = draft.mealType >= 0 && draft.mealType < MEAL_NAMES.length
                    ? MEAL_NAMES[draft.mealType] : "加餐";
            for (Map.Entry<Long, Double> t : entry.getValue().entrySet()) {
                Ingredient ing = ingredientMap.get(t.getKey());
                String name = ing != null ? ing.getName() : ("食材#" + t.getKey());
                double kcal = ing != null && ing.getCaloriesPer100g() != null ? ing.getCaloriesPer100g().doubleValue() : 0d;
                draft.records.add(new MealComposer.Ing(t.getKey(), name, kcal, t.getValue()));
                draft.targetCalories += kcal * t.getValue() / 100.0;
            }
            // 只有被指定的那一餐才应用"排除/保留"，其它餐次保持原样（缓存命中）
            boolean thisMealTargeted = targeted && req.getMealType() != null
                    && req.getMealType().intValue() == draft.mealType;
            if (thisMealTargeted && !keepDishes.isEmpty()) {
                applyKeepDishes(draft, keepDishes, ingredientMap);
            }
            drafts.add(draft);

            if (!aiAvailable || draft.mealType == 3 || draft.skipCompose) continue;
            final LlmMealPlanner.Context ctx = new LlmMealPlanner.Context();
            ctx.mealType = draft.mealType;
            ctx.mealName = draft.mealName;
            ctx.records = draft.restRecords != null ? draft.restRecords : draft.records;
            ctx.targetCalories = draft.restRecords != null ? draft.restCalories : draft.targetCalories;
            ctx.catalog = catalog;
            ctx.pref = composerPref;
            ctx.referenceDishes = refDishes;
            if (draft.restRecords != null) ctx.maxDishes = 1;
            if (thisMealTargeted) {
                ctx.excludeNames = new ArrayList<String>(excludeNames);
                ctx.keepDishNames = new ArrayList<String>(keepNames);
                if (!draft.keptDishes.isEmpty()) {
                    // 保留菜已经占用了一份，AI 只负责被换掉的那一道，不能和保留菜重名
                    for (MealComposer.Dish k : draft.keptDishes) ctx.excludeNames.add(k.name);
                }
            }
            final String key = cacheKey(ctx);
            List<MealComposer.Dish> cached = llmCache.get(key);
            if (cached != null && !cached.isEmpty()) {
                draft.aiDishes = cached;
                continue;
            }
            futures.put(draft.mealType, llmExecutor.submit(() -> {
                List<MealComposer.Dish> res = llmMealPlanner.plan(ctx);
                if (res != null && !res.isEmpty()) {
                    if (llmCache.size() > MAX_CACHE) llmCache.clear();
                    llmCache.put(key, res);
                }
                return res;
            }));
        }

        // ---------- 5. 逐餐落成 VO，并汇总食材用量 ----------
        Map<Long, Double> globalTotal = new LinkedHashMap<Long, Double>();
        Map<Long, Double> recordTotalGrams = new LinkedHashMap<Long, Double>();
        Set<Long> recordIngIds = new HashSet<Long>();
        Set<Long> addedIngIds = new LinkedHashSet<Long>();
        boolean anyAiFallback = false;
        double allTargetCal = 0, allPlanCal = 0, allTargetGrams = 0, allPlanGrams = 0;
        int dishCount = 0;

        for (MealDraft draft : drafts) {
            for (MealComposer.Ing r : draft.records) {
                recordTotalGrams.merge(r.id, r.grams, Double::sum);
                recordIngIds.add(r.id);
            }
            double recordGrams = 0;
            for (MealComposer.Ing r : draft.records) recordGrams += r.grams;

            MealPlanVO.MealVO mealVO = new MealPlanVO.MealVO();
            mealVO.setMealType(draft.mealType);
            mealVO.setMealName(draft.mealName);
            for (MealComposer.Ing r : draft.records) {
                MealPlanVO.RecordVO rv = new MealPlanVO.RecordVO();
                rv.setIngredientId(r.id);
                rv.setName(r.name);
                rv.setGrams(BD(round1(r.grams)));
                rv.setCalories(BD(round1(r.kcalPer100g * r.grams / 100.0)));
                mealVO.getRecords().add(rv);
            }

            List<MealComposer.Dish> dishes = null;
            boolean aiUsed = false;
            if (draft.mealType != 3) {
                if (draft.aiDishes != null) {
                    dishes = draft.aiDishes;
                    aiUsed = true;
                } else if (!draft.skipCompose) {
                    Future<List<MealComposer.Dish>> f = futures.get(draft.mealType);
                    if (f != null) {
                        try {
                            dishes = f.get(28, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            log.warn("[LLM] 等待餐次 {} 超时/失败：{}", draft.mealType, e.getMessage());
                            dishes = null;
                        }
                    }
                    if (dishes != null && !dishes.isEmpty()) {
                        aiUsed = true;
                    } else {
                        if (aiAvailable) anyAiFallback = true;
                        MealComposer.Options opts = new MealComposer.Options();
                        opts.library = library;
                        opts.recipeScores = recipeScores;
                        boolean mealTargeted = targeted && req.getMealType() != null
                                && req.getMealType().intValue() == draft.mealType;
                        if (mealTargeted) opts.excludeNames = new HashSet<String>(excludeNames);
                        if (draft.restRecords != null) {
                            // 换一道：只用被换菜占用的食材重算 1 道，且必须避开保留菜的名字
                            opts.maxDishes = 1;
                            for (MealComposer.Dish k : draft.keptDishes) opts.excludeNames.add(k.name);
                            dishes = MealComposer.compose(draft.restRecords, catalog, composerPref, opts);
                        } else {
                            dishes = MealComposer.compose(draft.records, catalog, composerPref, opts);
                        }
                    }
                }
                if (!draft.keptDishes.isEmpty()) {
                    List<MealComposer.Dish> merged = new ArrayList<MealComposer.Dish>(draft.keptDishes);
                    if (dishes != null) merged.addAll(dishes);
                    dishes = merged;
                    if (draft.restRecords != null) {
                        double keptCal = 0;
                        for (MealComposer.Dish k : draft.keptDishes) keptCal += k.calories();
                        scaleNewDishes(dishes, draft.keptDishes.size(), draft.targetCalories - keptCal);
                    }
                }
            }

            double planCal = 0;
            double planGrams = 0;
            if (draft.mealType == 3 || dishes == null || dishes.isEmpty()) {
                // 加餐 / 无法配菜：按记录直接采购
                mealVO.setSource("记录直采");
                mealVO.setTip(draft.mealType == 3 ? "加餐不配菜，按记录克数直接采购" : "本餐记录食材不足以配菜，已按记录克数直接采购");
                for (MealComposer.Ing r : draft.records) {
                    globalTotal.merge(r.id, r.grams, Double::sum);
                    MealPlanVO.UsageVO uv = new MealPlanVO.UsageVO();
                    uv.setIngredientId(r.id);
                    uv.setName(r.name);
                    uv.setRecordGrams(BD(round1(r.grams)));
                    uv.setUsedGrams(BD(round1(r.grams)));
                    uv.setPct(BD(100));
                    mealVO.getRecordUsage().add(uv);
                }
                planCal = draft.targetCalories;
                planGrams = recordGrams;
            } else {
                Map<Long, Double> usedByIng = new HashMap<Long, Double>();
                Map<Long, MealPlanVO.AddedVO> addedMap = new LinkedHashMap<Long, MealPlanVO.AddedVO>();
                Set<String> sourceSet = new LinkedHashSet<String>();
                for (MealComposer.Dish d : dishes) {
                    MealPlanVO.DishVO dv = new MealPlanVO.DishVO();
                    dv.setDishId(d.recipeId);
                    dv.setName(d.name);
                    dv.setDescription(d.description);
                    dv.setCuisineType(d.cuisineType);
                    dv.setTasteProfile(d.tasteProfile);
                    dv.setSource(d.source);
                    dv.setSteps(new ArrayList<String>(d.steps));
                    sourceSet.add(d.source);
                    Recipe recipeRow = d.recipeId == null ? null : recipeMap.get(d.recipeId);
                    if (recipeRow != null) {
                        dv.setImage(recipeRow.getImage());
                        dv.setCookingTime(recipeRow.getCookingTime());
                        dv.setDifficulty(recipeRow.getDifficulty());
                    }
                    double dishCal = 0;
                    StringBuilder dishText = new StringBuilder();
                    dishText.append(d.name).append(' ').append(d.description == null ? "" : d.description)
                            .append(' ').append(d.cuisineType == null ? "" : d.cuisineType)
                            .append(' ').append(d.tasteProfile == null ? "" : d.tasteProfile);
                    for (MealComposer.DishItem it : d.items) {
                        double grams = round1(it.grams);
                        double cal = it.ing.kcalPer100g * grams / 100.0;
                        dishCal += cal;
                        dishText.append(' ').append(it.ing.name);
                        MealPlanVO.DishIngredientVO iv = new MealPlanVO.DishIngredientVO();
                        iv.setIngredientId(it.ing.id);
                        iv.setName(it.ing.name);
                        iv.setGrams(BD(grams));
                        iv.setRole(it.role);
                        iv.setInTarget("main".equals(it.role));
                        iv.setCalories(BD(round1(cal)));
                        Ingredient ingRow = ingredientMap.get(it.ing.id);
                        iv.setImage(ingRow == null ? null : ingRow.getImage());
                        Product p = productByIngredient.get(it.ing.id);
                        if (p != null) {
                            iv.setProductId(p.getId());
                            iv.setProductName(p.getName());
                        }
                        dv.getIngredients().add(iv);

                        globalTotal.merge(it.ing.id, grams, Double::sum);
                        planGrams += grams;
                        if ("main".equals(it.role)) {
                            usedByIng.merge(it.ing.id, grams, Double::sum);
                        } else {
                            MealPlanVO.AddedVO av = addedMap.get(it.ing.id);
                            if (av == null) {
                                av = new MealPlanVO.AddedVO();
                                av.setIngredientId(it.ing.id);
                                av.setName(it.ing.name);
                                av.setGrams(BigDecimal.ZERO);
                                av.setCalories(BigDecimal.ZERO);
                                av.setRole(it.role);
                                if (p != null) av.setProductName(p.getName());
                                addedMap.put(it.ing.id, av);
                                addedIngIds.add(it.ing.id);
                            }
                            av.setGrams(av.getGrams().add(BD(grams)));
                            av.setCalories(av.getCalories().add(BD(round1(cal))));
                            if ("aux".equals(it.role)) av.setRole("aux");
                        }
                    }
                    dv.setCalories(BD(round1(dishCal)));
                    double sim = vectorIndexService.similarity(prefText, dishText.toString());
                    dv.setPrefScore(BigDecimal.valueOf(sim).setScale(3, RoundingMode.HALF_UP));
                    planCal += dishCal;
                    mealVO.getDishes().add(dv);
                    dishCount++;
                }
                mealVO.getAddedIngredients().addAll(addedMap.values());
                for (MealComposer.Ing r : draft.records) {
                    double used = usedByIng.containsKey(r.id) ? usedByIng.get(r.id) : 0d;
                    MealPlanVO.UsageVO uv = new MealPlanVO.UsageVO();
                    uv.setIngredientId(r.id);
                    uv.setName(r.name);
                    uv.setRecordGrams(BD(round1(r.grams)));
                    uv.setUsedGrams(BD(round1(used)));
                    uv.setPct(r.grams > 0 ? BD(round1(used / r.grams * 100.0)) : BD(0));
                    mealVO.getRecordUsage().add(uv);
                }
                if (aiUsed) mealVO.setSource("AI 定制");
                else if (sourceSet.contains("菜谱库")) mealVO.setSource("菜谱库");
                else mealVO.setSource("模板合成");
                if (!draft.keptDishes.isEmpty()) {
                    List<String> keptNames = new ArrayList<String>();
                    for (MealComposer.Dish k : draft.keptDishes) keptNames.add(k.name);
                    mealVO.setTip("已保留「" + String.join("」「", keptNames) + "」原配比不变，只重算了你换掉的那一道");
                }
            }

            mealVO.setTargetCalories(BD(round1(draft.targetCalories)));
            mealVO.setPlanCalories(BD(round1(planCal)));
            mealVO.setCalorieDiffPct(BD(draft.targetCalories > 0
                    ? round1((planCal / draft.targetCalories - 1.0) * 100.0) : 0d));
            mealVO.setRecordGrams(BD(round1(recordGrams)));
            mealVO.setPlanGrams(BD(round1(planGrams)));
            vo.getMeals().add(mealVO);

            allTargetCal += draft.targetCalories;
            allPlanCal += planCal;
            allTargetGrams += recordGrams;
            allPlanGrams += planGrams;
        }

        // ---------- 6. 采购清单（按克称重 + 最低起购/步长） ----------
        List<MealPlanVO.CartItemVO> cartItems = buildCartItems(globalTotal, recordIngIds, ingredientMap, productByIngredient);
        vo.setCartItems(cartItems);

        // ---------- 7. 汇总 ----------
        MealPlanVO.TotalsVO totals = vo.getTotals();
        totals.setTargetCalories(BD(round1(allTargetCal)));
        totals.setPlanCalories(BD(round1(allPlanCal)));
        totals.setCalorieDiffPct(BD(allTargetCal > 0 ? round1((allPlanCal / allTargetCal - 1.0) * 100.0) : 0d));
        totals.setTargetGrams(BD(round1(allTargetGrams)));
        totals.setPlanGrams(BD(round1(allPlanGrams)));
        totals.setDishCount(dishCount);
        totals.setAddedIngredientCount(addedIngIds.size());
        totals.setRecordKinds(recordIngIds.size());
        int usedKinds = 0;
        for (Long id : recordIngIds) {
            if (globalTotal.containsKey(id) && globalTotal.get(id) > 0.05) {
                // 只统计真正进了菜（而不是仅当调料）的记录食材
                boolean usedAsMain = false;
                for (MealPlanVO.MealVO m : vo.getMeals()) {
                    for (MealPlanVO.UsageVO u : m.getRecordUsage()) {
                        if (id.equals(u.getIngredientId()) && u.getUsedGrams().doubleValue() > 0.05) usedAsMain = true;
                    }
                }
                if (usedAsMain) usedKinds++;
            }
        }
        totals.setUsedKinds(usedKinds);
        totals.setCartItemCount(cartItems.size());
        BigDecimal needTotal = BigDecimal.ZERO, buyTotal = BigDecimal.ZERO, cartTotal = BigDecimal.ZERO;
        for (MealPlanVO.CartItemVO ci : cartItems) {
            needTotal = needTotal.add(ci.getNeedGrams());
            buyTotal = buyTotal.add(ci.getBuyGrams());
            cartTotal = cartTotal.add(ci.getSubtotal());
        }
        totals.setNeedGramsTotal(needTotal.setScale(1, RoundingMode.HALF_UP));
        totals.setBuyGramsTotal(buyTotal.setScale(1, RoundingMode.HALF_UP));
        totals.setCartTotalPrice(cartTotal.setScale(2, RoundingMode.HALF_UP));

        // ---------- 8. 提示 ----------
        if (llmAvailable) {
            vo.getNotices().add("已启用 DeepSeek 智能配餐：模型负责菜品创意，克数与热量经服务端校验配平");
        } else {
            vo.getNotices().add("未配置 DeepSeek Key：当前由确定性模板合成配餐（拆分 + 加配 + 热量配平）");
        }
        if (anyAiFallback) {
            vo.getNotices().add("部分餐次 AI 调用失败或输出未通过校验，已自动由模板合成兜底");
        }
        if ("memory-fallback".equals(vo.getVectorBackend())) {
            vo.getNotices().add("向量库 Qdrant 暂不可用，本次口味匹配已降级为内存向量检索");
        }
        vo.setEmpty(false);
        return vo;
    }

    // ------------------------------------------------------------------ 构建

    private static class MealDraft {
        int mealType;
        String mealName;
        List<MealComposer.Ing> records = new ArrayList<MealComposer.Ing>();
        double targetCalories;
        List<MealComposer.Dish> aiDishes;
        /** 换一道时原样保留的其它菜 */
        List<MealComposer.Dish> keptDishes = new ArrayList<MealComposer.Dish>();
        /** 扣除保留菜占用后，剩余要重新配的食材（null 表示全新生成） */
        List<MealComposer.Ing> restRecords;
        double restCalories;
        /** 剩余食材不足以再成菜：直接用保留菜 */
        boolean skipCompose;
    }

    /** 换一道：把新算出来的菜（fromIdx 之后）等比缩放，让"保留菜 + 新菜"回到本餐记录热量 */
    private static void scaleNewDishes(List<MealComposer.Dish> dishes, int fromIdx, double wantCal) {
        if (wantCal <= 0 || fromIdx >= dishes.size()) return;
        double total = 0, nonMain = 0, main = 0;
        for (int i = fromIdx; i < dishes.size(); i++) {
            for (MealComposer.DishItem it : dishes.get(i).items) {
                double cal = it.calories();
                total += cal;
                if ("main".equals(it.role)) main += cal;
                else nonMain += cal;
            }
        }
        if (main <= 0 || total <= 0) return;
        if (Math.abs(total - wantCal) <= wantCal * 0.02) return;
        double f = (wantCal - nonMain) / main;
        if (f > 1.35) f = 1.35;
        if (f < 0.65) f = 0.65;
        for (int i = fromIdx; i < dishes.size(); i++) {
            for (MealComposer.DishItem it : dishes.get(i).items) {
                if ("main".equals(it.role)) it.grams = round1(it.grams * f);
            }
        }
    }

    /**
     * 换一道：把前端回传的保留菜原样固定，并从本餐记录里扣掉它们占用的主料克数，
     * 剩下的克数就是"被换掉那道菜"的原料，交给配餐器重新做一道。
     */
    private void applyKeepDishes(MealDraft draft, List<MealPlanRequest.KeepDish> keep,
                                 Map<Long, Ingredient> ingredientMap) {
        Map<Long, Double> remain = new LinkedHashMap<Long, Double>();
        for (MealComposer.Ing r : draft.records) remain.put(r.id, r.grams);
        for (MealPlanRequest.KeepDish kd : keep) {
            if (kd == null || kd.getName() == null || kd.getName().trim().isEmpty()) continue;
            if (kd.getItems() == null || kd.getItems().isEmpty()) continue;
            MealComposer.Dish d = new MealComposer.Dish();
            d.name = kd.getName().trim();
            d.recipeId = kd.getRecipeId();
            d.description = kd.getDescription();
            d.cuisineType = kd.getCuisineType();
            d.tasteProfile = kd.getTasteProfile();
            d.source = kd.getSource() == null || kd.getSource().trim().isEmpty() ? "模板合成" : kd.getSource();
            if (kd.getSteps() != null) d.steps = new ArrayList<String>(kd.getSteps());
            for (MealPlanRequest.KeepItem it : kd.getItems()) {
                if (it == null || it.getIngredientId() == null || it.getGrams() == null || it.getGrams() <= 0) continue;
                Ingredient ing = ingredientMap.get(it.getIngredientId());
                if (ing == null) continue;
                double kcal = ing.getCaloriesPer100g() == null ? 0d : ing.getCaloriesPer100g().doubleValue();
                MealComposer.Ing ci = new MealComposer.Ing(ing.getId(), ing.getName(), kcal, it.getGrams());
                String role = it.getRole() == null || it.getRole().trim().isEmpty() ? "main" : it.getRole();
                d.items.add(new MealComposer.DishItem(ci, it.getGrams(), role));
                if ("main".equals(role) && remain.containsKey(ci.id)) {
                    double left = remain.get(ci.id) - it.getGrams();
                    remain.put(ci.id, left < 1.0 ? 0d : left);
                }
            }
            if (!d.items.isEmpty()) draft.keptDishes.add(d);
        }
        if (draft.keptDishes.isEmpty()) return;

        List<MealComposer.Ing> rest = new ArrayList<MealComposer.Ing>();
        double cal = 0;
        for (MealComposer.Ing r : draft.records) {
            double left = remain.containsKey(r.id) ? remain.get(r.id) : r.grams;
            if (left < 3.0) continue;
            rest.add(new MealComposer.Ing(r.id, r.name, r.kcalPer100g, round1(left)));
            cal += r.kcalPer100g * left / 100.0;
        }
        draft.restRecords = rest;
        draft.restCalories = cal;
        if (rest.isEmpty() || cal < 40.0) draft.skipCompose = true;
    }

    private List<MealPlanVO.CartItemVO> buildCartItems(Map<Long, Double> globalTotal, Set<Long> recordIngIds,
                                                       Map<Long, Ingredient> ingredientMap,
                                                       Map<Long, Product> productByIngredient) {
        List<MealPlanVO.CartItemVO> out = new ArrayList<MealPlanVO.CartItemVO>();
        for (Map.Entry<Long, Double> e : globalTotal.entrySet()) {
            long ingId = e.getKey();
            double need = round1(e.getValue());
            if (need <= 0) continue;
            Ingredient ing = ingredientMap.get(ingId);
            Product p = productByIngredient.get(ingId);
            int needInt = (int) Math.ceil(need - 1e-6);
            int min = p != null && p.getMinGrams() != null && p.getMinGrams() > 0 ? p.getMinGrams() : 100;
            int step = p != null && p.getStepGrams() != null && p.getStepGrams() > 0 ? p.getStepGrams() : 10;
            int buy = Math.max(needInt, min);
            if (step > 1) buy = ((buy + step - 1) / step) * step;
            BigDecimal pricePer100 = p != null && p.getPrice() != null ? p.getPrice() : BigDecimal.ZERO;
            BigDecimal subtotal = pricePer100.multiply(BigDecimal.valueOf(buy))
                    .divide(new BigDecimal(100), 2, RoundingMode.HALF_UP);

            MealPlanVO.CartItemVO ci = new MealPlanVO.CartItemVO();
            ci.setIngredientId(ingId);
            ci.setName(ing != null ? ing.getName() : ("食材#" + ingId));
            ci.setImage(ing == null ? null : ing.getImage());
            ci.setProductId(p == null ? null : p.getId());
            ci.setProductName(p == null ? null : p.getName());
            ci.setNeedGrams(BD(need));
            ci.setBuyGrams(BD(buy));
            ci.setMinGrams(min);
            ci.setStepGrams(step);
            ci.setMinApplied(needInt < min);
            ci.setPricePer100g(pricePer100);
            ci.setSubtotal(subtotal);
            ci.setSource(recordIngIds.contains(ingId) ? "record" : "added");
            out.add(ci);
        }
        return out;
    }

    private MealPlanVO.PrefVO buildPrefVO(MealComposer.Pref pref, UserPreference entity, String prefText) {
        MealPlanVO.PrefVO p = new MealPlanVO.PrefVO();
        p.setCuisines(new ArrayList<String>(pref.cuisines));
        p.setTastes(new ArrayList<String>(pref.tastes));
        p.setAvoidIngredients(new ArrayList<String>(pref.avoid));
        p.setHealthGoal(entity == null ? null : entity.getHealthGoal());
        p.setDailyCalorieTarget(entity == null ? null : entity.getDailyCalorieTarget());
        p.setPreferenceText(prefText);
        return p;
    }

    private MealComposer.Pref buildComposerPref(UserPreference entity) {
        MealComposer.Pref pref = new MealComposer.Pref();
        if (entity == null) return pref;
        pref.cuisines = clean(VectorIndexService.splitJsonArray(entity.getCuisinePreference()));
        pref.tastes = clean(VectorIndexService.splitJsonArray(entity.getTastePreference()));
        List<String> avoidRaw = VectorIndexService.splitJsonArray(entity.getAvoidIngredients());
        for (String a : avoidRaw) {
            if (a == null || a.trim().isEmpty()) continue;
            pref.avoid.add(a.startsWith("!") ? a.substring(1) : a);
        }
        pref.healthGoal = entity.getHealthGoal();
        return pref;
    }

    private static List<String> clean(List<String> raw) {
        List<String> out = new ArrayList<String>();
        for (String s : raw) {
            if (s == null) continue;
            if (s.startsWith("!")) continue; // dislike 口味不进"喜欢"
            out.add(s);
        }
        return out;
    }

    private List<MealComposer.LibraryDish> loadLibrary(Map<Long, Ingredient> ingredientMap) {
        List<Recipe> recipes = recipeMapper.selectList(new LambdaQueryWrapper<Recipe>().eq(Recipe::getStatus, 1));
        Map<Long, List<RecipeIngredient>> riByRecipe = new HashMap<Long, List<RecipeIngredient>>();
        for (RecipeIngredient ri : recipeIngredientMapper.selectList(null)) {
            List<RecipeIngredient> list = riByRecipe.get(ri.getRecipeId());
            if (list == null) {
                list = new ArrayList<RecipeIngredient>();
                riByRecipe.put(ri.getRecipeId(), list);
            }
            list.add(ri);
        }
        List<MealComposer.LibraryDish> out = new ArrayList<MealComposer.LibraryDish>();
        for (Recipe r : recipes) {
            MealComposer.LibraryDish ld = new MealComposer.LibraryDish();
            ld.id = r.getId();
            ld.name = r.getName();
            ld.description = r.getDescription();
            ld.cuisineType = r.getCuisineType();
            ld.tasteProfile = r.getTasteProfile();
            ld.steps = parseSteps(r.getSteps());
            List<RecipeIngredient> list = riByRecipe.get(r.getId());
            if (list != null) {
                for (RecipeIngredient ri : list) {
                    Ingredient ing = ingredientMap.get(ri.getIngredientId());
                    if (ing == null) continue;
                    if (MealComposer.SEASONING.contains(ing.getName())) continue;
                    ld.mainIngIds.add(ri.getIngredientId());
                }
            }
            if (!ld.mainIngIds.isEmpty()) out.add(ld);
        }
        return out;
    }

    private Map<Long, Product> loadProductsByIngredient() {
        Map<Long, Product> map = new HashMap<Long, Product>();
        for (Product p : productQueryMapper.selectList(null)) {
            if (p.getIngredientId() != null && (p.getStatus() == null || p.getStatus() == 1)) {
                map.put(p.getIngredientId(), p);
            }
        }
        return map;
    }

    private static String cacheKey(LlmMealPlanner.Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append(ctx.mealType).append('|');
        for (MealComposer.Ing r : ctx.records) {
            sb.append(r.id).append(':').append(round1(r.grams)).append(',');
        }
        sb.append('|').append(ctx.pref.cuisines).append('|').append(ctx.pref.tastes).append('|')
                .append(ctx.pref.avoid).append('|').append(ctx.pref.healthGoal)
                .append('|').append(ctx.excludeNames).append('|').append(ctx.keepDishNames);
        return DigestUtil.md5Hex(sb.toString());
    }

    private static List<String> parseSteps(String steps) {
        List<String> out = new ArrayList<String>();
        if (steps == null || steps.trim().isEmpty()) return out;
        String s = steps.trim();
        if (s.startsWith("[")) {
            try {
                JSONArray arr = JSONUtil.parseArray(s);
                for (int i = 0; i < arr.size(); i++) {
                    String step = arr.getStr(i);
                    if (step != null && !step.trim().isEmpty()) out.add(step.trim());
                }
                return out;
            } catch (Exception ignore) {
            }
        }
        for (String part : s.split("\\r?\\n|；|;")) {
            if (!part.trim().isEmpty()) out.add(part.trim());
        }
        return out;
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.trim().isEmpty()) return LocalDate.now();
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return LocalDate.now();
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10d) / 10d;
    }

    private static BigDecimal BD(double v) {
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.HALF_UP);
    }
}
