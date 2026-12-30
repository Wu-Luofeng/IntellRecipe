package com.springboot.intellrecipe.common.trace;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Servlet 服务的 traceId 入口。
 *
 * 优先级最高（最外层），保证后续所有 Filter / Interceptor / Controller 的日志都能带上 traceId。
 * 逻辑：有 header 就沿用（来自网关或上游服务），没有就生成一个；请求结束无论成败都清 MDC。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class TraceIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = request.getHeader(TraceConstants.TRACE_HEADER);
        // 请求头里已经有 traceId，说明来自网关/上游服务，响应头由入口（网关）统一回写，
        // 这里不再重复设置，避免响应出现两条同名的 X-Trace-Id
        boolean fromUpstream = StringUtils.hasText(traceId);
        if (!fromUpstream) {
            traceId = TraceConstants.generate();
        }
        TraceConstants.bind(traceId);
        if (!fromUpstream) {
            // 直连服务调试时也能从响应头拿到 traceId
            response.setHeader(TraceConstants.TRACE_HEADER, traceId);
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            TraceConstants.clear();
        }
    }
}
