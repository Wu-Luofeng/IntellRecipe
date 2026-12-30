-- =============================================================================
-- 2026-12-30  平台自营商城改造：一食材一商品
--
-- 背景：原商城是"多商家 + 净菜套餐"，与「按食材克数采购」的智能食谱场景语义错位：
--       套餐无法拆成单食材克数，多商家又带来比价/质量歧义。
-- 改造：只保留一个平台自营商家（id=1），每个 ingredient 恰好对应一个 product（100g/份）。
--       product.ingredient_id + 唯一索引 uk_product_ingredient 用数据库约束兜住"一食材一商品"。
--
-- 可重复执行（线上 MySQL 5.7 无 ADD COLUMN IF NOT EXISTS，用 information_schema + 预处理语句）；
-- 幂等但会重置商品/购物车（历史订单明细的商品快照不受影响）。
-- =============================================================================

USE intell_recipe;

-- ---------------------------------------------------------------------------
-- 1. 回填 ingredient.calories_per100g（种子数据只有文案 "144千卡/100g"）
-- ---------------------------------------------------------------------------
UPDATE `ingredient`
SET `calories_per100g` = CAST(
        TRIM(REPLACE(SUBSTRING_INDEX(REPLACE(`nutrition_value`, '约', ''), '千卡', 1), '约', ''))
        AS DECIMAL(10,1))
WHERE (`calories_per100g` IS NULL OR `calories_per100g` = 0)
  AND `nutrition_value` LIKE '%千卡%';

-- 仍没解析出来的（没有文案的），给一个安全默认值 0，不让 NULL 参与不了计算
UPDATE `ingredient` SET `calories_per100g` = 0 WHERE `calories_per100g` IS NULL;

-- ---------------------------------------------------------------------------
-- 2. product 增加 ingredient_id + 唯一索引
-- ---------------------------------------------------------------------------
SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'product' AND COLUMN_NAME = 'ingredient_id');
SET @ddl := IF(@has_col = 0,
    'ALTER TABLE `product` ADD COLUMN `ingredient_id` bigint(20) DEFAULT NULL COMMENT ''对应食材ID（平台自营：一食材一商品）'' AFTER `merchant_id`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_idx := (SELECT COUNT(*) FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'product' AND INDEX_NAME = 'uk_product_ingredient');
SET @ddl := IF(@has_idx = 0,
    'ALTER TABLE `product` ADD UNIQUE KEY `uk_product_ingredient` (`ingredient_id`)',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------------
-- 3. 商家：只留一个平台自营
-- ---------------------------------------------------------------------------
INSERT INTO `merchant` (`id`, `name`, `address`, `phone`, `image`, `score`, `description`, `open_time`, `deleted`) VALUES
(1, '鲜涞 · 平台自营食材仓', '平台中央净菜仓（自营直发）', '400-000-0001',
 'https://picsum.photos/seed/platform/400/300', 5.0,
 '平台自营：全品类食材按 100g 标准份直供，一食材一 SKU，不设多商家比价。', '00:00-24:00', 0)
ON DUPLICATE KEY UPDATE `name` = VALUES(`name`), `description` = VALUES(`description`), `deleted` = 0;

DELETE FROM `merchant` WHERE `id` <> 1;

-- ---------------------------------------------------------------------------
-- 4. 清空旧商品体系（套餐/多商家商品），重置购物车
-- ---------------------------------------------------------------------------
DELETE FROM `cart`;
DELETE FROM `product_ingredient`;
DELETE FROM `product`;

-- ---------------------------------------------------------------------------
-- 5. 每个食材生成一个 100g 标准份 SKU
--    id 规则：69000 + (ingredient.id % 60000)  → 60001..60045 → 69001..69045
--    价格：按每 100g 热量线性映射 1.5 ~ 19.9 元（高热量/肉蛋类更贵，蔬菜/调料便宜）
-- ---------------------------------------------------------------------------
INSERT INTO `product` (`id`, `merchant_id`, `ingredient_id`, `name`, `price`, `image`, `description`,
                       `weight`, `unit`, `status`, `stock`, `lock_stock`, `deleted`)
SELECT 69000 + (i.`id` % 60000),
       1,
       i.`id`,
       CONCAT(i.`name`, ' · 鲜切标准份 100g'),
       ROUND(GREATEST(1.5, LEAST(0.03 * IFNULL(i.`calories_per100g`, 50) + 1.5, 19.9)), 1),
       i.`image`,
       CONCAT('平台自营 · 净含量 100g/份 · ', IFNULL(i.`description`, '')),
       100.00, 'g', 1, 999, 0, 0
FROM `ingredient` i
WHERE i.`deleted` = 0;

-- ---------------------------------------------------------------------------
-- 6. product_ingredient 1:1，保证 item-service 既有"商品→食材"查询仍可用
-- ---------------------------------------------------------------------------
INSERT INTO `product_ingredient` (`product_id`, `ingredient_id`, `deleted`)
SELECT p.`id`, p.`ingredient_id`, 0
FROM `product` p
WHERE p.`ingredient_id` IS NOT NULL AND p.`deleted` = 0;

-- ---------------------------------------------------------------------------
-- 7. 优惠券归属统一到平台自营（避免券挂在已删除商家上）
-- ---------------------------------------------------------------------------
UPDATE `voucher` SET `shop_id` = 1 WHERE `shop_id` <> 1;

SELECT 'zz_20261230_platform_mall.sql done' AS result;
SELECT COUNT(*) AS product_cnt FROM `product`;
SELECT COUNT(*) AS merchant_cnt FROM `merchant`;
