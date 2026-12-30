package com.springboot.intellrecipe.recipe.mealplan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 确定性食谱合成器（不依赖 LLM，作为 AI 不可用/超时/输出不合法时的兜底，也可单独工作）。
 *
 * <p>核心思想：<b>热量守恒 + 主料微调 + 加配少量辅料 + 同一食材可拆分到多道菜</b>
 * <pre>
 *   记录：五花肉 200g(790kcal) + 北豆腐 200g(162kcal) + 绿豆芽 150g(27kcal)  → 目标 979 kcal
 *   拆分：五花肉 120g + 豆腐 200g ｜ 五花肉 80g + 豆芽 150g
 *   加配：每道菜从蔬菜/豆制品里选 1 种辅料，辅料热量 ≤ 本菜目标热量的 10%
 *   配平：f = (本菜目标热量 - 辅料/调料热量) / 本菜目标热量，主料克数 = 记录克数 × f（f ≥ 0.75）
 *         → 方案总热量 ≈ 记录总热量（误差 < 2%），猪肉用量约少 10%，多了一点豆腐/青椒
 * </pre>
 * 同样的输入 + 同样的 attempt 一定得到同样结果（可测试、可复现；换菜靠递增 attempt 轮换做法/辅料）。
 */
public final class MealComposer {

    private MealComposer() {
    }

    /** 调味料：不算"菜的主料"，可少量加入（随菜谱大扩充同步覆盖全部调味/腌菜类） */
    public static final Set<String> SEASONING = new HashSet<String>(Arrays.asList(
            "大蒜", "生姜", "生抽", "老抽", "料酒", "蚝油", "花生油", "食用盐", "白砂糖", "花椒", "干辣椒", "八角", "桂皮", "小米辣", "郫县豆瓣酱",
            "火锅底料", "酸菜", "泡椒", "榨菜", "梅干菜", "菜籽油", "玉米油", "橄榄油", "香油", "辣椒油", "花椒油", "米醋", "陈醋", "香醋", "白醋",
            "冰糖", "红糖", "蜂蜜", "番茄酱", "甜面酱", "黄豆酱", "辣椒酱", "剁椒", "豆豉", "腐乳", "芝麻酱", "花生酱", "沙拉酱", "咖喱块", "咖喱粉",
            "孜然粉", "五香粉", "十三香", "白胡椒粉", "黑胡椒碎", "辣椒粉", "淀粉", "小苏打", "干酵母", "鸡精", "味精", "蒸鱼豉油", "鱼露", "叉烧酱",
            "排骨酱", "海鲜酱", "照烧酱", "烧烤酱", "寿司醋", "米酒", "花雕酒", "味醂", "豆沙", "椰浆", "香叶", "草果", "肉蔻", "小茴香", "白芷",
            "罗勒", "迷迭香", "黄油", "淡奶油", "小葱", "香菜"));

    /** 主食 */
    public static final Set<String> STAPLE = new HashSet<String>(Arrays.asList(
            "五常大米", "挂面", "速冻水饺", "糯米", "小米", "糙米", "黑米", "燕麦", "荞麦", "藜麦", "玉米面", "面粉", "高筋面粉", "低筋面粉", "糯米粉",
            "米粉", "河粉", "粉丝", "粉条", "方便面", "意大利面", "通心粉", "馄饨皮", "饺子皮", "春卷皮", "吐司", "馒头", "花卷", "法棍", "年糕",
            "汤圆", "油条"));

    /** 肉蛋豆（"硬菜"主料，优先作为拆分对象） */
    public static final Set<String> MEAT = new HashSet<String>(Arrays.asList(
            "五花肉", "牛腩", "鸡翅中", "虾仁", "培根", "猪里脊", "猪梅花肉", "猪排骨", "猪蹄", "猪肝", "猪大肠", "猪肚", "猪心", "猪肘", "猪前腿肉",
            "猪后腿肉", "腊肉", "火腿", "香肠", "腊肠", "叉烧", "牛里脊", "牛腱子", "西冷牛排", "肥牛", "牛肉末", "牛百叶", "牛肚", "牛蹄筋", "羊肉",
            "羊排", "羊肉卷", "鸡胸肉", "鸡腿", "鸡爪", "鸡胗", "乌鸡", "鸭肉", "鸭血", "午餐肉", "兔肉", "驴肉", "鸽子肉", "鲈鱼", "草鱼", "鲫鱼",
            "鲤鱼", "带鱼", "黄花鱼", "鲳鱼", "黑鱼", "武昌鱼", "鳕鱼", "三文鱼", "金枪鱼", "巴沙鱼", "龙利鱼", "鳗鱼", "鱿鱼", "墨鱼", "八爪鱼",
            "蛤蜊", "扇贝", "生蚝", "青口贝", "蛏子", "鲍鱼", "海参", "海带", "裙带菜", "螃蟹", "基围虾", "小龙虾", "鱼丸", "蟹棒"));

    public static final Set<String> PROTEIN = new HashSet<String>(Arrays.asList(
            "鸡蛋", "五花肉", "牛腩", "鸡翅中", "虾仁", "北豆腐", "培根", "猪里脊", "猪梅花肉", "猪排骨", "猪蹄", "猪肝", "猪大肠",
            "猪肚", "猪心", "猪肘", "猪前腿肉", "猪后腿肉", "腊肉", "火腿", "香肠", "腊肠", "叉烧", "牛里脊", "牛腱子", "西冷牛排", "肥牛", "牛肉末",
            "牛百叶", "牛肚", "牛蹄筋", "羊肉", "羊排", "羊肉卷", "鸡胸肉", "鸡腿", "鸡爪", "鸡胗", "乌鸡", "鸭肉", "鸭血", "午餐肉", "兔肉",
            "驴肉", "鸽子肉", "鲈鱼", "草鱼", "鲫鱼", "鲤鱼", "带鱼", "黄花鱼", "鲳鱼", "黑鱼", "武昌鱼", "鳕鱼", "三文鱼", "金枪鱼", "巴沙鱼",
            "龙利鱼", "鳗鱼", "鱿鱼", "墨鱼", "八爪鱼", "蛤蜊", "扇贝", "生蚝", "青口贝", "蛏子", "鲍鱼", "海参", "海带", "裙带菜", "螃蟹",
            "基围虾", "小龙虾", "鱼丸", "蟹棒", "嫩豆腐", "内酯豆腐", "豆腐干", "千张", "豆皮", "素鸡", "纳豆", "鸭蛋", "咸鸭蛋", "皮蛋", "鹌鹑蛋",
            "鹅蛋"));

    /** 可作为"加配辅料"的低热量食材（蔬菜/菌菇/豆制品） */
    public static final Set<String> AUX_VEG = new HashSet<String>(Arrays.asList(
            "西红柿", "土豆", "青椒", "小葱", "北豆腐", "鲜香菇", "香菜", "芹菜", "胡萝卜", "洋葱", "黄瓜", "茄子", "莲藕", "菠菜", "大白菜",
            "金针菇", "绿豆芽", "冬瓜", "南瓜", "丝瓜", "苦瓜", "西葫芦", "山药", "芋头", "红薯", "紫薯", "甜玉米", "豌豆", "四季豆", "豇豆",
            "荷兰豆", "毛豆", "蚕豆", "芦笋", "西兰花", "菜花", "紫甘蓝", "卷心菜", "娃娃菜", "油菜", "生菜", "油麦菜", "空心菜", "苋菜", "茼蒿",
            "韭菜", "韭黄", "蒜苔", "蒜苗", "黄豆芽", "甜椒", "彩椒", "线椒", "杭椒", "青蒜", "竹笋", "莴笋", "茭白", "荸荠", "木耳菜", "芥兰",
            "芥菜", "红菜苔", "香椿", "折耳根", "嫩豆腐", "内酯豆腐", "豆腐干", "千张", "豆皮", "素鸡", "纳豆", "平菇", "杏鲍菇", "蟹味菇", "白玉菇",
            "口蘑", "草菇", "茶树菇", "猴头菇", "松茸", "牛肝菌", "鸡腿菇", "干木耳"));

    public static class Ing {
        public long id;
        public String name;
        public double kcalPer100g;
        /** 记录克数（作为记录食材时有效） */
        public double grams;

        public Ing() {
        }

        public Ing(long id, String name, double kcalPer100g, double grams) {
            this.id = id;
            this.name = name;
            this.kcalPer100g = kcalPer100g;
            this.grams = grams;
        }
    }

    public static class Pref {
        public List<String> cuisines = new ArrayList<String>();
        public List<String> tastes = new ArrayList<String>();
        public List<String> avoid = new ArrayList<String>();
        public String healthGoal;

        public boolean spicy() {
            for (String t : tastes) {
                if (t.contains("辣") || t.contains("麻")) return true;
            }
            for (String c : cuisines) {
                if (c.contains("川") || c.contains("湘")) return true;
            }
            return false;
        }

        public boolean light() {
            if (spicy()) return false;
            for (String t : tastes) {
                if (t.contains("清淡") || t.contains("少油")) return true;
            }
            if (healthGoal != null && (healthGoal.contains("减脂") || healthGoal.contains("减肥")
                    || healthGoal.contains("控糖"))) {
                return true;
            }
            for (String c : cuisines) {
                if (c.contains("粤")) return true;
            }
            return false;
        }

        public boolean avoids(String name) {
            for (String a : avoid) {
                if (a != null && a.equals(name)) return true;
            }
            return false;
        }

        public String tasteLabel() {
            StringBuilder sb = new StringBuilder();
            for (String t : tastes) {
                if (t != null && !t.startsWith("!") && !t.trim().isEmpty()) {
                    if (sb.length() > 0) sb.append(",");
                    sb.append(t.trim());
                }
            }
            return sb.length() == 0 ? (light() ? "清淡" : "家常") : sb.toString();
        }

        public String cuisineLabel() {
            for (String c : cuisines) {
                if (c != null && !c.startsWith("!") && !c.trim().isEmpty()) return c.trim();
            }
            return "家常菜";
        }
    }

    public static class DishItem {
        public Ing ing;
        public double grams;
        /** main=记录里的主料；aux=额外加的辅料；seasoning=调味料 */
        public String role;

        public DishItem() {
        }

        public DishItem(Ing ing, double grams, String role) {
            this.ing = ing;
            this.grams = grams;
            this.role = role;
        }

        public double calories() {
            return ing.kcalPer100g * grams / 100.0;
        }
    }

    public static class Dish {
        public Long recipeId;
        public String name;
        public String description;
        public String cuisineType;
        public String tasteProfile;
        public String source;
        public List<DishItem> items = new ArrayList<DishItem>();
        public List<String> steps = new ArrayList<String>();

        public double calories() {
            double c = 0;
            for (DishItem it : items) c += it.calories();
            return c;
        }
    }

    public static class LibraryDish {
        public long id;
        public String name;
        public String description;
        public String cuisineType;
        public String tasteProfile;
        public List<String> steps = new ArrayList<String>();
        /** 菜谱的非调味料食材 id 集合 */
        public Set<Long> mainIngIds = new HashSet<Long>();
    }

    public static class Options {
        public Set<String> excludeNames = new HashSet<String>();
        public List<LibraryDish> library = new ArrayList<LibraryDish>();
        /** 菜品 id → 向量相似度（口味偏好召回结果），用于同分时偏向用户喜欢的菜 */
        public Map<Long, Double> recipeScores = new HashMap<Long, Double>();
        /** 最多生成几道菜（换菜时只剩一道要重算，传 1） */
        public Integer maxDishes;
    }

    // ------------------------------------------------------------------ 入口

    /**
     * 合成一餐的菜品。
     *
     * @param records 本餐记录食材（含克数换算后的 kcalPer100g；重复食材已合并）
     * @param catalog 全量食材（用于挑选辅料/调料）
     * @param pref    用户偏好（忌口硬过滤；菜系/口味影响做法与命名）
     * @param opt     换菜排除名单 / 菜谱库 / 向量召回分
     * @return 1~2 道菜（记录 ≥3 种食材时 2 道；同一主料按克数拆分）
     */
    public static List<Dish> compose(List<Ing> records, List<Ing> catalog, Pref pref, Options opt) {
        if (records == null || records.isEmpty()) {
            return new ArrayList<Dish>();
        }
        if (pref == null) pref = new Pref();
        if (opt == null) opt = new Options();

        // 忌口硬过滤：记录里被忌口的食材直接剔除；辅料/调料也不允许出现
        List<Ing> safeRecords = new ArrayList<Ing>();
        for (Ing r : records) {
            if (!pref.avoids(r.name)) safeRecords.add(r);
        }
        if (safeRecords.isEmpty()) {
            return new ArrayList<Dish>();
        }

        int maxAttempts = 12;
        List<Dish> last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            List<Dish> dishes = composeOnce(safeRecords, catalog, pref, opt, attempt);
            last = dishes;
            boolean hitExcluded = false;
            for (Dish d : dishes) {
                if (opt.excludeNames != null && opt.excludeNames.contains(d.name)) {
                    hitExcluded = true;
                    break;
                }
            }
            if (!hitExcluded) {
                return dishes;
            }
        }
        return last == null ? new ArrayList<Dish>() : last;
    }

    // ------------------------------------------------------------------ 单次合成

    private static List<Dish> composeOnce(List<Ing> records, List<Ing> catalog, Pref pref, Options opt, int attempt) {
        int n = records.size();
        int dishCount = n <= 2 ? 1 : (n <= 5 ? 2 : 3);
        if (opt.maxDishes != null && opt.maxDishes > 0 && dishCount > opt.maxDishes) {
            dishCount = opt.maxDishes;
        }

        List<List<Object[]>> groups = new ArrayList<List<Object[]>>(); // 每个元素: List<{Ing, Double grams}>
        if (dishCount == 1) {
            groups.add(toGroup(records));
        } else {
            // 选拆分主料：优先"肉"，其次蛋/豆，其次热量最高的那个
            int splitterIdx = pickSplitter(records);
            Ing splitter = records.get(splitterIdx);
            double splitterGrams = splitter.grams;
            List<Ing> others = new ArrayList<Ing>();
            for (int i = 0; i < records.size(); i++) {
                if (i != splitterIdx) others.add(records.get(i));
            }
            // 拆分比例：2 道菜时在几组比例间轮换（换菜时会产生不同搭配）
            double[][] ratios;
            if (dishCount == 2) {
                ratios = new double[][]{
                        {0.60, 0.40}, {0.50, 0.50}, {0.70, 0.30}, {0.40, 0.60}, {0.55, 0.45}, {0.65, 0.35}};
            } else {
                ratios = new double[][]{
                        {0.50, 0.30, 0.20}, {0.40, 0.35, 0.25}, {0.34, 0.33, 0.33}, {0.45, 0.35, 0.20}};
            }
            double[] ratio = ratios[attempt % ratios.length];
            List<List<Ing>> ingGroups = new ArrayList<List<Ing>>();
            List<List<Double>> gramGroups = new ArrayList<List<Double>>();
            for (int d = 0; d < dishCount; d++) {
                ingGroups.add(new ArrayList<Ing>());
                gramGroups.add(new ArrayList<Double>());
                ingGroups.get(d).add(splitter);
                gramGroups.get(d).add(splitterGrams * ratio[d]);
            }
            // 其余食材按热量从高到低，分配给"当前食材少、热量低"的菜
            List<Ing> sortedOthers = new ArrayList<Ing>(others);
            Collections.sort(sortedOthers, new Comparator<Ing>() {
                @Override
                public int compare(Ing a, Ing b) {
                    return Double.compare(b.kcalPer100g, a.kcalPer100g);
                }
            });
            for (Ing o : sortedOthers) {
                int target = 0;
                double bestWeight = Double.MAX_VALUE;
                for (int d = 0; d < dishCount; d++) {
                    double w = gramGroups.get(d).size() * 1000.0 + groupCalories(ingGroups.get(d), gramGroups.get(d));
                    if (w < bestWeight) {
                        bestWeight = w;
                        target = d;
                    }
                }
                ingGroups.get(target).add(o);
                gramGroups.get(target).add(o.grams);
            }
            for (int d = 0; d < dishCount; d++) {
                List<Object[]> g = new ArrayList<Object[]>();
                for (int i = 0; i < ingGroups.get(d).size(); i++) {
                    g.add(new Object[]{ingGroups.get(d).get(i), gramGroups.get(d).get(i)});
                }
                groups.add(g);
            }
        }

        Set<String> usedAux = new HashSet<String>();
        List<Dish> dishes = new ArrayList<Dish>();
        for (int d = 0; d < groups.size(); d++) {
            Dish dish = buildDish(groups.get(d), catalog, pref, opt, attempt, d, usedAux, n);
            if (dish != null && !dish.items.isEmpty()) {
                dishes.add(dish);
                for (DishItem it : dish.items) {
                    if ("aux".equals(it.role)) usedAux.add(it.ing.name);
                }
            }
        }
        return dishes;
    }

    private static List<Object[]> toGroup(List<Ing> records) {
        List<Object[]> g = new ArrayList<Object[]>();
        for (Ing r : records) g.add(new Object[]{r, r.grams});
        return g;
    }

    private static double groupCalories(List<Ing> ings, List<Double> grams) {
        double c = 0;
        for (int i = 0; i < ings.size(); i++) c += ings.get(i).kcalPer100g * grams.get(i) / 100.0;
        return c;
    }

    private static int pickSplitter(List<Ing> records) {
        int best = 0;
        double bestScore = -1;
        for (int i = 0; i < records.size(); i++) {
            Ing ing = records.get(i);
            double score = ing.kcalPer100g;
            if (MEAT.contains(ing.name)) score += 1000;
            else if (PROTEIN.contains(ing.name) && !"鸡蛋".equals(ing.name)) score += 500;
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ 构建单道菜

    /**
     * @param group 本菜主料列表：[{Ing, grams}]
     */
    private static Dish buildDish(List<Object[]> group, List<Ing> catalog, Pref pref, Options opt,
                                  int attempt, int dishIndex, Set<String> usedAux, int recordKinds) {
        List<Ing> mains = new ArrayList<Ing>();
        List<Double> mainGrams = new ArrayList<Double>();
        for (Object[] gi : group) {
            mains.add((Ing) gi[0]);
            mainGrams.add((Double) gi[1]);
        }
        double targetCal = groupCalories(mains, mainGrams);
        if (targetCal <= 0) return null;

        boolean hasStaple = false;
        for (Ing m : mains) {
            if (STAPLE.contains(m.name)) hasStaple = true;
        }

        // 1. 选辅料（加配）：低热量蔬菜/豆制品，未在记录里、未忌口、未被其它菜用过
        Ing aux = pickAux(mains, catalog, pref, attempt, dishIndex, usedAux, hasStaple);
        double auxGrams = 0;
        double auxCal = 0;
        if (aux != null && targetCal >= 120) {
            double budget = Math.min(targetCal * 0.10, 110.0);
            double g = round5(budget / Math.max(aux.kcalPer100g, 1) * 100.0);
            if (g < 20) g = 20;
            if (g > 120) g = 120;
            // 辅料热量不能超过本菜目标热量的 12%
            if (aux.kcalPer100g * g / 100.0 > targetCal * 0.12) {
                g = round5(targetCal * 0.12 / Math.max(aux.kcalPer100g, 1) * 100.0);
            }
            if (g >= 20) {
                auxGrams = g;
                auxCal = aux.kcalPer100g * g / 100.0;
            }
        }
        if (aux != null && auxGrams <= 0) aux = null;

        // 2. 选调味料（按口味少量加，不改变"主料/辅料"结构）
        List<Ing> seasonings = pickSeasonings(catalog, pref, mains);
        double seasonCal = 0;
        for (Ing s : seasonings) seasonCal += s.kcalPer100g * 5 / 100.0; // 每种 5g

        // 3. 主料配平：f = (目标 - 辅料/调料热量) / 目标，限制在 [0.75, 1.0]
        double extraCal = auxCal + seasonCal;
        if (extraCal > targetCal * 0.25) {
            // 调料占比过高（极端小餐）：去掉辅料，只保留调料
            aux = null;
            auxGrams = 0;
            auxCal = 0;
            extraCal = seasonCal;
        }
        double f = (targetCal - extraCal) / targetCal;
        if (f > 1.0) f = 1.0;
        if (f < 0.75) f = 0.75;

        Dish dish = new Dish();
        for (int i = 0; i < mains.size(); i++) {
            double g = round1(mainGrams.get(i) * f);
            if (g <= 0.5) continue;
            dish.items.add(new DishItem(mains.get(i), g, "main"));
        }
        if (aux != null && auxGrams > 0) {
            dish.items.add(new DishItem(aux, auxGrams, "aux"));
        }
        for (Ing s : seasonings) {
            dish.items.add(new DishItem(s, 5.0, "seasoning"));
        }

        // 4. 命名 / 做法 / 菜系口味：优先复用菜谱库里食材吻合的菜，否则模板合成
        dish.cuisineType = pref.cuisineLabel();
        dish.tasteProfile = pref.tasteLabel();
        boolean fromLibrary = false;
        LibraryDish lib = matchLibrary(mains, aux, seasonings, opt, attempt);
        if (lib != null) {
            dish.recipeId = lib.id;
            dish.name = lib.name;
            dish.description = lib.description;
            dish.cuisineType = lib.cuisineType != null ? lib.cuisineType : dish.cuisineType;
            dish.tasteProfile = lib.tasteProfile != null ? lib.tasteProfile : dish.tasteProfile;
            dish.steps = new ArrayList<String>(lib.steps);
            dish.source = "菜谱库";
            fromLibrary = true;
        }
        if (!fromLibrary) {
            Style style = chooseStyle(mains, aux, pref, attempt);
            dish.name = buildName(mains, aux, style, pref);
            dish.description = buildDescription(mains, aux, style, pref, dish.calories());
            dish.steps = buildSteps(mains, aux, seasonings, style, pref);
            dish.source = "模板合成";
        }
        return dish;
    }

    private static final class Style {
        String method;     // 炒 / 烧 / 凉拌 / 清炒 ...
        String label;      // 用于步骤描述的动作
    }

    private static Style chooseStyle(List<Ing> mains, Ing aux, Pref pref, int attempt) {
        boolean hasStaple = false;
        boolean hasProtein = false;
        boolean hasTofu = false;
        boolean allVeg = true;
        for (Ing m : mains) {
            if (STAPLE.contains(m.name)) hasStaple = true;
            if (PROTEIN.contains(m.name)) {
                hasProtein = true;
                allVeg = false;
                if ("北豆腐".equals(m.name)) hasTofu = true;
            }
        }
        if (aux != null && PROTEIN.contains(aux.name)) {
            hasProtein = true;
            allVeg = false;
            if ("北豆腐".equals(aux.name)) hasTofu = true;
        }
        if (aux != null) allVeg = false;

        String[] pool;
        if (hasStaple) {
            pool = new String[]{"焖", "炒", "拌"};
        } else if (!hasProtein && allVeg) {
            pool = pref.light() ? new String[]{"凉拌", "清炒", "白灼"} : new String[]{"清炒", "凉拌", "蒜蓉"};
        } else if (hasTofu && hasProtein) {
            pool = pref.spicy() ? new String[]{"烧", "香辣烧", "家常烧"} : new String[]{"烧", "炖", "家常烧"};
        } else if (hasProtein) {
            pool = pref.spicy() ? new String[]{"炒", "香辣炒", "小炒"} : new String[]{"炒", "滑炒", "清炒"};
        } else {
            pool = new String[]{"炒", "烧", "炖"};
        }
        Style s = new Style();
        s.method = pool[Math.abs(attempt) % pool.length];
        if (s.method.contains("辣")) s.label = "加小米辣/豆瓣酱大火爆香";
        else if (s.method.contains("凉拌")) s.label = "焯水过凉后调味拌匀";
        else if (s.method.contains("白灼")) s.label = "水开下锅焯熟后淋汁";
        else if (s.method.contains("炒") || s.method.contains("烧") || s.method.contains("焖")) s.label = "热锅少油下锅翻炒";
        else s.label = "下锅烹制";
        return s;
    }

    private static Ing pickAux(List<Ing> mains, List<Ing> catalog, Pref pref, int attempt, int dishIndex,
                               Set<String> usedAux, boolean hasStaple) {
        if (catalog == null || catalog.isEmpty() || hasStaple) return null;
        Set<Long> mainIds = new HashSet<Long>();
        Set<String> mainNames = new HashSet<String>();
        for (Ing m : mains) {
            if (!SEASONING.contains(m.name)) {
                mainIds.add(m.id);
                mainNames.add(m.name);
            }
        }
        List<Ing> cands = new ArrayList<Ing>();
        for (Ing c : catalog) {
            if (mainIds.contains(c.id) || mainNames.contains(c.name)) continue;
            if (SEASONING.contains(c.name) || STAPLE.contains(c.name)) continue;
            if (!AUX_VEG.contains(c.name)) continue;
            if (pref.avoids(c.name)) continue;
            if (c.kcalPer100g > 150) continue;
            cands.add(c);
        }
        if (cands.isEmpty()) return null;
        // 口味打分：辣 → 青椒/豆腐/茄子/土豆/绿豆芽；清淡减脂 → 叶菜/瓜类；鲜 → 菌菇/豆芽/番茄
        List<Ing> scored = new ArrayList<Ing>(cands);
        final Map<Long, Integer> affinity = new HashMap<Long, Integer>();
        for (Ing c : cands) {
            int s = 1;
            if (pref.spicy() && Arrays.asList("青椒", "北豆腐", "茄子", "土豆", "绿豆芽", "洋葱").contains(c.name)) s += 3;
            if (pref.light() && Arrays.asList("黄瓜", "菠菜", "大白菜", "绿豆芽", "西红柿", "芹菜", "莲藕", "金针菇").contains(c.name)) s += 3;
            if (Arrays.asList("鲜香菇", "绿豆芽", "西红柿", "黄瓜").contains(c.name)) s += 1;
            if (usedAux.contains(c.name)) s -= 2;
            affinity.put(c.id, s);
        }
        Collections.sort(scored, new Comparator<Ing>() {
            @Override
            public int compare(Ing a, Ing b) {
                int c = Integer.compare(affinity.get(b.id), affinity.get(a.id));
                return c != 0 ? c : Long.compare(a.id, b.id);
            }
        });
        // 换菜轮换：只在亲和度靠前的 4 个里轮换，保证换出来的菜合理
        int top = Math.min(4, scored.size());
        int idx = Math.abs(attempt + dishIndex) % top;
        return scored.get(idx);
    }

    private static List<Ing> pickSeasonings(List<Ing> catalog, Pref pref, List<Ing> mains) {
        List<Ing> out = new ArrayList<Ing>();
        if (catalog == null) return out;
        Map<String, Ing> byName = new HashMap<String, Ing>();
        for (Ing c : catalog) byName.put(c.name, c);
        Set<String> mainNames = new HashSet<String>();
        boolean hasStaple = false;
        for (Ing m : mains) {
            mainNames.add(m.name);
            if (STAPLE.contains(m.name)) hasStaple = true;
        }
        String[] wanted;
        if (hasStaple) wanted = new String[]{"小葱", "生姜"};
        else if (pref.spicy()) wanted = new String[]{"大蒜", "小米辣"};
        else if (pref.light()) wanted = new String[]{"小葱", "生姜"};
        else wanted = new String[]{"大蒜", "小葱"};
        for (String w : wanted) {
            if (mainNames.contains(w) || pref.avoids(w)) continue;
            Ing ing = byName.get(w);
            if (ing != null) out.add(ing);
        }
        return out;
    }

    private static LibraryDish matchLibrary(List<Ing> mains, Ing aux, List<Ing> seasonings, Options opt, int attempt) {
        if (opt.library == null || opt.library.isEmpty()) return null;
        if (attempt > 0) return null; // 换菜时不再复用同一菜谱库菜，改用模板换花样
        Set<Long> available = new HashSet<Long>();
        Set<Long> mainIds = new HashSet<Long>();
        for (Ing m : mains) {
            if (!SEASONING.contains(m.name)) {
                available.add(m.id);
                mainIds.add(m.id);
            }
        }
        if (aux != null) available.add(aux.id);
        for (Ing s : seasonings) available.add(s.id);
        LibraryDish best = null;
        int bestOverlap = 0;
        double bestScore = -1;
        for (LibraryDish d : opt.library) {
            if (d.mainIngIds == null || d.mainIngIds.isEmpty()) continue;
            if (opt.excludeNames != null && opt.excludeNames.contains(d.name)) continue;
            if (prefAvoids(d, available)) continue;
            if (!available.containsAll(d.mainIngIds)) continue; // 菜谱所需食材必须都能提供
            int overlap = 0;
            for (Long id : d.mainIngIds) {
                if (mainIds.contains(id)) overlap++;
            }
            if (overlap == 0) continue;
            // 要求菜谱不要比我们的食材多太多（最多多 1 样辅料，且食材数不超过 6）
            if (d.mainIngIds.size() > mainIds.size() + 2) continue;
            double vecScore = opt.recipeScores == null ? 0 : (opt.recipeScores.containsKey(d.id) ? opt.recipeScores.get(d.id) : 0);
            double score = overlap * 10 + vecScore;
            if (overlap > bestOverlap || (overlap == bestOverlap && score > bestScore)) {
                best = d;
                bestOverlap = overlap;
                bestScore = score;
            }
        }
        return best;
    }

    private static boolean prefAvoids(LibraryDish d, Set<Long> available) {
        // 菜谱食材必须是 available 的子集（available 已排除忌口），此处无需额外判断
        return false;
    }

    private static String buildName(List<Ing> mains, Ing aux, Style style, Pref pref) {
        List<Ing> nonStaple = new ArrayList<Ing>();
        Ing staple = null;
        for (Ing m : mains) {
            if (SEASONING.contains(m.name)) continue;
            if (STAPLE.contains(m.name)) staple = m;
            else nonStaple.add(m);
        }
        if (staple != null) {
            boolean hasEgg = false;
            boolean hasTomato = false;
            List<String> extras = new ArrayList<String>();
            for (Ing m : mains) {
                if (m == staple || SEASONING.contains(m.name)) continue;
                if ("鸡蛋".equals(m.name)) hasEgg = true;
                if ("西红柿".equals(m.name)) hasTomato = true;
                extras.add(shortName(m.name));
            }
            if (staple.name.equals("五常大米")) {
                if (hasEgg) return extras.contains("番茄") ? "番茄蛋炒饭" : "蛋炒饭";
                if (!extras.isEmpty()) return String.join("", extras) + "焖饭";
                if (aux != null) return shortName(aux.name) + "焖饭";
                return "白米饭";
            }
            if (staple.name.equals("挂面")) {
                if (hasTomato && hasEgg) return "番茄鸡蛋面";
                if (!extras.isEmpty()) return String.join("", extras) + "汤面";
                if (aux != null) return shortName(aux.name) + "汤面";
                return "清汤挂面";
            }
            return "水煮水饺";
        }
        String method = style.method;
        if (nonStaple.isEmpty()) {
            return method + shortName(mains.get(0).name);
        }
        if (nonStaple.size() >= 2) {
            // 两道主料：如 猪肉炒豆芽 / 猪肉烧豆腐
            Ing a = nonStaple.get(0);
            Ing b = nonStaple.get(1);
            // 肉类放前面更像菜名（猪肉炒豆芽 而不是 豆芽炒猪肉）
            Ing meat = PROTEIN.contains(a.name) || MEAT.contains(a.name) ? a : (PROTEIN.contains(b.name) || MEAT.contains(b.name) ? b : a);
            Ing other = meat == a ? b : a;
            String verb = method.contains("凉拌") || method.contains("白灼") ? method.replace("白灼", "拌").replace("凉拌", "拌") : method;
            return shortName(meat.name) + verb + shortName(other.name);
        }
        Ing main = nonStaple.get(0);
        if (aux != null) {
            // 一道主料 + 辅料：青椒炒肉 / 番茄炒蛋
            String auxName = shortName(aux.name);
            String mainName = shortName(main.name);
            String verb = method.contains("凉拌") || method.contains("白灼") ? "拌" : method;
            if ("鸡蛋".equals(main.name) && "西红柿".equals(aux.name)) return "番茄炒蛋";
            if ("西红柿".equals(main.name) && "鸡蛋".equals(aux.name)) return "番茄炒蛋";
            if (PROTEIN.contains(main.name) || MEAT.contains(main.name)) {
                // 青椒炒肉 比 青椒炒猪肉 更顺口
                String meatWord = "五花肉".equals(main.name) ? "肉" : mainName;
                return auxName + verb + meatWord;
            }
            return auxName + verb + mainName;
        }
        return method + shortName(main.name);
    }

    private static String buildDescription(List<Ing> mains, Ing aux, Style style, Pref pref, double cal) {
        StringBuilder sb = new StringBuilder();
        List<String> names = new ArrayList<String>();
        for (Ing m : mains) if (!SEASONING.contains(m.name)) names.add(shortName(m.name));
        sb.append(String.join(" + ", names));
        if (aux != null) sb.append(" + ").append(shortName(aux.name));
        sb.append("，").append(style.method).append("做法");
        if (pref.light()) sb.append("，少油少盐");
        if (pref.spicy()) sb.append("，带一点辣味");
        sb.append("，约 ").append(Math.round(cal)).append(" kcal");
        return sb.toString();
    }

    private static List<String> buildSteps(List<Ing> mains, Ing aux, List<Ing> seasonings, Style style, Pref pref) {
        List<String> steps = new ArrayList<String>();
        StringBuilder mainDesc = new StringBuilder();
        for (Ing m : mains) {
            if (mainDesc.length() > 0) mainDesc.append("、");
            mainDesc.append(shortName(m.name));
        }
        steps.add(mainDesc + " 洗净切好备用（按配比表称重）");
        StringBuilder sea = new StringBuilder();
        for (Ing s : seasonings) {
            if (sea.length() > 0) sea.append("、");
            sea.append(s.name);
        }
        if (sea.length() > 0) {
            steps.add("热锅少油，" + sea + "下锅爆香");
        }
        if (style.method.contains("凉拌") || style.method.contains("白灼") || style.method.contains("拌")) {
            steps.add(mainDesc + (aux != null ? "、" + shortName(aux.name) : "") + " 沸水焯熟，捞出过凉沥干");
            steps.add("加生抽、香醋" + (pref.spicy() ? "、小米辣" : "") + " 调味拌匀即可");
        } else if (style.method.contains("焖")) {
            steps.add(mainDesc + " 下锅翻炒均匀");
            if (aux != null) steps.add("加入" + shortName(aux.name) + "继续翻炒，加少量水没过食材");
            steps.add("盖盖小火焖 10~15 分钟，收汁调味出锅");
        } else if (style.method.contains("烧") || style.method.contains("炖")) {
            steps.add(mainDesc + " 下锅煸炒至表面微黄");
            if (aux != null) steps.add("加入" + shortName(aux.name) + "翻炒，加生抽和少量水");
            steps.add("小火" + (style.method.contains("炖") ? "炖 10 分钟" : "焖烧 5 分钟") + "至入味，收汁出锅");
        } else {
            steps.add(mainDesc + " 下锅" + (PROTEIN.contains(mains.get(0).name) ? "翻炒至变色断生" : "大火快炒至断生"));
            if (aux != null) steps.add("加入" + shortName(aux.name) + "继续翻炒 1~2 分钟");
            steps.add("加盐/生抽调味，翻匀出锅");
        }
        return steps;
    }

    /** 菜名用简称：让"猪肉炒豆芽"这种叫法自然 */
    public static String shortName(String name) {
        if (name == null) return "";
        switch (name) {
            case "五花肉": return "猪肉";
            case "北豆腐": return "豆腐";
            case "西红柿": return "番茄";
            case "鲜香菇": return "香菇";
            case "绿豆芽": return "豆芽";
            case "鸡翅中": return "鸡翅";
            case "五常大米": return "米饭";
            case "速冻水饺": return "水饺";
            case "大白菜": return "白菜";
            case "干木耳": return "木耳";
            case "郫县豆瓣酱": return "豆瓣酱";
            case "花生油": return "食用油";
            default: return name;
        }
    }

    // ------------------------------------------------------------------ 工具

    static double round1(double v) {
        return Math.round(v * 10d) / 10d;
    }

    static double round5(double v) {
        return Math.round(v / 5d) * 5d;
    }
}
