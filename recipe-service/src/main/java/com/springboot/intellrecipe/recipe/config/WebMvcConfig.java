package com.springboot.intellrecipe.recipe.config;

import com.springboot.intellrecipe.common.interceptor.LoginInterceptor;
import com.springboot.intellrecipe.common.interceptor.RefreshTokenInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.annotation.Resource;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate))
                .addPathPatterns("/**")
                .order(0);
        // 菜谱/食材浏览（/recipe/browse/**）是公开页面，未登录也能看
        registry.addInterceptor(new LoginInterceptor())
                .addPathPatterns("/recipe/**")
                .excludePathPatterns("/recipe/browse/**")
                .order(1);
    }
}