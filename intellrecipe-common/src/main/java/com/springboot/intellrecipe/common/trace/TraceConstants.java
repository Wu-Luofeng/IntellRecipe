package com.springboot.intellrecipe.common.trace;

import cn.hutool.core.util.IdUtil;
import org.slf4j.MDC;

/**
 * 全链路追踪常量与工具。
 *
 * 设计要点：
 * 1. traceId 放在 MDC（SLF4J 的线程上下文），logback pattern 里用 %X{traceId} 输出，
 *    业务代码不需要在任何日志语句里手动拼 traceId。
 * 2. 跨进程传递走 HTTP header，跨线程传递靠显式快照（见 MdcTaskDecorator）。
 */
public final class TraceConstants {

    /** 跨进程传递 traceId 的 HTTP header 名 */
    public static final String TRACE_HEADER = "X-Trace-Id";

    /** MDC 中的 key，和 logback pattern 的 %X{traceId} 对应 */
    public static final String MDC_KEY = "traceId";

    /**
     * Reactor Context 中的 key（仅 WebFlux/网关使用）。
     *
     * 为什么需要它：MDC 底层是 ThreadLocal，而 Reactor 的请求会在 event-loop 线程间流转，
     * ThreadLocal 跟不过去。Reactor 为此提供了 Context —— 一个随数据流一起传播的不可变 Map，
     * 在整条流上共享，不受线程切换影响。
     *
     * 注意 InheritableThreadLocal / 普通 ThreadLocal 在这里都无效：
     * 前者只在"新建线程"时复制父线程的值，而 Reactor 的 event-loop 线程是复用的；
     * 后者更不用说。所以必须显式把 traceId 放进 Context。
     */
    public static final String CONTEXT_KEY = "traceId";

    private TraceConstants() {
    }

    /** 生成 16 位短 traceId，足够区分单次请求且日志更短 */
    public static String generate() {
        return IdUtil.fastSimpleUUID().substring(0, 16);
    }

    /** 把 traceId 绑定到当前线程 */
    public static void bind(String traceId) {
        if (traceId != null && !traceId.isEmpty()) {
            MDC.put(MDC_KEY, traceId);
        }
    }

    /** 读取当前线程的 traceId */
    public static String current() {
        return MDC.get(MDC_KEY);
    }

    /**
     * 读取当前线程的 traceId，没有则返回空串。
     * 用于 Redis 脚本参数、消息头等不允许 null 的场景。
     */
    public static String currentOrEmpty() {
        String traceId = MDC.get(MDC_KEY);
        return traceId == null ? "" : traceId;
    }

    /** 清理，必须在 finally 里调用，否则线程池复用会串味 */
    public static void clear() {
        MDC.remove(MDC_KEY);
    }
}
