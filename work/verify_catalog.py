# -*- coding: utf-8 -*-
"""
食材 / 菜谱大扩充验收脚本。

用法：
  python work/verify_catalog.py                 # 只校验数据源（JSON/目录文件）
  python work/verify_catalog.py http://127.0.0.1:8085   # 额外校验接口（recipe-service 直连）

校验项：
  1) 331 个食材名称唯一，热量/分类字段合法；530 道新增菜谱菜名唯一、食材全部在食材表内、热量一致
  2) /recipe/browse/list：总数 554、按菜名搜、按食材名搜（命中 matchedIngredients）、按菜系/口味/食材ID筛
  3) /recipe/browse/{id}：配料热量 = 克数 × kcal/100g，步骤非空，同菜系推荐非空
  4) 食材详情关联菜品：ingredientId=60012（北豆腐）能查回 20+ 道菜
"""
import json
import os
import sys
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SEED = os.path.join(ROOT, "docker", "mysql", "init", "seed_expand")

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
    else:
        failed += 1
        print("FAIL:", name, detail)


def load():
    rows = []
    with open(os.path.join(SEED, "catalog_20261231.txt"), encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#"):
                n, c, k, d = line.split("|")
                rows.append({"name": n, "cat": c, "kcal": float(k), "desc": d})
    recipes = json.load(open(os.path.join(SEED, "recipes_20261231.json"), encoding="utf-8"))
    return rows, recipes


def verify_data():
    cat, recipes = load()
    names = [r["name"] for r in cat]
    check("食材总数=331", len(cat) == 331, str(len(cat)))
    check("食材名称唯一", len(names) == len(set(names)))
    check("食材热量非负", all(0 <= r["kcal"] <= 950 for r in cat))
    check("食材描述非空", all(r["desc"].strip() for r in cat))
    by = {r["name"]: r for r in cat}
    rnames = [d["name"] for d in recipes]
    check("新增菜谱数=530", len(recipes) == 530, str(len(recipes)))
    check("菜名唯一", len(rnames) == len(set(rnames)))
    bad = [(d["name"], n) for d in recipes for n, g in d["ings"] if n not in by]
    check("菜谱食材全部命中主表", not bad, str(bad[:5]))
    check("每道菜 4~8 个食材", all(4 <= len(d["ings"]) <= 8 for d in recipes))
    check("每道菜 3~5 步", all(3 <= len(d["steps"]) <= 5 for d in recipes))
    check("菜系字段非空", all(d["cuisine"] for d in recipes))
    maxdiff = 0
    for d in recipes:
        cal = sum(g * by[n]["kcal"] / 100.0 for n, g in d["ings"])
        maxdiff = max(maxdiff, abs(cal - d["cal"]))
    check("热量与食材克数一致(±1)", maxdiff <= 1.0, "maxdiff=%.2f" % maxdiff)
    return cat, recipes


def http_get(base, path):
    with urllib.request.urlopen(base + path, timeout=15) as r:
        return json.loads(r.read().decode("utf-8"))


def verify_api(base):
    base = base.rstrip("/")
    d = http_get(base, "/recipe/browse/list?size=1")["data"]
    check("接口菜谱总数=554", d["total"] == 554, str(d["total"]))
    check("菜系筛选项非空", len(d.get("cuisines") or []) >= 10, str(len(d.get("cuisines") or [])))

    # 搜菜名
    d = http_get(base, "/recipe/browse/list?size=10&keyword=" + urllib.parse.quote("鱼香"))["data"]
    names = [x["name"] for x in d["list"]]
    check("菜名搜索：鱼香", any("鱼香肉丝" == x for x in names), str(names))
    # 搜成分名（食材名）→ 命中菜谱 + 命中的食材
    d = http_get(base, "/recipe/browse/list?size=10&keyword=" + urllib.parse.quote("豆腐"))["data"]
    check("食材名搜索：返回豆腐相关菜谱", d["total"] >= 20, str(d["total"]))
    mi = [m["name"] for m in d["matchedIngredients"]]
    check("食材名搜索：命中食材本身", "北豆腐" in mi and "嫩豆腐" in mi, str(mi))
    # 新食材可被搜索到
    d = http_get(base, "/recipe/browse/list?size=10&keyword=" + urllib.parse.quote("杏鲍菇"))["data"]
    check("新食材搜索：杏鲍菇", d["total"] >= 2 and "杏鲍菇" in [m["name"] for m in d["matchedIngredients"]])
    # 菜系 + 口味
    d = http_get(base, "/recipe/browse/list?size=5&cuisine=" + urllib.parse.quote("川菜"))["data"]
    check("菜系筛选：川菜", d["total"] >= 40, str(d["total"]))
    # 按食材 ID 查关联菜品（北豆腐 60012）
    d = http_get(base, "/recipe/browse/list?size=30&ingredientId=60012")["data"]
    check("按食材查关联菜品：北豆腐", d["total"] >= 20, str(d["total"]))
    # 分页
    d2 = http_get(base, "/recipe/browse/list?size=12&page=2")["data"]
    check("分页第2页有数据", len(d2["list"]) == 12 and d2["page"] == 2)
    # 详情
    rid = d["list"][0]["id"]
    det = http_get(base, "/recipe/browse/%d" % rid)["data"]
    check("详情：配料非空", len(det["ingredients"]) >= 4)
    check("详情：步骤非空", len(det["steps"]) >= 3)
    ok = True
    for it in det["ingredients"]:
        expect = round(float(it["amount"]) * float(it["caloriesPer100g"]) / 100.0)
        if abs(expect - int(it["calories"])) > 1:
            ok = False
    check("详情：配料热量折算正确", ok)
    check("详情：同菜系推荐非空", len(det.get("related") or []) >= 1)


if __name__ == "__main__":
    verify_data()
    if len(sys.argv) > 1:
        try:
            verify_api(sys.argv[1])
        except Exception as e:
            check("接口校验异常", False, repr(e))
    print("verify_catalog: %d passed, %d failed" % (passed, failed))
    sys.exit(1 if failed else 0)
