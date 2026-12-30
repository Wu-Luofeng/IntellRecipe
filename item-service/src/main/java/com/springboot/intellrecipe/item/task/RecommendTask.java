package com.springboot.intellrecipe.item.task;

import com.springboot.intellrecipe.item.service.IngredientService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 今日推荐食材。
 *
 * <p>
 * 两件事分开看：
 * </p>
 * <ul>
 *   <li><b>启动预热</b>：{@link ApplicationRunner}，服务起来后补一次，避免冷启动首页推荐是空的。
 *       这一半留在本地，因为它依赖"本进程刚启动"这个时机，跟调度中心没关系。</li>
 *   <li><b>每天刷新</b>：已迁到 XXL-JOB（{@code recommendRefreshHandler}），cron 在后台配
 *       {@code 0 0 3 * * ?}。迁它的原因是"每天凌晨要有人负责"这件事该由调度中心统一看管，
 *       进程重启不该重新触发一次日更。</li>
 * </ul>
 *
 * <p>
 * <b>顺带修掉一个隐患</b>：原实现是在 {@code run()} 里直接 {@code Thread.sleep(10秒)}。
 * {@code ApplicationRunner} 是跑在 Spring 的主启动线程上的，睡 10 秒等于把"启动完成"
 * 这件事硬生生推迟 10 秒——健康检查探针、注册中心上线、网关接流量全都被拖住。
 * 现在改成提交到异步线程去睡，主线程立刻往下走。
 * </p>
 */
@Component
public class RecommendTask implements ApplicationRunner {

    private static final Logger logger = LoggerFactory.getLogger(RecommendTask.class);

    /** 启动预热延迟（毫秒）：避开启动瞬间 ES 同步、连接池预热等资源争抢 */
    private static final long WARMUP_DELAY_MS = 10_000L;

    @Autowired
    private IngredientService ingredientService;

    /**
     * 启动预热：异步执行，绝不阻塞 Spring 主启动线程。
     *
     * <p>
     * 预热失败不影响服务可用性——首页推荐是"锦上添花"的功能，刷不出来就等凌晨的定时任务，
     * 所以这里只记 warn 不往外抛。
     * </p>
     */
    @Override
    public void run(ApplicationArguments args) {
        CompletableFuture.runAsync(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(WARMUP_DELAY_MS);
            } catch (InterruptedException e) {
                // 容器关闭时被打断，属于正常退出路径，直接放弃预热
                Thread.currentThread().interrupt();
                return;
            }
            logger.info("[RecommendTask] 服务启动，开始预热今日推荐食材...");
            try {
                ingredientService.refreshRecommend();
                logger.info("[RecommendTask] 启动预热完成");
            } catch (Exception e) {
                logger.warn("[RecommendTask] 启动预热失败，等待定时任务兜底", e);
            }
        });
    }

    /**
     * 每天凌晨 3 点刷新推荐食材（由 XXL-JOB 的 {@code recommendRefreshHandler} 触发）。
     *
     * <p>
     * 写 Redis 是覆盖式的，重复执行只会白跑一次，不会产生脏数据——所以这个任务在
     * 多实例下的风险等级最低。
     * </p>
     */
    @XxlJob("recommendRefreshHandler")
    public void refreshDailyRecommend() {
        XxlJobHelper.log("[RecommendTask] 开始刷新今日推荐食材");
        try {
            ingredientService.refreshRecommend();
            XxlJobHelper.log("[RecommendTask] 刷新完成");
            logger.info("[RecommendTask] 定时刷新完成");
        } catch (Exception e) {
            logger.error("[RecommendTask] 定时刷新失败", e);
            XxlJobHelper.handleFail("刷新推荐食材失败：" + e.getMessage());
        }
    }
}
