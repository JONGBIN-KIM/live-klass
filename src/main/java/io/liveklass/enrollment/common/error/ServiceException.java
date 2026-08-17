package io.liveklass.enrollment.common.error;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ServiceException extends RuntimeException {

    private final ErrorCode code;
    private final Map<String, Object> extensions;
    private final Integer retryAfterSeconds;

    public ServiceException(ErrorCode code, String detail) {
        this(code, detail, Map.of(), null);
    }

    public ServiceException(ErrorCode code, String detail, Map<String, ?> extensions) {
        this(code, detail, extensions, null);
    }

    public ServiceException(
            ErrorCode code,
            String detail,
            Map<String, ?> extensions,
            Integer retryAfterSeconds
    ) {
        super(detail);
        this.code = code;
        this.extensions = Map.copyOf(new LinkedHashMap<>(extensions));
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public ErrorCode code() {
        return code;
    }

    public Map<String, Object> extensions() {
        return extensions;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
