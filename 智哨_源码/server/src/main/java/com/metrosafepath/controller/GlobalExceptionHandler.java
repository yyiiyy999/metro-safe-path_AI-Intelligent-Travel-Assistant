package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 全局异常处理（@RestControllerAdvice）
 * 兜底所有 Controller 未捕获的异常：
 * - HTTP 状态码规范：参数错误 400 / 服务异常 500（RESTful）
 * - 响应体统一 {code, msg}（前端契约不变）
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** BUG-06 修复：异常必须落日志，否则故障无法追溯 */
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 缺少必填参数，如 /api/last-train 不传 from */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse missingParam(MissingServletRequestParameterException e) {
        return ApiResponse.err(400, "缺少必填参数: " + e.getParameterName());
    }

    /** 参数类型不匹配，如 trip_id 传数字以外的非法值 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse typeMismatch(MethodArgumentTypeMismatchException e) {
        return ApiResponse.err(400, "参数 " + e.getName() + " 格式不正确");
    }

    /**
     * 业务参数非法（如日期格式不合法）。
     * 这类异常只有消息本身有意义，直接透出给用户，不再笼统化成"服务器开小差"。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse illegalArgument(IllegalArgumentException e) {
        String msg = e.getMessage();
        return ApiResponse.err(400, (msg == null || msg.isBlank()) ? "请求参数不合法" : msg);
    }

    /**
     * 兜底异常。
     * BUG-06 修复：完整堆栈写入服务端日志（可追溯），但对外仅返回统一安全文案，
     * 避免把异常类名/内部实现细节透给客户端（原 IllegalArgument 分支的 msg 由业务主动构造，保留）。
     */
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse handleException(Exception e) {
        log.error("[未处理异常] {} : {}", e.getClass().getName(), e.getMessage(), e);
        return ApiResponse.err(500, "服务器开小差了，请稍后重试");
    }
}
