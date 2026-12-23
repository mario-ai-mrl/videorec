package com.videorec.support;

/**
 * Reference to a missing user or video; mapped to HTTP 404.
 *
 * <p>中文：用于“资源不存在”的业务错误（上报时 USER_NOT_FOUND / VIDEO_NOT_FOUND、封面 COVER_NOT_FOUND）。
 * 与 BadRequestException 一样带稳定 `code`，由 {@link ApiExceptionHandler} 转成 404 错误体。</p>
 */
public class NotFoundException extends RuntimeException {

    private final String code;

    public NotFoundException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
