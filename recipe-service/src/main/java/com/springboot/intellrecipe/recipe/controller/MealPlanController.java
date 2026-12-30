package com.springboot.intellrecipe.recipe.controller;

import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.dto.UserDTO;
import com.springboot.intellrecipe.common.utils.UserHolder;
import com.springboot.intellrecipe.recipe.dto.MealPlanRequest;
import com.springboot.intellrecipe.recipe.service.MealPlanService;
import com.springboot.intellrecipe.recipe.vo.MealPlanVO;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;

/**
 * 智能食谱规划接口（走 /recipe/** 登录拦截）。
 * <ul>
 *   <li>POST /recipe/meal-plan/generate —— 按当天饮食记录生成整日食谱</li>
 *   <li>POST /recipe/meal-plan/replace  —— 单道菜不满意，换一道（排除该餐已试过的菜）</li>
 * </ul>
 */
@RestController
@RequestMapping("/recipe/meal-plan")
public class MealPlanController {

    @Resource
    private MealPlanService mealPlanService;

    @PostMapping("/generate")
    public Result<MealPlanVO> generate(@RequestBody(required = false) MealPlanRequest request) {
        UserDTO user = UserHolder.getUser();
        if (user == null) return Result.fail("请先登录");
        try {
            return Result.ok(mealPlanService.generate(user.getId(),
                    request == null ? new MealPlanRequest() : request));
        } catch (Exception e) {
            return Result.fail("生成食谱失败: " + e.getMessage());
        }
    }

    @PostMapping("/replace")
    public Result<MealPlanVO> replace(@RequestBody MealPlanRequest request) {
        UserDTO user = UserHolder.getUser();
        if (user == null) return Result.fail("请先登录");
        if (request == null || request.getMealType() == null) {
            return Result.fail("缺少餐次 mealType");
        }
        try {
            if (request.getExcludeDishIds() == null) {
                request.setExcludeDishIds(new ArrayList<Long>());
            }
            List<Long> excluded = request.getExcludeDishIds();
            return Result.ok(mealPlanService.generate(user.getId(), request));
        } catch (Exception e) {
            return Result.fail("换菜失败: " + e.getMessage());
        }
    }
}
