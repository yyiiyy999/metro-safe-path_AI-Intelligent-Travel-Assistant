package com.metrosafepath.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 失物↔招领匹配打分单元测试（物品关键词 + 线路 + 时间）。
 */
@DisplayName("失物匹配打分")
class LostFoundMatchTest {

    @Test
    @DisplayName("物品关键词命中按每个 +2 计分")
    void keywordHits() {
        int s = LostFoundService.matchScore(
                "丢了黑色钱包", "里面有身份证和银行卡",
                "捡到黑色钱包", "内有身份证和银行卡",
                "1", "1", "2026-12-24 08:00", "2026-12-25 09:00");
        // 共同关键词：钱包、身份证、银行卡 = 3 个 × 2 = 6；同线路 +1 = 7；不同天 +0
        assertEquals(7, s);
    }

    @Test
    @DisplayName("同线路加 1 分、同一天再加 1 分")
    void lineAndTimeBonus() {
        int base = LostFoundService.matchScore(
                "丢手机", "", "捡到手机", "",
                "2", "2", "2026-12-24 08:00", "2026-12-24 20:00");
        // 手机 ×2 = 2；同线路 +1；同一天 +1 = 4
        assertEquals(4, base);

        int diffLine = LostFoundService.matchScore(
                "丢手机", "", "捡到手机", "",
                "2", "3", "2026-12-24 08:00", "2026-12-25 20:00");
        // 手机 ×2 = 2；不同线路 +0；不同天 +0 = 2
        assertEquals(2, diffLine);
    }
}
