package com.springboot.intellrecipe.recipe.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestTemplateConfig {

    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        // 连接超时 3s：Qdrant / DeepSeek 不可达时快速失败，走降级
        factory.setConnectTimeout(3000);
        // 读超时 30s：DeepSeek 生成一餐食谱通常 3~10s，留足余量
        factory.setReadTimeout(30000);
        return new RestTemplate(factory);
    }
}
