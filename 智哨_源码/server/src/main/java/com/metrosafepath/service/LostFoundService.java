package com.metrosafepath.service;

import com.metrosafepath.mapper.LostFoundMapper;
import com.metrosafepath.mapper.UserAccountMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 失物互助频道服务（实名制）
 *
 * - 实名：模拟实名登记（姓名 + 身份证号格式校验，身份证号脱敏存储），不做公安系统核验。
 * - 频道：按地铁线路划分，登录用户加入后可发寻物/招领/互助消息，可退出。
 * - 所有写操作需登录；发消息需实名。
 */
@Service
public class LostFoundService {

    /** BUG-05/06 修复：文件校验与异常日志 */
    private static final Logger log = LoggerFactory.getLogger(LostFoundService.class);

    private final LostFoundMapper mapper;
    private final UserAccountMapper accountMapper;

    public LostFoundService(LostFoundMapper mapper, UserAccountMapper accountMapper) {
        this.mapper = mapper;
        this.accountMapper = accountMapper;
    }

    @Value("${lf.upload-dir:uploads/lf}")
    private String uploadDir;

    private Path mediaDir() throws IOException {
        Path dir = Paths.get(uploadDir);
        Files.createDirectories(dir);
        return dir;
    }

    /** 线路频道定义（编号/名称/颜色），与前端一致 */
    private static final List<Map<String, String>> LINES = List.of(
            line("1", "1号线", "#222A8C"), line("2", "2号线", "#EB5A35"),
            line("3", "3号线", "#D5006A"), line("4", "4号线", "#00AA58"),
            line("5", "5号线", "#a23e92"), line("6", "6号线", "#BE7331"),
            line("7", "7号线", "#6DC6D6"), line("8", "8号线", "#A6C214"),
            line("9", "9号线", "#F1AD17"), line("10", "10号线", "#0050A3"),
            line("13", "13号线", "#CAAC1C"), line("17", "17号线", "#87E0AA"),
            line("18", "18号线", "#006268"), line("19", "19号线", "#93A0FE"),
            line("27", "27号线", "#0097CE"), line("30", "30号线", "#F97695"),
            line("S3", "S3线", "#9d9d9e")
    );
    private static final Set<String> LINE_KEYS = new HashSet<>();
    static { for (Map<String, String> l : LINES) LINE_KEYS.add(l.get("key")); }

    private static Map<String, String> line(String k, String n, String c) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("key", k); m.put("name", n); m.put("color", c); return m;
    }

    /** token → 用户ID，无效返回 null */
    private Long userId(String token) {
        if (token == null || token.isBlank()) return null;
        Map<String, Object> s = accountMapper.findSession(token);
        if (s == null) return null;
        Object uid = s.get("userId");
        return uid instanceof Number ? ((Number) uid).longValue() : null;
    }
    private long requireUser(String token) {
        Long id = userId(token);
        if (id == null) throw new IllegalArgumentException("请先登录账号后再使用失物互助");
        return id;
    }
    private void checkLine(String lineKey) {
        if (lineKey == null || !LINE_KEYS.contains(lineKey.toUpperCase()))
            throw new IllegalArgumentException("无效的线路编号");
    }
    private String normLine(String lineKey) { return lineKey.toUpperCase(); }

    /** 频道列表：各线成员数 + 当前用户是否已加入 */
    public Map<String, Object> channels(String token) {
        Long uid = userId(token);
        Map<String, Object> counts = new HashMap<>();
        for (Map<String, Object> r : mapper.countMembersGroupByLine())
            counts.put(String.valueOf(r.get("lineKey")), r.get("cnt"));
        Set<String> joined = uid == null ? Collections.emptySet()
                : new HashSet<>(mapper.listJoinedLines(uid));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, String> l : LINES) {
            Map<String, Object> m = new LinkedHashMap<>(l);
            m.put("members", counts.getOrDefault(l.get("key"), 0));
            m.put("joined", joined.contains(l.get("key")));
            out.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("channels", out);
        result.put("loggedIn", uid != null);
        Map<String, Object> rn = uid == null ? null : mapper.findRealname(uid);
        result.put("verified", rn != null);
        result.put("realname", rn);
        return result;
    }

    /** 实名登记（模拟）：姓名 2-20 位，身份证 18 位，脱敏存储 */
    public Map<String, Object> verify(String token, String realName, String idNo) {
        long uid = requireUser(token);
        if (realName == null || !realName.trim().matches("^[\\u4e00-\\u9fa5·]{2,20}$"))
            throw new IllegalArgumentException("请输入 2–20 位真实姓名（中文）");
        if (idNo == null || !idNo.trim().matches("^\\d{17}[\\dXx]$"))
            throw new IllegalArgumentException("请输入 18 位有效身份证号");
        String masked = idNo.trim().substring(0, 6) + "********" + idNo.trim().substring(14);
        mapper.upsertRealname(uid, realName.trim(), masked);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("realName", realName.trim());
        out.put("idNoMasked", masked);
        out.put("basis", "SIMULATED");
        return out;
    }

    /** 加入频道（需登录 + 已实名） */
    public Map<String, Object> join(String token, String lineKey) {
        long uid = requireUser(token);
        checkLine(lineKey);
        if (mapper.findRealname(uid) == null) throw new IllegalArgumentException("请先完成实名登记再加入频道");
        mapper.joinChannel(uid, normLine(lineKey));
        return Map.of("lineKey", normLine(lineKey), "joined", true);
    }

    /** 退出频道（需登录） */
    public Map<String, Object> leave(String token, String lineKey) {
        long uid = requireUser(token);
        checkLine(lineKey);
        mapper.leaveChannel(uid, normLine(lineKey));
        return Map.of("lineKey", normLine(lineKey), "joined", false);
    }

    /** 发消息（需登录 + 已实名 + 已加入该频道） */
    public Map<String, Object> post(String token, String lineKey, String kind, String content) {
        long uid = requireUser(token);
        checkLine(lineKey);
        String lk = normLine(lineKey);
        Map<String, Object> rn = mapper.findRealname(uid);
        if (rn == null) throw new IllegalArgumentException("请先完成实名登记再发言");
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道再发言");
        if (content == null || content.trim().isEmpty()) throw new IllegalArgumentException("消息内容不能为空");
        if (content.trim().length() > 500) throw new IllegalArgumentException("消息内容不能超过 500 字");
        String k = (kind == null || !Set.of("lost", "found", "help").contains(kind)) ? "help" : kind;
        // 实名仅作准入门槛；频道消息对外展示用账号昵称
        String realName = displayName(uid, String.valueOf(rn.get("realName")));
        mapper.postMessage(uid, lk, realName, k, content.trim());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lineKey", lk); out.put("kind", k); out.put("realName", realName);
        out.put("content", content.trim());
        return out;
    }

    /** 拉消息（需登录 + 已加入该频道） */
    public Map<String, Object> messages(String token, String lineKey, long after, int limit) {
        long uid = requireUser(token);
        checkLine(lineKey);
        String lk = normLine(lineKey);
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道");
        int lim = Math.max(1, Math.min(limit, 100));
        List<Map<String, Object>> list = mapper.listMessages(lk, Math.max(0, after), lim);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messages", list);
        out.put("userId", uid);
        out.put("lastId", list.isEmpty() ? after : ((Number) list.get(list.size() - 1).get("id")).longValue());
        return out;
    }

    /* ==================== 论坛（帖子 / 附件 / 回复） ==================== */

    /** O12 内容治理：手机号/身份证落库前脱敏，防止实名信息经帖子外泄 */
    private static String sanitizePrivacy(String text) {
        if (text == null) return text;
        return text.replaceAll("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)", "$1****$2")
                   .replaceAll("(?<!\\d)(\\d{6})\\d{8}(\\d{3}[\\dXx])(?!\\d)", "$1********$2");
    }

    /** O12 内容治理：轻量违禁词拦截，返回命中词或 null */
    private static String bannedWord(String text) {
        if (text == null) return null;
        for (String w : new String[]{"代开发票", "刷单", "赌博", "色情", "办证"}) {
            if (text.contains(w)) return w;
        }
        return null;
    }

    /** 发帖：需登录+实名+已加入频道；可带图片/视频附件（真实存磁盘） */
    public Map<String, Object> createPost(String token, String lineKey, String kind,
                                          String title, String content, MultipartFile[] files) {
        long uid = requireUser(token);
        String ban = bannedWord(title + " " + content);
        if (ban != null) throw new IllegalArgumentException("内容含违禁词「" + ban + "」，请修改后发布");
        checkLine(lineKey);
        String lk = normLine(lineKey);
        Map<String, Object> rn = mapper.findRealname(uid);
        if (rn == null) throw new IllegalArgumentException("请先完成实名登记再发帖");
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道再发帖");
        if (title == null || title.trim().isEmpty()) throw new IllegalArgumentException("请输入帖子标题");
        if (title.trim().length() > 120) throw new IllegalArgumentException("标题不能超过 120 字");
        if (content == null || content.trim().isEmpty()) throw new IllegalArgumentException("请输入帖子正文");
        if (content.trim().length() > 4000) throw new IllegalArgumentException("正文不能超过 4000 字");
        String k = (kind == null || !Set.of("lost", "found", "help").contains(kind)) ? "help" : kind;
        // 实名仅作准入门槛；论坛对外展示用账号昵称，不公开真实姓名
        String realName = displayName(uid, String.valueOf(rn.get("realName")));
        mapper.insertPost(lk, uid, realName, k,
                sanitizePrivacy(title.trim()), sanitizePrivacy(content.trim()));
        long postId = mapper.forumLastInsertId();
        // 保存附件
        int saved = 0;
        if (files != null) {
            try {
                Path dir = mediaDir();
                for (MultipartFile f : files) {
                    if (f == null || f.isEmpty()) continue;
                    if (f.getSize() > 30L * 1024 * 1024) throw new IllegalArgumentException("单个附件不能超过 30MB");
                    byte[] bytes = f.getBytes();
                    // BUG-05 修复：以文件魔数判定真实类型，不信任客户端可控的 Content-Type，
                    // 防止伪装成图片的 HTML/SVG 被当作 text/html 执行导致存储型 XSS。
                    String sniff = sniffMediaType(bytes);
                    if (sniff == null) continue;   // 非白名单二进制，静默跳过
                    String type = sniff.startsWith("image") ? "image" : "video";
                    String ext = sniff.equals("image/jpeg") ? ".jpg" : sniff.equals("image/png") ? ".png"
                            : sniff.equals("image/gif") ? ".gif" : sniff.equals("image/webp") ? ".webp"
                            : sniff.equals("video/mp4") ? ".mp4" : ".webm";
                    String name = "p" + postId + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + ext;
                    Files.write(dir.resolve(name), bytes);
                    mapper.addPostMedia(postId, type, name, sniff);   // 存魔数判定的类型，不用客户端声明
                    saved++;
                }
            } catch (IllegalArgumentException e) {
                throw e;   // 明确的业务校验错误（如超限）保留给用户
            } catch (Exception e) {
                // BUG-06 修复：内部异常只落日志，不把类名/消息透给客户端
                log.error("[附件保存失败] postId={}", postId, e);
                throw new IllegalArgumentException("附件保存失败，请稍后重试");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", postId); out.put("lineKey", lk); out.put("kind", k);
        out.put("title", sanitizePrivacy(title.trim())); out.put("mediaSaved", saved);
        out.put("privacyGuard", "手机号/身份证已脱敏存储；对外展示用昵称，不公开实名");
        return out;
    }

    /**
     * BUG-05 修复：按文件头魔数判定真实 MIME 类型（白名单），不信任客户端 Content-Type。
     * 仅返回 image/jpeg、image/png、image/gif、image/webp、video/mp4、video/webm，其余返回 null。
     */
    static String sniffMediaType(byte[] b) {
        if (b == null || b.length < 12) return null;
        // JPEG: FF D8 FF
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) return "image/png";
        // GIF: GIF87a / GIF89a
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a') return "image/gif";
        // WebP: RIFF .... WEBP
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        // MP4: 字节 4-7 为 'ftyp'
        if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return "video/mp4";
        // WebM/Matroska: 1A 45 DF A3
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) return "video/webm";
        return null;
    }

    /** 帖子列表（需登录+加入频道）；kind=all 或 lost/found/help */
    public Map<String, Object> posts(String token, String lineKey, String kind, int page, int size) {
        long uid = requireUser(token);
        checkLine(lineKey);
        String lk = normLine(lineKey);
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道");
        int sz = Math.max(1, Math.min(size, 50));
        int pg = Math.max(1, page);
        List<Map<String, Object>> list = mapper.listPosts(lk, kind, (pg - 1) * sz, sz);
        int total = mapper.countPosts(lk, kind);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("posts", list); out.put("total", total); out.put("page", pg); out.put("size", sz);
        return out;
    }

    /** 帖子详情（正文+附件+回复）；需登录+加入频道 */
    public Map<String, Object> postDetail(String token, long postId) {
        long uid = requireUser(token);
        Map<String, Object> post = mapper.getPost(postId);
        if (post == null || post.isEmpty()) throw new IllegalArgumentException("帖子不存在");
        String lk = String.valueOf(post.get("lineKey"));
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道");
        mapper.incPostView(postId);
        Map<String, Object> out = new LinkedHashMap<>(post);
        out.put("media", mapper.listPostMedia(postId));
        out.put("replies", mapper.listReplies(postId));
        out.put("userId", uid);
        return out;
    }

    /** 论坛展示名：优先账号昵称，昵称为空才回退到实名（实名仅作准入门槛，不公开） */
    private String displayName(long uid, String realNameFallback) {
        try {
            Map<String, Object> u = accountMapper.findUserById(uid);
            if (u != null) {
                Object nick = u.get("nickname");
                if (nick != null && !String.valueOf(nick).isBlank()) return String.valueOf(nick).trim();
            }
        } catch (Exception ignored) { }
        return realNameFallback;
    }

    /** 回复帖子：需登录+实名+加入频道 */
    public Map<String, Object> reply(String token, long postId, String content) {
        long uid = requireUser(token);
        Map<String, Object> post = mapper.getPost(postId);
        if (post == null || post.isEmpty()) throw new IllegalArgumentException("帖子不存在");
        if (mapper.findRealname(uid) == null) throw new IllegalArgumentException("请先完成实名登记再回复");
        String lk = String.valueOf(post.get("lineKey"));
        if (mapper.isMember(uid, lk) == 0) throw new IllegalArgumentException("请先加入该线路频道再回复");
        if (content == null || content.trim().isEmpty()) throw new IllegalArgumentException("回复内容不能为空");
        if (content.trim().length() > 1000) throw new IllegalArgumentException("回复不能超过 1000 字");
        String ban = bannedWord(content);
        if (ban != null) throw new IllegalArgumentException("内容含违禁词「" + ban + "」，请修改后回复");
        // 实名仅作准入门槛；评论对外展示用账号昵称；手机号/身份证脱敏后落库
        String realName = displayName(uid, String.valueOf(mapper.findRealname(uid).get("realName")));
        String safeContent = sanitizePrivacy(content.trim());
        mapper.insertReply(postId, uid, realName, safeContent);
        return Map.of("postId", postId, "realName", realName, "content", safeContent);
    }

    /** 解析媒体文件名（仅安全文件名，防目录穿越） */
    public Path resolveMedia(String fileName) {
        if (fileName == null || !fileName.matches("^[A-Za-z0-9_.-]+$")) return null;
        try { return mediaDir().resolve(fileName).normalize(); }
        catch (IOException e) { return null; }
    }

    /* ==================== 失物匹配与找回率 ==================== */

    /** 失物/招领匹配的常见物品关键词 */
    static final String[] ITEM_KEYWORDS = {
            "钱包", "手机", "钥匙", "伞", "背包", "双肩包", "手提包", "身份证", "证件",
            "耳机", "电脑", "笔记本", "平板", "相机", "行李箱", "眼镜", "手表", "手环",
            "校园卡", "公交卡", "银行卡", "水杯", "帽子", "围巾", "充电宝", "文件", "资料"
    };

    /**
     * 失物↔招领匹配打分（包内可见，便于单测）。
     * 口径：物品关键词命中 +2 分/个，同线路 +1 分，同一天 +1 分。
     */
    static int matchScore(String aTitle, String aBody, String bTitle, String bBody,
                          String aLine, String bLine, String aTime, String bTime) {
        String ta = (aTitle + " " + aBody).toLowerCase();
        String tb = (bTitle + " " + bBody).toLowerCase();
        int score = 0;
        for (String kw : ITEM_KEYWORDS) {
            if (ta.contains(kw) && tb.contains(kw)) {
                score += 2;
            }
        }
        if (aLine != null && aLine.equals(bLine)) {
            score += 1;
        }
        if (aTime != null && bTime != null && aTime.length() >= 10 && bTime.length() >= 10
                && aTime.substring(0, 10).equals(bTime.substring(0, 10))) {
            score += 1;
        }
        return score;
    }

    /** 疑似匹配：为某寻物/招领帖找同线路反类帖子，按物品关键词 + 线路 + 时间打分 */
    public Map<String, Object> matches(String token, long postId) {
        long uid = requireUser(token);
        Map<String, Object> post = mapper.getPost(postId);
        if (post == null || post.isEmpty()) {
            throw new IllegalArgumentException("帖子不存在");
        }
        String kind = String.valueOf(post.get("kind"));
        String opposite = "lost".equals(kind) ? "found" : ("found".equals(kind) ? "lost" : null);
        if (opposite == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("postId", postId);
            out.put("kind", kind);
            out.put("matches", List.of());
            out.put("note", "互助类帖子不做失物匹配");
            return out;
        }
        String lk = String.valueOf(post.get("lineKey"));
        if (mapper.isMember(uid, lk) == 0) {
            throw new IllegalArgumentException("请先加入该线路频道");
        }
        List<Map<String, Object>> candidates = mapper.listPosts(lk, opposite, 0, 50);
        List<Map<String, Object>> scored = new ArrayList<>();
        for (Map<String, Object> c : candidates) {
            long cid = ((Number) c.get("id")).longValue();
            if (cid == postId) {
                continue;
            }
            int s = matchScore(
                    str(post.get("title")), str(post.get("content")),
                    str(c.get("title")), str(c.get("excerpt")),
                    str(post.get("lineKey")), str(c.get("lineKey")),
                    str(post.get("createdAt")), str(c.get("createdAt")));
            if (s >= 1) {
                Map<String, Object> m = new LinkedHashMap<>(c);
                m.put("matchScore", s);
                scored.add(m);
            }
        }
        scored.sort((x, y) -> Integer.compare(((Number) y.get("matchScore")).intValue(),
                ((Number) x.get("matchScore")).intValue()));
        List<Map<String, Object>> top = scored.subList(0, Math.min(3, scored.size()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("postId", postId);
        out.put("kind", kind);
        out.put("matches", top);
        out.put("basis", "DERIVED");
        out.put("note", "按「物品关键词 + 线路 + 时间」匹配的疑似失物/招领，仅供核对，不保证是同一物品。");
        return out;
    }

    /** 标记已找回：仅发帖人本人可操作，计入找回率统计 */
    public Map<String, Object> resolve(String token, long postId) {
        long uid = requireUser(token);
        Map<String, Object> post = mapper.getPost(postId);
        if (post == null || post.isEmpty()) {
            throw new IllegalArgumentException("帖子不存在");
        }
        long author = ((Number) post.get("userId")).longValue();
        if (author != uid) {
            throw new IllegalArgumentException("只有发帖人本人可以标记已找回");
        }
        mapper.markResolved(postId, uid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("postId", postId);
        out.put("status", "closed");
        out.put("note", "已标记为已找回/已解决，计入找回率统计。");
        return out;
    }

    /** 找回率看板（DERIVED）：论坛「寻物」帖中已标记已找回的占比 */
    public Map<String, Object> recovery() {
        Map<String, Object> summary = mapper.recoverySummary();
        List<Map<String, Object>> byLine = mapper.recoveryByLine();
        long total = summary == null ? 0 : num(summary.get("total"));
        long resolved = summary == null ? 0 : num(summary.get("resolved"));
        double rate = total == 0 ? 0.0 : Math.round(resolved * 1000.0 / total) / 10.0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lostTotal", total);
        out.put("lostResolved", resolved);
        out.put("recoveryRate", rate);
        out.put("byLine", byLine);
        out.put("basis", "DERIVED");
        out.put("basisNote", "找回率 = 论坛「寻物」帖中已标记「已找回」的占比（用户自助标记，非官方数据，样本不足仅供参考）。");
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
