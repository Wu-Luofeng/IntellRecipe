"""智能食谱规划工具：把「今日饮食记录 → 三餐菜品 + 食材采购清单」交给 Java 侧算法完成。

LLM 只负责判断「用户想看今天的食谱」，具体配比计算不发散到模型里去算 ——
模型算克数容易幻觉，交给 Java 侧的确定性算法（MealPlanPlanner），
这里只做结果摘要返回给模型复述。
"""
from __future__ import annotations

from typing import Any, ClassVar

from app.core.api_client import ApiClient, field
from app.tools.base import Tool
from app.tools.base_ctx import ToolContext


class PlanMealsTool(Tool):
    name = "plan_daily_meals"
    description = (
        "根据用户当天的饮食记录（食材+克数）与口味偏好，生成一日三餐的完整食谱："
        "每道菜来自菜谱库、按标准配比缩放，菜谱没覆盖的部分按记录克数直采补足，"
        "并给出可直接下单的食材采购清单。"
        "当用户说'帮我安排今天的食谱/今天怎么吃/按我记录的食材生成食谱/算一下要买什么'时调用。"
    )
    parameters: ClassVar[dict] = {
        "type": "object",
        "properties": {
            "date": {"type": "string", "description": "规划日期 yyyy-MM-dd，不传则默认今天"},
        },
        "required": [],
    }

    def __init__(self, client: ApiClient, endpoints: dict[str, str]):
        self._client = client
        self._path = endpoints["meal_plan"]

    async def execute(self, ctx: ToolContext, **kwargs: Any) -> dict:
        body: dict[str, Any] = {}
        date = str(kwargs.get("date") or "").strip()
        if date:
            body["date"] = date

        resp = await self._client.request(ctx, "POST", self._path, json_body=body)
        if not resp.get("ok"):
            return {"ok": False,
                    "error": f"食谱规划接口不可用：{resp.get('error', resp.get('status'))}（路径 {self._path}）"}

        plan = resp.get("data") or {}
        if plan.get("empty"):
            return {"ok": True, "empty": True,
                    "message": plan.get("message") or "当天没有饮食记录，无法规划食谱"}

        meals = []
        for m in plan.get("meals") or []:
            dishes = []
            for d in m.get("dishes") or []:
                ing = [{"name": field(i, "name"), "grams": field(i, "grams"),
                        "target_grams": field(i, "targetGrams")}
                       for i in (d.get("ingredients") or [])]
                dishes.append({
                    "dish": field(d, "name"),
                    "scale": field(d, "scale"),
                    "calories_kcal": field(d, "calories"),
                    "cooking_time_min": field(d, "cookingTime"),
                    "ingredients": ing,
                })
            directs = [{"name": field(x, "name"), "grams": field(x, "grams")}
                       for x in (m.get("directs") or [])]
            meals.append({
                "meal": field(m, "mealName"),
                "target_grams": field(m, "targetGrams"),
                "plan_calories_kcal": field(m, "planCalories"),
                "coverage_pct": field(m, "coveragePct"),
                "dishes": dishes,
                "direct_purchase": directs,
                "tip": field(m, "tip"),
            })

        totals = plan.get("totals") or {}
        shopping = [{"name": field(c, "name"), "grams": field(c, "grams"),
                     "pack": f"{field(c, 'specGrams')}g x {field(c, 'quantity')}",
                     "subtotal": field(c, "subtotal")}
                    for c in (plan.get("cartItems") or [])]

        return {
            "ok": True,
            "date": field(plan, "date"),
            "meals": meals,
            "summary": {
                "coverage_pct": field(totals, "coveragePct"),
                "deviation_pct": field(totals, "deviationPct"),
                "plan_calories_kcal": field(totals, "planCalories"),
                "target_calories_kcal": field(totals, "targetCalories"),
                "dish_count": field(totals, "dishCount"),
                "cart_total_price": field(totals, "cartTotalPrice"),
            },
            "shopping_list": shopping,
            "next_step_hint": "如需换掉某道菜可提示用户打开「智能食谱」页面点击「换一道」；确认方案后可在该页一键加购。",
        }
