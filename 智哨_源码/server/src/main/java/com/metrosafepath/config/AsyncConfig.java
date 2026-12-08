package com.metrosafepath.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步与线程池配置
 * - @EnableAsync 开启 @Async 异步方法
 * - queryLogExecutor：查询日志异步写入 MongoDB（不阻塞主请求线程）
 * - tripLoadExecutor：车次数据并行加载（CompletableFuture）
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /** 查询日志异步写入线程池 */
    @Bean("queryLogExecutor")
    public Executor queryLogExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("query-log-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /** 车次数据并行加载线程池（多线路/多车次批量加载） */
    @Bean("tripLoadExecutor")
    public Executor tripLoadExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("trip-load-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
