package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceService.MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC;

@Service
@RequiredArgsConstructor
public class AcHeartbeatService {

    public static final String HEARTBEAT_PAYLOAD = "{\"device\":\"SYSTEM\",\"state\":\"heartbeat\"}";
    private static final Logger LOGGER = LoggerFactory.getLogger(AcHeartbeatService.class);

    private final ApplianceRepository applianceRepository;
    private final ApplianceFacade applianceFacade;
    private final MessageSenderService messageSenderService;

    @Scheduled(fixedRate = 30_000)
    public void publishHeartbeat() {
        try {
            Optional<Appliance> acOpt = applianceRepository.findByIdForRead("AC");
            Optional<Appliance> fanOpt = applianceRepository.findByIdForRead("FAN");

            messageSenderService.sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, HEARTBEAT_PAYLOAD);
            acOpt.ifPresent(applianceFacade::sendState);
            fanOpt.ifPresent(applianceFacade::sendState);
        } catch (Exception e) {
            LOGGER.error("AC heartbeat skipped due to DB/publish error", e);
        }
    }
}
