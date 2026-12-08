package com.metrosafepath;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * MetroSafePath 启动类
 * 城市轨道交通多交路出行安全辅助系统（Java 后端）
 */
@SpringBootApplication
@MapperScan("com.metrosafepath.mapper")
@EnableScheduling
public class MetroSafePathApplication {

    public static void main(String[] args) {
        SpringApplication.run(MetroSafePathApplication.class, args);
    }
}
