package com.springboot.intellrecipe.recipe.service;

import com.springboot.intellrecipe.recipe.dto.MealPlanRequest;
import com.springboot.intellrecipe.recipe.vo.MealPlanVO;

public interface MealPlanService {

    /**
     * 根据用户某天的饮食记录生成整日智能食谱（换菜也走这里，通过 excludeDishIds 排除已试过的菜）。
     *
     * @param userId 当前登录用户
     * @param req    日期 + 可选的餐次排除集
     * @return 方案（empty=true 表示当天没有记录）
     */
    MealPlanVO generate(Long userId, MealPlanRequest req);
}
