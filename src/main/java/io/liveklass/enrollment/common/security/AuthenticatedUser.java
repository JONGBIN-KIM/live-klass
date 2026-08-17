package io.liveklass.enrollment.common.security;

import java.security.Principal;

public record AuthenticatedUser(long id) implements Principal {

    public AuthenticatedUser {
        if (id <= 0) {
            throw new IllegalArgumentException("Authenticated user id must be positive");
        }
    }

    @Override
    public String getName() {
        return Long.toString(id);
    }
}
