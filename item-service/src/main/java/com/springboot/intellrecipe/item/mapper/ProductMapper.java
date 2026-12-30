package com.springboot.intellrecipe.item.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.springboot.intellrecipe.common.entity.Product;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ProductMapper extends BaseMapper<Product> {

    /**
     * 物理删除（绕过逻辑删除，真正从数据库中删除记录）
     */
    @Delete("DELETE FROM product WHERE id = #{id}")
    int physicalDeleteById(@Param("id") Long id);

    /**
     * 锁库存（下单未支付）：判断与扣减在同一条 SQL 里完成。
     *
     * <p>关键在于 {@code stock - lock_stock >= #{qty}} 写在 WHERE 上：数据库对这一行的更新
     * 天然串行，并发时后到的那条会因为可用库存不足而影响行数为 0，应用层据此判定"库存不足"。
     * 若写成"先 select 查余量、再 update 扣减"，两步之间就是超卖窗口 —— 查得再快也堵不住。
     *
     * <p>{@code status = 1} 顺带挡住"查询后被下架"的并发。
     * {@code deleted = 0} 必须手写：自定义 SQL 不走 MyBatis-Plus 的逻辑删除拦截。
     *
     * @return 影响行数，0 表示库存不足 / 已下架 / 不存在
     */
    @Update("UPDATE product SET lock_stock = lock_stock + #{qty} "
            + "WHERE id = #{id} AND deleted = 0 AND status = 1 "
            + "AND stock - lock_stock >= #{qty}")
    int lockStock(@Param("id") Long id, @Param("qty") Integer qty);

    /**
     * 释放锁定库存（取消 / 下单失败）：把占位还回去，总库存不变。
     *
     * <p>带 {@code lock_stock >= #{qty}} 防御，重复释放时影响行数为 0 而不是把列扣成负数。
     */
    @Update("UPDATE product SET lock_stock = lock_stock - #{qty} "
            + "WHERE id = #{id} AND lock_stock >= #{qty}")
    int releaseStock(@Param("id") Long id, @Param("qty") Integer qty);

    /**
     * 确认扣减（支付成功）：总库存与锁定库存同时减，两列始终同步变化。
     *
     * <p>不校验 status：支付发生在下单之后，商品中途下架不应导致已付款订单回滚。
     */
    @Update("UPDATE product SET stock = stock - #{qty}, lock_stock = lock_stock - #{qty} "
            + "WHERE id = #{id} AND stock >= #{qty} AND lock_stock >= #{qty}")
    int confirmStock(@Param("id") Long id, @Param("qty") Integer qty);
}
