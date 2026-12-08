package com.metrosafepath.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一响应包装：{code, data | msg}
 * code=0 成功；非 0 失败（400 参数/业务错误，404 不存在）
 * 与前端契约一致：前端 api.js 校验 res.code === 0
 */
public class ApiResponse {

    public int code;
    public Object data;
    public String msg;

    public static ApiResponse ok(Object data) {
        ApiResponse r = new ApiResponse();
        r.code = 0;
        r.data = data;
        return r;
    }

    public static ApiResponse err(int code, String msg) {
        ApiResponse r = new ApiResponse();
        r.code = code;
        r.msg = msg;
        return r;
    }

    /** 便捷：构造错误信息（前端 res.msg 展示） */
    public static Map<String, Object> errMsg(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("msg", msg);
        return m;
    }
}
