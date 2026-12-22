package com.alexsoft.smarthouse.appliance;
import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;

import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.core.EventRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.appliance.ApplianceService.MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;
import static com.alexsoft.smarthouse.core.util.DateUtils.toLocalDateTime;

@Service
@RequiredArgsConstructor
public class ApplianceFacade {

    private static final Logger LOGGER = LoggerFactory.getLogger(ApplianceFacade.class);
    public static final long AC_PRE_OFF_DELAY_SECONDS = AcConsumptionService.COMPRESSOR_OFF_DELAY_SECONDS;

    private final ApplianceRepository applianceRepository;
    private final MessageSenderService messageSenderService;
    private final EventRepository eventRepository;
    private final IndicationServiceV3 indicationServiceV3;
    private final AcConsumptionService acConsumptionService;

    private volatile LocalDateTime acPreOffStartedUtc = null;
    private volatile String acPreOffSource = null;

    public void initiateAcPreOff(Appliance ac, LocalDateTime utc, String source) {
        if (ac == null || !"AC".equals(ac.getCode()) || ac.getState() != ON || utc == null) {
            return;
        }
        if (acPreOffStartedUtc == null) {
            acPreOffStartedUtc = utc;
            acPreOffSource = source;
            LOGGER.info("AC {}s pre-off started (source={}); sending MQTT AC:off while keeping UI ON",
                    AC_PRE_OFF_DELAY_SECONDS, source);
            messageSenderService.sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, "{\"device\":\"AC\",\"state\":\"off\"}");
        }
    }

    public void cancelAcPreOff(Appliance ac) {
        if (acPreOffStartedUtc == null) {
            return;
        }
        String prevSource = acPreOffSource;
        acPreOffStartedUtc = null;
        acPreOffSource = null;
        LOGGER.info("AC {}s pre-off cancelled (previous source={}); restoring MQTT AC:on",
                AC_PRE_OFF_DELAY_SECONDS, prevSource);
        if (ac != null && "AC".equals(ac.getCode()) && ac.getState() == ON) {
            messageSenderService.sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, "{\"device\":\"AC\",\"state\":\"on\"}");
        }
    }

    public boolean isAcPreOffActive() {
        return acPreOffStartedUtc != null;
    }

    public boolean isAcPreOffActiveFor(String source) {
        return acPreOffStartedUtc != null && source != null && source.equals(acPreOffSource);
    }

    public boolean isAcPreOffElapsed(LocalDateTime utc) {
        LocalDateTime started = acPreOffStartedUtc;
        return started != null && utc != null && !utc.isBefore(started.plusSeconds(AC_PRE_OFF_DELAY_SECONDS));
    }

    public LocalDateTime getAcPreOffStartedUtc() {
        return acPreOffStartedUtc;
    }

    public void toggle(Appliance appliance, ApplianceState newState, LocalDateTime utc, String requester, boolean sendMqtt) {
        boolean switched = false;
        boolean isAc = "AC".equals(appliance.getCode());
        LocalDateTime preOffStartSnapshot = isAc ? acPreOffStartedUtc : null;
        if (isAc && preOffStartSnapshot != null) {
            acPreOffStartedUtc = null;
            acPreOffSource = null;
        }
        boolean trackConsumption = acConsumptionService != null
                && (isAc || "FAN".equals(appliance.getCode()));
        if (newState != appliance.getState()) {
            if (trackConsumption) {
                acConsumptionService.accrueBeforeStateChange(
                        utc,
                        isAc ? appliance : null,
                        "FAN".equals(appliance.getCode()) ? appliance : null);
            }
            appliance.setState(newState, utc);
            if (trackConsumption && isAc) {
                if (newState == OFF && preOffStartSnapshot != null) {
                    acConsumptionService.setAcCompressorTailEndUtc(
                            preOffStartSnapshot.plusSeconds(AC_PRE_OFF_DELAY_SECONDS));
                } else {
                    acConsumptionService.setAcCompressorTailEndUtc(null);
                }
            }
            switched = true;
        }

        if (!sendMqtt) {
            saveStateIndicationIfNeeded(appliance, utc);
        }

        setLock(appliance, utc, requester, switched);

        if (switched) {
            LOGGER.info("Switching '{}' {}: '{}'", appliance.getCode(), newState, requester);
            String mqttTopic = requester != null && requester.startsWith("zigbee2mqtt/") ? requester : null;
            eventRepository.save(Event.builder().utcTime(utc).type("switch").device(appliance.getCode()).mqttTopic(mqttTopic)
                    .data(Map.of("state", newState.name(), "source", requester)).build());
            applianceRepository.save(appliance);
            if (trackConsumption) {
                acConsumptionService.recordAfterStateChange(
                        utc,
                        "AC".equals(appliance.getCode()) ? appliance : null,
                        "FAN".equals(appliance.getCode()) ? appliance : null);
            }
        }
        if (sendMqtt) {
            sendState(appliance);
        }
    }

    private void setLock(Appliance appliance, LocalDateTime utc, String requester, boolean switched) {

        if (switched && !appliance.isManuallyLocked()) {
            if (appliance.getState() == OFF) {
                if (appliance.getMinimumOffCycleMinutes() != null && appliance.getMinimumOffCycleMinutes() > 0) {
                    appliance.setLocked(true);
                    LocalDateTime lockedUntilUtc = utc.plusMinutes(appliance.getMinimumOffCycleMinutes());
                    appliance.setLockedUntilUtc(lockedUntilUtc);
                    appliance.setLockSource(Appliance.LOCK_SOURCE_CYCLE);
                    eventRepository.save(Event.builder().utcTime(getUtc()).type("locked-until").device(appliance.getCode())
                            .data(Map.of("until", lockedUntilUtc.toString(), "rule", 5)).build());
                }
            } else {
                if (appliance.getMinimumOnCycleMinutes() != null && appliance.getMinimumOnCycleMinutes() > 0) {
                    appliance.setLocked(true);
                    LocalDateTime lockedUntilUtc = utc.plusMinutes(appliance.getMinimumOnCycleMinutes());
                    appliance.setLockedUntilUtc(lockedUntilUtc);
                    appliance.setLockSource(Appliance.LOCK_SOURCE_CYCLE);
                    eventRepository.save(Event.builder().utcTime(getUtc()).type("locked-until").device(appliance.getCode())
                            .data(Map.of("until", lockedUntilUtc.toString(), "rule", 6)).build());
                }
            }
        }
    }

    public void sendState(Appliance appliance) {
        if (appliance.getZigbee2MqttTopic() != null) {
            messageSenderService.sendMessage(appliance.getZigbee2MqttTopic(), "{\"state\": \"%s\"}"
                    .formatted(appliance.getState() == ON ? "on" : "off"));
        } else {
            boolean acPreOff = "AC".equals(appliance.getCode())
                    && appliance.getState() == ON
                    && acPreOffStartedUtc != null;
            String mqttState = (appliance.getState() == ON && !acPreOff) ? "on" : "off";
            messageSenderService.sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, "{\"device\":\"%s\",\"state\":\"%s\"}"
                    .formatted(appliance.getCode(), mqttState));
        }
        saveStateIndicationIfNeeded(appliance, getUtc());
    }

    private void saveStateIndicationIfNeeded(Appliance appliance, LocalDateTime utc) {
        if ("AC".equals(appliance.getCode()) || "FAN".equals(appliance.getCode())) {
            indicationServiceV3.save(IndicationV3.builder()
                    .publisherId("i7-4770k")
                    .measurementType("state")
                    .localTime(toLocalDateTime(utc))
                    .utcTime(utc)
                    .locationId(appliance.getCode())
                    .value(appliance.getState() == ON ? 1.0 : 0.0)
                    .build());
        }
    }

}
