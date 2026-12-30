package com.springboot.intellrecipe.common.trace;

import feign.RequestInterceptor;
import feign.RequestTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Feign 出站拦截器：把当前线程 MDC 里的 traceId 塞进下游请求头。
 *
 * 这是"服务 A 调服务 B"时链路不断的关键——没有它，B 的日志会是另一个新 traceId。
 * 声明为全局 RequestInterceptor，所有 @FeignClient 自动生效，不需要逐个配置。
 */
@Component
@ConditionalOnClass(name = "feign.RequestInterceptor")
public class FeignTraceInterceptor implements RequestInterceptor {

    @Override
    public void apply(RequestTemplate template) {
        String traceId = TraceConstants.current();
        if (StringUtils.hasText(traceId)) {
            template.header(TraceConstants.TRACE_HEADER, traceId);
        }
    }
}
