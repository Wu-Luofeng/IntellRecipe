package com.springboot.intellrecipe.item.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.springboot.intellrecipe.common.entity.Cart;
import com.springboot.intellrecipe.common.dto.CartDTO;

import java.util.List;

public interface CartService extends IService<Cart> {

    /**
     * 添加商品到购物车（菜市场模式：按克称重）
     *
     * @param quantity 旧的按份数量（grams 为空时生效）
     * @param grams    购买克数（优先；不足最低起购按起购计，向上取整到步长）
     * @return 实际加入的克数
     */
    int addToCart(Long userId, Long productId, Integer quantity, Integer grams);

    /**
     * 修改购物车商品克数（最低起购 / 步长校验）
     */
    void updateGrams(Long userId, Long id, Integer grams);

    /**
     * 查询用户购物车列表
     */
    List<CartDTO> listMyCart(Long userId);

    /**
     * 修改购物车商品数量
     */
    void updateQuantity(Long userId, Long id, Integer quantity);

    /**
     * 修改选中状态
     */
    void updateSelected(Long userId, Long id, Integer selected);

    /**
     * 全选/取消全选
     */
    void updateAllSelected(Long userId, Integer selected);

    /**
     * 删除购物车商品
     */
    void removeItem(Long userId, Long id);

    /**
     * 批量删除购物车商品
     */
    void removeBatch(Long userId, List<Long> ids);

    /**
     * 清空购物车
     */
    void clearCart(Long userId);
}