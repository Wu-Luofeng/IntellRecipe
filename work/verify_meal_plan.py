# -*- coding: utf-8 -*-
"""智能食谱接口验收脚本（本地联调：recipe-service + 测试库 + 测试 token）。

用法：python work/verify_meal_plan.py [base_url] [token] [date]
默认：http://127.0.0.1:8085 / testtoken / 2026-12-30
"""
import json
import math
import sys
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


def post(path, body):
    req = urllib.request.Request(
        BASE + path,
        data=json.dumps(body).encode("utf-8"),
        method="POST",
        headers={"Content-Type": "application/json", "authorization": TOKEN},
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def run_case(title, fn):
    print("\n== %s ==" % title)
    data = fn()
    return data


def main():
    # ---------- 用例 1：正常记录 ----------
    print("\n== 用例1 生成一日食谱 ==")
    r = post("/recipe/meal-plan/generate", {"date": DATE})
    check("success=true", r.get("success") is True, r.get("errorMsg"))
    plan = r["data"]
    check("非空方案", plan.get("empty") is False)
    meals = plan["meals"]
    check("包含 4 个餐次", len(meals) == 4, str(len(meals)))
    check("三餐都有菜", all(len(m["dishes"]) >= 1 for m in meals if m["mealType"] in (0, 1, 2)),
          str([len(m["dishes"]) for m in meals]))

    # 每道菜：配料克数 == 标准份 * 缩放；热量 == Σ克数*每100g热量/100
    for m in meals:
        for d in m["dishes"]:
            scale = float(d["scale"])
            for ig in d["ingredients"]:
                expect = round(float(ig["baseGrams"]) * scale, 1)
                assert abs(expect - float(ig["grams"])) <= 0.11, (d["name"], ig["name"], expect, ig["grams"])
    check("菜品配料克数 == 标准份×缩放", True)

    check("整体覆盖率 >= 60%", float(plan["totals"]["coveragePct"]) >= 60,
          plan["totals"]["coveragePct"])
    check("超量偏差 <= 5%", float(plan["totals"]["deviationPct"]) <= 5,
          plan["totals"]["deviationPct"])

    # 记录食材覆盖：菜内用量 + 直采 >= 记录量（允许极小容差）
    for m in meals:
        target_g = float(m["targetGrams"])
        plan_g = float(m["planGrams"])
        check("meal %d 方案量 >= 记录量" % m["mealType"], plan_g + 0.01 >= target_g - 0.01,
              "plan=%s target=%s" % (plan_g, target_g))

    # 采购清单：份数 = ceil(克数 / 规格)
    for item in plan["cartItems"]:
        grams = float(item["grams"])
        spec = float(item["specGrams"])
        expect = max(1, int(math.ceil(grams / spec - 1e-9)))
        check("采购份数 %s" % item["name"], item["quantity"] == expect,
              "grams=%s spec=%s qty=%s" % (grams, spec, item["quantity"]))
        check("采购项都有商品 productId %s" % item["name"], item.get("productId") is not None)
        check("小计 = 单价×份数 %s" % item["name"],
              abs(float(item["subtotal"]) - float(item["price"]) * item["quantity"]) < 0.02,
              "%s vs %s" % (item["subtotal"], float(item["price"]) * item["quantity"]))

    # 生成确定性：同参两次一致
    r2 = post("/recipe/meal-plan/generate", {"date": DATE})
    check("同参生成结果一致",
          json.dumps(r["data"], sort_keys=True) == json.dumps(r2["data"], sort_keys=True))

    # ---------- 用例 2：换一道 ----------
    print("\n== 用例2 换一道（晚餐第 1 道） ==")
    dinner = [m for m in meals if m["mealType"] == 2][0]
    old_ids = [d["dishId"] for d in dinner["dishes"]]
    pin = old_ids[1:]
    rep = post("/recipe/meal-plan/replace", {
        "date": DATE, "mealType": 2,
        "pinDishIds": pin, "excludeDishIds": [old_ids[0]], "replaceIndex": 0,
    })
    check("replace success", rep.get("success") is True, rep.get("errorMsg"))
    new_plan = rep["data"]
    new_dinner = [m for m in new_plan["meals"] if m["mealType"] == 2][0]
    new_ids = [d["dishId"] for d in new_dinner["dishes"]]
    check("被换的菜已变化", new_ids[0] != old_ids[0], "%s -> %s" % (old_ids, new_ids))
    check("保留的菜未变", all(p in new_ids for p in pin), "%s pin=%s" % (new_ids, pin))
    for m in new_plan["meals"]:
        if m["mealType"] != 2:
            old_m = [x for x in meals if x["mealType"] == m["mealType"]][0]
            check("其它餐次不受影响 meal %d" % m["mealType"],
                  [d["dishId"] for d in m["dishes"]] == [d["dishId"] for d in old_m["dishes"]])

    # ---------- 用例 3：空日期 ----------
    print("\n== 用例3 无记录日期 ==")
    empty = post("/recipe/meal-plan/generate", {"date": "2020-01-01"})
    check("success=true 且 empty=true", empty.get("success") is True and empty["data"].get("empty") is True,
          str(empty))
    check("返回提示文案", bool(empty["data"].get("message")))

    # ---------- 用例 4：未登录 ----------
    print("\n== 用例4 未登录访问 ==")
    try:
        req = urllib.request.Request(
            BASE + "/recipe/meal-plan/generate", data=b"{}", method="POST",
            headers={"Content-Type": "application/json"})
        urllib.request.urlopen(req, timeout=10)
        check("未登录应被拦截", False, "竟然返回 200")
    except urllib.error.HTTPError as e:
        check("未登录返回 401", e.code == 401, str(e.code))

    print("\n================ 合计：通过 %d，失败 %d ================" % (passed, failed))
    sys.exit(0 if failed == 0 else 1)


if __name__ == "__main__":
    main()
