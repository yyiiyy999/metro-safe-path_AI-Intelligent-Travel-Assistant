package com.metrosafepath.service;

import com.metrosafepath.mapper.UserAccountMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 用户账号服务（手机号 / 微信 / QQ 注册，token 鉴权）
 *
 * 注册方式：仅手机号 + 密码（无短信验证码）。provider 字段保留 phone 值以兼容数据结构。
 *
 * 密码存储：SHA-256(salt + 密码)，每用户随机 salt，格式 salt$hash，绝不存明文。
 * 会话：随机 token，7 天有效；登录时把该设备的匿名收藏/提醒迁移到账号。
 */
@Service
public class AccountService {

    private static final String PROVIDER = "phone";
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int SESSION_DAYS = 7;

    private final UserAccountMapper mapper;
    private final SecureRandom random = new SecureRandom();

    public AccountService(UserAccountMapper mapper) {
        this.mapper = mapper;
    }

    /** 注册：仅手机号（可带头像 base64 data URL） */
    public Map<String, Object> register(String provider, String identifier, String password, String nickname, String avatar) {
        provider = checkProvider(provider);
        identifier = normalizeIdentifier(identifier);
        validatePassword(password);
        if (mapper.findUser(provider, identifier) != null)
            throw new IllegalArgumentException("该账号已注册，请直接登录");

        String hash = hashPassword(password);
        String nick = (nickname == null || nickname.isBlank())
                ? defaultNick(provider, identifier) : nickname.trim();
        mapper.insertUser(provider, identifier, hash, nick, normalizeAvatar(avatar));
        long id = mapper.lastInsertId();
        Map<String, Object> user = safeUser(mapper.findUserById(id));
        return user;
    }

    /** 登录：校验密码 → 发 token → 迁移匿名数据 */
    public Map<String, Object> login(String provider, String identifier, String password, String deviceId) {
        provider = checkProvider(provider);
        identifier = normalizeIdentifier(identifier);
        Map<String, Object> row = mapper.findUser(provider, identifier);
        if (row == null) throw new IllegalArgumentException("账号不存在，请先注册");
        String stored = String.valueOf(row.get("passwordHash"));
        if (!verifyPassword(password, stored)) throw new IllegalArgumentException("密码错误");

        long id = ((Number) row.get("id")).longValue();
        mapper.updateLastLogin(id);

        // 清理过期会话 + 迁移该设备的匿名数据
        mapper.deleteExpiredSessions(LocalDateTime.now().format(DT));
        if (deviceId != null && !deviceId.isBlank()) {
            mapper.adoptFavorites(id, deviceId);
            mapper.adoptReminders(id, deviceId);
        }

        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        mapper.insertSession(token, id, LocalDateTime.now().plusDays(SESSION_DAYS).format(DT));
        Map<String, Object> out = new LinkedHashMap<>(safeUser(row));
        out.put("token", token);
        return out;
    }

    /** 按 token 取当前用户；无效/过期返回 null */
    public Map<String, Object> currentUser(String token) {
        if (token == null || token.isBlank()) return null;
        Map<String, Object> session = mapper.findSession(token);
        if (session == null) return null;
        long uid = ((Number) session.get("userId")).longValue();
        return safeUser(mapper.findUserById(uid));
    }

    public void logout(String token) {
        if (token != null && !token.isBlank()) mapper.deleteSession(token);
    }

    /** 更新当前用户头像：返回更新后的头像 data URL */
    public String updateAvatar(String token, String avatar) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("未登录或登录已过期");
        Map<String, Object> session = mapper.findSession(token);
        if (session == null) throw new IllegalArgumentException("未登录或登录已过期");
        long uid = ((Number) session.get("userId")).longValue();
        String normalized = normalizeAvatar(avatar);
        if (normalized == null) throw new IllegalArgumentException("头像数据无效");
        mapper.updateAvatar(uid, normalized);
        return normalized;
    }

    /* ---------------- 内部 ---------------- */

    /** 头像只允许 base64 图片 data URL，限制长度（约 1.5MB 以内），防止写入超大内容 */
    private String normalizeAvatar(String avatar) {
        if (avatar == null || avatar.isBlank()) return null;
        String a = avatar.trim();
        if (!a.matches("^data:image/(png|jpeg|jpg|gif|webp);base64,[A-Za-z0-9+/=]+$"))
            throw new IllegalArgumentException("头像格式不支持，请上传 png/jpg/gif/webp 图片");
        if (a.length() > 1_500_000) throw new IllegalArgumentException("头像过大，请压缩后再上传");
        return a;
    }

    /** 仅接受手机号注册：provider 必须是 phone，空值或其它值一律拒绝 */
    private String checkProvider(String provider) {
        if (!PROVIDER.equals(provider))
            throw new IllegalArgumentException("当前仅支持手机号注册登录");
        return PROVIDER;
    }

    private String normalizeIdentifier(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("请输入手机号");
        s = s.trim();
        if (!s.matches("1\\d{10}")) throw new IllegalArgumentException("请输入 11 位手机号");
        return s;
    }

    private void validatePassword(String pwd) {
        if (pwd == null || pwd.length() < 6 || pwd.length() > 32)
            throw new IllegalArgumentException("密码长度需为 6–32 位");
    }

    private String defaultNick(String provider, String identifier) {
        String tail = identifier.length() <= 4 ? identifier : identifier.substring(identifier.length() - 4);
        return "手机用户_" + tail;
    }

    private Map<String, Object> safeUser(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (row == null) return m;
        m.put("id", row.get("id"));
        m.put("provider", row.get("provider"));
        m.put("identifier", mask(String.valueOf(row.get("identifier"))));
        m.put("nickname", row.get("nickname"));
        m.put("avatar", row.get("avatar"));
        return m;
    }

    private String mask(String id) {
        if (id == null) return null;
        if (id.length() == 11) return id.substring(0, 3) + "****" + id.substring(7);
        return id;
    }

    private String hashPassword(String pwd) {
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        String saltB64 = Base64.getEncoder().encodeToString(salt);
        return saltB64 + "$" + sha256(saltB64 + pwd);
    }

    private boolean verifyPassword(String pwd, String stored) {
        int i = stored.indexOf('$');
        if (i < 0) return false;
        String salt = stored.substring(0, i), hash = stored.substring(i + 1);
        return constantTimeEquals(hash, sha256(salt + pwd));
    }

    private String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("密码哈希失败", e);
        }
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int r = 0;
        for (int i = 0; i < a.length(); i++) r |= a.charAt(i) ^ b.charAt(i);
        return r == 0;
    }
}
