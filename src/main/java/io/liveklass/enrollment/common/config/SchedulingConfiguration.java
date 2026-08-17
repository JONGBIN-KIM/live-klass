package io.liveklass.enrollment.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
public class SchedulingConfiguration {

    @Bean("waitingRoomTickTaskScheduler")
    ThreadPoolTaskScheduler waitingRoomTickTaskScheduler() {
        return scheduler("waiting-room-tick-");
    }

    @Bean("waitingRoomReconciliationTaskScheduler")
    ThreadPoolTaskScheduler waitingRoomReconciliationTaskScheduler() {
        return scheduler("waiting-room-reconcile-");
    }

    @Bean("expirationTaskScheduler")
    ThreadPoolTaskScheduler expirationTaskScheduler() {
        return scheduler("enrollment-expiration-");
    }

    private ThreadPoolTaskScheduler scheduler(String threadNamePrefix) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
