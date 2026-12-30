package com.springboot.intellrecipe.common.trace;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.util.StringUtils;

/**
 * 发送 MQ 消息时，把当前线程的 traceId 写进消息头。
 *
 * <p>为什么需要它：HTTP 调用可以靠 header 把 traceId 带过去，MQ 是异步的，
 * 生产者投递完就和消息没关系了，消费者在新线程里处理时 MDC 是空的。
 * 如果不显式把 traceId 塞进消息头，消费端的所有日志都会是"孤儿"——
 * 出了问题无法从用户请求一路追到消息处理。</p>
 *
 * <p>注册方式见 {@link RabbitTraceConfiguration}：挂在 RabbitTemplate 的
 * beforePublish 阶段，所有 convertAndSend / send 自动生效，业务代码零改动。</p>
 */
public class TraceMessagePostProcessor implements MessagePostProcessor {

    @Override
    public Message postProcessMessage(Message message) {
        String traceId = TraceConstants.current();
        if (StringUtils.hasText(traceId)) {
            message.getMessageProperties().setHeader(TraceConstants.TRACE_HEADER, traceId);
        }
        return message;
    }
}
