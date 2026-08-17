package io.liveklass.enrollment.support;

import io.liveklass.enrollment.common.time.TransactionTimeProvider;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@Import(ControlledTimeIntegrationTest.TimeConfiguration.class)
public abstract class ControlledTimeIntegrationTest extends MySqlIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    public static class TimeConfiguration {

        @Bean
        @Primary
        MutableTimeProvider mutableTimeProvider() {
            return new MutableTimeProvider();
        }
    }

    public static final class MutableTimeProvider implements TransactionTimeProvider {

        private final AtomicReference<Instant> current = new AtomicReference<>(
                Instant.now().truncatedTo(ChronoUnit.MICROS)
        );

        @Override
        public Instant now() {
            return current.get();
        }

        public void set(Instant instant) {
            current.set(instant.truncatedTo(ChronoUnit.MICROS));
        }

        public void advance(java.time.Duration duration) {
            current.updateAndGet(value -> value.plus(duration).truncatedTo(ChronoUnit.MICROS));
        }
    }
}
