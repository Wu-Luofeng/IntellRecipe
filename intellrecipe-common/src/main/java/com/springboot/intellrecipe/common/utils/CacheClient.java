package com.springboot.intellrecipe.common.utils;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.springboot.intellrecipe.common.dto.RedisData;
import com.springboot.intellrecipe.common.dto.ScrollResult;
import com.springboot.intellrecipe.common.trace.TraceConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;

@Slf4j
@Component
public class CacheClient {

    private final StringRedisTemplate stringRedisTemplate;

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = new ThreadPoolExecutor(
            10, 
            10, 
            0L, 
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(100), // 使用有界队列防止 OOM
            Executors.defaultThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy() // 拒绝策略
    );

    /** 锁的基础 TTL（秒）。看门狗每 TTL/3 续一次，重建线程卡住超过 TTL 也不会被别的线程抢锁 */
    private static final long LOCK_TTL_SECONDS = 10L;

    /**
     * 看门狗线程：独立于重建线程池。
     * 必须是另一个线程，否则重建线程被 DB 卡住时没人给它续期，看门狗就失去意义了。
     * daemon 是为了应用关停时不被它拖住。
     */
    private static final ScheduledThreadPoolExecutor LOCK_WATCHDOG_EXECUTOR =
            new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "cache-lock-watchdog");
                t.setDaemon(true);
                return t;
            });

    /**
     * 解锁脚本：value 等于自己的 token 才删。
     * 必须用 Lua，因为「GET 比对」和「DEL」如果分两条命令发，
     * 中间这一瞬间锁可能刚好过期被别人抢到，DEL 就会把别人的锁删掉。
     */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;

    /** 续期脚本：value 等于自己的 token 才 PEXPIRE，防止给别人的锁续命 */
    private static final DefaultRedisScript<Long> RENEW_SCRIPT;

    static {
        // cancel 掉的周期任务默认还赖在延时队列里，直到它下一次到期才被清除。
        // 重建本身很频繁（每次过期都来一轮），不设这个开关，队列里会攒一堆「已取消但还没到期」的节点。
        LOCK_WATCHDOG_EXECUTOR.setRemoveOnCancelPolicy(true);

        UNLOCK_SCRIPT = new DefaultRedisScript<>();
        UNLOCK_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then "
                        + "return redis.call('del', KEYS[1]) "
                        + "else return 0 end");
        UNLOCK_SCRIPT.setResultType(Long.class);

        RENEW_SCRIPT = new DefaultRedisScript<>();
        RENEW_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then "
                        + "return redis.call('pexpire', KEYS[1], ARGV[2]) "
                        + "else return 0 end");
        RENEW_SCRIPT.setResultType(Long.class);
    }

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public void set(String key, Object value, Long time, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }

    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit) {
        // 设置逻辑过期
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        // 写入Redis
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData));
    }


    public <R> R queryWithLogicalExpire(
            String key, String lockKey, Class<R> type, Supplier<R> dbFallback, Long time, TimeUnit unit) {
        // 1.从redis查询商铺缓存
        String json = stringRedisTemplate.opsForValue().get(key);
        // 2.判断是否存在
        if (StrUtil.isBlank(json)) {
            // 3.不存在，直接返回null或者查询数据库并建立缓存
            // 实际上逻辑过期通常假设热点key一直在缓存里
            R r = dbFallback.get();
            if (r != null && !isEmptyScrollResult(r)) {
                this.setWithLogicalExpire(key, r, time, unit);
            }
            return r;
        }
        // 3.命中，需要先把json反序列化为对象
        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        R r = JSONUtil.toBean((JSONObject) redisData.getData(), type);
        LocalDateTime expireTime = redisData.getExpireTime();
        // 4.判断是否过期
        if (expireTime.isAfter(LocalDateTime.now())) {
            // 5.未过期；若缓存的是「空列表」ScrollResult（常见于先访问页面后导数），丢弃并回源
            if (isEmptyScrollResult(r)) {
                stringRedisTemplate.delete(key);
                R fresh = dbFallback.get();
                if (fresh != null && !isEmptyScrollResult(fresh)) {
                    this.setWithLogicalExpire(key, fresh, time, unit);
                }
                return fresh != null ? fresh : r;
            }
            return r;
        }
        // 6.已过期，需要缓存重建
        // 6.1.生成持有者凭证：锁的 value 存 UUID，之后续期和解锁都靠它证明「这把锁是我的」
        String token = UUID.randomUUID().toString();
        // 6.2.获取互斥锁
        if (!tryLock(lockKey, token)) {
            // 没抢到，说明别人正在重建，直接返回旧数据，不阻塞请求
            return r;
        }
        // 6.3.抓一份当前请求的 traceId，显式传给重建线程
        //     线程池线程不继承调用方的 MDC，不显式传的话重建日志就是孤儿日志
        String traceId = TraceConstants.current();
        if (traceId == null) {
            // 没有上游上下文（比如定时任务触发），自己造一个，至少这次重建的几条日志能串起来
            traceId = TraceConstants.generate();
        }
        try {
            final String taskTraceId = traceId;
            CACHE_REBUILD_EXECUTOR.submit(
                    () -> rebuildAsync(key, lockKey, token, taskTraceId, dbFallback, time, unit));
        } catch (RejectedExecutionException e) {
            // 6.4.队列满被拒：任务压根没进线程池，锁必须在这里立刻还回去，
            //     否则任务体里的 finally 永远不会执行，锁白占 LOCK_TTL_SECONDS 秒
            log.warn("[缓存重建] 线程池拒绝任务，放弃本次重建, key={}", key);
            unlock(lockKey, token);
        }
        // 6.5.返回过期数据。逻辑过期的核心就是「先给旧的，重建在后台做」，请求线程不等重建
        return r;
    }

    /**
     * 后台重建。
     *
     * 之所以抽成独立方法：这里的「资源」有三对，必须成对启停，写在 Lambda 里很容易漏一个 finally
     * ① 看门狗 启动 / 取消
     * ② MDC traceId 绑定 / 清理（线程池线程是复用的，不清理会串到下一个任务）
     * ③ Redis 锁 获取（在外层）/ 释放
     */
    private <R> void rebuildAsync(String key, String lockKey, String token, String traceId,
                                  Supplier<R> dbFallback, Long time, TimeUnit unit) {
        ScheduledFuture<?> watchdog = startWatchdog(lockKey, token);
        TraceConstants.bind(traceId);
        try {
            R newR = dbFallback.get();
            if (newR != null && !isEmptyScrollResult(newR)) {
                this.setWithLogicalExpire(key, newR, time, unit);
            }
            log.debug("[缓存重建] 完成, key={}", key);
        } catch (Exception e) {
            // 这里不能往外抛：submit 提交的任务没有 Future 去 get，抛出去异常会被线程池直接吞掉，
            // 现场连堆栈都看不到。只能自己 log，然后把锁和 MDC 正常收尾。
            log.error("[缓存重建] 失败, key={}", key, e);
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            unlock(lockKey, token);
            TraceConstants.clear();
        }
    }

    /** 启动看门狗：每 TTL/3 续一次。起不来不致命，退化成固定 TTL */
    private ScheduledFuture<?> startWatchdog(String lockKey, String token) {
        long period = Math.max(1L, LOCK_TTL_SECONDS / 3);
        try {
            return LOCK_WATCHDOG_EXECUTOR.scheduleAtFixedRate(
                    () -> renew(lockKey, token), period, period, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            log.warn("[缓存重建] 看门狗调度失败，本次退化为固定 TTL, lockKey={}", lockKey);
            return null;
        }
    }

    private boolean tryLock(String key, String token) {
        Boolean flag = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, token, LOCK_TTL_SECONDS, TimeUnit.SECONDS);
        return BooleanUtil.isTrue(flag);
    }

    /** 续期。锁已经不是自己的（过期后被人抢了）就续不上，返回 0，等任务结束时自然不再续 */
    private void renew(String key, String token) {
        try {
            Long r = stringRedisTemplate.execute(RENEW_SCRIPT,
                    Collections.singletonList(key), token, String.valueOf(LOCK_TTL_SECONDS * 1000));
            if (r != null && r == 0L) {
                log.debug("[缓存重建] 锁已不属于当前重建线程，停止续期, key={}", key);
            }
        } catch (Exception e) {
            // 续期失败不能让重建线程挂掉，锁到点自动过期即可
            log.warn("[缓存重建] 续期异常, key={}", key, e);
        }
    }

    /** 解锁。Lua 里完成「比对 + 删除」，不会误删别人刚抢到的锁 */
    private void unlock(String key, String token) {
        try {
            stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), token);
        } catch (Exception e) {
            log.warn("[分布式锁] 解锁异常, key={}（锁会在 TTL 后自动过期）", key, e);
        }
    }

    // ── 定时任务级互斥 ──────────────────────────────────────────────────

    /**
     * 任务级互斥执行：<b>抢到锁才跑，抢不到立刻返回 false，不排队、不阻塞。</b>
     *
     * <p>
     * 和上面缓存重建锁的区别只在"抢不到之后干什么"：
     * 缓存重建是"抢不到就返回旧数据，让请求先走"；
     * 这里是"抢不到就跳过本轮"。
     * </p>
     *
     * <p>
     * 为什么跳过而不是排队：定时任务天然会再来一轮（10 秒后又是一次）。排队等着
     * 上一轮结束没有意义，反而会堆出一串补执行；跳过一轮的代价只是"这次没轮到我"。
     * </p>
     *
     * <p>
     * <b>这是替换 ShedLock 的最小实现</b>，不需要引入新依赖。它的能力边界要说清楚：
     * 只有"互斥"，没有"持久化补偿"——如果持锁实例在执行中途被 kill，
     * 锁要等到 TTL 过期才释放，这段时间其他实例都会跳过。
     * 所以 TTL 的取舍是：<b>要大于任务最长耗时，又要尽量短</b>。
     * </p>
     *
     * @param lockKey    锁 key，建议 {@code lock:task:<任务名>}
     * @param ttlSeconds 锁自动过期时间（秒）
     * @param action     抢到锁后执行的动作
     * @return true=本轮由当前实例执行；false=锁在别的实例手上，本轮跳过
     */
    public boolean executeIfLocked(String lockKey, long ttlSeconds, Runnable action) {
        // 和缓存重建同一套凭证机制：value 存 UUID，解锁时靠它证明"这锁是我的"
        String token = UUID.randomUUID().toString();
        Boolean got = stringRedisTemplate.opsForValue()
                .setIfAbsent(lockKey, token, ttlSeconds, TimeUnit.SECONDS);
        if (!BooleanUtil.isTrue(got)) {
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            // 哪怕 action 抛异常也要还锁，否则要白占一个 TTL
            unlock(lockKey, token);
        }
    }


    /** 空列表不写缓存、命中时视为脏数据需回源，避免「先空库访问」挡 30 分钟无数据。 */
    private static boolean isEmptyScrollResult(Object o) {
        if (!(o instanceof ScrollResult)) {
            return false;
        }
        ScrollResult sr = (ScrollResult) o;
        return sr.getList() == null || sr.getList().isEmpty();
    }
}
