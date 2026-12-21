package com.metrosafepath.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S1 v3 分层评估辅助函数单测：线路识别与时段分桶是分层指标的基础，
 * 分错桶会让"深夜误判率"等结论失真，因此独立覆盖。
 */
@DisplayName("S1 分层评估分桶")
class PredictionServiceTest {

    @Test
    @DisplayName("从车次号识别线路")
    void lineOf() {
        assertEquals("1", PredictionService.lineOf("l1-001"));
        assertEquals("10", PredictionService.lineOf("l10-023"));
        assertEquals("S3", PredictionService.lineOf("s3-008"));
        assertEquals("未知", PredictionService.lineOf("unknown"));
    }

    @Test
    @DisplayName("按分钟划分运营时段")
    void periodOf() {
        assertEquals("深夜", PredictionService.periodOf(23 * 60 + 10));
        assertEquals("深夜", PredictionService.periodOf(2 * 60));
        assertEquals("早高峰", PredictionService.periodOf(8 * 60 + 30));
        assertEquals("晚高峰", PredictionService.periodOf(18 * 60 + 15));
        assertEquals("平峰", PredictionService.periodOf(14 * 60));
    }
}
