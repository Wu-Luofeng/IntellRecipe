-- ---------------------------------------------------------------------------
-- 商品库存：两列式两阶段扣减
--
-- stock      : 总库存（账面上还剩多少，含已被未支付订单锁定的部分）
-- lock_stock : 已锁定库存（下单未支付占用的部分）
-- 可用库存   = stock - lock_stock（不落列，查询时算，避免三处数字打架）
--
-- 三个动作：
--   下单    lock_stock += N        （条件：stock - lock_stock >= N）
--   支付    stock -= N 且 lock_stock -= N
--   取消/失败 lock_stock -= N
--
-- 为什么不用 Redis：常规商品并发压不垮一条带索引的 UPDATE，
-- 把库存搬到 Redis 反而要额外解决持久化、双写一致、对账、回补。
-- 秒杀是例外（热点行会被行锁打爆），那条链路已经在 Redis Lua 里预扣。
-- ---------------------------------------------------------------------------

ALTER TABLE `product`
  ADD COLUMN `stock` int(11) NOT NULL DEFAULT 0 COMMENT '总库存' AFTER `status`,
  ADD COLUMN `lock_stock` int(11) NOT NULL DEFAULT 0 COMMENT '锁定库存（下单未支付）' AFTER `stock`;

-- 存量商品给一个可售初始值，避免历史数据全是 0 导致一上线下单就报库存不足
UPDATE `product` SET `stock` = 100 WHERE `stock` = 0;
