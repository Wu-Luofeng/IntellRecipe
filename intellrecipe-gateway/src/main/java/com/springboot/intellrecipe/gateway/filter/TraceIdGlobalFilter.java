package com.springboot.intellrecipe.gateway.filter;

import com.springboot.intellrecipe.common.trace.TraceConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 网关全链路追踪入口（WebFlux 版本）。
 *
 * <pre>
 * 一、为什么不能复用 common 里的 TraceIdFilter
 * Gateway 基于 WebFlux（Netty + Reactor），没有 Servlet 容器，Servlet Filter 不生效；
 * 而且一个请求会在线程间流转，MDC（ThreadLocal）跟不过去，框架日志的 %X{traceId} 是空的。
 *
 * 二、网关这一层做三件事
 * 1. 生成 / 沿用 traceId，写进转发给下游的请求头（下游 Servlet 服务能直接接住）；
 * 2. 响应头回写，方便前端和抓包定位问题；
 * 3. 打一行带 traceId 的访问日志 —— 靠 doOnEach 里显式 bind，不依赖 MDC 自动传播。
 *
 * 三、为什么是"显式传递"而不是全局 Hook
 * 曾尝试 Hooks.onEachOperator 做全局 MDC 还原（Micrometer Context Propagation 的思路），
 * 但 Reactor 要求包装后的对象必须仍是 Flux/Mono：Spring Cloud Gateway 内部有 (Flux) 强转，
 * 返回自定义 Publisher 会直接 ClassCastException；而 Reactor 3.4 的 Flux 又没有 lift()，
 * 要实现就得自己继承 Flux 写子类，侵入性过大。
 * 结论：只在需要打日志的地方显式 bind/clear，代价最小、行为最确定。
 *
 * 关于 ThreadLocal 的其他实现类：InheritableThreadLocal 只在 new Thread 时复制父线程值，
 * Reactor 的 event-loop 线程是复用的，不会触发复制；TransmittableThreadLocal 需要装饰线程池，
 * Reactor 的算子调度不走 submit 语义，同样接不住。这条路走不通，只能显式传递。
 * </pre>
 */
@Component
public class TraceIdGlobalFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(TraceIdGlobalFilter.class);

    /** header 名：优先取上游（前端 / 网关前一层）传下来的，没有就新建 */
    private static final String TRACE_HEADER = TraceConstants.TRACE_HEADER;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String traceId = request.getHeaders().getFirst(TRACE_HEADER);
        if (!StringUtils.hasText(traceId)) {
            traceId = TraceConstants.generate();
        }
        final String finalTraceId = traceId;

        // 把 traceId 透传给下游服务（下游 TraceIdFilter 会沿用，不会另生成）
        ServerHttpRequest mutatedRequest = request.mutate()
                .header(TRACE_HEADER, finalTraceId)
                .build();

        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().set(TRACE_HEADER, finalTraceId);

        long start = System.currentTimeMillis();
        final String path = request.getURI().getPath();
        final String method = request.getMethodValue();

        return chain.filter(exchange.mutate().request(mutatedRequest).build())
                .doOnEach(signal -> {
                    if (!signal.isOnComplete() && !signal.isOnError()) {
                        return;
                    }
                    // 回调此刻已运行在 Reactor 的线程上，与 filter 入口不是同一线程，
                    // MDC 是空的。所以在这里显式绑定，打完立刻清理 —— 线程会被复用，
                    // 不清理会把 traceId 串到下一个请求的日志里。
                    TraceConstants.bind(finalTraceId);
                    try {
                        long cost = System.currentTimeMillis() - start;
                        if (signal.isOnError() && signal.getThrowable() != null) {
                            log.error("{} {} -> ERROR ({}ms) : {}", method, path, cost,
                                    signal.getThrowable().getMessage());
                        } else {
                            Integer status = response.getStatusCode() == null
                                    ? null : response.getStatusCode().value();
                            log.info("{} {} -> {} ({}ms)", method, path, status == null ? "-" : status, cost);
                        }
                    } finally {
                        TraceConstants.clear();
                    }
                })
                // 语义上仍把 traceId 注入本次请求的 Reactor Context：
                // 将来若接入 Micrometer Context Propagation 或改为声明式埋点，这个约定不用变。
                .contextWrite(context -> context.put(TraceConstants.CONTEXT_KEY, finalTraceId));
    }

    @Override
    public int getOrder() {
        // 最高优先级，保证耗时统计覆盖后续所有过滤器（含鉴权、限流）
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
