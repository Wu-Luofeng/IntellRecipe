"""智能食谱规划工具：把「今日饮食记录 → 三餐菜品 + 按克采购清单」交给 Java 侧完成。

LLM 只负责判断「用户想看今天的食谱」，具体配比计算不发散到模型里去算 ——
Java 侧先用口味偏好向量（Qdrant）召回同口味菜品，再交给 DeepSeek 按记录食材创意配菜，
克数与热量由服务端校验配平（DeepSeek 不可用/输出不合法时回退确定性模板合成）。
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
        "可按记录食材拆分/加配少量辅料成菜，保持热量与记录接近，"
        "并给出按克称重（含最低起购克数）的食材采购清单。"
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
                        "role": field(i, "role"), "calories_kcal": field(i, "calories")}
                       for i in (d.get("ingredients") or [])]
                dishes.append({
                    "dish": field(d, "name"),
                    "source": field(d, "source"),
                    "cuisine": field(d, "cuisineType"),
                    "taste": field(d, "tasteProfile"),
                    "calories_kcal": field(d, "calories"),
                    "ingredients": ing,
                    "steps": d.get("steps") or [],
                })
            meals.append({
                "meal": field(m, "mealName"),
                "source": field(m, "source"),
                "target_calories_kcal": field(m, "targetCalories"),
                "plan_calories_kcal": field(m, "planCalories"),
                "calorie_diff_pct": field(m, "calorieDiffPct"),
                "record_usage": [{"name": field(u, "name"), "record_grams": field(u, "recordGrams"),
                                  "used_grams": field(u, "usedGrams"), "pct": field(u, "pct")}
                                 for u in (m.get("recordUsage") or [])],
                "added_ingredients": [{"name": field(x, "name"), "grams": field(x, "grams"),
                                       "role": field(x, "role")}
                                      for x in (m.get("addedIngredients") or [])],
                "dishes": dishes,
                "tip": field(m, "tip"),
            })

        totals = plan.get("totals") or {}
        shopping = [{"name": field(c, "name"), "need_grams": field(c, "needGrams"),
                     "buy_grams": field(c, "buyGrams"), "min_grams": field(c, "minGrams"),
                     "min_applied": field(c, "minApplied"),
                     "price_per_100g": field(c, "pricePer100g"), "subtotal": field(c, "subtotal"),
                     "source": field(c, "source")}
                    for c in (plan.get("cartItems") or [])]

        return {
            "ok": True,
            "date": field(plan, "date"),
            "ai_engine": field(plan, "aiEngine"),
            "vector_backend": field(plan, "vectorBackend"),
            "preference": plan.get("preference") or {},
            "meals": meals,
            "summary": {
                "plan_calories_kcal": field(totals, "planCalories"),
                "target_calories_kcal": field(totals, "targetCalories"),
                "calorie_diff_pct": field(totals, "calorieDiffPct"),
                "dish_count": field(totals, "dishCount"),
                "cart_item_count": field(totals, "cartItemCount"),
                "need_grams_total": field(totals, "needGramsTotal"),
                "buy_grams_total": field(totals, "buyGramsTotal"),
                "cart_total_price": field(totals, "cartTotalPrice"),
            },
            "shopping_list": shopping,
            "next_step_hint": "如需换掉某道菜可提示用户打开「智能食谱」页面点击「换一道」；确认方案后可在该页一键加购。",
        }
