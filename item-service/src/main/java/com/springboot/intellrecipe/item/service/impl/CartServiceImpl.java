package com.springboot.intellrecipe.item.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.springboot.intellrecipe.common.dto.CartDTO;
import com.springboot.intellrecipe.common.entity.Cart;
import com.springboot.intellrecipe.common.entity.Product;
import com.springboot.intellrecipe.item.mapper.CartMapper;
import com.springboot.intellrecipe.item.service.CartService;
import com.springboot.intellrecipe.item.service.ProductService;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class CartServiceImpl extends ServiceImpl<CartMapper, Cart> implements CartService {

    @Resource
    private ProductService productService;

    @Override
    public int addToCart(Long userId, Long productId, Integer quantity, Integer grams) {
        // 1. 查询商品信息
        Product product = productService.getById(productId);
        if (product == null) {
            throw new RuntimeException("商品不存在");
        }
        if (product.getStatus() == null || product.getStatus() != 1) {
            throw new RuntimeException("商品已下架");
        }

        int min = product.getMinGrams() != null && product.getMinGrams() > 0 ? product.getMinGrams() : 100;
        int step = product.getStepGrams() != null && product.getStepGrams() > 0 ? product.getStepGrams() : 10;
        // 本次想加多少克（兼容旧的按份加购：1 份 = 100g），只按步长向上取整，不先按起购补足
        int want;
        if (grams != null && grams > 0) {
            want = grams;
        } else {
            int q = (quantity == null || quantity < 1) ? 1 : quantity;
            int weight = product.getWeight() != null && product.getWeight().intValue() > 0
                    ? product.getWeight().intValue() : 100;
            want = q * weight;
        }
        want = stepUp(want, step);

        // 2. 查询购物车是否已有该商品
        Cart existing = this.getOne(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .eq(Cart::getProductId, productId));
        int oldGrams = 0;
        if (existing != null) {
            oldGrams = existing.getGrams() != null ? existing.getGrams()
                    : (existing.getQuantity() == null ? 0 : existing.getQuantity() * 100);
        }
        // 3. 累加后的总克数：首次加购不足最低起购要补足；已有库存时在原有基础上累加，但总量不低于起购
        int total = Math.max(oldGrams + want, min);
        total = stepUp(total, step);
        int addGrams = total - oldGrams;

        // 4. 可售库存 = stock - lock_stock（库存单位：克）
        int stock = product.getStock() == null ? 0 : product.getStock();
        int locked = product.getLockStock() == null ? 0 : product.getLockStock();
        if (stock - locked < total) {
            throw new RuntimeException("库存不足：" + product.getName() + " 仅剩 " + Math.max(stock - locked, 0) + "g");
        }

        if (existing != null) {
            // 已存在，克数累加
            existing.setGrams(total);
            existing.setQuantity(ceilUnits(total));
            // 更新商品快照（防止商品信息变更）
            existing.setProductName(product.getName());
            existing.setProductImage(product.getImage());
            existing.setProductPrice(product.getPrice());
            existing.setMerchantId(product.getMerchantId());
            this.updateById(existing);
        } else {
            // 不存在，新增
            Cart cart = new Cart()
                    .setUserId(userId)
                    .setProductId(productId)
                    .setMerchantId(product.getMerchantId())
                    .setProductName(product.getName())
                    .setProductImage(product.getImage())
                    .setProductPrice(product.getPrice())
                    .setQuantity(ceilUnits(total))
                    .setGrams(total)
                    .setSelected(1);
            this.save(cart);
        }
        return addGrams;
    }

    /** 按步长向上取整 */
    private static int stepUp(int grams, int stepGrams) {
        if (stepGrams > 1) {
            return ((grams + stepGrams - 1) / stepGrams) * stepGrams;
        }
        return grams;
    }

    /** 克数归一：不足起购按起购，向上取整到步长 */
    private static int normGrams(int grams, int minGrams, int stepGrams) {
        int g = Math.max(grams, minGrams);
        if (stepGrams > 1) {
            g = ((g + stepGrams - 1) / stepGrams) * stepGrams;
        }
        return g;
    }

    private static int ceilUnits(int grams) {
        return Math.max(1, (grams + 99) / 100);
    }

    @Override
    public List<CartDTO> listMyCart(Long userId) {
        List<Cart> list = this.list(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .orderByDesc(Cart::getCreateTime));
        return list.stream().map(cart -> {
            CartDTO dto = BeanUtil.copyProperties(cart, CartDTO.class);
            if (cart.getGrams() != null) {
                // 菜市场模式：小计 = 元/100g * 克数 / 100
                if (cart.getProductPrice() != null) {
                    dto.setSubtotal(cart.getProductPrice()
                            .multiply(new BigDecimal(cart.getGrams()))
                            .divide(new BigDecimal(100), 2, BigDecimal.ROUND_HALF_UP));
                }
                Product p = productService.getById(cart.getProductId());
                if (p != null) {
                    dto.setMinGrams(p.getMinGrams());
                    dto.setStepGrams(p.getStepGrams());
                }
            } else if (cart.getProductPrice() != null && cart.getQuantity() != null) {
                dto.setSubtotal(cart.getProductPrice().multiply(new BigDecimal(cart.getQuantity())));
            }
            return dto;
        }).collect(Collectors.toList());
    }

    @Override
    public void updateQuantity(Long userId, Long id, Integer quantity) {
        if (quantity == null || quantity < 1) {
            throw new RuntimeException("数量必须大于0");
        }
        // 旧接口按"份"修改：1 份 = 100g（菜市场模式下等价于 grams = quantity * 100）
        Cart cart = this.getOne(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getId, id).eq(Cart::getUserId, userId));
        if (cart == null) {
            throw new RuntimeException("购物车商品不存在");
        }
        int grams = quantity * 100;
        this.update(new LambdaUpdateWrapper<Cart>()
                .eq(Cart::getId, id)
                .eq(Cart::getUserId, userId)
                .set(Cart::getQuantity, quantity)
                .set(Cart::getGrams, grams));
    }

    @Override
    public void updateGrams(Long userId, Long id, Integer grams) {
        if (grams == null || grams <= 0) {
            throw new RuntimeException("克数必须大于0");
        }
        Cart cart = this.getOne(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getId, id).eq(Cart::getUserId, userId));
        if (cart == null) {
            throw new RuntimeException("购物车商品不存在");
        }
        Product p = productService.getById(cart.getProductId());
        int min = p != null && p.getMinGrams() != null && p.getMinGrams() > 0 ? p.getMinGrams() : 100;
        int step = p != null && p.getStepGrams() != null && p.getStepGrams() > 0 ? p.getStepGrams() : 10;
        int g = normGrams(grams, min, step);
        this.update(new LambdaUpdateWrapper<Cart>()
                .eq(Cart::getId, id)
                .eq(Cart::getUserId, userId)
                .set(Cart::getGrams, g)
                .set(Cart::getQuantity, ceilUnits(g)));
    }

    @Override
    public void updateSelected(Long userId, Long id, Integer selected) {
        this.update(new LambdaUpdateWrapper<Cart>()
                .eq(Cart::getId, id)
                .eq(Cart::getUserId, userId)
                .set(Cart::getSelected, selected));
    }

    @Override
    public void updateAllSelected(Long userId, Integer selected) {
        this.update(new LambdaUpdateWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .set(Cart::getSelected, selected));
    }

    @Override
    public void removeItem(Long userId, Long id) {
        this.remove(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getId, id)
                .eq(Cart::getUserId, userId));
    }

    @Override
    public void removeBatch(Long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        this.remove(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .in(Cart::getId, ids));
    }

    @Override
    public void clearCart(Long userId) {
        this.remove(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId));
    }
}