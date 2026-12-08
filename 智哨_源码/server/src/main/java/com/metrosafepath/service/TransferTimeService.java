package com.metrosafepath.service;

import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.mapper.TransferMapper;
import com.metrosafepath.model.entity.Stop;
import com.metrosafepath.model.entity.Transfer;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 换乘接续时间分级模型（服务层修正，不改 transfers 表数据）。
 *
 * 数据现状与设计前提：
 *   transfers 表的 min_transfer_min 已经按站分档（STD 常规 4 分 / 3LINE 三线 5 分 /
 *   HUB 枢纽 6 分），basis 字段记录了取值依据。所以本类不再对"枢纽"无脑 +2 ——
 *   那会造成双重计费。它只修两类表里没体现的偏差：
 *
 *   ① hubAdjust：某站实际服务 ≥3 条线路（枢纽），但 transfers 按 STD 常规档取值
 *      （数据错档）。这类低估在末班车场景足以决定"赶上/赶不上"，补 +2 分钟，
 *      解释文案写明"表内按常规站取值，按实际线路数补正"。
 *   ② walkAdjust：basis 为 ESTIMATED 且站名命中"已知长通道名单"（预留空集合，
 *      后续可配置）→ +1 分钟。名单为空时本项恒为 0，不产生任何魔法效果。
 *
 *   ③ slowFactor：步行速度档 slow 时，对 (base + 各修正) ×1.3 向上取整。
 *      乘在总和上而不是 base 上，保证修正项与慢行折扣的语义一致。
 *
 * 请求级步行档位用 ThreadLocal 传递：journey 的换乘枚举会几十次调用 transferMin，
 * 把档位塞进每个方法签名要改穿半层服务，ThreadLocal 一次设定整条请求生效，
 * 请求结束必须 clear（Controller 的 finally 负责），避免线程池串味。
 */
@Service
public class TransferTimeService {

    public static final String MODE_NORMAL = "normal";
    public static final String MODE_SLOW = "slow";
    /** 慢行系数：老人/携行行李按常规步速的 1/1.3 估算，向上取整不往乐观侧收 */
    public static final double SLOW_FACTOR = 1.3;
    /** 枢纽错档修正：STD 档 + 实际 ≥3 线 → 补 2 分钟（HUB 与 STD 档的官方差值） */
    public static final int HUB_ADJUST_MIN = 2;
    /** 长通道修正：ESTIMATED 档 + 命中名单 → 补 1 分钟 */
    public static final int CORRIDOR_ADJUST_MIN = 1;

    /**
     * 已知长通道站点名单（占位，后续可配置化）。
     * 当前为空：没有实测依据的站一律不修，宁缺毋滥 —— 这比编一个名单诚实。
     */
    private static final Set<String> LONG_CORRIDOR_STATIONS = Set.of();

    private static final ThreadLocal<String> WALK_MODE = new ThreadLocal<>();

    private final TransferMapper transferMapper;
    private final StopMapper stopMapper;

    /** 站点静态画像缓存：basis / 线路数在运行期不变 */
    private final Map<String, Profile> profiles = new ConcurrentHashMap<>();

    public TransferTimeService(TransferMapper transferMapper, StopMapper stopMapper) {
        this.transferMapper = transferMapper;
        this.stopMapper = stopMapper;
    }

    // ------------------------------------------------------------ 步行档位

    /** 设定本次请求的步行档位；只接受 normal/slow，其它值按 normal 处理 */
    public static void setWalkMode(String mode) {
        WALK_MODE.set(MODE_SLOW.equals(mode) ? MODE_SLOW : MODE_NORMAL);
    }

    public static String walkMode() {
        String m = WALK_MODE.get();
        return m == null ? MODE_NORMAL : m;
    }

    public static boolean isSlow() {
        return MODE_SLOW.equals(walkMode());
    }

    /** 请求结束时必须调用（Controller finally），防止线程池复用导致档位泄漏 */
    public static void clear() {
        WALK_MODE.remove();
    }

    // ------------------------------------------------------------ 修正计算

    /** 对 transfers 表的 base 值做修正，返回实际用于判定的分钟数 */
    public int adjust(String station, int base) {
        return totalOf(breakdown(station, base));
    }

    /** 完整修正明细：每一项修正都有来源解释，禁止无来源的数字 */
    public Map<String, Object> breakdown(String station, int base) {
        Profile p = profileOf(station);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("station", station);
        m.put("base", base);
        m.put("basis", p.basis);
        m.put("lineCount", p.lineCount);
        m.put("walkMode", walkMode());

        int hub = 0;
        String hubExplain = null;
        if (p.lineCount >= 3 && !p.hubTiered) {
            hub = HUB_ADJUST_MIN;
            hubExplain = "该站实际服务 " + p.lineCount + " 条线路（枢纽），但 transfers 表按常规档（"
                    + p.basis + "）取值，按枢纽与常规档的差值补 +" + HUB_ADJUST_MIN + " 分钟";
        }
        int corridor = 0;
        String corridorExplain = null;
        if (p.estimated && LONG_CORRIDOR_STATIONS.contains(station)) {
            corridor = CORRIDOR_ADJUST_MIN;
            corridorExplain = "命中已知长通道名单，ESTIMATED 档未计入通道长度，补 +"
                    + CORRIDOR_ADJUST_MIN + " 分钟";
        }
        int sum = base + hub + corridor;
        Integer slowRounded = null;
        if (isSlow()) {
            slowRounded = (int) Math.ceil(sum * SLOW_FACTOR);
        }
        int total = slowRounded == null ? sum : slowRounded;

        m.put("hubAdjust", hub);
        m.put("hubExplain", hubExplain);
        m.put("walkAdjust", corridor);
        m.put("walkExplain", corridorExplain);
        m.put("slowFactor", isSlow() ? SLOW_FACTOR : null);
        m.put("total", total);
        m.put("explain", explainOf(base, hub, hubExplain, corridor, corridorExplain, slowRounded, total));
        return m;
    }

    private static int totalOf(Map<String, Object> breakdown) {
        Object t = breakdown.get("total");
        return t instanceof Number ? ((Number) t).intValue() : 0;
    }

    private static String explainOf(int base, int hub, String hubExplain, int corridor,
                                    String corridorExplain, Integer slowRounded, int total) {
        List<String> parts = new ArrayList<>();
        parts.add("表内基础值 " + base + " 分钟");
        if (hub > 0) {
            parts.add(hubExplain);
        }
        if (corridor > 0) {
            parts.add(corridorExplain);
        }
        if (slowRounded != null) {
            parts.add("慢行档按 ×" + SLOW_FACTOR + " 向上取整");
        }
        parts.add("合计 " + total + " 分钟");
        return String.join("；", parts);
    }

    // ------------------------------------------------------------ 站点画像

    private Profile profileOf(String station) {
        Profile p = profiles.get(station);
        if (p != null) {
            return p;
        }
        String basis = null;
        int minTransfer = -1;
        List<Transfer> rows = transferMapper.findByStationName(station);
        if (rows != null) {
            // findTransferMin 的口径是多路径取最大（安全侧），这里取同一行做 basis 展示
            for (Transfer t : rows) {
                if (t.getMinTransferMin() != null && t.getMinTransferMin() > minTransfer) {
                    minTransfer = t.getMinTransferMin();
                    basis = t.getBasis();
                }
            }
        }
        Set<String> lines = new HashSet<>();
        List<Stop> ss = stopMapper.findByStopName(station);
        if (ss != null) {
            for (Stop s : ss) {
                lines.add(s.getLineId());
            }
        }
        p = new Profile();
        p.basis = basis == null ? "UNKNOWN" : basis;
        p.lineCount = lines.size();
        p.hubTiered = p.basis.contains("HUB") || p.basis.contains("3LINE") || "OFFICIAL".equals(p.basis);
        p.estimated = p.basis.startsWith("ESTIMATED");
        profiles.put(station, p);
        return p;
    }

    private static final class Profile {
        String basis;
        int lineCount;
        boolean hubTiered;
        boolean estimated;
    }
}
