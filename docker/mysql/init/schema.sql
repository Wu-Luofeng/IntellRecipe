CREATE DATABASE IF NOT EXISTS intell_recipe DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

USE intell_recipe;

DROP TABLE IF EXISTS `user`;
CREATE TABLE `user` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `phone` varchar(20) NOT NULL COMMENT '手机号',
  `nickname` varchar(50) DEFAULT NULL COMMENT '昵称',
  `password` varchar(100) DEFAULT NULL COMMENT '密码',
  `avatar` varchar(255) DEFAULT NULL COMMENT '头像',
  `height` decimal(5,1) DEFAULT NULL COMMENT '身高(cm)',
  `weight` decimal(5,1) DEFAULT NULL COMMENT '体重(kg)',
  `age` int DEFAULT NULL COMMENT '年龄',
  `gender` tinyint DEFAULT NULL COMMENT '性别 0:女 1:男',
  `status` tinyint DEFAULT 0 COMMENT '状态 0:正常 1:禁用',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `deleted` tinyint DEFAULT 0 COMMENT '逻辑删除 0:未删除 1:已删除',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_phone` (`phone`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户表';

DROP TABLE IF EXISTS `merchant`;
CREATE TABLE `merchant` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `name` varchar(50) NOT NULL COMMENT '商家名称',
  `address` varchar(255) DEFAULT NULL COMMENT '商家地址',
  `phone` varchar(20) DEFAULT NULL COMMENT '商家电话',
  `image` varchar(255) DEFAULT NULL COMMENT '商家图片',
  `score` decimal(2,1) DEFAULT 5.0 COMMENT '商家评分',
  `description` varchar(500) DEFAULT NULL COMMENT '商家描述',
  `open_time` varchar(50) DEFAULT NULL COMMENT '营业时间',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `deleted` tinyint DEFAULT 0 COMMENT '逻辑删除 0:未删除 1:已删除',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商家表';

DROP TABLE IF EXISTS `ingredient`;
CREATE TABLE `ingredient` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `name` varchar(64) NOT NULL COMMENT '食材名称',
  `image` varchar(255) DEFAULT NULL COMMENT '食材图片',
  `description` varchar(500) DEFAULT NULL COMMENT '食材描述',
  `nutrition_value` varchar(100) DEFAULT NULL COMMENT '单位热量文案(如:50千卡/100g)',
  `calories_per100g` decimal(8,1) DEFAULT NULL COMMENT '每100g热量(千卡)，数值型，用于计算',
  `seq_no` int(11) DEFAULT NULL COMMENT '序列号（从1递增，删除后重排）',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `deleted` tinyint DEFAULT 0 COMMENT '逻辑删除 0:未删除 1:已删除',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='食材总表';

DROP TABLE IF EXISTS `diet_log`;
CREATE TABLE `diet_log` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint(20) NOT NULL COMMENT '用户ID',
  `ingredient_id` bigint(20) DEFAULT NULL COMMENT '食材ID',
  `ingredient_name` varchar(64) NOT NULL COMMENT '食材名称(快照)',
  `calories_per100g` decimal(8,1) DEFAULT 0 COMMENT '每100g热量(快照，千卡)',
  `grams` decimal(8,1) NOT NULL COMMENT '摄入克数',
  `meal_type` tinyint DEFAULT 0 COMMENT '0:早餐 1:午餐 2:晚餐 3:加餐',
  `log_date` date NOT NULL COMMENT '记录日期',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`),
  KEY `idx_user_date` (`user_id`, `log_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='饮食记录表';

DROP TABLE IF EXISTS `product`;
CREATE TABLE `product` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `merchant_id` bigint(20) NOT NULL COMMENT '商家ID',
  `name` varchar(64) NOT NULL COMMENT '商品名称',
  `price` decimal(10,2) NOT NULL COMMENT '商品价格',
  `image` varchar(255) DEFAULT NULL COMMENT '商品图片',
  `description` varchar(500) DEFAULT NULL COMMENT '商品描述',
  `weight` decimal(10,2) DEFAULT NULL COMMENT '商品重量',
  `unit` varchar(20) DEFAULT NULL COMMENT '计量单位',
  `status` tinyint DEFAULT 1 COMMENT '状态 1:上架 0:下架',
  `stock` int(11) NOT NULL DEFAULT 0 COMMENT '总库存',
  `lock_stock` int(11) NOT NULL DEFAULT 0 COMMENT '锁定库存（下单未支付）',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `deleted` tinyint DEFAULT 0 COMMENT '逻辑删除 0:未删除 1:已删除',
  PRIMARY KEY (`id`),
  KEY `idx_merchant_id` (`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品表';

DROP TABLE IF EXISTS `product_ingredient`;
CREATE TABLE `product_ingredient` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `product_id` bigint(20) NOT NULL COMMENT '商品ID',
  `ingredient_id` bigint(20) NOT NULL COMMENT '食材ID',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `deleted` tinyint DEFAULT 0 COMMENT '逻辑删除 0:未删除 1:已删除',
  PRIMARY KEY (`id`),
  KEY `idx_product_id` (`product_id`),
  KEY `idx_ingredient_id` (`ingredient_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品食材关联表';

DROP TABLE IF EXISTS `cart`;
CREATE TABLE `cart` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint(20) NOT NULL COMMENT '用户ID',
  `product_id` bigint(20) NOT NULL COMMENT '商品ID',
  `merchant_id` bigint(20) NOT NULL COMMENT '商家ID',
  `product_name` varchar(64) NOT NULL COMMENT '商品名称(快照)',
  `product_image` varchar(255) DEFAULT NULL COMMENT '商品图片(快照)',
  `product_price` decimal(10,2) NOT NULL COMMENT '商品单价(快照)',
  `quantity` int NOT NULL DEFAULT 1 COMMENT '数量',
  `selected` tinyint DEFAULT 1 COMMENT '是否选中 0:未选中 1:选中',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_product` (`user_id`, `product_id`),
  KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='购物车表';

DROP TABLE IF EXISTS `voucher`;
CREATE TABLE `voucher` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `shop_id` bigint(20) NOT NULL COMMENT '商家ID',
  `title` varchar(255) NOT NULL COMMENT '代金券标题',
  `sub_title` varchar(255) DEFAULT NULL COMMENT '副标题',
  `pay_value` bigint(20) NOT NULL COMMENT '抵扣金额（分）',
  `actual_value` bigint(20) NOT NULL COMMENT '使用门槛（分，0表示无门槛）',
  `type` tinyint NOT NULL DEFAULT 0 COMMENT '0:普通券 1:秒杀券',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '1:上架 2:下架 3:过期',
  `validity_days` int DEFAULT NULL COMMENT '有效期（天），购买后在此天数后过期',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  KEY `idx_shop_id` (`shop_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='优惠券表';

DROP TABLE IF EXISTS `seckill_voucher`;
CREATE TABLE `seckill_voucher` (
  `voucher_id` bigint(20) NOT NULL COMMENT '关联优惠券ID',
  `stock` int(11) NOT NULL COMMENT '库存',
  `begin_time` datetime NOT NULL COMMENT '秒杀开始时间',
  `end_time` datetime NOT NULL COMMENT '秒杀结束时间',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`voucher_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀优惠券扩展表';

DROP TABLE IF EXISTS `voucher_order`;
CREATE TABLE `voucher_order` (
  `id` bigint(20) NOT NULL COMMENT '订单ID（雪花算法）',
  `user_id` bigint(20) NOT NULL COMMENT '下单用户ID',
  `voucher_id` bigint(20) NOT NULL COMMENT '购买的优惠券ID',
  `voucher_type` tinyint NOT NULL DEFAULT 0 COMMENT '冗余券类型 0:普通券 1:秒杀券（生成列 dedup_key 依赖）',
  `pay_type` tinyint DEFAULT 1 COMMENT '支付方式 1:余额 2:支付宝 3:微信',
  `status` tinyint DEFAULT 1 COMMENT '订单状态 1:待支付 2:已支付 3:已核销 4:已取消 5:退款中 6:已退款',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '下单时间',
  `expire_time` datetime DEFAULT NULL COMMENT '过期时间（创建时间+有效期）',
  `pay_time` datetime DEFAULT NULL COMMENT '支付时间',
  `use_time` datetime DEFAULT NULL COMMENT '核销时间',
  `refund_time` datetime DEFAULT NULL COMMENT '退款时间',
  `used_order_no` varchar(32) DEFAULT NULL COMMENT '关联商城订单号（结算抵现核销）',
  `used_order_id` bigint(20) DEFAULT NULL COMMENT '关联商城订单主键ID',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `dedup_key` varchar(64) GENERATED ALWAYS AS (IF(`voucher_type` = 1, CONCAT(`user_id`, ':', `voucher_id`), NULL)) VIRTUAL COMMENT '秒杀券一人一单去重键（普通券恒 NULL 逃逸唯一索引）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_seckill_dedup` (`dedup_key`),
  KEY `idx_user_id` (`user_id`),
  KEY `idx_voucher_id` (`voucher_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='优惠券订单表';

-- ---------------------------------------------------------------------------
-- 商城订单体系（购物车结算闭环），字段含义见 migration/20260902_trade_order.sql
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS `trade_order`;
CREATE TABLE `trade_order` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `order_no` varchar(32) NOT NULL COMMENT '业务订单号（全局唯一，对外展示/追溯）',
  `user_id` bigint(20) NOT NULL COMMENT '下单用户ID',
  `merchant_id` bigint(20) DEFAULT NULL COMMENT '商家ID（多商家整单为空，以明细为准）',
  `merchant_name` varchar(64) DEFAULT NULL COMMENT '商家名称快照（多商家订单可空）',
  `voucher_merchant_id` bigint(20) DEFAULT NULL COMMENT '所用优惠券所属商家ID（按该商家小计校验门槛）',
  `total_amount` decimal(10,2) NOT NULL COMMENT '商品总额',
  `discount_amount` decimal(10,2) NOT NULL DEFAULT 0.00 COMMENT '优惠券抵扣金额',
  `pay_amount` decimal(10,2) NOT NULL COMMENT '应付金额 = total - discount',
  `voucher_order_id` bigint(20) DEFAULT NULL COMMENT '使用的券实例ID（voucher_order.id）',
  `voucher_title` varchar(255) DEFAULT NULL COMMENT '使用的券标题（快照）',
  `receiver_name` varchar(50) DEFAULT NULL COMMENT '收货人',
  `receiver_phone` varchar(20) DEFAULT NULL COMMENT '收货电话',
  `receiver_address` varchar(255) DEFAULT NULL COMMENT '收货地址',
  `remark` varchar(255) DEFAULT NULL COMMENT '买家备注',
  `client_token` varchar(40) DEFAULT NULL COMMENT '结算幂等键（同一结算会话唯一）',
  `status` tinyint NOT NULL DEFAULT 4 COMMENT '4:处理中 0:待支付 1:已支付 2:已完成 3:已取消 5:下单失败',
  `fail_reason` varchar(500) DEFAULT NULL COMMENT '下单失败原因（status=5）',
  `retry_count` int NOT NULL DEFAULT 0 COMMENT '异步处理重试次数（MQ 消费/补偿失败递增，达上限置失败）',
  `active_voucher_key` bigint GENERATED ALWAYS AS (IF(`status` IN (0,4) AND `voucher_order_id` IS NOT NULL, `voucher_order_id`, NULL)) VIRTUAL COMMENT '在途券去重键（终态/无券恒 NULL 逃逸唯一索引）',
  `pay_time` datetime DEFAULT NULL COMMENT '支付时间',
  `finish_time` datetime DEFAULT NULL COMMENT '完成时间',
  `cancel_time` datetime DEFAULT NULL COMMENT '取消时间',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '下单时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_no` (`order_no`),
  UNIQUE KEY `uk_user_client_token` (`user_id`, `client_token`),
  UNIQUE KEY `uk_active_voucher` (`active_voucher_key`),
  KEY `idx_user_id` (`user_id`),
  KEY `idx_merchant_id` (`merchant_id`),
  KEY `idx_status_time` (`status`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商城订单表';

DROP TABLE IF EXISTS `trade_order_item`;
CREATE TABLE `trade_order_item` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `order_no` varchar(32) NOT NULL COMMENT '订单号',
  `merchant_id` bigint(20) NOT NULL COMMENT '商家ID',
  `product_id` bigint(20) NOT NULL COMMENT '商品ID',
  `product_name` varchar(64) NOT NULL COMMENT '商品名称（快照）',
  `product_image` varchar(255) DEFAULT NULL COMMENT '商品图片（快照）',
  `price` decimal(10,2) NOT NULL COMMENT '成交单价（快照）',
  `quantity` int NOT NULL COMMENT '购买数量',
  `subtotal` decimal(10,2) NOT NULL COMMENT '小计 = price * quantity',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`),
  KEY `idx_order_no` (`order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商城订单明细表';

DROP TABLE IF EXISTS `trade_order_status_log`;
CREATE TABLE `trade_order_status_log` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `order_no` varchar(32) NOT NULL COMMENT '订单号',
  `from_status` tinyint DEFAULT NULL COMMENT '原状态',
  `order_status` tinyint NOT NULL COMMENT '变更后状态',
  `operator` varchar(32) DEFAULT NULL COMMENT '操作人/系统',
  `remark` varchar(255) DEFAULT NULL COMMENT '说明',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',
  PRIMARY KEY (`id`),
  KEY `idx_order_no` (`order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单状态流转日志表';

-- 收货地址簿（增量脚本 migration/20260902c_user_address.sql）
DROP TABLE IF EXISTS `user_address`;
CREATE TABLE `user_address` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint(20) NOT NULL COMMENT '用户ID',
  `receiver_name` varchar(50) NOT NULL COMMENT '收货人',
  `receiver_phone` varchar(20) NOT NULL COMMENT '收货电话',
  `receiver_address` varchar(255) NOT NULL COMMENT '收货地址',
  `is_default` tinyint NOT NULL DEFAULT 0 COMMENT '是否默认 0:否 1:是',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='收货地址簿';

