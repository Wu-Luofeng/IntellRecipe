package com.springboot.intellrecipe.recipe.service.impl;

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
import com.springboot.intellrecipe.recipe.mealplan.MealPlanPlanner;
import com.springboot.intellrecipe.recipe.mapper.DietLogRecordMapper;
import com.springboot.intellrecipe.recipe.mapper.IngredientQueryMapper;
import com.springboot.intellrecipe.recipe.mapper.ProductQueryMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeIngredientMapper;
import com.springboot.intellrecipe.recipe.mapper.RecipeMapper;
import com.springboot.intellrecipe.recipe.mapper.UserPreferenceMapper;
import com.springboot.intellrecipe.recipe.service.MealPlanService;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 智能食谱规划：
 * <pre>
 *   diet_log(当天记录) ──按 meal_type 分组──▶ 每餐目标向量 T (ingredientId → 克数)
 *   user_preference  ──▶ 忌口(硬过滤) / 菜系·口味(软加分)
 *   recipe + recipe_ingredient ──▶ 候选菜 (标准份配比 p)
 *   MealPlanPlanner.chooseOne ──▶ 早 1 道 / 午晚各 2 道（容量递进贪心）+ 缩放倍数 s
 *   残差 (T - s·p) ──▶ 直采补足项（保证买到的食材总量 == 记录量）
 *   product(一食材一商品) ──▶ 采购清单（100g/份 向上取整算份数）
 * </pre>
 */
@Slf4j
@Service
public class MealPlanServiceImpl implements MealPlanService {

    private static final String[] MEAL_NAMES = {"早餐", "午餐", "晚餐", "加餐"};
    private static final double EPS = 0.05;
    private static final double DEFAULT_SPEC_GRAMS = 100.0;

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

    @Override
    public MealPlanVO generate(Long userId, MealPlanRequest req) {
        LocalDate date = parseDate(req == null ? null : req.getDate());

        MealPlanVO vo = new MealPlanVO();
        vo.setDate(date.toString());

        // ---------- 1. 当天饮食记录（目标向量按餐次分组） ----------
        List<DietLogRecord> logs = dietLogRecordMapper.selectList(new LambdaQueryWrapper<DietLogRecord>()
                .eq(DietLogRecord::getUserId, userId)
                .eq(DietLogRecord::getLogDate, date)
                .orderByAsc(DietLogRecord::getId));

        // ---------- 2. 基础数据：食材 / 菜品 / 偏好 / 商品 ----------
        Map<Long, Ingredient> ingredientMap = new HashMap<Long, Ingredient>();
        for (Ingredient ing : ingredientQueryMapper.selectList(null)) {
            ingredientMap.put(ing.getId(), ing);
        }
        UserPreference preference = userPreferenceMapper.selectByUserId(userId);
        MealPlanVO.PrefVO prefVO = buildPrefVO(preference);
        vo.setPreference(prefVO);

        if (logs == null || logs.isEmpty()) {
            vo.setEmpty(true);
            vo.setMessage("这一天还没有饮食记录，请先在「今日食谱」里记下吃了什么、多少克");
            return vo;
        }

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

        List<MealPlanPlanner.Dish> dishes = loadDishes();
        Map<Long, MealPlanPlanner.Dish> dishById = new HashMap<Long, MealPlanPlanner.Dish>();
        for (MealPlanPlanner.Dish d : dishes) {
            dishById.put(d.id, d);
        }
        Map<Long, Recipe> recipeMap = loadRecipes();
        Map<Long, Product> productByIngredient = loadProductsByIngredient();
        MealPlanPlanner.Pref pref = buildPlannerPref(preference, ingredientMap);

        // ---------- 3. 逐餐生成 ----------
        Map<Long, Double> dishTotalByIngredient = new HashMap<Long, Double>();
        Map<Long, Double> targetTotalByIngredient = new HashMap<Long, Double>();

        double allTargetGrams = 0, allPlanGrams = 0, allTargetCal = 0, allPlanCal = 0;
        double allCoveredGrams = 0, allOverflowGrams = 0;
        int dishCount = 0;

        for (Map.Entry<Integer, LinkedHashMap<Long, Double>> entry : targetsByMeal.entrySet()) {
            int mealType = entry.getKey();
            LinkedHashMap<Long, Double> targets = entry.getValue();

            MealPlanVO.MealVO mealVO = new MealPlanVO.MealVO();
            mealVO.setMealType(mealType);
            mealVO.setMealName(mealType >= 0 && mealType < MEAL_NAMES.length ? MEAL_NAMES[mealType] : "加餐");

            double mealTargetGrams = 0, mealTargetCal = 0;
            for (Map.Entry<Long, Double> t : targets.entrySet()) {
                double g = t.getValue();
                mealTargetGrams += g;
                mealTargetCal += calories(g, ingredientMap.get(t.getKey()));
                Double old = targetTotalByIngredient.get(t.getKey());
                targetTotalByIngredient.put(t.getKey(), (old == null ? 0d : old) + g);
            }

            // 本餐菜品用量（按食材聚合）
            Map<Long, Double> mealDishByIngredient = new HashMap<Long, Double>();
            double mealDishCal = 0;
            double mealPlanGrams = 0;

            // 加餐不配菜（水果/零食/主食类），直接按记录采购
            if (mealType == 3) {
                mealVO.setTip("加餐不配菜，按记录克数直接采购");
            } else {
                boolean targeted = req != null && req.getMealType() != null && req.getMealType() == mealType;
                List<Long> pinDishIds = targeted ? req.getPinDishIds() : null;
                Set<Long> excludeDishIds = null;
                if (targeted && req.getExcludeDishIds() != null) {
                    excludeDishIds = new HashSet<Long>(req.getExcludeDishIds());
                }
                List<MealPlanPlanner.Pick> picks = selectMealPicks(mealType, targets, dishes, dishById, pref,
                        pinDishIds, excludeDishIds);
                if (picks.isEmpty()) {
                    mealVO.setTip("菜谱库里暂时没有与这些食材匹配的菜，已按记录克数直接采购");
                } else {
                    // 「换一道」时把新菜放回被替换的位置（pinned 之后的最后一道是本次新选的）
                    if (targeted && req.getReplaceIndex() != null && pinDishIds != null
                            && picks.size() > pinDishIds.size()) {
                        int idx = req.getReplaceIndex();
                        MealPlanPlanner.Pick moved = picks.remove(picks.size() - 1);
                        if (idx >= 0 && idx < picks.size()) {
                            picks.add(idx, moved);
                        } else {
                            picks.add(moved);
                        }
                    }
                    for (MealPlanPlanner.Pick pick : picks) {
                        MealPlanVO.DishVO dishVO = buildDishVO(pick, recipeMap, ingredientMap, targets,
                                productByIngredient, mealDishByIngredient, dishTotalByIngredient);
                        mealVO.getDishes().add(dishVO);
                        mealDishCal += dishVO.getCalories().doubleValue();
                        dishCount++;
                    }
                }
            }
            for (Double g : mealDishByIngredient.values()) {
                mealPlanGrams += g;
            }

            // 直采补足：记录量 - 菜品已覆盖量
            double mealDirectCal = 0;
            double mealCovered = 0;
            double mealOverflow = 0;
            for (Map.Entry<Long, Double> t : targets.entrySet()) {
                long ingId = t.getKey();
                double targetG = t.getValue();
                double dishG = mealDishByIngredient.containsKey(ingId) ? mealDishByIngredient.get(ingId) : 0d;
                Ingredient ing = ingredientMap.get(ingId);
                // 容差：差值 <= max(5g, 记录的 3%) 视为吻合，不做「补 5g 鸡翅」这种无意义的直采
                double tolerance = Math.max(5.0, targetG * 0.03);
                if (dishG < targetG - tolerance) {
                    double directG = round1(targetG - dishG);
                    MealPlanVO.DirectVO direct = new MealPlanVO.DirectVO();
                    direct.setIngredientId(ingId);
                    direct.setName(ingName(ing, ingId));
                    direct.setImage(ing == null ? null : ing.getImage());
                    direct.setGrams(BigDecimal.valueOf(directG));
                    direct.setTargetGrams(BigDecimal.valueOf(round1(targetG)));
                    direct.setCalories(BigDecimal.valueOf(round1(calories(directG, ing))));
                    Product p = productByIngredient.get(ingId);
                    if (p != null) {
                        direct.setProductId(p.getId());
                        direct.setProductName(p.getName());
                    }
                    mealVO.getDirects().add(direct);
                    mealDirectCal += calories(directG, ing);
                    mealPlanGrams += directG;
                    mealCovered += dishG;
                } else {
                    mealCovered += targetG;
                    if (dishG > targetG + EPS) {
                        mealOverflow += dishG - targetG;
                    }
                }
            }
            mealVO.setTargetGrams(BigDecimal.valueOf(round1(mealTargetGrams)));
            mealVO.setPlanGrams(BigDecimal.valueOf(round1(mealPlanGrams)));
            mealVO.setTargetCalories(BigDecimal.valueOf(round1(mealTargetCal)));
            mealVO.setPlanCalories(BigDecimal.valueOf(round1(mealDishCal + mealDirectCal)));
            mealVO.setCoveragePct(pct(mealCovered, mealTargetGrams));
            vo.getMeals().add(mealVO);

            allTargetGrams += mealTargetGrams;
            allPlanGrams += mealPlanGrams;
            allTargetCal += mealTargetCal;
            allPlanCal += mealDishCal + mealDirectCal;
            allCoveredGrams += mealCovered;
            allOverflowGrams += mealOverflow;

            for (Map.Entry<Long, Double> t : targets.entrySet()) {
                dishTotalByIngredient.putIfAbsent(t.getKey(), 0d);
            }
        }

        // 去重计数：被覆盖到的目标食材种数
        int coveredKinds = 0;
        for (Map.Entry<Long, Double> t : targetTotalByIngredient.entrySet()) {
            if (dishTotalByIngredient.containsKey(t.getKey()) && dishTotalByIngredient.get(t.getKey()) > EPS) {
                coveredKinds++;
            }
        }

        // ---------- 4. 汇总 + 采购清单 ----------
        MealPlanVO.TotalsVO totals = vo.getTotals();
        totals.setTargetGrams(BigDecimal.valueOf(round1(allTargetGrams)));
        totals.setPlanGrams(BigDecimal.valueOf(round1(allPlanGrams)));
        totals.setTargetCalories(BigDecimal.valueOf(round1(allTargetCal)));
        totals.setPlanCalories(BigDecimal.valueOf(round1(allPlanCal)));
        totals.setCoveragePct(pct(allCoveredGrams, allTargetGrams));
        totals.setDeviationPct(pct(allOverflowGrams, allTargetGrams));
        totals.setTargetIngredientCount(targetTotalByIngredient.size());
        totals.setCoveredIngredientCount(coveredKinds);
        totals.setDishCount(dishCount);

        List<MealPlanVO.CartItemVO> cartItems = buildCartItems(targetTotalByIngredient, dishTotalByIngredient,
                ingredientMap, productByIngredient);
        vo.setCartItems(cartItems);
        totals.setCartItemCount(cartItems.size());
        BigDecimal cartTotal = BigDecimal.ZERO;
        for (MealPlanVO.CartItemVO item : cartItems) {
            cartTotal = cartTotal.add(item.getSubtotal() == null ? BigDecimal.ZERO : item.getSubtotal());
        }
        totals.setCartTotalPrice(cartTotal.setScale(2, RoundingMode.HALF_UP));
        vo.setEmpty(false);
        return vo;
    }

    /** 早 1 道、午/晚各 2 道（一荤一素），加餐 0 道 */
    private static final int[] MAX_DISHES = {1, 2, 2, 0};

    /**
     * 为一餐选菜（按「容量递进」贪心）：
     * <ol>
     *   <li>先把用户要保留的菜（换一道时的 pin）按当前容量定缩放；</li>
     *   <li>再用剩余容量挑下一道菜，直到达到该餐上限；追加的菜必须有实质贡献才要，否则宁可直采。</li>
     * </ol>
     */
    private List<MealPlanPlanner.Pick> selectMealPicks(int mealType,
                                                       LinkedHashMap<Long, Double> targets,
                                                       List<MealPlanPlanner.Dish> dishes,
                                                       Map<Long, MealPlanPlanner.Dish> dishById,
                                                       MealPlanPlanner.Pref pref,
                                                       List<Long> pinDishIds,
                                                       Set<Long> excludeDishIds) {
        int maxDishes = mealType >= 0 && mealType < MAX_DISHES.length ? MAX_DISHES[mealType] : 1;
        LinkedHashMap<Long, Double> capacity = new LinkedHashMap<Long, Double>(targets);
        List<MealPlanPlanner.Pick> picks = new ArrayList<MealPlanPlanner.Pick>();

        if (pinDishIds != null) {
            for (Long id : pinDishIds) {
                MealPlanPlanner.Dish d = dishById.get(id);
                if (d == null) continue;
                MealPlanPlanner.Pick pk = MealPlanPlanner.evaluate(d, capacity);
                if (pk == null) continue;
                picks.add(pk);
                deductCapacity(capacity, pk);
            }
        }

        double totalTarget = 0;
        for (Double v : targets.values()) totalTarget += v;

        while (picks.size() < maxDishes) {
            Set<Long> excluded = new HashSet<Long>();
            if (excludeDishIds != null) excluded.addAll(excludeDishIds);
            for (MealPlanPlanner.Pick pk : picks) excluded.add(pk.dish.id);

            MealPlanPlanner.Pick pk = MealPlanPlanner.chooseOne(dishes, capacity, pref, excluded);
            if (pk == null) break;
            if (!picks.isEmpty()) {
                // 追加菜的门槛：至少再覆盖 max(25g, 本餐记录的 10%)，且原始分 > 0（不吃亏）
                if (pk.covered < Math.max(25.0, 0.10 * totalTarget) || pk.raw <= 0) break;
            }
            picks.add(pk);
            deductCapacity(capacity, pk);
        }
        return picks;
    }

    /** 从容量里扣掉一道菜实际用掉的量（扣到 0 为止） */
    private static void deductCapacity(LinkedHashMap<Long, Double> capacity, MealPlanPlanner.Pick pick) {
        for (MealPlanPlanner.DishIngredient di : pick.dish.ingredients) {
            Double cap = capacity.get(di.ingredientId);
            if (cap == null) continue;
            double used = pick.scale * di.amount;
            double left = cap - used;
            capacity.put(di.ingredientId, left > 0 ? left : 0d);
        }
    }

    // ------------------------------------------------------------------ 构建

    private MealPlanVO.DishVO buildDishVO(MealPlanPlanner.Pick pick,
                                          Map<Long, Recipe> recipeMap,
                                          Map<Long, Ingredient> ingredientMap,
                                          Map<Long, Double> targets,
                                          Map<Long, Product> productByIngredient,
                                          Map<Long, Double> mealDishByIngredient,
                                          Map<Long, Double> dishTotalByIngredient) {
        Recipe recipe = recipeMap.get(pick.dish.id);
        MealPlanVO.DishVO dishVO = new MealPlanVO.DishVO();
        dishVO.setDishId(pick.dish.id);
        dishVO.setScale(BigDecimal.valueOf(pick.scale).setScale(2, RoundingMode.HALF_UP));
        if (recipe != null) {
            dishVO.setName(recipe.getName());
            dishVO.setDescription(recipe.getDescription());
            dishVO.setCuisineType(recipe.getCuisineType());
            dishVO.setTasteProfile(recipe.getTasteProfile());
            dishVO.setImage(recipe.getImage());
            dishVO.setCookingTime(recipe.getCookingTime());
            dishVO.setDifficulty(recipe.getDifficulty());
            dishVO.setSteps(parseSteps(recipe.getSteps()));
        } else {
            dishVO.setName("菜品 #" + pick.dish.id);
        }

        double dishCal = 0;
        StringBuilder matchDesc = new StringBuilder();
        for (MealPlanPlanner.DishIngredient di : pick.dish.ingredients) {
            Ingredient ing = ingredientMap.get(di.ingredientId);
            double grams = round1(di.amount * pick.scale);
            MealPlanVO.DishIngredientVO iv = new MealPlanVO.DishIngredientVO();
            iv.setIngredientId(di.ingredientId);
            iv.setName(ingName(ing, di.ingredientId));
            iv.setImage(ing == null ? null : ing.getImage());
            iv.setUnit("克");
            iv.setBaseGrams(BigDecimal.valueOf(round1(di.amount)));
            iv.setGrams(BigDecimal.valueOf(grams));
            double cal = calories(grams, ing);
            iv.setCalories(BigDecimal.valueOf(round1(cal)));
            dishCal += cal;

            boolean inTarget = targets.containsKey(di.ingredientId);
            iv.setInTarget(inTarget);
            if (inTarget) {
                double targetG = targets.get(di.ingredientId);
                iv.setTargetGrams(BigDecimal.valueOf(round1(targetG)));
                if (matchDesc.length() > 0) matchDesc.append("、");
                matchDesc.append(iv.getName()).append(" ").append(trimNum(grams)).append("g（记录 ")
                        .append(trimNum(targetG)).append("g）");
            }
            Product p = productByIngredient.get(di.ingredientId);
            if (p != null) {
                iv.setProductId(p.getId());
                iv.setProductName(p.getName());
            }
            dishVO.getIngredients().add(iv);

            Double oldMeal = mealDishByIngredient.get(di.ingredientId);
            mealDishByIngredient.put(di.ingredientId, (oldMeal == null ? 0d : oldMeal) + grams);
            Double oldAll = dishTotalByIngredient.get(di.ingredientId);
            dishTotalByIngredient.put(di.ingredientId, (oldAll == null ? 0d : oldAll) + grams);
        }
        dishVO.setCalories(BigDecimal.valueOf(round1(dishCal)).setScale(1, RoundingMode.HALF_UP));
        dishVO.setMatchDesc(matchDesc.length() == 0 ? "本菜食材不在本餐记录内" : "覆盖 " + matchDesc);
        return dishVO;
    }

    private List<MealPlanVO.CartItemVO> buildCartItems(Map<Long, Double> targetTotalByIngredient,
                                                       Map<Long, Double> dishTotalByIngredient,
                                                       Map<Long, Ingredient> ingredientMap,
                                                       Map<Long, Product> productByIngredient) {
        Set<Long> allIds = new HashSet<Long>();
        allIds.addAll(targetTotalByIngredient.keySet());
        allIds.addAll(dishTotalByIngredient.keySet());

        List<MealPlanVO.CartItemVO> items = new ArrayList<MealPlanVO.CartItemVO>();
        for (Long ingId : allIds) {
            double dishG = dishTotalByIngredient.containsKey(ingId) ? dishTotalByIngredient.get(ingId) : 0d;
            double targetG = targetTotalByIngredient.containsKey(ingId) ? targetTotalByIngredient.get(ingId) : 0d;
            double need;
            String source;
            if (targetG > 0) {
                need = Math.max(dishG, targetG);
                if (dishG <= EPS) {
                    source = "direct";
                } else if (dishG < targetG - EPS) {
                    source = "dish+direct";
                } else {
                    source = "dish";
                }
            } else {
                // 菜谱里的调料等（记录里没有的食材）
                need = dishG;
                source = "condiment";
            }
            if (need <= EPS) continue;

            Ingredient ing = ingredientMap.get(ingId);
            Product p = productByIngredient.get(ingId);
            double spec = p != null && p.getWeight() != null && p.getWeight().doubleValue() > 0
                    ? p.getWeight().doubleValue() : DEFAULT_SPEC_GRAMS;
            int quantity = (int) Math.ceil(need / spec);
            if (quantity < 1) quantity = 1;

            MealPlanVO.CartItemVO item = new MealPlanVO.CartItemVO();
            item.setIngredientId(ingId);
            item.setName(ingName(ing, ingId));
            item.setImage(ing == null ? null : ing.getImage());
            item.setGrams(BigDecimal.valueOf(round1(need)));
            item.setSpecGrams(BigDecimal.valueOf(spec).setScale(0, RoundingMode.HALF_UP));
            item.setQuantity(quantity);
            item.setSource(source);
            if (p != null) {
                item.setProductId(p.getId());
                item.setProductName(p.getName());
                BigDecimal price = p.getPrice() == null ? BigDecimal.ZERO : p.getPrice();
                item.setPrice(price);
                item.setSubtotal(price.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP));
            } else {
                item.setPrice(BigDecimal.ZERO);
                item.setSubtotal(BigDecimal.ZERO);
            }
            items.add(item);
        }

        // 排序：记录食材在前（按需求量降序），调料在后
        Collections.sort(items, new Comparator<MealPlanVO.CartItemVO>() {
            @Override
            public int compare(MealPlanVO.CartItemVO a, MealPlanVO.CartItemVO b) {
                boolean aCond = "condiment".equals(a.getSource());
                boolean bCond = "condiment".equals(b.getSource());
                if (aCond != bCond) return aCond ? 1 : -1;
                int c = b.getGrams().compareTo(a.getGrams());
                if (c != 0) return c;
                return Long.compare(a.getIngredientId(), b.getIngredientId());
            }
        });
        return items;
    }

    // ------------------------------------------------------------------ 数据加载

    private List<MealPlanPlanner.Dish> loadDishes() {
        List<Recipe> recipes = recipeMapper.selectList(new LambdaQueryWrapper<Recipe>()
                .eq(Recipe::getStatus, 1));
        if (recipes == null || recipes.isEmpty()) return Collections.emptyList();

        List<Long> recipeIds = new ArrayList<Long>();
        for (Recipe r : recipes) recipeIds.add(r.getId());

        List<RecipeIngredient> rows = recipeIngredientMapper.selectList(new LambdaQueryWrapper<RecipeIngredient>()
                .in(RecipeIngredient::getRecipeId, recipeIds));
        Map<Long, List<MealPlanPlanner.DishIngredient>> byRecipe = new HashMap<Long, List<MealPlanPlanner.DishIngredient>>();
        if (rows != null) {
            for (RecipeIngredient ri : rows) {
                if (ri.getRecipeId() == null || ri.getIngredientId() == null || ri.getAmount() == null) continue;
                double amount = ri.getAmount().doubleValue();
                if (amount <= 0) continue;
                List<MealPlanPlanner.DishIngredient> list = byRecipe.get(ri.getRecipeId());
                if (list == null) {
                    list = new ArrayList<MealPlanPlanner.DishIngredient>();
                    byRecipe.put(ri.getRecipeId(), list);
                }
                list.add(new MealPlanPlanner.DishIngredient(ri.getIngredientId(), amount));
            }
        }

        List<MealPlanPlanner.Dish> dishes = new ArrayList<MealPlanPlanner.Dish>();
        for (Recipe r : recipes) {
            List<MealPlanPlanner.DishIngredient> list = byRecipe.get(r.getId());
            if (list == null || list.isEmpty()) continue;
            dishes.add(new MealPlanPlanner.Dish(r.getId(), r.getCuisineType(), r.getTasteProfile(), list));
        }
        return dishes;
    }

    private Map<Long, Recipe> loadRecipes() {
        Map<Long, Recipe> map = new HashMap<Long, Recipe>();
        List<Recipe> list = recipeMapper.selectList(new LambdaQueryWrapper<Recipe>().eq(Recipe::getStatus, 1));
        if (list != null) {
            for (Recipe r : list) map.put(r.getId(), r);
        }
        return map;
    }

    private Map<Long, Product> loadProductsByIngredient() {
        Map<Long, Product> map = new HashMap<Long, Product>();
        List<Product> list = productQueryMapper.selectList(new LambdaQueryWrapper<Product>()
                .eq(Product::getStatus, 1).isNotNull(Product::getIngredientId));
        if (list != null) {
            for (Product p : list) map.put(p.getIngredientId(), p);
        }
        return map;
    }

    // ------------------------------------------------------------------ 工具

    private MealPlanPlanner.Pref buildPlannerPref(UserPreference pref, Map<Long, Ingredient> ingredientMap) {
        if (pref == null) return new MealPlanPlanner.Pref(null, null, null);
        Set<String> cuisines = new HashSet<String>(parseStringList(pref.getCuisinePreference()));
        Set<String> tastes = new HashSet<String>(parseStringList(pref.getTastePreference()));
        Set<Long> avoid = new HashSet<Long>();
        for (String name : parseStringList(pref.getAvoidIngredients())) {
            for (Ingredient ing : ingredientMap.values()) {
                if (ing.getName() != null && ing.getName().equals(name)) {
                    avoid.add(ing.getId());
                }
            }
        }
        return new MealPlanPlanner.Pref(cuisines, tastes, avoid);
    }

    private MealPlanVO.PrefVO buildPrefVO(UserPreference pref) {
        MealPlanVO.PrefVO pv = new MealPlanVO.PrefVO();
        if (pref == null) return pv;
        pv.setCuisines(parseStringList(pref.getCuisinePreference()));
        pv.setTastes(parseStringList(pref.getTastePreference()));
        pv.setAvoidIngredients(parseStringList(pref.getAvoidIngredients()));
        pv.setHealthGoal(pref.getHealthGoal());
        pv.setDailyCalorieTarget(pref.getDailyCalorieTarget());
        return pv;
    }

    /** 偏好字段是 JSON 数组字符串，容错中文逗号/顿号分隔 */
    static List<String> parseStringList(String raw) {
        List<String> result = new ArrayList<String>();
        if (raw == null) return result;
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return result;
        if (s.startsWith("[")) {
            try {
                JSONArray arr = JSONUtil.parseArray(s);
                for (Object o : arr) {
                    if (o != null && !o.toString().trim().isEmpty()) result.add(o.toString().trim());
                }
                return result;
            } catch (Exception ignore) {
                // 落到分隔符解析
            }
        }
        for (String part : s.replace("，", ",").replace("、", ",").split(",")) {
            String p = part.replace("\"", "").trim();
            if (!p.isEmpty()) result.add(p);
        }
        return result;
    }

    static List<String> parseSteps(String steps) {
        List<String> list = new ArrayList<String>();
        if (steps == null || steps.trim().isEmpty()) return list;
        try {
            JSONArray arr = JSONUtil.parseArray(steps);
            for (Object o : arr) {
                if (o != null && !o.toString().trim().isEmpty()) list.add(o.toString());
            }
        } catch (Exception ignore) {
            list.add(steps);
        }
        return list;
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.trim().isEmpty()) return LocalDate.now();
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return LocalDate.now();
        }
    }

    private static String ingName(Ingredient ing, long id) {
        return ing != null && ing.getName() != null ? ing.getName() : ("食材#" + id);
    }

    /** 克数 → 热量（千卡）：grams / 100 * caloriesPer100g */
    private static double calories(double grams, Ingredient ing) {
        if (ing == null || ing.getCaloriesPer100g() == null) return 0;
        return grams / 100.0 * ing.getCaloriesPer100g().doubleValue();
    }

    private static BigDecimal pct(double part, double total) {
        if (total <= 0) return BigDecimal.ZERO;
        return BigDecimal.valueOf(part / total * 100.0).setScale(1, RoundingMode.HALF_UP);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String trimNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-6) return String.valueOf((long) Math.rint(v));
        return String.valueOf(round1(v));
    }
}
