package io.liveklass.enrollment.common.security;

import io.liveklass.enrollment.common.error.ErrorCode;
import io.liveklass.enrollment.common.error.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Component
public class SecurityProblemWriter {

    private final HandlerExceptionResolver exceptionResolver;

    public SecurityProblemWriter(
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver
    ) {
        this.exceptionResolver = exceptionResolver;
    }

    public void write(
            HttpServletRequest request,
            HttpServletResponse response,
            ErrorCode code,
            String detail
    ) {
        if (response.isCommitted()) {
            return;
        }
        exceptionResolver.resolveException(
                request,
                response,
                null,
                new ServiceException(code, detail, Map.of())
        );
    }
}
