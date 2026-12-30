package com.springboot.intellrecipe.item.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.springboot.intellrecipe.item.entity.TradeOrder;
import com.springboot.intellrecipe.item.mapper.TradeOrderMapper;
import com.springboot.intellrecipe.item.service.OrderService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 待支付订单超时自动关闭。
 *
 * <p>
 * 支付超时（默认 30 分钟）仍未支付的订单自动取消，并连带释放它占用的优惠券。
 * 不处理的话，未付款订单越积越多，券被一直占用，别人就用不了。
 * </p>
 *
 * <p>
 * <b>已从本地 {@code @Scheduled} 迁移到 XXL-JOB</b>（{@code orderExpireHandler}）。原因：
 * 这是几个定时任务里唯一"多实例会真出事"的一个——两个实例同时扫到同一批待关闭订单，
 * 都会去调取消；虽然取消本身是状态 CAS 推进、第二个推不动，但会刷一堆
 * "订单状态已变化"的 ERROR，排查线上问题时干扰极大。
 * </p>
 *
 * <p>
 * <b>阻塞策略必须配「单机串行」</b>：原来是 {@code fixedDelay=60s}（跑完再等 60 秒），
 * 换成 cron 之后是"每分钟整点触发"，如果某轮跑了 90 秒就会自己套自己。
 * </p>
 *
 * <p>
 * 单轮上限 50 笔：积压多的时候分多轮慢慢消化，不会一轮把数据库连接和线程占太久。
 * 处理失败的订单不打 {@code handleFail}，因为它下一轮还会被扫到、自动重试；
 * 只有"整体扫表都失败"（通常是数据库不可用）才判任务失败，让调度中心标红。
 * </p>
 */
@Component
public class OrderExpireTask {

    private static final Logger log = LoggerFactory.getLogger(OrderExpireTask.class);

    /** 待支付超时时间（分钟） */
    private static final int EXPIRE_MINUTES = 30;

    /** 单轮最多处理条数 */
    private static final int BATCH_LIMIT = 50;

    @Resource
    private OrderService orderService;

    @Resource
    private TradeOrderMapper tradeOrderMapper;

    @XxlJob("orderExpireHandler")
    public void expirePendingOrders() {
        List<TradeOrder> expired;
        try {
            expired = tradeOrderMapper.selectList(new LambdaQueryWrapper<TradeOrder>()
                    .eq(TradeOrder::getStatus, TradeOrder.STATUS_PENDING)
                    .lt(TradeOrder::getCreateTime, LocalDateTime.now().minusMinutes(EXPIRE_MINUTES))
                    .orderByAsc(TradeOrder::getCreateTime)
                    .last("limit " + BATCH_LIMIT));
        } catch (Exception e) {
            log.error("[超时关单] 扫描待关闭订单失败", e);
            XxlJobHelper.handleFail("扫描待关闭订单失败：" + e.getMessage());
            return;
        }

        if (expired.isEmpty()) {
            // 空轮是常态，只在执行日志留一行，不打应用日志
            XxlJobHelper.log("本轮无超时待支付订单");
            return;
        }

        log.info("[超时关单] 扫描到 {} 笔待关闭订单（超时阈值 {} 分钟）", expired.size(), EXPIRE_MINUTES);
        XxlJobHelper.log("本轮扫描到 {} 笔待关闭订单，超时阈值 {} 分钟，单轮上限 {}",
                expired.size(), EXPIRE_MINUTES, BATCH_LIMIT);

        int ok = 0;
        int failed = 0;
        for (TradeOrder order : expired) {
            try {
                orderService.cancel(order.getUserId(), order.getOrderNo());
                ok++;
                log.info("[超时关单] 自动取消成功。orderNo={}", order.getOrderNo());
            } catch (Exception e) {
                // 单笔失败不影响其余订单，也不判任务失败：下一轮还会扫到它
                failed++;
                log.error("[超时关单] 自动取消失败。orderNo={}", order.getOrderNo(), e);
            }
        }

        XxlJobHelper.log("本轮关单完成：成功 {} 笔，失败 {} 笔", ok, failed);
        if (failed > 0) {
            // 有失败就在调度中心页面标黄，方便发现"某批订单一直关不掉"这种系统性问题
            XxlJobHelper.handleFail("本轮有 " + failed + " 笔订单关单失败，详见应用日志");
        }
    }
}
