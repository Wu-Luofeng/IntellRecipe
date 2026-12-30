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
import java.util.List;

/**
 * 订单补偿任务（单表模型 + 线性退避）：
 * 扫描 status=处理中(4) 且退避窗口已到的订单（(status,create_time) 索引 + update_time 退避条件），
 * 走与 MQ 消费者相同的 processOrderCreate 幂等补做。
 * 退避规则：第 n 次失败后（retry_count=n，递增会刷新 update_time），
 * 需再等 (n+1)*BACKOFF_MINUTES 分钟才会被再次扫出；达重试上限由 Service 收敛为终态失败。
 *
 * <p>
 * <b>已从本地 {@code @Scheduled} 迁移到 XXL-JOB</b>，调度中心里任务配置要点：
 * </p>
 * <ul>
 *   <li>JobHandler：{@code orderCompensateHandler}</li>
 *   <li>Cron：{@code 0 0/1 * * * ?}（每分钟。注意别在注释里写星号加斜杠那种写法，会提前闭合块注释）</li>
 *   <li><b>阻塞处理策略必须选「单机串行」</b>。这个配置不是可选项：原来 {@code @Scheduled(fixedDelay=60s)}
 *       的语义是"上一次跑完再等 60 秒"，天然不会自己套自己；换成 cron 之后是"每分钟的整点触发"，
 *       如果某轮因为订单多跑了 90 秒，下一轮的触发点已经到了，选「并行」就会出现两个线程同时扫同一批订单。
 *       单机串行会让后到的触发排队等前一个跑完，语义才和原来对齐。</li>
 *   <li>路由策略：执行器只有一个实例时随便选；多实例时选「第一个」或「轮询」，靠数据库 CAS 保证只推进一次</li>
 * </ul>
 *
 * <p>
 * <b>幂等兜底没有变</b>：补偿状态全在 DB（订单表当本地消息表用 + 状态 CAS），
 * 所以即使调度重复触发、或多实例同时跑，也只会推进一次。调度器只是触发器，不是正确性的依赖。
 * </p>
 */
@Component
public class OrderCompensateTask {

    private static final Logger log = LoggerFactory.getLogger(OrderCompensateTask.class);

    /** 退避基数（分钟）：首次补偿 2 分钟后，第 n 次失败后等 (n+1)*2 分钟 */
    private static final int BACKOFF_MINUTES = 2;

    /** 单轮最多处理条数，避免某一轮把线程和数据库连接占太久 */
    private static final int BATCH_LIMIT = 50;

    @Resource
    private OrderService orderService;

    @Resource
    private TradeOrderMapper tradeOrderMapper;

    @XxlJob("orderCompensateHandler")
    public void compensateProcessingOrders() {
        // 线性退避：update_time 距今不足 (retry_count+1)*BACKOFF 分钟的订单本轮跳过
        List<TradeOrder> pendings;
        try {
            pendings = tradeOrderMapper.selectList(new LambdaQueryWrapper<TradeOrder>()
                    .eq(TradeOrder::getStatus, TradeOrder.STATUS_PROCESSING)
                    .apply("update_time < DATE_SUB(NOW(), INTERVAL (IFNULL(retry_count, 0) + 1) * "
                            + BACKOFF_MINUTES + " MINUTE)")
                    .orderByAsc(TradeOrder::getCreateTime)
                    .last("limit " + BATCH_LIMIT));
        } catch (Exception e) {
            // 连"扫出待补偿订单"这一步都失败，通常是数据库不可用，本轮直接判失败让调度中心标红
            log.error("[订单补偿] 扫描待补偿订单失败", e);
            XxlJobHelper.handleFail("扫描待补偿订单失败：" + e.getMessage());
            return;
        }

        if (pendings.isEmpty()) {
            // 空轮是常态（大多数分钟没有卡住的订单），这里只在执行日志里留一行，不打应用日志，避免刷屏
            XxlJobHelper.log("本轮无待补偿订单");
            return;
        }

        log.info("[订单补偿] 扫描到 {} 条“处理中”超时订单", pendings.size());
        XxlJobHelper.log("本轮扫描到 {} 条待补偿订单，上限 {}", pendings.size(), BATCH_LIMIT);

        int ok = 0;
        int converged = 0;
        int failed = 0;
        for (TradeOrder order : pendings) {
            try {
                orderService.processOrderCreate(order.getOrderNo());
                ok++;
            } catch (Exception e) {
                // processOrderCreate 对「业务性失败」（券不存在/不属于该用户、券不可用、余额或库存不足…）
                // 已经在内部收敛为终态(status=5)并释放了锁定库存与幂等键，这里再抛出只是为了通知调用方。
                // 对补偿任务来说，目标是「让订单离开处理中」，它已经离开了 → 本轮算达成，不该标红。
                // 只有「还停在处理中」（券服务超时等瞬时故障、或 markOrderFail 本身没成功）
                // 才是需要下轮按退避继续重试的技术失败。
                if (isStillProcessing(order.getOrderNo())) {
                    failed++;
                    log.error("[订单补偿] 执行异常，按退避策略下轮再试。orderNo={}, retryCount={}",
                            order.getOrderNo(), order.getRetryCount(), e);
                    // 逐笔记录到调度日志，这样在调度中心页面上能直接看到是哪几笔失败了，不用去翻服务器日志
                    XxlJobHelper.log("订单 " + order.getOrderNo() + " 补偿未完成（仍在处理中，下轮按退避重试）："
                            + e.getMessage());
                } else {
                    converged++;
                    log.warn("[订单补偿] 业务失败已收敛为终态，无需再补偿。orderNo={}, reason={}",
                            order.getOrderNo(), e.getMessage());
                    XxlJobHelper.log("订单 " + order.getOrderNo() + " 业务失败已收敛为终态，无需再补偿："
                            + e.getMessage());
                }
            }
        }

        XxlJobHelper.log("本轮补偿结束：成功 {} 笔，已收敛 {} 笔，待重试 {} 笔", ok, converged, failed);
        if (failed > 0) {
            // 只有「仍在处理中」才算失败：调度中心的失败率统计和告警是给技术故障用的，
            // 业务失败已经在上一行收敛掉了，混进来只会让告警失去意义。
            XxlJobHelper.handleFail("部分订单补偿未完成：" + failed + " 笔仍停留在处理中，成功 " + ok
                    + " 笔，已收敛 " + converged + " 笔");
        }
    }

    /** 订单是否仍停在「处理中」——补偿失败后据此区分「技术失败待重试」与「业务失败已收敛」 */
    private boolean isStillProcessing(String orderNo) {
        TradeOrder cur = tradeOrderMapper.selectOne(new LambdaQueryWrapper<TradeOrder>()
                .eq(TradeOrder::getOrderNo, orderNo)
                .last("limit 1"));
        return cur != null && cur.getStatus() != null && cur.getStatus() == TradeOrder.STATUS_PROCESSING;
    }
}
