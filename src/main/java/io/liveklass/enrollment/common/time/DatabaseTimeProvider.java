package io.liveklass.enrollment.common.time;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class DatabaseTimeProvider implements TransactionTimeProvider {

    private final JdbcTemplate jdbcTemplate;

    public DatabaseTimeProvider(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Instant now() {
        LocalDateTime databaseNow = jdbcTemplate.queryForObject(
                "SELECT UTC_TIMESTAMP(6)",
                LocalDateTime.class
        );
        if (databaseNow == null) {
            throw new IllegalStateException("Database returned no UTC timestamp");
        }
        return databaseNow.toInstant(ZoneOffset.UTC);
    }
}
