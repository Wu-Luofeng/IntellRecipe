package com.springboot.intellrecipe.item.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.springboot.intellrecipe.common.entity.Product;
import com.springboot.intellrecipe.common.dto.ScrollResult;
import com.springboot.intellrecipe.common.dto.ProductDTO;

public interface ProductService extends IService<Product> {
    ScrollResult queryProductByMerchant(Long merchantId, Integer limit, Long lastId);

    ProductDTO getProductById(Long id);

    /**
     * 锁库存（下单未支付）。判断与扣减由一条带条件的 UPDATE 完成，并发安全。
     *
     * @return true=锁定成功；false=可用库存不足 / 已下架 / 商品不存在
     */
    boolean lockStock(Long productId, Integer qty);

    /** 释放锁定库存（取消 / 下单失败），总库存不变 */
    boolean releaseStock(Long productId, Integer qty);

    /** 确认扣减（支付成功），总库存与锁定库存同时减 */
    boolean confirmStock(Long productId, Integer qty);
}
