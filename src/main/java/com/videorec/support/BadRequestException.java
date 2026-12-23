package com.videorec.support;

/**
 * Client-visible validation failure. Mapped to HTTP 400 with a stable machine-readable code.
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
