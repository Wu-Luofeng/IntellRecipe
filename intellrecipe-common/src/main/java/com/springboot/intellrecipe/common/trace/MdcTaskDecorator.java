package com.springboot.intellrecipe.common.trace;

import org.springframework.core.task.TaskDecorator;

/**
 * 线程池装饰器：提交任务时抓一份 traceId 快照，执行线程里回放，跑完恢复。
 *
 * MDC 是 ThreadLocal 的，线程池复用线程会导致：
 * 1. 子线程看不到父线程的 traceId（异步任务日志断链）；
 * 2. 上一个任务残留的 traceId 污染下一个任务（串味）。
 * 所以必须"提交时捕获 + 执行时绑定 + 结束清理"三件套。
 *
 * 用法：给 ThreadPoolTaskExecutor 设置 setTaskDecorator(new MdcTaskDecorator())。
 */
public class MdcTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable runnable) {
        String traceId = TraceConstants.current();
        return () -> {
            try {
                if (traceId != null) {
                    TraceConstants.bind(traceId);
                }
                runnable.run();
            } finally {
                TraceConstants.clear();
            }
        };
    }
}
