# -*- coding: utf-8 -*-
"""智能食谱 v2 接口验收脚本（本地联调：recipe-service + 测试库 + 测试 token）。

覆盖：记录 → AI/模板配餐 → 换一道（保留其它菜）→ 按克采购清单（最低起购/步长/小计）
      → 口味偏好读写 + 向量库状态 + 空日期 + 未登录拦截。

用法：python work/verify_meal_plan.py [base_url] [token] [date]
默认：http://127.0.0.1:8085 / testtoken / 2026-12-30
"""
import json
import sys
import urllib.error
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8085"
TOKEN = sys.argv[2] if len(sys.argv) > 2 else "testtoken"
DATE = sys.argv[3] if len(sys.argv) > 3 else "2026-12-30"

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [PASS] %s" % name)
    else:
        failed += 1
        print("  [FAIL] %s %s" % (name, detail))


def call(method, path, body=None, token=TOKEN):
    data = None if body is None else json.dumps(body).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["authorization"] = token
    req = urllib.request.Request(BASE + path, data=data, method=method, headers=headers)
    with urllib.request.urlopen(req, timeout=120) as resp:
        return json.loads(resp.read().decode("utf-8"))


def meal_of(plan, meal_type):
    for m in plan["meals"]:
        if m["mealType"] == meal_type:
            return m
    return None


def check_plan_consistency(plan, label):
    """通用一致性：每道菜热量 = Σ 配料热量；餐热量 = Σ 菜热量；采购清单克数/小计正确。"""
    for m in plan["meals"]:
        if not m["dishes"]:
            continue
        dish_sum = 0.0
        for d in m["dishes"]:
            ing_sum = 0.0
            roles = set()
            for ig in d["ingredients"]:
                ing_sum += float(ig["calories"])
                roles.add(ig["role"])
            check("%s %s「%s」有主料" % (label, m["mealName"], d["name"]), "main" in roles, str(roles))
            check("%s「%s」热量 = Σ配料热量" % (label, d["name"]),
                  abs(ing_sum - float(d["calories"])) <= 1.5,
                  "dish=%s sum=%s" % (d["calories"], round(ing_sum, 1)))
            dish_sum += float(d["calories"])
        check("%s %s 餐热量 = Σ菜热量" % (label, m["mealName"]),
              abs(dish_sum - float(m["planCalories"])) <= 1.0,
              "meal=%s sum=%s" % (m["planCalories"], round(dish_sum, 1)))
        check("%s %s 热量偏差 ≤ 9%%" % (label, m["mealName"]),
              abs(float(m["calorieDiffPct"])) <= 9.0, str(m["calorieDiffPct"]))

    for item in plan["cartItems"]:
        need = float(item["needGrams"])
        buy = int(float(item["buyGrams"]))
        min_g = int(item["minGrams"])
        step = int(item["stepGrams"])
        expect = max(int(-(-need // 1)), min_g)
        if step > 1:
            expect = ((expect + step - 1) // step) * step
        check("%s 采购克数 %s（需 %sg → 买 %s g，起购 %s）" % (label, item["name"], need, buy, min_g),
              buy == expect, "expect=%s" % expect)
        check("%s 最低起购标记 %s" % (label, item["name"]), bool(item["minApplied"]) == (int(-(-need // 1)) < min_g))
        expect_amt = float(item["pricePer100g"]) * buy / 100.0
        check("%s 小计 %s" % (label, item["name"]),
              abs(float(item["subtotal"]) - expect_amt) <= 0.02,
              "%s vs %s" % (item["subtotal"], round(expect_amt, 2)))

    t = plan["totals"]
    if plan["cartItems"]:
        check("%s 采购总价 = Σ小计" % label,
              abs(float(t["cartTotalPrice"]) - sum(float(c["subtotal"]) for c in plan["cartItems"])) <= 0.1)
        check("%s 需买总克数 = Σ需买" % label,
              abs(float(t["needGramsTotal"]) - sum(float(c["needGrams"]) for c in plan["cartItems"])) <= 1.5)
        check("%s 实买总克数 = Σ实买" % label,
              abs(float(t["buyGramsTotal"]) - sum(float(c["buyGrams"]) for c in plan["cartItems"])) <= 1.5)
        check("%s 实买 ≥ 需买" % label, float(t["buyGramsTotal"]) >= float(t["needGramsTotal"]) - 0.1)
    check("%s 总热量偏差 ≤ 9%%" % label, abs(float(t["calorieDiffPct"])) <= 9.0, str(t["calorieDiffPct"]))


def main():
    # ---------- 用例 1：模板合成（确定性） ----------
    print("\n== 用例1 模板合成配餐（useAi=false） ==")
    r = call("POST", "/recipe/meal-plan/generate", {"date": DATE, "useAi": False})
    check("success=true", r.get("success") is True, r.get("errorMsg"))
    plan = r["data"]
    check("非空方案", plan.get("empty") is False)
    check("vectorBackend 有值", plan.get("vectorBackend") in ("qdrant", "memory-fallback"),
          str(plan.get("vectorBackend")))
    meals = plan["meals"]
    check("含早/午/晚三餐", all(meal_of(plan, t) is not None for t in (0, 1, 2)),
          str([m["mealType"] for m in meals]))
    check("三餐都有菜", all(len(meal_of(plan, t)["dishes"]) >= 1 for t in (0, 1, 2)))
    check("每道菜来源合法",
          all(d["source"] in ("模板合成", "菜谱库") for m in meals for d in m["dishes"]))
    check_plan_consistency(plan, "模板")

    # 确定性：同参两次完全一致
    r2 = call("POST", "/recipe/meal-plan/generate", {"date": DATE, "useAi": False})
    check("同参两次结果一致",
          json.dumps(r["data"], sort_keys=True) == json.dumps(r2["data"], sort_keys=True))

    # 记录分解：同一种食材可拆到多道菜
    split_found = False
    for m in meals:
        for u in m.get("recordUsage") or []:
            cnt = sum(1 for d in m["dishes"] for ig in d["ingredients"]
                      if ig["ingredientId"] == u["ingredientId"] and ig["role"] == "main")
            if cnt > 1 and float(u["pct"]) > 50:
                split_found = True
    print("  [INFO] 记录食材拆分到多道菜：%s" % ("是" if split_found else "本次未触发"))

    # ---------- 用例 2：换一道（保留其它菜） ----------
    print("\n== 用例2 换一道（晚餐第 1 道，保留另一道） ==")
    dinner = meal_of(plan, 2)
    old0, old1 = dinner["dishes"][0], dinner["dishes"][1]
    keep = [{
        "name": old1["name"], "recipeId": old1.get("dishId"),
        "description": old1.get("description"), "cuisineType": old1.get("cuisineType"),
        "tasteProfile": old1.get("tasteProfile"), "source": old1.get("source"),
        "steps": old1.get("steps") or [],
        "items": [{"ingredientId": ig["ingredientId"], "name": ig["name"],
                   "grams": float(ig["grams"]), "role": ig["role"]} for ig in old1["ingredients"]],
    }]
    rep = call("POST", "/recipe/meal-plan/replace", {
        "date": DATE, "mealType": 2, "useAi": False,
        "excludeDishNames": [old0["name"]], "keepDishNames": [old1["name"]], "keepDishes": keep,
    })
    check("replace success", rep.get("success") is True, rep.get("errorMsg"))
    new_plan = rep["data"]
    new_dinner = meal_of(new_plan, 2)
    new_names = [d["name"] for d in new_dinner["dishes"]]
    check("被换的菜已变化", old0["name"] not in new_names, "%s -> %s" % (old0["name"], new_names))
    kept = [d for d in new_dinner["dishes"] if d["name"] == old1["name"]]
    check("保留的菜仍在且克数不变", len(kept) == 1 and
          [(ig["ingredientId"], ig["grams"]) for ig in kept[0]["ingredients"]] ==
          [(ig["ingredientId"], ig["grams"]) for ig in old1["ingredients"]],
          str(new_names))
    check("晚餐热量偏差 ≤ 9%", abs(float(new_dinner["calorieDiffPct"])) <= 9.0,
          str(new_dinner["calorieDiffPct"]))
    for t in (0, 1):
        old_m, new_m = meal_of(plan, t), meal_of(new_plan, t)
        check("其它餐次不受影响 meal %d" % t,
              [d["name"] for d in old_m["dishes"]] == [d["name"] for d in new_m["dishes"]],
              "%s vs %s" % ([d["name"] for d in old_m["dishes"]], [d["name"] for d in new_m["dishes"]]))
    check_plan_consistency(new_plan, "换菜后")

    # ---------- 用例 3：默认（AI 配餐，失败自动回退模板） ----------
    print("\n== 用例3 默认配餐（启用 DeepSeek 时走 AI，失败回退模板） ==")
    ra = call("POST", "/recipe/meal-plan/generate", {"date": DATE})
    check("success=true", ra.get("success") is True, ra.get("errorMsg"))
    pa = ra["data"]
    check("aiEngine 合法", pa.get("aiEngine") in ("deepseek", "template"), str(pa.get("aiEngine")))
    check("有方案", pa.get("empty") is False)
    check("每道菜来源合法",
          all(d["source"] in ("AI 定制", "模板合成", "菜谱库") for m in pa["meals"] for d in m["dishes"]))
    check_plan_consistency(pa, "AI/默认")
    ai_meals = [m["mealName"] for m in pa["meals"] if m["source"] == "AI 定制"]
    print("  [INFO] AI 定制餐次：%s（aiEngine=%s, vector=%s）" % (
        ",".join(ai_meals) if ai_meals else "无（已回退模板）", pa["aiEngine"], pa["vectorBackend"]))

    # ---------- 用例 4：口味偏好 + 向量库 ----------
    print("\n== 用例4 口味偏好读写 & 向量库状态 ==")
    pref = call("GET", "/recipe/preference")["data"]
    check("偏好接口可读", "cuisinePreference" in pref and "preferenceText" in pref, str(pref)[:80])
    st = call("GET", "/recipe/vector/status")["data"]
    check("向量库 enabled", st.get("enabled") is True, str(st))
    check("菜品画像已索引", int(st.get("points", {}).get("dish_profile", 0)) > 0, str(st.get("points")))
    check("偏好记忆已索引", int(st.get("points", {}).get("preference_memory", 0)) > 0, str(st.get("points")))
    rec = call("GET", "/recipe/vector/recommend?text=%E8%BE%A3%20%E5%B7%9D%E8%8F%9C&limit=3")["data"]
    check("向量召回返回菜品", isinstance(rec, list) and len(rec) > 0, str(rec)[:80])

    # ---------- 用例 5：空日期 ----------
    print("\n== 用例5 无记录日期 ==")
    empty = call("POST", "/recipe/meal-plan/generate", {"date": "2020-01-01"})
    check("success=true 且 empty=true", empty.get("success") is True and empty["data"].get("empty") is True)
    check("返回提示文案", bool(empty["data"].get("message")))

    # ---------- 用例 6：未登录 ----------
    print("\n== 用例6 未登录访问 ==")
    try:
        call("POST", "/recipe/meal-plan/generate", {"date": DATE}, token=None)
        check("未登录应被拦截", False, "竟然返回 200")
    except urllib.error.HTTPError as e:
        check("未登录返回 401", e.code == 401, str(e.code))

    print("\n================ 合计：通过 %d，失败 %d ================" % (passed, failed))
    sys.exit(0 if failed == 0 else 1)


if __name__ == "__main__":
    main()
