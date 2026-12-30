package com.springboot.intellrecipe.recipe.controller;

import cn.hutool.json.JSONArray;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.dto.UserDTO;
import com.springboot.intellrecipe.common.utils.UserHolder;
import com.springboot.intellrecipe.recipe.entity.UserPreference;
import com.springboot.intellrecipe.recipe.mapper.UserPreferenceMapper;
import com.springboot.intellrecipe.recipe.vector.VectorIndexService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户口味偏好（结构化字段 + 写入向量库的"口味记忆"）。
 * GET  /recipe/preference
 * PUT  /recipe/preference  {cuisinePreference:["川菜"], tastePreference:["辣"], avoidIngredients:["香菜"], healthGoal:"减脂", dailyCalorieTarget:1800}
 */
@RestController
@RequestMapping("/recipe/preference")
public class PreferenceController {

    @Resource
    private UserPreferenceMapper preferenceMapper;
    @Resource
    private VectorIndexService vectorIndexService;

    @GetMapping
    public Result<?> get() {
        UserDTO user = UserHolder.getUser();
        if (user == null) return Result.fail("请先登录");
        UserPreference pref = preferenceMapper.selectByUserId(user.getId());
        if (pref == null) {
            pref = new UserPreference();
            pref.setUserId(user.getId());
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("cuisinePreference", VectorIndexService.splitJsonArray(pref.getCuisinePreference()));
        out.put("tastePreference", VectorIndexService.splitJsonArray(pref.getTastePreference()));
        out.put("avoidIngredients", stripBang(VectorIndexService.splitJsonArray(pref.getAvoidIngredients())));
        out.put("healthGoal", pref.getHealthGoal());
        out.put("dailyCalorieTarget", pref.getDailyCalorieTarget());
        out.put("preferenceText", VectorIndexService.preferenceText(pref));
        return Result.ok(out);
    }

    @PutMapping
    public Result<?> save(@RequestBody Map<String, Object> body) {
        UserDTO user = UserHolder.getUser();
        if (user == null) return Result.fail("请先登录");
        UserPreference pref = preferenceMapper.selectByUserId(user.getId());
        if (pref == null) {
            pref = new UserPreference();
            pref.setUserId(user.getId());
        }
        pref.setCuisinePreference(toJsonArray(body.get("cuisinePreference")));
        pref.setTastePreference(toJsonArray(body.get("tastePreference")));
        pref.setAvoidIngredients(toJsonArray(body.get("avoidIngredients")));
        if (body.containsKey("healthGoal")) {
            pref.setHealthGoal(body.get("healthGoal") == null ? null : String.valueOf(body.get("healthGoal")));
        }
        if (body.containsKey("dailyCalorieTarget") && body.get("dailyCalorieTarget") != null) {
            try {
                pref.setDailyCalorieTarget(Integer.parseInt(String.valueOf(body.get("dailyCalorieTarget"))));
            } catch (Exception ignore) {
            }
        }
        if (pref.getId() == null) {
            preferenceMapper.insert(pref);
        } else {
            preferenceMapper.updateById(pref);
        }
        // 同步写入向量库（preference_memory）：口味偏好变更后立即能被检索
        vectorIndexService.upsertPreference(user.getId(), pref);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("saved", true);
        out.put("preferenceText", VectorIndexService.preferenceText(pref));
        return Result.ok(out);
    }

    private static String toJsonArray(Object v) {
        if (v == null) return "[]";
        if (v instanceof List) {
            JSONArray arr = new JSONArray();
            for (Object o : (List<?>) v) {
                if (o != null && !String.valueOf(o).trim().isEmpty()) arr.add(String.valueOf(o).trim());
            }
            return arr.toString();
        }
        String s = String.valueOf(v).trim();
        if (s.startsWith("[")) return s;
        List<String> list = new ArrayList<String>();
        for (String part : s.split("[,，、]")) {
            if (!part.trim().isEmpty()) list.add(part.trim());
        }
        return new JSONArray(list).toString();
    }

    private static List<String> stripBang(List<String> list) {
        List<String> out = new ArrayList<String>();
        for (String s : list) {
            if (s != null && s.startsWith("!")) out.add(s.substring(1));
            else if (s != null) out.add(s);
        }
        return out;
    }
}
