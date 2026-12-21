package com.alexsoft.smarthouse.mqtt.internal;

import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.integration.mqtt.event.MqttSubscribedEvent;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class MqttBackendStatusPublisher {

    private static final Logger LOGGER = LoggerFactory.getLogger(MqttBackendStatusPublisher.class);

    private final MessageSenderService messageSenderService;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        publishOnline();
    }

    @EventListener(MqttSubscribedEvent.class)
    public void onMqttSubscribed() {
        publishOnline();
    }

    public void publishOnline() {
        try {
            messageSenderService.sendRetainedMessage(Mqtt.BACKEND_STATUS_TOPIC, Mqtt.BACKEND_STATUS_ONLINE);
        } catch (Exception e) {
            LOGGER.warn("Failed to publish retained backend online status to {}", Mqtt.BACKEND_STATUS_TOPIC, e);
        }
    }
}
