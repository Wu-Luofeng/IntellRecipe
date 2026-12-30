package com.springboot.intellrecipe.recipe.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.springboot.intellrecipe.common.entity.Ingredient;
import com.springboot.intellrecipe.recipe.entity.Recipe;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 菜谱数据访问 + 菜谱/食材检索（公开浏览页用）。
 */
@Mapper
public interface RecipeMapper extends BaseMapper<Recipe> {

    /** 配餐用：避开包含指定食材（忌口）的菜谱 */
    @Select("<script>" +
            "SELECT * FROM recipe WHERE status = 1 AND deleted = 0 " +
            "<if test='avoidIds != null and avoidIds.size() > 0'>" +
            "AND id NOT IN (" +
            "  SELECT recipe_id FROM recipe_ingredient WHERE ingredient_id IN " +
            "  <foreach collection='avoidIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>" +
            ")" +
            "</if>" +
            "ORDER BY create_time DESC" +
            "</script>")
    List<Recipe> selectExcludeIngredients(@Param("avoidIds") List<Long> avoidIds);

    /**
     * 菜谱浏览计数：关键词同时匹配「菜名 / 描述 / 食材名」，
     * 这样搜「豆腐」既能搜到带豆腐的菜，也会在 matchedIngredients 里返回食材本身。
     */
    @Select("<script>" +
            "SELECT COUNT(*) FROM recipe r WHERE r.deleted = 0 AND r.status = 1 " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (r.name LIKE CONCAT('%', #{keyword}, '%') " +
            "  OR r.description LIKE CONCAT('%', #{keyword}, '%') " +
            "  OR EXISTS (SELECT 1 FROM recipe_ingredient ri JOIN ingredient i ON i.id = ri.ingredient_id " +
            "             WHERE ri.recipe_id = r.id AND i.deleted = 0 AND i.name LIKE CONCAT('%', #{keyword}, '%'))) " +
            "</if>" +
            "<if test='cuisine != null and cuisine != \"\"'>AND r.cuisine_type = #{cuisine} </if>" +
            "<if test='taste != null and taste != \"\"'>AND r.taste_profile LIKE CONCAT('%', #{taste}, '%') </if>" +
            "<if test='ingredientId != null'>AND EXISTS (SELECT 1 FROM recipe_ingredient ri2 WHERE ri2.recipe_id = r.id AND ri2.ingredient_id = #{ingredientId}) </if>" +
            "</script>")
    long countBrowse(@Param("keyword") String keyword,
                     @Param("cuisine") String cuisine,
                     @Param("taste") String taste,
                     @Param("ingredientId") Long ingredientId);

    /** 菜谱浏览分页查询 */
    @Select("<script>" +
            "SELECT r.* FROM recipe r WHERE r.deleted = 0 AND r.status = 1 " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (r.name LIKE CONCAT('%', #{keyword}, '%') " +
            "  OR r.description LIKE CONCAT('%', #{keyword}, '%') " +
            "  OR EXISTS (SELECT 1 FROM recipe_ingredient ri JOIN ingredient i ON i.id = ri.ingredient_id " +
            "             WHERE ri.recipe_id = r.id AND i.deleted = 0 AND i.name LIKE CONCAT('%', #{keyword}, '%'))) " +
            "</if>" +
            "<if test='cuisine != null and cuisine != \"\"'>AND r.cuisine_type = #{cuisine} </if>" +
            "<if test='taste != null and taste != \"\"'>AND r.taste_profile LIKE CONCAT('%', #{taste}, '%') </if>" +
            "<if test='ingredientId != null'>AND EXISTS (SELECT 1 FROM recipe_ingredient ri2 WHERE ri2.recipe_id = r.id AND ri2.ingredient_id = #{ingredientId}) </if>" +
            "ORDER BY r.id ASC LIMIT #{offset}, #{size}" +
            "</script>")
    List<Recipe> selectBrowse(@Param("keyword") String keyword,
                              @Param("cuisine") String cuisine,
                              @Param("taste") String taste,
                              @Param("ingredientId") Long ingredientId,
                              @Param("offset") int offset,
                              @Param("size") int size);

    /**
     * 批量取菜谱的食材明细（用于列表页展示主料标签 + 详情页配料表）。
     */
    @Select("<script>" +
            "SELECT ri.recipe_id AS recipeId, i.id AS ingredientId, i.name AS name, " +
            "       ri.amount AS amount, ri.unit AS unit, i.calories_per100g AS caloriesPer100g, " +
            "       i.image AS image " +
            "FROM recipe_ingredient ri JOIN ingredient i ON i.id = ri.ingredient_id " +
            "WHERE i.deleted = 0 AND ri.recipe_id IN " +
            "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>" +
            "ORDER BY ri.recipe_id ASC, ri.amount DESC" +
            "</script>")
    List<Map<String, Object>> selectRecipeIngredients(@Param("ids") List<Long> ids);

    /** 关键词命中的食材（搜成分名 → 直达食材） */
    @Select("SELECT id, name, image, description, nutrition_value, calories_per100g " +
            "FROM ingredient WHERE deleted = 0 AND name LIKE CONCAT('%', #{keyword}, '%') " +
            "ORDER BY CHAR_LENGTH(name) ASC, id ASC LIMIT 8")
    List<Ingredient> searchIngredientsByName(@Param("keyword") String keyword);

    /** 菜系分布（筛选项 + 数量） */
    @Select("SELECT cuisine_type AS name, COUNT(*) AS cnt FROM recipe " +
            "WHERE deleted = 0 AND status = 1 AND cuisine_type IS NOT NULL AND cuisine_type <> '' " +
            "GROUP BY cuisine_type ORDER BY cnt DESC, name ASC")
    List<Map<String, Object>> countByCuisine();

    /** 同菜系的其它推荐菜 */
    @Select("SELECT * FROM recipe WHERE deleted = 0 AND status = 1 AND cuisine_type = #{cuisine} " +
            "AND id <> #{excludeId} ORDER BY ABS(calories - #{calories}) ASC, id ASC LIMIT #{size}")
    List<Recipe> selectSimilar(@Param("cuisine") String cuisine,
                               @Param("excludeId") Long excludeId,
                               @Param("calories") Integer calories,
                               @Param("size") int size);
}
