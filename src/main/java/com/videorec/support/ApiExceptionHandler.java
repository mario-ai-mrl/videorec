package com.videorec.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Turns validation failures into a small, stable JSON error body:
 * {@code {"code": "...", "message": "..."}}. Unexpected failures are logged and returned as 500
 * without leaking stack traces.
 *
 * <p><b>中文学习说明：</b>Spring MVC 的异常在这里统一翻译成 HTTP 状态 + 稳定错误体，客户端只需要判
 * `code` 而不是解析字符串。核心设计：业务代码只抛 {@link BadRequestException}（400）或
 * {@link NotFoundException}（404），带自己的 machine-readable `code`；Spring 自己在参数绑定阶段
 * 抛的异常（缺参、类型不对、body 不可读、Content-Type 不支持、路径不存在、方法不允许）在这里
 * 逐个映射为 400/404/405 + `BAD_REQUEST`/`NOT_FOUND`/`METHOD_NOT_ALLOWED`。最后一层
 * `Exception` 捕获所有未预期异常：**记 ERROR 日志**但不把堆栈/消息返回给客户端（避免泄露内部实现），
 * 只回 500 `INTERNAL_ERROR`。注意 `HttpMediaTypeNotSupportedException` 也按 400 处理（而非 415），
 * 这是本 MVP 选择的统一“客户端输入错误=400”语义。`error()` 用 LinkedHashMap 保持 code、message
 * 的字段顺序确定。</p>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(BadRequestException e) {
        return error(HttpStatus.BAD_REQUEST, e.getCode(), e.getMessage());
    }

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NotFoundException e) {
        return error(HttpStatus.NOT_FOUND, e.getCode(), e.getMessage());
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParameter(MissingServletRequestParameterException e) {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Missing required parameter: " + e.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST",
                "Parameter '" + e.getName() + "' has an invalid value: " + e.getValue());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(HttpMessageNotReadableException e) {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Request body is missing or is not valid JSON");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST",
                "Request body is missing or is not valid JSON (Content-Type must be application/json)");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoResourceFoundException e) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such endpoint or resource");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "HTTP method not supported for this endpoint");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception e) {
        // 兜底 500：日志里保留完整异常（供排查），响应里只有固定文案，不回传 e.getMessage()/堆栈。
        log.error("Unhandled request failure", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected server error");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        // LinkedHashMap 而不是 Map.of：保证 JSON 字段顺序固定为 code → message，便于人读/快照断言。
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
