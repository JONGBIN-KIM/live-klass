package io.liveklass.enrollment.waitingroom.config;

import io.liveklass.enrollment.waitingroom.persistence.RedisWaitingRoomModeEventBus;
import io.liveklass.enrollment.waitingroom.application.WaitingRoomRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.concurrent.Executor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
public class WaitingRoomConfiguration {

    @Bean
    Clock waitingRoomClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "liveklass.waiting-room",
            name = "enabled",
            havingValue = "true"
    )
    ThreadPoolTaskExecutor waitingRoomModeEventExecutor(
            MeterRegistry meterRegistry,
            WaitingRoomRegistry registry,
            Clock waitingRoomClock
    ) {
        Counter droppedEvents = meterRegistry.counter(
                "liveklass.waiting_room.mode_events.dropped"
        );
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1024);
        executor.setThreadNamePrefix("waiting-room-mode-event-");
        executor.setRejectedExecutionHandler((task, threadPool) -> {
            droppedEvents.increment();
            registry.markFailure(waitingRoomClock.instant());
        });
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "liveklass.waiting-room",
            name = "enabled",
            havingValue = "true"
    )
    ThreadPoolTaskExecutor waitingRoomModeSubscriptionExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("waiting-room-mode-subscription-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "liveklass.waiting-room",
            name = "enabled",
            havingValue = "true"
    )
    RedisMessageListenerContainer waitingRoomModeListenerContainer(
            RedisConnectionFactory connectionFactory,
            RedisWaitingRoomModeEventBus eventBus,
            @Qualifier("waitingRoomModeEventExecutor") Executor eventExecutor,
            @Qualifier("waitingRoomModeSubscriptionExecutor") Executor subscriptionExecutor
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(eventExecutor);
        container.setSubscriptionExecutor(subscriptionExecutor);
        container.addMessageListener(eventBus, RedisWaitingRoomModeEventBus.TOPIC);
        return container;
    }
}
