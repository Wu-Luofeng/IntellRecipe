package com.springboot.intellrecipe.item.task;

import com.springboot.intellrecipe.common.utils.CacheClient;
import com.springboot.intellrecipe.item.service.IngredientService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时把食材数据同步到 Elasticsearch。
 *
 * <p>
 * <b>每 10 秒触发一次"探测"，但不是每次都写 ES。</b>
 * 探测本身只跑一条聚合 SQL 算全表变更指纹，只有指纹真的变了（发生增删改）
 * 才会全量写一次索引 —— 具体见 {@code IngredientServiceImpl#syncEs()}。
 * </p>
 *
 * <p>
 * 这样设计的原因：如果每次触发都无条件 {@code saveAll}，ES 会为每条记录反复
 * 写入新版本并把旧版本标记删除（Lucene 段不可变，墓碑要等 merge 才回收）。
 * 实测 52 条数据、10 秒一次的频率，三天就堆出 135 万条墓碑、索引膨胀到 206MB。
 * 改成"高频探测 + 按需写入"后，既保留了数据变更后 10 秒内热更新的能力，
 * 又不会在数据没动的时候产生任何索引写入。
 * </p>
 *
 * <p>
 * <b>为什么它没迁到 XXL-JOB</b>：10 秒一次的频率对调度中心是灾难。调度中心每 5 秒扫一轮
 * 待触发任务，这种密度会把时间轮扫描和触发线程池长期占满；而且每次触发都是一次
 * HTTP 往返 + 一次带锁的数据库操作，收益极低（只是问一句"变了吗"）。
 * 集中式调度适合"每分钟以上的低频关键任务"，高频探测留本地、用分布式锁保证
 * 多实例只有一个在探测，是更合适的分工。
 * </p>
 *
 * <p>
 * ES 不可用时这里只记 warn，不影响主流程：搜索会自动降级到
 * MySQL ngram 全文索引（见 IngredientSearchChain）。
 * </p>
 */
@Component
public class EsSyncTask {

    private static final Logger logger = LoggerFactory.getLogger(EsSyncTask.class);

    /** 同步任务锁：同一时刻只允许一个实例真正去探测并写索引 */
    private static final String SYNC_LOCK_KEY = "lock:task:es-sync-ingredient";

    /**
     * 锁有效期（秒）。取值权衡：
     * 要大于任务最长耗时（一次指纹聚合 + 52 条 saveAll，正常几百毫秒），
     * 又要足够短，保证持锁实例万一被 kill，其他实例最多等这么久就能接手。
     * 60 秒 = 6 个触发周期，是个偏保守的折中。
     */
    private static final long SYNC_LOCK_TTL_SECONDS = 60L;

    @Autowired
    private IngredientService ingredientService;

    @Autowired
    private CacheClient cacheClient;

    /**
     * 每 10 秒探测一次。fixedRate 从上次开始执行算起；
     * initialDelay 延迟 30 秒，避免与启动时 ApplicationRunner 的首次同步重叠。
     *
     * <p>
     * <b>多实例语义</b>：抢锁成功才执行，抢不到直接跳过本轮（不排队）。
     * 跳过是合理的——10 秒后又是一轮，没必要等着上一轮跑完。
     * 这样即使起 5 个实例，同一时刻也只有 1 个在探测，不会出现
     * "两个实例各算各的指纹、可能都触发写索引"的浪费。
     * </p>
     *
     * <p>
     * 正常情况下（数据无变更）本方法只有一条聚合查询的开销，不打日志。
     * </p>
     */
    @Scheduled(fixedRate = 10 * 1000L, initialDelay = 30 * 1000L)
    public void syncIngredientToEs() {
        boolean executed = cacheClient.executeIfLocked(SYNC_LOCK_KEY, SYNC_LOCK_TTL_SECONDS, () -> {
            try {
                ingredientService.syncEs();
            } catch (Exception e) {
                // 单次失败不中断定时任务，下个周期自动重试
                logger.warn("[ScheduledSync] 定时同步失败，下次继续重试", e);
            }
        });
        if (!executed) {
            // 别的实例正在同步，本轮让给它。
            // 这里用 info 而不是 debug：单实例部署时这条永远不会出现，
            // 一旦出现就说明"当前有多个实例在抢同一个任务锁"，属于运维需要知道的事实，
            // 而不是开发期的细枝末节。
            logger.info("[ScheduledSync] 其他实例持有同步锁，本轮跳过");
        }
    }
}
