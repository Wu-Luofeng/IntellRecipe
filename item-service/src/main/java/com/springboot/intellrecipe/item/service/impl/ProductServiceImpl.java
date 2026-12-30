package com.springboot.intellrecipe.item.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.springboot.intellrecipe.common.dto.ProductDTO;
import com.springboot.intellrecipe.common.dto.ScrollResult;
import com.springboot.intellrecipe.common.entity.Product;
import com.springboot.intellrecipe.item.mapper.ProductMapper;
import com.springboot.intellrecipe.item.service.ProductService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class ProductServiceImpl extends ServiceImpl<ProductMapper, Product> implements ProductService {

    @Override
    public ScrollResult queryProductByMerchant(Long merchantId, Integer limit, Long lastId) {
        // 1. 构建查询条件
        LambdaQueryWrapper<Product> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Product::getMerchantId, merchantId)
                .eq(Product::getStatus, 1); // 只查上架商品

        // 滚动分页核心逻辑: WHERE id < lastId ORDER BY id DESC LIMIT limit
        if (lastId != null) {
            wrapper.lt(Product::getId, lastId);
        }
        wrapper.orderByDesc(Product::getId)
                .last("LIMIT " + limit);

        // 2. 查询数据库
        List<Product> list = list(wrapper);

        // 3. 转换为 DTO
        List<ProductDTO> dtos = list.stream()
                .map(this::toDTO)
                .collect(Collectors.toList());

        // 4. 计算下一次的游标 (minId)
        Long minId = null;
        if (!list.isEmpty()) {
            // 获取列表中最后一个元素的 ID 作为下一次查询的 lastId
            minId = list.get(list.size() - 1).getId();
        }

        // 5. 封装并返回 ScrollResult
        return new ScrollResult(dtos, minId, list.size());
    }

    @Override
    public ProductDTO getProductById(Long id) {
        // 1. 获取 Product 对象
        Product product = this.getById(id);
        if (product == null) {
            return null;
        }

        // 2. 返回 DTO
        return toDTO(product);
    }

    /**
     * 实体 → DTO。
     *
     * <p>对外暴露的 {@code stock} 是**可用库存**（总库存 − 锁定库存），而不是表里的 stock 列。
     * 用户看到的、能下单的数量必须是可用的；被未支付订单占着的那部分不能算进去，
     * 否则页面显示有货、下单却报库存不足。锁定库存是对内账务概念，不下发。
     */
    private ProductDTO toDTO(Product product) {
        ProductDTO dto = BeanUtil.copyProperties(product, ProductDTO.class);
        int stock = product.getStock() == null ? 0 : product.getStock();
        int locked = product.getLockStock() == null ? 0 : product.getLockStock();
        dto.setStock(Math.max(stock - locked, 0));
        return dto;
    }

    @Override
    public boolean lockStock(Long productId, Integer qty) {
        if (productId == null || qty == null || qty <= 0) {
            return false;
        }
        return baseMapper.lockStock(productId, qty) > 0;
    }

    @Override
    public boolean releaseStock(Long productId, Integer qty) {
        if (productId == null || qty == null || qty <= 0) {
            return false;
        }
        return baseMapper.releaseStock(productId, qty) > 0;
    }

    @Override
    public boolean confirmStock(Long productId, Integer qty) {
        if (productId == null || qty == null || qty <= 0) {
            return false;
        }
        return baseMapper.confirmStock(productId, qty) > 0;
    }
}
