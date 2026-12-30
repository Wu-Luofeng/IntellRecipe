package com.springboot.intellrecipe.voucher.task;

import com.springboot.intellrecipe.voucher.service.DeadLetterService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 死信清扫任务：每小时扫描一次，把创建超过 24 小时仍未处理的死信
 * 自动"放弃 + 补偿"（归还秒杀 Redis 库存、SREM 用户）。
 *
 * <p>
 * 为什么不能在消费失败时就补偿：死信可重放，提前归还库存会导致
 * "重放成功 = 没扣库存卖一张"（反向超卖）。补偿只属于"放弃"时刻。
 * </p>
 *
 * <p>
 * <b>已迁移到 XXL-JOB</b>，调度中心配置要点：
 * </p>
 * <ul>
 *   <li>JobHandler：{@code deadLetterSweepHandler}</li>
 *   <li>Cron：{@code 0 0 * * * ?}（每小时整点）</li>
 *   <li>阻塞处理策略：单机串行（清扫会遍历死信表，不能两轮叠着跑）</li>
 * </ul>
 *
 * <p>
 * <b>这个任务特别适合交给调度中心管的两个原因：</b>
 * 一是它一小时才跑一次，用本地定时器为了"一小时动一次"常驻一个线程池，性价比很低；
 * 二是它做的是"归还库存"这种有外部副作用的补偿动作，一旦真出问题，
 * 在调度中心页面上能看到"上一次什么时候跑的、跑了多久、成功还是失败、放弃了几条"，
 * 比在服务器上 grep 日志有用得多。
 * </p>
 */
@Slf4j
@Component
public class DeadLetterSweepTask {

    /** 死信保留期：超过该时长仍未处理的视为彻底放弃 */
    private static final int RETAIN_HOURS = 24;

    @Resource
    private DeadLetterService deadLetterService;

    @XxlJob("deadLetterSweepHandler")
    public void sweep() {
        long start = System.currentTimeMillis();
        try {
            int n = deadLetterService.abandonTimeoutDeadLetters(RETAIN_HOURS);
            long cost = System.currentTimeMillis() - start;
            if (n > 0) {
                log.warn("[DeadLetterSweep] 本轮自动放弃并补偿 {} 条超时死信，耗时 {}ms", n, cost);
            }
            // 无论有没有扫到都写执行日志：空了也说明"这一小时表里确实没有超期死信"，
            // 这本身就是有用的信息，能区分"没死信"和"任务压根没跑"
            XxlJobHelper.log("死信清扫完成：保留阈值 {} 小时，本轮放弃并补偿 {} 条，耗时 {}ms",
                    RETAIN_HOURS, n, cost);
        } catch (Exception e) {
            log.error("[DeadLetterSweep] 死信清扫任务异常", e);
            XxlJobHelper.handleFail("死信清扫失败：" + e.getMessage());
        }
    }
}
