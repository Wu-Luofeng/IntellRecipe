package com.springboot.intellrecipe.item.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.entity.Ingredient;
import com.springboot.intellrecipe.common.entity.Merchant;
import com.springboot.intellrecipe.common.entity.Product;
import com.springboot.intellrecipe.common.utils.RedisConstants;
import com.springboot.intellrecipe.item.mapper.IngredientMapper;
import com.springboot.intellrecipe.item.mapper.MerchantMapper;
import com.springboot.intellrecipe.item.mapper.ProductMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;
import java.util.Set;

/**
 * 管理端控制器 —— 食材/商家/商品的增删改查
 * 不做登录鉴权，仅供内部管理使用
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private static final Logger logger = LoggerFactory.getLogger(AdminController.class);

    @Resource
    private IngredientMapper ingredientMapper;
    @Resource
    private MerchantMapper merchantMapper;
    @Resource
    private ProductMapper productMapper;
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    // ==================== 缓存清理工具方法 ====================

    /**
     * 清理食材相关缓存：
     * - cache:ingredient:firstpage:* （首页列表缓存，逻辑过期）
     * - cache:ingredient:recommend （今日推荐缓存）
     */
    private void clearIngredientCache() {
        try {
            Set<String> keys = stringRedisTemplate.keys(RedisConstants.INGREDIENT_FIRSTPAGE_KEY + ":*");
            if (keys != null && !keys.isEmpty()) {
                stringRedisTemplate.delete(keys);
            }
            stringRedisTemplate.delete(RedisConstants.INGREDIENT_RECOMMEND_KEY);
            logger.info("[Admin] 食材缓存已清理");
        } catch (Exception e) {
            logger.warn("[Admin] 清理食材缓存失败", e);
        }
    }

    /**
     * 清理商家相关缓存：
     * - cache:merchant:firstpage:* （首页列表缓存，逻辑过期）
     */
    private void clearMerchantCache() {
        try {
            Set<String> keys = stringRedisTemplate.keys(RedisConstants.MERCHANT_FIRSTPAGE_KEY + ":*");
            if (keys != null && !keys.isEmpty()) {
                stringRedisTemplate.delete(keys);
            }
            logger.info("[Admin] 商家缓存已清理");
        } catch (Exception e) {
            logger.warn("[Admin] 清理商家缓存失败", e);
        }
    }

    /**
     * 清理商品相关缓存（目前商品无独立缓存，预留扩展）
     */
    private void clearProductCache() {
        // 商品目前无 Redis 缓存，预留扩展位
        logger.info("[Admin] 商品缓存清理（无缓存，跳过）");
    }

    // ==================== 食材管理 ====================

    /**
     * 新增食材
     * 必选: name, caloriesPer100g
     * 可选: description, nutritionValue, image
     */
    @PostMapping("/ingredient")
    public Result addIngredient(@RequestBody Ingredient ingredient) {
        if (ingredient.getName() == null || ingredient.getName().trim().isEmpty()) {
            return Result.fail("食材名称不能为空");
        }
        if (ingredient.getCaloriesPer100g() == null) {
            return Result.fail("热量不能为空");
        }
        // 检查名称是否重复
        Ingredient exist = ingredientMapper.selectOne(
                new LambdaQueryWrapper<Ingredient>().eq(Ingredient::getName, ingredient.getName()));
        if (exist != null) {
            return Result.fail("食材名称已存在");
        }
        // 自动分配序列号 = 当前最大序列号 + 1
        Integer maxSeqNo = ingredientMapper.getMaxSeqNo();
        ingredient.setSeqNo(maxSeqNo + 1);
        ingredientMapper.insert(ingredient);
        clearIngredientCache();
        return Result.ok(ingredient);
    }

    /**
     * 修改食材
     */
    @PutMapping("/ingredient")
    public Result updateIngredient(@RequestBody Ingredient ingredient) {
        if (ingredient.getId() == null) {
            return Result.fail("ID不能为空");
        }
        ingredientMapper.updateById(ingredient);
        clearIngredientCache();
        return Result.ok();
    }

    /**
     * 删除食材（逻辑删除 + 序列号重排，保证不跳号）。
     * <p>
     * 改成逻辑删除的原因：ES 增量同步依赖 {@code update_time} 的变更来发现数据。
     * 物理删除会让这行从表里彻底消失，增量查询这辈子都看不到它，
     * ES 里就会永久残留一个"搜得到、点不开"的幽灵文档。
     * <p>
     * 逻辑删除后 ES 的清理有两个途径，都在 10 秒内完成：
     * <ul>
     *   <li>增量同步：捞到 {@code deleted = 1} 的记录 → 从 ES 删除对应文档</li>
     *   <li>全量对账：{@code deleteStaleFromEs} 以 MySQL 存活 id 为准清理多余文档</li>
     * </ul>
     */
    @DeleteMapping("/ingredient/{id}")
    public Result deleteIngredient(@PathVariable Long id) {
        // 1. 先查出被删记录的 seq_no
        Integer deletedSeqNo = ingredientMapper.getSeqNoById(id);
        // 2. 逻辑删除 + seq_no 置 NULL 让位
        int affected = ingredientMapper.logicalDeleteById(id);
        if (affected == 0) {
            return Result.fail("食材不存在或已删除");
        }
        // 3. 将 seq_no > deletedSeqNo 的未删除记录全部减 1，填补空缺
        if (deletedSeqNo != null) {
            ingredientMapper.shiftSeqNoAfterDelete(deletedSeqNo);
        }
        clearIngredientCache();
        return Result.ok();
    }

    /**
     * 查询全部食材（分页，按序列号正序）
     */
    @GetMapping("/ingredient/list")
    public Result listIngredient(
            @RequestParam(value = "page", defaultValue = "1") Integer page,
            @RequestParam(value = "size", defaultValue = "20") Integer size,
            @RequestParam(value = "keyword", required = false) String keyword) {
        LambdaQueryWrapper<Ingredient> wrapper = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            wrapper.like(Ingredient::getName, keyword);
        }
        wrapper.orderByAsc(Ingredient::getSeqNo);
        Page<Ingredient> p = ingredientMapper.selectPage(new Page<>(page, size), wrapper);
        return Result.ok(p.getRecords(), p.getTotal());
    }

    // ==================== 商家管理 ====================

    /**
     * 新增商家
     * 必选: name
     * 可选: address, phone, image, score, description, openTime
     */
    @PostMapping("/merchant")
    public Result addMerchant(@RequestBody Merchant merchant) {
        if (merchant.getName() == null || merchant.getName().trim().isEmpty()) {
            return Result.fail("商家名称不能为空");
        }
        if (merchant.getScore() == null) {
            merchant.setScore(5.0);
        }
        merchantMapper.insert(merchant);
        clearMerchantCache();
        return Result.ok(merchant);
    }

    /**
     * 修改商家
     */
    @PutMapping("/merchant")
    public Result updateMerchant(@RequestBody Merchant merchant) {
        if (merchant.getId() == null) {
            return Result.fail("ID不能为空");
        }
        merchantMapper.updateById(merchant);
        clearMerchantCache();
        return Result.ok();
    }

    /**
     * 删除商家（物理删除）
     */
    @DeleteMapping("/merchant/{id}")
    public Result deleteMerchant(@PathVariable Long id) {
        merchantMapper.physicalDeleteById(id);
        clearMerchantCache();
        return Result.ok();
    }

    /**
     * 查询全部商家（分页）
     */
    @GetMapping("/merchant/list")
    public Result listMerchant(
            @RequestParam(value = "page", defaultValue = "1") Integer page,
            @RequestParam(value = "size", defaultValue = "20") Integer size,
            @RequestParam(value = "keyword", required = false) String keyword) {
        LambdaQueryWrapper<Merchant> wrapper = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            wrapper.like(Merchant::getName, keyword);
        }
        wrapper.orderByDesc(Merchant::getId);
        Page<Merchant> p = merchantMapper.selectPage(new Page<>(page, size), wrapper);
        return Result.ok(p.getRecords(), p.getTotal());
    }

    /**
     * 查询全部商家（不分页，给下拉选择用）
     */
    @GetMapping("/merchant/all")
    public Result allMerchant() {
        List<Merchant> list = merchantMapper.selectList(
                new LambdaQueryWrapper<Merchant>().orderByDesc(Merchant::getId));
        return Result.ok(list);
    }

    // ==================== 商品管理 ====================

    /**
     * 新增商品
     * 必选: merchantId, name, price
     * 可选: image, description, weight, unit, status
     */
    @PostMapping("/product")
    public Result addProduct(@RequestBody Product product) {
        if (product.getMerchantId() == null) {
            return Result.fail("商家ID不能为空");
        }
        if (product.getName() == null || product.getName().trim().isEmpty()) {
            return Result.fail("商品名称不能为空");
        }
        if (product.getPrice() == null) {
            return Result.fail("商品价格不能为空");
        }
        if (product.getStatus() == null) {
            product.setStatus(1);
        }
        productMapper.insert(product);
        clearProductCache();
        return Result.ok(product);
    }

    /**
     * 修改商品
     */
    @PutMapping("/product")
    public Result updateProduct(@RequestBody Product product) {
        if (product.getId() == null) {
            return Result.fail("ID不能为空");
        }
        productMapper.updateById(product);
        clearProductCache();
        return Result.ok();
    }

    /**
     * 删除商品（物理删除）
     */
    @DeleteMapping("/product/{id}")
    public Result deleteProduct(@PathVariable Long id) {
        productMapper.physicalDeleteById(id);
        clearProductCache();
        return Result.ok();
    }

    /**
     * 查询商品列表（按商家筛选，分页）
     */
    @GetMapping("/product/list")
    public Result listProduct(
            @RequestParam(value = "merchantId", required = false) Long merchantId,
            @RequestParam(value = "page", defaultValue = "1") Integer page,
            @RequestParam(value = "size", defaultValue = "20") Integer size,
            @RequestParam(value = "keyword", required = false) String keyword) {
        LambdaQueryWrapper<Product> wrapper = new LambdaQueryWrapper<>();
        if (merchantId != null) {
            wrapper.eq(Product::getMerchantId, merchantId);
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            wrapper.like(Product::getName, keyword);
        }
        wrapper.orderByDesc(Product::getId);
        Page<Product> p = productMapper.selectPage(new Page<>(page, size), wrapper);
        return Result.ok(p.getRecords(), p.getTotal());
    }
}