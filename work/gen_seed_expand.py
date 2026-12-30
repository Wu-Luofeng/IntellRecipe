# -*- coding: utf-8 -*-
"""
生成「食材/菜谱大扩充」迁移 SQL：docker/mysql/init/zz_20261231_catalog_expand.sql

数据源（均已入库到 docker/mysql/init/seed_expand/）：
  - catalog_20261231.txt   331 个真实食材：名称|分类|千卡每100g|描述（前 45 个与库里 60001~60045 一一对应）
  - recipes_20261231.json  530 道真实菜品：name/cuisine/taste/time/difficulty/desc/steps/ings

产出内容：
  1. ingredient：新增食材 60046 起（seq_no 顺延）
  2. product / product_ingredient：一食材一 SKU，按克称重语义（price = 元/100g，stock 按克）
  3. recipe / recipe_ingredient：新增菜谱 id 从 101 起，热量按食材克数 × 千卡/100g 计算

幂等：可重复执行（新食材用 ON DUPLICATE KEY UPDATE，新菜谱先删后插，只作用于 101 以上区间）
用法：python work/gen_seed_expand.py
"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SEED_DIR = os.path.join(ROOT, "docker", "mysql", "init", "seed_expand")
OUT_SQL = os.path.join(ROOT, "docker", "mysql", "init", "zz_20261231_catalog_expand.sql")

# 库里已有的 45 个食材（60001~60045，顺序不能动）
EXISTING = [
    "鸡蛋", "西红柿", "土豆", "青椒", "大蒜", "生姜", "小葱", "五花肉", "牛腩", "鸡翅中",
    "虾仁", "北豆腐", "鲜香菇", "干木耳", "五常大米", "生抽", "老抽", "料酒", "蚝油", "花生油",
    "食用盐", "白砂糖", "花椒", "干辣椒", "八角", "桂皮", "香菜", "芹菜", "胡萝卜", "洋葱",
    "黄瓜", "茄子", "莲藕", "菠菜", "大白菜", "金针菇", "绿豆芽", "小米辣", "郫县豆瓣酱", "火锅底料",
    "挂面", "速冻水饺", "培根", "黄油", "淡奶油",
]

# 分类 → 最低起购克数（与 zz_20261231_market_by_gram.sql 的语义一致）
MIN_GRAMS_BY_CAT = {
    "肉类": 200, "水产": 200, "主食": 200,
    "干货": 20, "调味": 20, "腌菜": 20,
    "蔬菜": 100, "水果": 100, "菌菇": 100, "豆制品": 100, "蛋奶": 100,
}

RECIPE_START_ID = 101


def esc(s):
    return str(s).replace("\\", "\\\\").replace("'", "''")


def load_catalog():
    rows = []
    with open(os.path.join(SEED_DIR, "catalog_20261231.txt"), encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            name, cat, kcal, desc = line.split("|")
            rows.append({"name": name, "cat": cat, "kcal": float(kcal), "desc": desc})
    return rows


def main():
    cat_rows = load_catalog()
    by_name = {r["name"]: r for r in cat_rows}
    # 校验前 45 个与库内已有食材完全一致
    assert [r["name"] for r in cat_rows[:45]] == EXISTING, "catalog 前 45 个顺序与库内已有食材不一致"
    new_ings = cat_rows[45:]
    ing_id = {}
    for i, n in enumerate(EXISTING):
        ing_id[n] = 60001 + i
    for i, r in enumerate(new_ings):
        r["id"] = 60046 + i
        r["seq"] = 46 + i
        ing_id[r["name"]] = r["id"]

    recipes = json.load(open(os.path.join(SEED_DIR, "recipes_20261231.json"), encoding="utf-8"))

    out = []
    out.append("""-- =============================================================================
-- 2026-12-31  食材 / 菜谱数据大扩充（真实菜品与食材）
--
--   - ingredient：新增 286 个真实食材（60046 起，共 331 个），带 kcal 数值与描述
--   - product：一食材一 SKU（69046 起），按克称重：price=元/100g、stock 按克、
--              min_grams 按品类（肉/水产/主食 200g，干货/调味 20g，蔬果蛋豆 100g）、step_grams=10
--   - recipe：新增 530 道真实菜品（id 101 起，全库共 554 道），热量按食材克数计算
--
-- 幂等，可重复执行；由 work/gen_seed_expand.py 生成，数据源在 docker/mysql/init/seed_expand/
-- =============================================================================

USE intell_recipe;
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- 1. 新增食材
-- ---------------------------------------------------------------------------
INSERT INTO `ingredient`
  (`id`, `name`, `image`, `description`, `nutrition_value`, `calories_per100g`, `seq_no`, `deleted`)
VALUES""")
    vals = []
    for r in new_ings:
        img = "https://picsum.photos/seed/ing%d/200/200" % r["id"]
        kcal = ("%g" % r["kcal"])
        vals.append("(%d, '%s', '%s', '%s', '%s千卡/100g', %s, %d, 0)" % (
            r["id"], esc(r["name"]), img, esc(r["desc"]), kcal, kcal, r["seq"]))
    out.append(",\n".join(vals) + "\nON DUPLICATE KEY UPDATE\n"
               "  `image` = VALUES(`image`), `description` = VALUES(`description`),\n"
               "  `nutrition_value` = VALUES(`nutrition_value`), `calories_per100g` = VALUES(`calories_per100g`),\n"
               "  `seq_no` = VALUES(`seq_no`), `deleted` = 0;\n")

    # 2. 商品（一食材一 SKU）
    out.append("""-- ---------------------------------------------------------------------------
-- 2. 新增食材对应的按克商品（一食材一 SKU，id = 69000 + id % 60000）
--    价格：元/100g，按热量线性映射 1.5 ~ 19.9 元（高热量肉蛋更贵，蔬果调料便宜）
-- ---------------------------------------------------------------------------
DELETE FROM `product_ingredient` WHERE `product_id` BETWEEN 69046 AND 69331;
DELETE FROM `product` WHERE `id` BETWEEN 69046 AND 69331;

INSERT INTO `product`
  (`id`, `merchant_id`, `ingredient_id`, `name`, `price`, `image`, `description`,
   `weight`, `unit`, `min_grams`, `step_grams`, `status`, `stock`, `lock_stock`, `deleted`)
VALUES""")
    pvals = []
    pi_vals = []
    for r in new_ings:
        pid = 69000 + r["id"] % 60000
        price = round(max(1.5, min(0.03 * r["kcal"] + 1.5, 19.9)), 1)
        min_g = MIN_GRAMS_BY_CAT.get(r["cat"], 100)
        cat = by_name[r["name"]]["cat"]
        pname = "%s · 鲜切称重" % r["name"]
        pdesc = "平台自营 · ¥%.1f/100g · 最低起购 %dg · 现称现切，按克计价" % (price, min_g)
        img = "https://picsum.photos/seed/ing%d/200/200" % r["id"]
        pvals.append("(%d, 1, %d, '%s', %.1f, '%s', '%s', 100.00, 'g', %d, 10, 1, 99900, 0, 0)" % (
            pid, r["id"], esc(pname), price, img, esc(pdesc), min_g))
        pi_vals.append("(%d, %d, 0)" % (pid, r["id"]))
    out.append(",\n".join(pvals) + ";\n")
    out.append("-- 商品 ↔ 食材 1:1\nINSERT INTO `product_ingredient` (`product_id`, `ingredient_id`, `deleted`) VALUES\n"
               + ",\n".join(pi_vals) + ";\n")

    # 3. 菜谱
    out.append("""-- ---------------------------------------------------------------------------
-- 3. 新增菜谱（id 从 101 起，共 530 道；先删旧区间保证幂等）
-- ---------------------------------------------------------------------------
DELETE FROM `recipe_ingredient` WHERE `recipe_id` BETWEEN 101 AND 700;
DELETE FROM `recipe` WHERE `id` BETWEEN 101 AND 700;

INSERT INTO `recipe`
  (`id`, `name`, `description`, `cuisine_type`, `taste_profile`, `cooking_time`, `difficulty`,
   `calories`, `protein`, `fat`, `carbs`, `image`, `steps`, `status`)
VALUES""")
    rvals = []
    ri_vals = []
    total_cal = 0
    for i, d in enumerate(recipes):
        rid = RECIPE_START_ID + i
        cal = 0.0
        for n, g in d["ings"]:
            cal += float(g) * by_name[n]["kcal"] / 100.0
        cal = int(round(cal))
        total_cal += cal
        img = "https://picsum.photos/seed/recipe%d/400/300" % rid
        steps = json.dumps(d["steps"], ensure_ascii=False)
        rvals.append("(%d, '%s', '%s', '%s', '%s', %d, %d, %d, 0, 0, 0, '%s', '%s', 1)" % (
            rid, esc(d["name"]), esc(d["desc"]), esc(d["cuisine"]), esc(d["taste"]),
            int(d["time"]), int(d["difficulty"]), cal, img, esc(steps)))
        for n, g in d["ings"]:
            ri_vals.append("(%d, %d, %s, '克')" % (rid, ing_id[n], ("%g" % float(g))))
    out.append(",\n".join(rvals) + ";\n")
    out.append("INSERT INTO `recipe_ingredient` (`recipe_id`, `ingredient_id`, `amount`, `unit`) VALUES\n"
               + ",\n".join(ri_vals) + ";\n")
    out.append("SELECT 'zz_20261231_catalog_expand.sql done' AS result;\n"
               "SELECT COUNT(*) AS ingredient_cnt FROM `ingredient` WHERE `deleted` = 0;\n"
               "SELECT COUNT(*) AS recipe_cnt FROM `recipe` WHERE `deleted` = 0 AND `status` = 1;\n"
               "SELECT COUNT(*) AS product_cnt FROM `product` WHERE `deleted` = 0;\n")

    with open(OUT_SQL, "w", encoding="utf-8") as f:
        f.write("\n".join(out))
    print("wrote %s" % OUT_SQL)
    print("new ingredients=%d, recipes=%d, avg kcal=%.0f, max kcal=%d" % (
        len(new_ings), len(recipes), total_cal / len(recipes),
        max(int(d["cal"]) for d in recipes)))


if __name__ == "__main__":
    main()
