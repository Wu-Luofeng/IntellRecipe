package com.springboot.intellrecipe.common.trace;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 给容器里所有 RabbitTemplate 挂上 traceId 发送拦截器。
 *
 * <p>为什么用 BeanPostProcessor 而不是 RabbitTemplateCustomizer：
 * Customizer 是 Boot 2.4 之后才有的定制点，且只在自动配置路径上生效；
 * BeanPostProcessor 是容器级钩子，不管 RabbitTemplate 是自动配置的还是自己 new 的，
 * 初始化完成后都会被增强一次，覆盖面更全。</p>
 *
 * <p>@ConditionalOnClass 用 name 字符串：common 被所有服务依赖，但只有 item / voucher
 * 引入了 AMQP，没引的服务不能因为类缺失而启动失败。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = "org.springframework.amqp.rabbit.core.RabbitTemplate")
public class RabbitTraceConfiguration {

    @Bean
    public static BeanPostProcessor traceRabbitTemplatePostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof RabbitTemplate) {
                    ((RabbitTemplate) bean).setBeforePublishPostProcessors(new TraceMessagePostProcessor());
                }
                return bean;
            }
        };
    }
}
