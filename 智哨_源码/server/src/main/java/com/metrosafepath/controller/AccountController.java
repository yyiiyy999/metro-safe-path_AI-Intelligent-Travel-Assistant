package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.AccountService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 用户账号接口
 *
 * POST /api/account/register  provider,identifier,password,nickname?
 * POST /api/account/login     provider,identifier,password,deviceId?
 * GET  /api/account/me        header: X-Auth-Token
 * POST /api/account/logout    header: X-Auth-Token
 */
@RestController
@RequestMapping("/api/account")
public class AccountController {

    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping("/register")
    public ApiResponse register(@RequestParam("provider") String provider,
                                @RequestParam("identifier") String identifier,
                                @RequestParam("password") String password,
                                @RequestParam(value = "nickname", required = false) String nickname,
                                @RequestParam(value = "avatar", required = false) String avatar) {
        return ApiResponse.ok(accountService.register(provider, identifier, password, nickname, avatar));
    }

    @PostMapping("/login")
    public ApiResponse login(@RequestParam("provider") String provider,
                             @RequestParam("identifier") String identifier,
                             @RequestParam("password") String password,
                             @RequestParam(value = "deviceId", required = false) String deviceId) {
        return ApiResponse.ok(accountService.login(provider, identifier, password, deviceId));
    }

    @GetMapping("/me")
    public ApiResponse me(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        Map<String, Object> user = accountService.currentUser(token);
        if (user == null || user.isEmpty()) return ApiResponse.err(401, "未登录或登录已过期");
        return ApiResponse.ok(user);
    }

    @PostMapping("/logout")
    public ApiResponse logout(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        accountService.logout(token);
        return ApiResponse.ok(Map.of("msg", "已退出登录"));
    }

    /** 更新头像：body 为 JSON {"avatar":"data:image/...;base64,..."} 或 form avatar */
    @PostMapping("/avatar")
    public ApiResponse avatar(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                              @RequestBody(required = false) Map<String, Object> body) {
        String data = body == null ? null : (String) body.get("avatar");
        return ApiResponse.ok(accountService.updateAvatar(token, data));
    }
}
