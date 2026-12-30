package com.springboot.intellrecipe.recipe.vector;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 启动时把菜品画像与用户口味偏好灌入向量库（幂等 upsert）。
 * 任何失败只打日志，不影响服务启动（检索会自动降级为内存向量）。
 */
@Slf4j
@Component
public class VectorBootstrap implements ApplicationRunner {

    @Resource
    private VectorIndexService vectorIndexService;

    @Override
    public void run(ApplicationArguments args) {
        try {
            vectorIndexService.indexAllDishes();
            vectorIndexService.indexAllPreferences();
        } catch (Exception e) {
            log.warn("[vector] 启动建索引失败（已降级，可稍后调用 /recipe/vector/reindex 重建）: {}", e.getMessage());
        }
    }
}
