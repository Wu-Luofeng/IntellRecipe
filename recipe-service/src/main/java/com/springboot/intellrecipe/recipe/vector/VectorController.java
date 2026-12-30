package com.springboot.intellrecipe.recipe.vector;

import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.dto.UserDTO;
import com.springboot.intellrecipe.common.utils.UserHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * 向量库相关接口（走 /recipe/** 登录拦截）。
 * <ul>
 *   <li>GET  /recipe/vector/status     —— 向量库后端 / 点数 / 是否在线</li>
 *   <li>POST /recipe/vector/reindex    —— 全量重建菜品 + 偏好向量</li>
 *   <li>GET  /recipe/vector/recommend  —— 按自然语言口味描述做语义召回</li>
 * </ul>
 */
@RestController
@RequestMapping("/recipe/vector")
public class VectorController {

    @Resource
    private VectorIndexService vectorIndexService;

    @GetMapping("/status")
    public Result<?> status() {
        if (UserHolder.getUser() == null) return Result.fail("请先登录");
        return Result.ok(vectorIndexService.status());
    }

    @PostMapping("/reindex")
    public Result<?> reindex() {
        if (UserHolder.getUser() == null) return Result.fail("请先登录");
        try {
            return Result.ok(vectorIndexService.reindexAll());
        } catch (Exception e) {
            return Result.fail("重建索引失败: " + e.getMessage());
        }
    }

    @GetMapping("/recommend")
    public Result<?> recommend(@RequestParam String text,
                               @RequestParam(defaultValue = "5") Integer limit) {
        UserDTO user = UserHolder.getUser();
        if (user == null) return Result.fail("请先登录");
        return Result.ok(vectorIndexService.recommendDishes(text, Math.min(Math.max(limit, 1), 20)));
    }
}
