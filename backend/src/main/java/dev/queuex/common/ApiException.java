package dev.queuex.common;

import org.springframework.http.HttpStatus;

import java.util.Map;

/** An error with a stable machine-readable code, returned as {"error": code, ...}. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> extra;
    private final Integer retryAfterSeconds;

    public ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, Map.of(), null);
    }

    public ApiException(HttpStatus status, String code, String message, Map<String, Object> extra,
                        Integer retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.extra = extra;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static ApiException retryLater(String code, String message, int seconds) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, message, Map.of(), seconds);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public Map<String, Object> extra() { return extra; }
    public Integer retryAfterSeconds() { return retryAfterSeconds; }
}
