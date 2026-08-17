package io.liveklass.enrollment.waitingroom.persistence;

import io.liveklass.enrollment.waitingroom.application.WaitingRoomModeEventHandler;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.stereotype.Component;

@Component
public class RedisWaitingRoomModeEventBus implements MessageListener {

    public static final ChannelTopic TOPIC = new ChannelTopic(
            RedisWaitingRoomStore.MODE_EVENT_CHANNEL
    );

    private static final Logger log = LoggerFactory.getLogger(RedisWaitingRoomModeEventBus.class);

    private final WaitingRoomModeEventHandler eventHandler;

    public RedisWaitingRoomModeEventBus(WaitingRoomModeEventHandler eventHandler) {
        this.eventHandler = eventHandler;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            long courseId = Long.parseLong(new String(message.getBody(), StandardCharsets.US_ASCII));
            eventHandler.handle(courseId);
        } catch (NumberFormatException exception) {
            log.warn("Ignored malformed waiting-room mode event payload", exception);
        }
    }
}
