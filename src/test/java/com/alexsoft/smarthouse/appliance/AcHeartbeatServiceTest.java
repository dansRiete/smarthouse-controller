package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceService.MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC;
import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AcHeartbeatServiceTest {

    @Mock
    private ApplianceRepository applianceRepository;

    @Mock
    private ApplianceFacade applianceFacade;

    @Mock
    private MessageSenderService messageSenderService;

    private AcHeartbeatService service;

    @BeforeEach
    void setUp() {
        service = new AcHeartbeatService(applianceRepository, applianceFacade, messageSenderService);
    }

    @Test
    void publishHeartbeatReadsDbAndPublishesHeartbeatAndAuthoritativeStates() {
        Appliance ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON);
        Appliance fan = new Appliance();
        fan.setCode("FAN");
        fan.setState(OFF);
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.publishHeartbeat();

        verify(applianceRepository).findByIdForRead("AC");
        verify(applianceRepository).findByIdForRead("FAN");
        verify(messageSenderService).sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, AcHeartbeatService.HEARTBEAT_PAYLOAD);
        verify(applianceFacade).sendState(ac);
        verify(applianceFacade).sendState(fan);
    }

    @Test
    void publishHeartbeatSkipsMqttWhenDbReadFails() {
        when(applianceRepository.findByIdForRead("AC")).thenThrow(new RuntimeException("PostgreSQL unavailable"));

        service.publishHeartbeat();

        verifyNoInteractions(messageSenderService, applianceFacade);
    }
}
