package com.videorec.support;

/**
 * Client-visible validation failure. Mapped to HTTP 400 with a stable machine-readable code.
 *
 * <p>中文：业务校验失败（未知 actionType、count 越界、非法 scene 等）抛它。`code` 是稳定契约，
 * `message` 是给人看的说明；不要把用户输入原样放进 `code`。它是 RuntimeException（非受检），
 * 由 {@link ApiExceptionHandler} 统一捕获为 400。</p>
 */
public class BadRequestException extends RuntimeException {

    private final String code;

    public BadRequestException(String code, String message) {
        super(message);
        this.code = code;
    }

    public BadRequestException(String message) {
        this("BAD_REQUEST", message);
    }

    public String getCode() {
        return code;
    }
}
