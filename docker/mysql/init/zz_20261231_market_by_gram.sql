-- =============================================================================
-- 2026-12-31  菜市场模式：按克称重购买 + 最低起购克数
--
-- 背景：平台自营"一食材一商品"后，商品规格固定 100g/份，与"记录精确到克、按食谱买菜"
--       的诉求不匹配（食谱要 120g 猪肉却只能买 100g/份）。改为菜市场式称重：
--       - product.price 语义 = 元/100g；product.weight = 100（计价基准）
--       - product.stock / lock_stock 语义 = 克（库存按克计，下单锁克数、支付扣克数）
--       - product.min_grams = 最低起购克数（猪肉 200g、蔬菜 100g、调味料 20g ...）
--       - product.step_grams = 称重步长（每 10g 一档，向上取整）
--       - cart.grams / trade_order_item.grams = 购买克数（quantity 保留为"约几份"= ceil(grams/100)）
--
-- 幂等，可重复执行；历史订单明细没有 grams 时按 quantity * 100 回填。
-- =============================================================================

USE intell_recipe;

-- ---------------------------------------------------------------------------
-- 1. product 增加 min_grams / step_grams
-- ---------------------------------------------------------------------------
SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'product' AND COLUMN_NAME = 'min_grams');
SET @ddl := IF(@has_col = 0,
    'ALTER TABLE `product` ADD COLUMN `min_grams` int NOT NULL DEFAULT 100 COMMENT ''最低起购克数'' AFTER `weight`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'product' AND COLUMN_NAME = 'step_grams');
SET @ddl := IF(@has_col = 0,
    'ALTER TABLE `product` ADD COLUMN `step_grams` int NOT NULL DEFAULT 10 COMMENT ''称重步长（克）'' AFTER `min_grams`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------------
-- 2. cart.grams / trade_order_item.grams
-- ---------------------------------------------------------------------------
SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'cart' AND COLUMN_NAME = 'grams');
SET @ddl := IF(@has_col = 0,
    'ALTER TABLE `cart` ADD COLUMN `grams` int DEFAULT NULL COMMENT ''购买克数（菜市场模式），NULL 表示旧的按份购买'' AFTER `quantity`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_col := (SELECT COUNT(*) FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'trade_order_item' AND COLUMN_NAME = 'grams');
SET @ddl := IF(@has_col = 0,
    'ALTER TABLE `trade_order_item` ADD COLUMN `grams` int DEFAULT NULL COMMENT ''购买克数（菜市场模式）'' AFTER `quantity`',
    'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------------
-- 3. 库存单位从"份"改为"克"（只转换一次：999 份 -> 99900 克）
-- ---------------------------------------------------------------------------
UPDATE `product` SET `stock` = `stock` * 100, `lock_stock` = 0
WHERE `stock` < 5000 AND `deleted` = 0;

-- ---------------------------------------------------------------------------
-- 4. 每个食材按品类设定最低起购克数与步长
--    肉/水产/培根 200g；蛋/蔬菜/豆制品/菌菇/水果 100g；干货(木耳) 20g；
--    米面水饺 200g；调味料 20g；步长统一 10g
-- ---------------------------------------------------------------------------
UPDATE `product` p
JOIN `ingredient` i ON p.`ingredient_id` = i.`id`
SET p.`min_grams` = CASE
        WHEN i.`name` IN ('五花肉','牛腩','鸡翅中','虾仁','培根') THEN 200
        WHEN i.`name` IN ('五常大米','挂面','速冻水饺') THEN 200
        WHEN i.`name` IN ('大蒜','生姜','小葱','生抽','老抽','料酒','蚝油','花生油','食用盐',
                          '白砂糖','花椒','干辣椒','八角','桂皮','香菜','小米辣',
                          '郫县豆瓣酱','火锅底料','香醋','黄油','淡奶油') THEN 20
        WHEN i.`name` IN ('干木耳') THEN 20
        ELSE 100
    END,
    p.`step_grams` = 10,
    p.`weight` = 100,
    p.`unit` = 'g'
WHERE p.`deleted` = 0;

-- 商品名与描述同步为"按克称重"语义（price 即 元/100g）
UPDATE `product` p
JOIN `ingredient` i ON p.`ingredient_id` = i.`id`
SET p.`name` = CONCAT(i.`name`, ' · 鲜切称重'),
    p.`description` = CONCAT('平台自营 · ¥', p.`price`, '/100g · 最低起购 ', p.`min_grams`, 'g · 现称现切，按克计价')
WHERE p.`deleted` = 0;

-- ---------------------------------------------------------------------------
-- 5. 回填历史购物车 / 订单明细的克数（数量 × 100g）
-- ---------------------------------------------------------------------------
UPDATE `cart` SET `grams` = `quantity` * 100 WHERE `grams` IS NULL;
UPDATE `trade_order_item` SET `grams` = `quantity` * 100 WHERE `grams` IS NULL;

SELECT COUNT(*) AS product_cnt, MIN(min_grams) AS min_g, MAX(min_grams) AS max_g FROM `product`;
