package com.springboot.intellrecipe.voucher.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.springboot.intellrecipe.common.dto.MyVoucherDTO;
import com.springboot.intellrecipe.common.dto.Result;
import com.springboot.intellrecipe.common.dto.VoucherOrderDTO;
import com.springboot.intellrecipe.common.entity.Voucher;
import com.springboot.intellrecipe.common.entity.VoucherOrder;
import com.springboot.intellrecipe.common.utils.RedisIdWorker;
import com.springboot.intellrecipe.common.utils.UserHolder;
import com.springboot.intellrecipe.voucher.mapper.VoucherOrderMapper;
import com.springboot.intellrecipe.voucher.service.SeckillVoucherService;
import com.springboot.intellrecipe.voucher.service.VoucherOrderService;
import com.springboot.intellrecipe.voucher.service.VoucherService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.springboot.intellrecipe.api.dto.VoucherReleaseDTO;
import com.springboot.intellrecipe.api.dto.VoucherBriefDTO;
import com.springboot.intellrecipe.api.dto.VoucherPrecheckDTO;

import com.springboot.intellrecipe.api.dto.VoucherUseDTO;
import java.math.BigDecimal;
import java.math.RoundingMode;


@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements VoucherOrderService {

    @Resource
    private SeckillVoucherService seckillVoucherService;

    @Resource
    private VoucherService voucherService;

    @Resource
    private RedisIdWorker redisIdWorker;

    @Override
    @Transactional
    public Long purchaseVoucher(Long voucherId) {
        // 1. 查询优惠券
        Voucher voucher = voucherService.getById(voucherId);
        if (voucher == null) {
            throw new RuntimeException("优惠券不存在！");
        }

        // 2. 秒杀券逻辑
        if (voucher.getType() == 1) {
            return seckillVoucherService.seckillVoucher(voucherId);
        }

        // 3. 普通券逻辑：同步落库，避免 MQ 异常时接口成功但无订单
        Long userId = UserHolder.getUser().getId();
        if (userId == null) {
            throw new RuntimeException("请先登录");
        }
        long orderId = redisIdWorker.nextId("order");
        VoucherOrderDTO orderDTO = new VoucherOrderDTO();
        orderDTO.setOrderId(orderId);
        orderDTO.setUserId(userId);
        orderDTO.setVoucherId(voucherId);
        orderDTO.setType(0);

        createVoucherOrder(orderDTO);
        return orderId;
    }

    @Override
    @Transactional
    public void createVoucherOrder(VoucherOrderDTO voucherOrderDTO) {
        Long userId = voucherOrderDTO.getUserId();
        Long voucherId = voucherOrderDTO.getVoucherId();
        Integer type = voucherOrderDTO.getType();

        if (userId == null) {
            throw new RuntimeException("订单用户ID为空，请重新登录");
        }

        // 幂等：订单已存在则直接返回
        if (getById(voucherOrderDTO.getOrderId()) != null) {
            return;
        }

        // 1. 扣减库存 (秒杀券)
        boolean success = true;
        if (type == 1) {
            success = seckillVoucherService.deductStock(voucherId);
            if (!success) {
                // 抛出异常以触发MQ的消费失败（进入死信队列进行重试或人工干预）
                throw new RuntimeException("扣减库存失败，数据库操作未生效");
            }
        }

        // 2. 保存订单
        if (success) {
            LocalDateTime now = LocalDateTime.now();
            VoucherOrder voucherOrder = new VoucherOrder();
            voucherOrder.setId(voucherOrderDTO.getOrderId());
            voucherOrder.setUserId(userId);
            voucherOrder.setVoucherId(voucherId);
            // 冗余券类型：秒杀券(1)参与 uk_seckill_dedup 一人一单约束，普通券(0)生成 NULL 逃逸
            voucherOrder.setVoucherType(type);
            voucherOrder.setPayType(1);
            voucherOrder.setStatus(1);
            voucherOrder.setCreateTime(now);
            voucherOrder.setUpdateTime(now);

            // 设置过期时间 = 创建时间 + 有效期
            Voucher voucher = voucherService.getById(voucherId);
            if (voucher != null && voucher.getValidityDays() != null && voucher.getValidityDays() > 0) {
                voucherOrder.setExpireTime(now.plusDays(voucher.getValidityDays()));
            }

            save(voucherOrder);
        }
    }

    @Override
    public Result queryMyVouchers() {
        Long userId = UserHolder.getUser().getId();

        // 惰性过期：先将已过期的优惠券状态置为0
        baseMapper.updateExpiredVouchers();

        // 只展示「还能用」的券：1=待支付、2=已支付未核销。
        // 这里必须和 {@link #queryUsableByShop} 用同一套判定，否则会出现
        // 「券在列表里看不到、下单时又能选中」的错位——取消订单退券后
        // releaseVoucher 把状态从 3 置回 2，若此处只留 1，券就凭空消失了。
        // 过滤掉的：0=已过期、3=已核销、4=已取消、5=退款中、6=已退款。
        List<MyVoucherDTO> vouchers = baseMapper.selectMyVouchers(userId);
        List<MyVoucherDTO> activeVouchers = vouchers.stream()
                .filter(v -> v.getStatus() != null && (v.getStatus() == 1 || v.getStatus() == 2))
                .collect(Collectors.toList());
        return Result.ok(activeVouchers);
    }

    @Override
    public Result queryUsableByShop(Long userId, Long shopId) {
        // 惰性过期：将已过期的券置为 status=0
        baseMapper.updateExpiredVouchers();
        List<MyVoucherDTO> vouchers = baseMapper.selectMyVouchers(userId);
        LocalDateTime now = LocalDateTime.now();
        List<MyVoucherDTO> usable = vouchers.stream()
                .filter(v -> v.getStatus() != null && (v.getStatus() == 1 || v.getStatus() == 2))
                .filter(v -> v.getShopId() != null && v.getShopId().equals(shopId))
                .filter(v -> v.getExpireTime() == null || v.getExpireTime().isAfter(now))
                .collect(Collectors.toList());
        return Result.ok(usable);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal useVoucher(VoucherUseDTO dto) {
        if (dto == null || dto.getUserId() == null || dto.getVoucherOrderId() == null) {
            throw new RuntimeException("核销参数缺失");
        }
        VoucherOrder vo = getById(dto.getVoucherOrderId());
        // 两种语义必须分开报：「券查不到」是数据问题（被删/传错 id），「不属于你」是越权或串号，
        // 合并成一句话时线上只能看到"不存在或不属于"，排查方向完全没法收敛。
        if (vo == null) {
            throw new RuntimeException("优惠券不存在");
        }
        if (!vo.getUserId().equals(dto.getUserId())) {
            throw new RuntimeException("优惠券不属于当前用户");
        }
        LocalDateTime now = LocalDateTime.now();

        // 已核销：幂等——同订单号重复调用返回原抵扣额；否则视为已被其它订单占用
        if (vo.getStatus() != null && vo.getStatus() == 3) {
            if (dto.getOrderNo() != null && dto.getOrderNo().equals(vo.getUsedOrderNo())) {
                return discountOf(dto.getVoucherOrderId());
            }
            throw new RuntimeException("优惠券已被使用");
        }
        if (vo.getStatus() == null || (vo.getStatus() != 1 && vo.getStatus() != 2)) {
            throw new RuntimeException("优惠券状态不可用");
        }
        if (vo.getExpireTime() != null && !vo.getExpireTime().isAfter(now)) {
            throw new RuntimeException("优惠券已过期");
        }
        if (dto.getOrderNo() == null || dto.getShopId() == null) {
            throw new RuntimeException("缺少关联订单号或商家信息");
        }

        Voucher voucher = voucherService.getById(vo.getVoucherId());
        if (voucher == null) {
            throw new RuntimeException("优惠券模板不存在");
        }
        if (!voucher.getShopId().equals(dto.getShopId())) {
            throw new RuntimeException("该优惠券不适用于本商家订单");
        }
        // 满减门槛校验（actual_value 单位：分）
        if (voucher.getActualValue() != null && voucher.getActualValue() > 0) {
            BigDecimal orderAmount = dto.getOrderAmount() == null ? BigDecimal.ZERO : dto.getOrderAmount();
            if (orderAmount.multiply(BigDecimal.valueOf(100)).compareTo(BigDecimal.valueOf(voucher.getActualValue())) < 0) {
                throw new RuntimeException("订单金额未达到优惠券使用门槛");
            }
        }

        // 原子核销：并发下仅一笔成功（status∈{1,2} 且未被使用）
        boolean updated = update(new LambdaUpdateWrapper<VoucherOrder>()
                .eq(VoucherOrder::getId, vo.getId())
                .eq(VoucherOrder::getUserId, vo.getUserId())
                .in(VoucherOrder::getStatus, 1, 2)
                .isNull(VoucherOrder::getUsedOrderNo)
                .set(VoucherOrder::getStatus, 3)
                .set(VoucherOrder::getUseTime, now)
                .set(VoucherOrder::getUsedOrderNo, dto.getOrderNo()));
        if (!updated) {
            VoucherOrder latest = getById(vo.getId());
            if (latest != null && dto.getOrderNo().equals(latest.getUsedOrderNo())) {
                return discountOf(dto.getVoucherOrderId());
            }
            throw new RuntimeException("优惠券已被使用");
        }
        return discountOf(dto.getVoucherOrderId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void releaseVoucher(VoucherReleaseDTO dto) {
        if (dto == null || dto.getUserId() == null || dto.getVoucherOrderId() == null) {
            throw new RuntimeException("退券参数缺失");
        }
        VoucherOrder vo = getById(dto.getVoucherOrderId());
        // 两种语义必须分开报：「券查不到」是数据问题（被删/传错 id），「不属于你」是越权或串号，
        // 合并成一句话时线上只能看到"不存在或不属于"，排查方向完全没法收敛。
        if (vo == null) {
            throw new RuntimeException("优惠券不存在");
        }
        if (!vo.getUserId().equals(dto.getUserId())) {
            throw new RuntimeException("优惠券不属于当前用户");
        }
        if (vo.getStatus() == null || vo.getStatus() != 3) {
            // 未核销 / 已退回：幂等放行
            return;
        }
        if (dto.getOrderNo() == null || !dto.getOrderNo().equals(vo.getUsedOrderNo())) {
            throw new RuntimeException("该券未核销到指定订单，不允许退回");
        }
        update(new LambdaUpdateWrapper<VoucherOrder>()
                .eq(VoucherOrder::getId, vo.getId())
                .eq(VoucherOrder::getUserId, vo.getUserId())
                .eq(VoucherOrder::getStatus, 3)
                .set(VoucherOrder::getStatus, 2)
                .set(VoucherOrder::getUseTime, null)
                .set(VoucherOrder::getUsedOrderNo, null));
    }

    /**
     * 计算某张券的抵扣金额（元）：actual_value（分）÷100。
     * <p>
     * <b>必须用 actual_value（券面抵扣额），不能用 pay_value（买券时付的钱）。</b>
     * 两者语义完全不同，秒杀券的典型形态就是「花 20 元买一张面值 50 元的券」：
     * {@code pay_value=2000}、{@code actual_value=5000}。
     * <ul>
     *   <li>按 pay_value 抵扣 → 用户到手只减 20 元，30 元凭空蒸发，属资损；</li>
     *   <li>对 {@code actual_value=0} 的赠券（无门槛免单/试用券），pay_value 却可能大于 0，
     *       会倒贴出本来不该有的优惠。</li>
     * </ul>
     * 且 {@link #useVoucher} 的门槛判定用的也是 actual_value，
     * 「门槛按一个字段、抵扣按另一个字段」会让满减规则自相矛盾，两边必须同源。
     */
    private BigDecimal discountOf(Long voucherOrderId) {
        VoucherOrder vo = getById(voucherOrderId);
        Voucher voucher = vo == null ? null : voucherService.getById(vo.getVoucherId());
        if (voucher == null || voucher.getActualValue() == null || voucher.getActualValue() <= 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(voucher.getActualValue())
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    @Override
    public VoucherBriefDTO precheck(VoucherPrecheckDTO dto) {
        if (dto == null || dto.getUserId() == null || dto.getVoucherOrderId() == null) {
            throw new RuntimeException("校验参数缺失");
        }
        VoucherOrder vo = getById(dto.getVoucherOrderId());
        // 两种语义必须分开报：「券查不到」是数据问题（被删/传错 id），「不属于你」是越权或串号，
        // 合并成一句话时线上只能看到"不存在或不属于"，排查方向完全没法收敛。
        if (vo == null) {
            throw new RuntimeException("优惠券不存在");
        }
        if (!vo.getUserId().equals(dto.getUserId())) {
            throw new RuntimeException("优惠券不属于当前用户");
        }
        if (vo.getStatus() == null || (vo.getStatus() != 1 && vo.getStatus() != 2)) {
            throw new RuntimeException("优惠券不可用");
        }
        if (vo.getExpireTime() != null && !vo.getExpireTime().isAfter(LocalDateTime.now())) {
            throw new RuntimeException("优惠券已过期");
        }
        Voucher voucher = voucherService.getById(vo.getVoucherId());
        if (voucher == null) {
            throw new RuntimeException("优惠券模板不存在");
        }
        VoucherBriefDTO brief = new VoucherBriefDTO();
        brief.setVoucherOrderId(vo.getId());
        brief.setVoucherId(voucher.getId());
        brief.setShopId(voucher.getShopId());
        brief.setTitle(voucher.getTitle());
        brief.setPayValue(voucher.getPayValue());
        brief.setActualValue(voucher.getActualValue());
        brief.setType(voucher.getType());
        brief.setStatus(vo.getStatus());
        brief.setExpireTime(vo.getExpireTime());
        return brief;
    }
}