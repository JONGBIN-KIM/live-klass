package io.liveklass.enrollment.common.security;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.error.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

public class DemoHeaderAuthenticationFilter extends OncePerRequestFilter {

    public static final String USER_ID_HEADER = "X-User-Id";
    private static final Pattern POSITIVE_LONG = Pattern.compile("[1-9][0-9]{0,18}");

    private final LiveklassProperties properties;
    private final SecurityProblemWriter problemWriter;

    public DemoHeaderAuthenticationFilter(
            LiveklassProperties properties,
            SecurityProblemWriter problemWriter
    ) {
        this.properties = properties;
        this.problemWriter = problemWriter;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!properties.getSecurity().isDemoHeaderEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        List<String> values = Collections.list(request.getHeaders(USER_ID_HEADER));
        if (values.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }

        if (values.size() != 1 || !isValid(values.getFirst())) {
            problemWriter.write(
                    request,
                    response,
                    ErrorCode.INVALID_AUTHENTICATION,
                    "X-User-Id must contain one positive 64-bit integer"
            );
            return;
        }

        long userId;
        try {
            userId = Long.parseLong(values.getFirst());
        } catch (NumberFormatException exception) {
            problemWriter.write(
                    request,
                    response,
                    ErrorCode.INVALID_AUTHENTICATION,
                    "X-User-Id must contain one positive 64-bit integer"
            );
            return;
        }

        AuthenticatedUser principal = new AuthenticatedUser(userId);
        UsernamePasswordAuthenticationToken authentication =
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(authentication);
        filterChain.doFilter(request, response);
    }

    private boolean isValid(String value) {
        return value != null && POSITIVE_LONG.matcher(value).matches();
    }
}
