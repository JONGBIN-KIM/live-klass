package io.liveklass.enrollment.common.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "liveklass")
public class LiveklassProperties {

    @Valid
    private final Security security = new Security();

    @Valid
    private final Enrollment enrollment = new Enrollment();

    @Valid
    private final Expiration expiration = new Expiration();

    @Valid
    private final WaitingRoom waitingRoom = new WaitingRoom();

    public Security getSecurity() {
        return security;
    }

    public Enrollment getEnrollment() {
        return enrollment;
    }

    public Expiration getExpiration() {
        return expiration;
    }

    public WaitingRoom getWaitingRoom() {
        return waitingRoom;
    }

    public static class Security {

        private boolean demoHeaderEnabled;

        public boolean isDemoHeaderEnabled() {
            return demoHeaderEnabled;
        }

        public void setDemoHeaderEnabled(boolean demoHeaderEnabled) {
            this.demoHeaderEnabled = demoHeaderEnabled;
        }
    }

    public static class Enrollment {

        @NotNull
        private Duration holdDuration = Duration.ofMinutes(10);

        @NotNull
        private Duration cancellationWindow = Duration.ofDays(7);

        public Duration getHoldDuration() {
            return holdDuration;
        }

        public void setHoldDuration(Duration holdDuration) {
            this.holdDuration = holdDuration;
        }

        public Duration getCancellationWindow() {
            return cancellationWindow;
        }

        public void setCancellationWindow(Duration cancellationWindow) {
            this.cancellationWindow = cancellationWindow;
        }

        @AssertTrue(message = "enrollment durations are outside the supported range")
        public boolean isConfigurationValid() {
            return holdDuration != null
                    && holdDuration.compareTo(Duration.ofMinutes(1)) >= 0
                    && holdDuration.compareTo(Duration.ofHours(24)) <= 0
                    && cancellationWindow != null
                    && cancellationWindow.compareTo(Duration.ofHours(1)) >= 0
                    && cancellationWindow.compareTo(Duration.ofDays(30)) <= 0;
        }
    }

    public static class Expiration {

        private boolean enabled = true;

        @NotNull
        private Duration fixedDelay = Duration.ofSeconds(5);

        @NotNull
        private Duration initialDelay = Duration.ofSeconds(5);

        @Min(1)
        @Max(1000)
        private int batchSize = 200;

        @NotNull
        private Duration leaseDuration = Duration.ofSeconds(30);

        @NotNull
        private Duration retryBaseDelay = Duration.ofSeconds(1);

        @NotNull
        private Duration retryMaxDelay = Duration.ofMinutes(1);

        @AssertTrue(message = "expiration durations must be positive and ordered")
        public boolean isConfigurationValid() {
            return between(fixedDelay, Duration.ofMillis(100), Duration.ofMinutes(1))
                    && initialDelay != null
                    && !initialDelay.isNegative()
                    && initialDelay.compareTo(Duration.ofMinutes(10)) <= 0
                    && between(leaseDuration, Duration.ofSeconds(1), Duration.ofMinutes(10))
                    && between(retryBaseDelay, Duration.ofMillis(100), Duration.ofMinutes(1))
                    && retryMaxDelay != null
                    && retryMaxDelay.compareTo(retryBaseDelay) >= 0
                    && retryMaxDelay.compareTo(Duration.ofHours(1)) <= 0;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getFixedDelay() {
            return fixedDelay;
        }

        public void setFixedDelay(Duration fixedDelay) {
            this.fixedDelay = fixedDelay;
        }

        public Duration getInitialDelay() {
            return initialDelay;
        }

        public void setInitialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getLeaseDuration() {
            return leaseDuration;
        }

        public void setLeaseDuration(Duration leaseDuration) {
            this.leaseDuration = leaseDuration;
        }

        public Duration getRetryBaseDelay() {
            return retryBaseDelay;
        }

        public void setRetryBaseDelay(Duration retryBaseDelay) {
            this.retryBaseDelay = retryBaseDelay;
        }

        public Duration getRetryMaxDelay() {
            return retryMaxDelay;
        }

        public void setRetryMaxDelay(Duration retryMaxDelay) {
            this.retryMaxDelay = retryMaxDelay;
        }

        private static boolean between(Duration value, Duration minimum, Duration maximum) {
            return value != null && value.compareTo(minimum) >= 0 && value.compareTo(maximum) <= 0;
        }
    }

    public static class WaitingRoom {

        private boolean enabled;

        private boolean tickEnabled = true;

        @NotNull
        private Duration tickInterval = Duration.ofSeconds(1);

        @NotNull
        private Duration modeSyncInterval = Duration.ofSeconds(5);

        @NotNull
        private Duration initialDelay = Duration.ZERO;

        @Min(1)
        @Max(1_000_000)
        private int defaultAdmissionRatePerSecond = 20;

        @Min(1)
        @Max(1_000_000)
        private int defaultBurstCapacity = 20;

        @NotNull
        private Duration reentryWindowDuration = Duration.ofSeconds(30);

        @NotNull
        private Duration queuedTicketTtl = Duration.ofHours(2);

        @NotNull
        @Pattern(regexp = "[A-Za-z][A-Za-z0-9_-]{0,31}")
        private String cookieName = "LK_WAITING_ROOM";

        @NotNull
        private String ticketSecret = "";

        private boolean secureCookie = true;

        @AssertTrue(message = "waiting-room durations and ticket secret are invalid")
        public boolean isConfigurationValid() {
            if (!enabled) {
                return true;
            }
            return Duration.ofSeconds(1).equals(tickInterval)
                    && between(modeSyncInterval, Duration.ofSeconds(1), Duration.ofMinutes(1))
                    && between(initialDelay, Duration.ZERO, Duration.ofMinutes(1))
                    && between(reentryWindowDuration, Duration.ofSeconds(1), Duration.ofHours(1))
                    && between(queuedTicketTtl, reentryWindowDuration, Duration.ofHours(24))
                    && isWholeSeconds(reentryWindowDuration)
                    && isWholeSeconds(queuedTicketTtl)
                    && ticketSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length >= 32;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isTickEnabled() {
            return tickEnabled;
        }

        public void setTickEnabled(boolean tickEnabled) {
            this.tickEnabled = tickEnabled;
        }

        public Duration getTickInterval() {
            return tickInterval;
        }

        public void setTickInterval(Duration tickInterval) {
            this.tickInterval = tickInterval;
        }

        public Duration getModeSyncInterval() {
            return modeSyncInterval;
        }

        public void setModeSyncInterval(Duration modeSyncInterval) {
            this.modeSyncInterval = modeSyncInterval;
        }

        public Duration getInitialDelay() {
            return initialDelay;
        }

        public void setInitialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
        }

        public int getDefaultAdmissionRatePerSecond() {
            return defaultAdmissionRatePerSecond;
        }

        public void setDefaultAdmissionRatePerSecond(int defaultAdmissionRatePerSecond) {
            this.defaultAdmissionRatePerSecond = defaultAdmissionRatePerSecond;
        }

        public int getDefaultBurstCapacity() {
            return defaultBurstCapacity;
        }

        public void setDefaultBurstCapacity(int defaultBurstCapacity) {
            this.defaultBurstCapacity = defaultBurstCapacity;
        }

        public Duration getReentryWindowDuration() {
            return reentryWindowDuration;
        }

        public void setReentryWindowDuration(Duration reentryWindowDuration) {
            this.reentryWindowDuration = reentryWindowDuration;
        }

        public Duration getQueuedTicketTtl() {
            return queuedTicketTtl;
        }

        public void setQueuedTicketTtl(Duration queuedTicketTtl) {
            this.queuedTicketTtl = queuedTicketTtl;
        }

        public String getCookieName() {
            return cookieName;
        }

        public void setCookieName(String cookieName) {
            this.cookieName = cookieName;
        }

        public String getTicketSecret() {
            return ticketSecret;
        }

        public void setTicketSecret(String ticketSecret) {
            this.ticketSecret = ticketSecret;
        }

        public boolean isSecureCookie() {
            return secureCookie;
        }

        public void setSecureCookie(boolean secureCookie) {
            this.secureCookie = secureCookie;
        }

        private static boolean between(Duration value, Duration minimum, Duration maximum) {
            return value != null && value.compareTo(minimum) >= 0 && value.compareTo(maximum) <= 0;
        }

        private static boolean isWholeSeconds(Duration value) {
            return value != null && value.getNano() == 0;
        }
    }
}
