package com.alexsoft.smarthouse.mqtt.internal;

import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.junit.jupiter.api.Test;
import org.springframework.integration.mqtt.core.MqttPahoClientFactory;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MqttLwtTest {

    @Test
    void mqttClientFactoryConfiguresRetainedOfflineLastWill() {
        Mqtt mqtt = new Mqtt();
        MqttPahoClientFactory factory = mqtt.mqttClientFactory();
        MqttConnectOptions options = factory.getConnectionOptions();

        assertThat(options.getWillDestination()).isEqualTo(Mqtt.BACKEND_STATUS_TOPIC);
        assertThat(new String(options.getWillMessage().getPayload(), StandardCharsets.UTF_8))
                .isEqualTo(Mqtt.BACKEND_STATUS_OFFLINE);
        assertThat(options.getWillMessage().isRetained()).isTrue();
        assertThat(options.getWillMessage().getQos()).isEqualTo(1);
    }

    @Test
    void backendStatusPublisherSendsRetainedOnlineOnConnectAndReady() {
        MessageSenderService sender = mock(MessageSenderService.class);
        MqttBackendStatusPublisher publisher = new MqttBackendStatusPublisher(sender);

        publisher.onApplicationReady();
        publisher.onMqttSubscribed();

        verify(sender, org.mockito.Mockito.times(2))
                .sendRetainedMessage(Mqtt.BACKEND_STATUS_TOPIC, Mqtt.BACKEND_STATUS_ONLINE);
    }
}
