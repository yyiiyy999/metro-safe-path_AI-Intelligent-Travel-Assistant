package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.LostFoundService;
import com.metrosafepath.service.OfficialLostFoundService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 失物互助论坛接口（真实后端：帖子/附件/回复存服务端）
 *
 * GET  /api/lf/posts?line=1&kind=all&page=1&size=20   帖子列表
 * POST /api/lf/post  (multipart) 发帖+图片/视频         发帖
 * GET  /api/lf/post?id=1                              帖子详情
 * POST /api/lf/reply?id=1&content=..                  回复
 * GET  /api/lf/media/{name}                           媒体文件
 */
@RestController
@RequestMapping("/api/lf")
public class LostFoundForumController {

    private final LostFoundService service;
    private final OfficialLostFoundService officialLostFoundService;

    public LostFoundForumController(LostFoundService service, OfficialLostFoundService officialLostFoundService) {
        this.service = service;
        this.officialLostFoundService = officialLostFoundService;
    }

    /**
     * 官网官方失物招领（实时抓取 + 30 分钟缓存 + 失败降级快照）。
     * GET /api/lf/official?line=1   按线路筛选（官网数据无线路字段，留空则全部展示）
     */
    @GetMapping("/official")
    public ApiResponse official(@RequestParam(value = "line", required = false) String line) {
        return ApiResponse.ok(officialLostFoundService.latest(line));
    }

    @GetMapping("/posts")
    public ApiResponse posts(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                             @RequestParam("line") String line,
                             @RequestParam(value = "kind", defaultValue = "all") String kind,
                             @RequestParam(value = "page", defaultValue = "1") int page,
                             @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.ok(service.posts(token, line, kind, page, size));
    }

    @PostMapping("/post")
    public ApiResponse createPost(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                                  @RequestParam("line") String line,
                                  @RequestParam(value = "kind", defaultValue = "help") String kind,
                                  @RequestParam("title") String title,
                                  @RequestParam("content") String content,
                                  @RequestParam(value = "files", required = false) MultipartFile[] files) {
        return ApiResponse.ok(service.createPost(token, line, kind, title, content, files));
    }

    @GetMapping("/post")
    public ApiResponse postDetail(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                                  @RequestParam("id") long id) {
        return ApiResponse.ok(service.postDetail(token, id));
    }

    @PostMapping("/reply")
    public ApiResponse reply(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                             @RequestParam("id") long id,
                             @RequestParam("content") String content) {
        return ApiResponse.ok(service.reply(token, id, content));
    }

    /** 失物↔招领疑似匹配（按物品关键词 + 线路 + 时间打分） */
    @GetMapping("/post/matches")
    public ApiResponse matches(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                               @RequestParam("id") long id) {
        return ApiResponse.ok(service.matches(token, id));
    }

    /** 标记已找回（仅发帖人本人） */
    @PostMapping("/post/resolve")
    public ApiResponse resolve(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                               @RequestParam("id") long id) {
        return ApiResponse.ok(service.resolve(token, id));
    }

    /** 找回率看板（DERIVED） */
    @GetMapping("/recovery")
    public ApiResponse recovery() {
        return ApiResponse.ok(service.recovery());
    }

    /**
     * 媒体文件服务：图片/视频真实从服务端磁盘读取。
     * BUG-05 修复：Content-Type 按扩展名白名单固定（不用 probeContentType，避免被伪装文件影响），
     * 并加 nosniff 响应头，杜绝存储型 XSS；非白名单扩展名一律 404。
     */
    @GetMapping("/media/{name}")
    public ResponseEntity<?> media(@PathVariable("name") String name) {
        // 路径遍历防护：文件名不得含路径分隔符或 ..
        if (name == null || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return ResponseEntity.notFound().build();
        }
        String lower = name.toLowerCase();
        String ct;
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ct = "image/jpeg";
        else if (lower.endsWith(".png")) ct = "image/png";
        else if (lower.endsWith(".gif")) ct = "image/gif";
        else if (lower.endsWith(".webp")) ct = "image/webp";
        else if (lower.endsWith(".mp4")) ct = "video/mp4";
        else if (lower.endsWith(".webm")) ct = "video/webm";
        else return ResponseEntity.notFound().build();   // 非白名单类型不提供
        Path p = service.resolveMedia(name);
        if (p == null || !Files.exists(p) || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_TYPE, ct)
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                    .body(new FileSystemResource(p));
        } catch (Exception e) {
            return ResponseEntity.notFound().build();
        }
    }
}
