package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.mqtt.MqttMessageReceivedEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceService.AVERAGE_LOCATION_ID;
import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

@Service
@RequiredArgsConstructor
@Slf4j
public class BalconyDoorClimateService {

    public static final String DOOR_DEVICE_ID = "BALCONY_DOOR";
    public static final long OPEN_GRACE_SECONDS = 60;
    public static final long CLOSE_DEBOUNCE_SECONDS = 10;
    public static final double MIN_TEMP_MARGIN_C = 1.5;
    public static final long MAX_RECOVERY_MINUTES = 60;

    private static final String AC_CODE = "AC";
    private static final String DEH_CODE = "DEH";
    private static final long INDICATION_LOOKBACK_MINUTES = 10;

    public enum Mode {
        NORMAL,
        DOOR_OPEN_GRACE,
        DOOR_OPEN_PAUSED,
        RECOVERING_HUMIDITY
    }

    public record StatusSnapshot(
            Boolean open,
            Mode mode,
            Double recoveryTargetAh,
            Long openSeconds,
            long graceSeconds
    ) {
    }

    private final ApplianceService applianceService;
    private final ApplianceFacade applianceFacade;
    private final IndicationServiceV3 indicationServiceV3;
    private final EventRepository eventRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private Boolean doorOpen;
    private Mode mode = Mode.NORMAL;
    private LocalDateTime openSinceUtc;
    private LocalDateTime closedSinceUtc;
    private LocalDateTime pausedSinceUtc;
    private LocalDateTime recoveryStartedUtc;
    private boolean acLockedByDoor;
    private boolean dehLockedByDoor;
    private LocalDateTime acPreviousLockedUntilUtc;
    private Double recoveryTargetAh;

    @EventListener
    public void handleMqttMessage(MqttMessageReceivedEvent event) {
        String topic = event.getTopic();
        if (topic == null || !topic.startsWith("zigbee2mqtt/") || topic.startsWith("zigbee2mqtt/bridge")
                || topic.endsWith("/set") || topic.endsWith("/get") || topic.endsWith("/availability")) {
            return;
        }
        String[] parts = topic.split("/");
        if (parts.length < 2 || !DOOR_DEVICE_ID.equalsIgnoreCase(parts[1])) {
            return;
        }
        try {
            Map<String, Object> payload = objectMapper.readValue(event.getPayload(), new TypeReference<>() {});
            Object contactRaw = payload.get("contact");
            if (contactRaw instanceof Boolean contact) {
                onDoorContactChanged(!contact, getUtc());
            }
        } catch (Exception e) {
            log.error("Failed to parse BALCONY_DOOR MQTT payload: {}", event.getPayload(), e);
        }
    }

    public synchronized void onDoorContactChanged(boolean isOpen, LocalDateTime utc) {
        boolean stateChanged = !Boolean.valueOf(isOpen).equals(doorOpen);
        doorOpen = isOpen;

        if (isOpen) {
            closedSinceUtc = null;
            if (openSinceUtc == null) {
                openSinceUtc = utc;
            }
            if (mode == Mode.NORMAL) {
                mode = Mode.DOOR_OPEN_GRACE;
            }
            if (stateChanged) {
                log.info("Balcony door opened (mode={})", mode);
                saveEvent(utc, "balcony-door.opened", Map.of("mode", mode.name()));
            }
        } else {
            openSinceUtc = null;
            if (mode == Mode.DOOR_OPEN_GRACE) {
                mode = Mode.NORMAL;
                closedSinceUtc = null;
            } else if (mode == Mode.DOOR_OPEN_PAUSED && closedSinceUtc == null) {
                closedSinceUtc = utc;
            }
            if (stateChanged) {
                log.info("Balcony door closed (mode={})", mode);
                saveEvent(utc, "balcony-door.closed", Map.of("mode", mode.name()));
            }
        }
    }

    @Transactional
    public synchronized void evaluate(LocalDateTime utc) {
        if (Boolean.TRUE.equals(doorOpen)) {
            if ((mode == Mode.DOOR_OPEN_GRACE || mode == Mode.RECOVERING_HUMIDITY)
                    && openSinceUtc != null
                    && !utc.isBefore(openSinceUtc.plusSeconds(OPEN_GRACE_SECONDS))) {
                pauseClimateForOpenDoor(utc);
            }
            return;
        }

        if (mode == Mode.DOOR_OPEN_PAUSED) {
            if (Boolean.FALSE.equals(doorOpen)
                    && closedSinceUtc != null
                    && !utc.isBefore(closedSinceUtc.plusSeconds(CLOSE_DEBOUNCE_SECONDS))) {
                handleDoorClosedAfterPause(utc);
            }
        } else if (mode == Mode.RECOVERING_HUMIDITY) {
            checkRecoveryCompletion(utc);
        }
    }

    @Transactional
    public synchronized void onManualOverride(String applianceCode, Map<String, Object> updates, LocalDateTime utc) {
        if (!AC_CODE.equals(applianceCode) && !DEH_CODE.equals(applianceCode)) {
            return;
        }
        boolean unlocked = Boolean.FALSE.equals(updates.get("locked"));
        boolean turnedOff = "OFF".equalsIgnoreCase(String.valueOf(updates.get("state")));

        if (mode == Mode.DOOR_OPEN_PAUSED) {
            if (unlocked) {
                if (AC_CODE.equals(applianceCode)) {
                    acLockedByDoor = false;
                } else {
                    dehLockedByDoor = false;
                }
            }
        } else if (mode == Mode.RECOVERING_HUMIDITY) {
            if (unlocked || (AC_CODE.equals(applianceCode) && turnedOff)) {
                log.info("Manual override on {} aborted balcony-door humidity recovery", applianceCode);
                if (AC_CODE.equals(applianceCode) && unlocked) {
                    acLockedByDoor = false;
                }
                if (DEH_CODE.equals(applianceCode) && unlocked) {
                    dehLockedByDoor = false;
                }
                finishRecovery(utc, "manual_override", null, recoveryTargetAh, null, false);
            }
        }
    }

    public synchronized StatusSnapshot getStatus(LocalDateTime utc) {
        Long openSecs = (Boolean.TRUE.equals(doorOpen) && openSinceUtc != null && !utc.isBefore(openSinceUtc))
                ? Duration.between(openSinceUtc, utc).getSeconds()
                : null;
        return new StatusSnapshot(doorOpen, mode, recoveryTargetAh, openSecs, OPEN_GRACE_SECONDS);
    }

    private void pauseClimateForOpenDoor(LocalDateTime utc) {
        boolean fromRecovery = (mode == Mode.RECOVERING_HUMIDITY);
        Optional<Appliance> acOpt = applianceService.getApplianceByCode(AC_CODE);
        Optional<Appliance> dehOpt = applianceService.getApplianceByCode(DEH_CODE);

        if (acOpt.isPresent()) {
            Appliance ac = acOpt.get();
            if (!fromRecovery) {
                boolean acIndefinitelyLockedOff = ac.isLocked()
                        && ac.getLockedUntilUtc() == null
                        && ac.getState() == OFF;
                acLockedByDoor = !acIndefinitelyLockedOff;
                acPreviousLockedUntilUtc = (ac.isLocked() && ac.getLockedUntilUtc() != null)
                        ? ac.getLockedUntilUtc()
                        : null;
            }
            if (ac.getState() != OFF) {
                applianceFacade.toggle(ac, OFF, utc, "balcony-door", true);
            }
            if (acLockedByDoor) {
                ac.setLocked(true);
                ac.setLockedUntilUtc(null);
                applianceService.saveOrUpdateAppliance(ac);
            }
        }

        if (dehOpt.isPresent()) {
            Appliance deh = dehOpt.get();
            if (!fromRecovery) {
                boolean dehIndefinitelyLockedOff = deh.isLocked()
                        && deh.getLockedUntilUtc() == null
                        && deh.getState() == OFF;
                dehLockedByDoor = !dehIndefinitelyLockedOff;
            }
            if (deh.getState() != OFF) {
                applianceFacade.toggle(deh, OFF, utc, "balcony-door", true);
            }
            if (dehLockedByDoor) {
                deh.setLocked(true);
                deh.setLockedUntilUtc(null);
                applianceService.saveOrUpdateAppliance(deh);
            }
        }

        mode = Mode.DOOR_OPEN_PAUSED;
        pausedSinceUtc = utc;
        closedSinceUtc = null;
        recoveryStartedUtc = null;
        recoveryTargetAh = null;

        log.info("Balcony door open >= {}s: paused AC (doorLock={}) and DEH (doorLock={})",
                OPEN_GRACE_SECONDS, acLockedByDoor, dehLockedByDoor);
        saveEvent(utc, "balcony-door.climate.paused", Map.of(
                "graceSeconds", OPEN_GRACE_SECONDS,
                "acLockedByDoor", acLockedByDoor,
                "dehLockedByDoor", dehLockedByDoor
        ));
    }

    private void handleDoorClosedAfterPause(LocalDateTime utc) {
        Optional<Appliance> acOpt = applianceService.getApplianceByCode(AC_CODE);
        Optional<Appliance> dehOpt = applianceService.getApplianceByCode(DEH_CODE);

        Appliance ac = acOpt.orElse(null);
        Appliance deh = dehOpt.orElse(null);

        Double targetAh = resolveDehTargetAh(deh);
        Double currentAh = resolveCurrentAh(deh, utc);
        Double currentTemp = resolveCurrentTemp(ac, utc);
        Double minTempFloor = resolveMinTempFloor(ac);

        boolean needsHumidityRecovery = ac != null
                && acLockedByDoor
                && targetAh != null
                && currentAh != null
                && currentAh > targetAh
                && (minTempFloor == null || currentTemp == null || currentTemp > minTempFloor);

        if (needsHumidityRecovery) {
            if (deh != null && dehLockedByDoor) {
                deh.setLocked(true);
                deh.setLockedUntilUtc(null);
                applianceService.saveOrUpdateAppliance(deh);
            }

            applianceFacade.toggle(ac, ON, utc, "balcony-door-recovery", true);
            ac.setLocked(true);
            ac.setLockedUntilUtc(null);
            applianceService.saveOrUpdateAppliance(ac);

            mode = Mode.RECOVERING_HUMIDITY;
            recoveryStartedUtc = utc;
            recoveryTargetAh = targetAh;
            closedSinceUtc = null;

            log.info("Balcony door closed: starting AC humidity recovery (ah={} -> target={}, temp={})",
                    currentAh, targetAh, currentTemp);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ah", currentAh);
            data.put("targetAh", targetAh);
            if (currentTemp != null) data.put("temp", currentTemp);
            if (minTempFloor != null) data.put("minTempFloor", minTempFloor);
            saveEvent(utc, "balcony-door.recovery.started", data);
            return;
        }

        String reason;
        if (!acLockedByDoor || ac == null) {
            reason = "ac_prelocked";
        } else if (targetAh == null || currentAh == null) {
            reason = "missing_humidity_data";
        } else if (currentAh <= targetAh) {
            reason = "humidity_already_below_target";
        } else {
            reason = "below_min_temp_floor";
        }

        releaseDoorLocks(ac, deh, utc, false);
        resetToNormal();

        log.info("Balcony door closed: resuming normal climate without AC recovery (reason={}, ah={}, targetAh={})",
                reason, currentAh, targetAh);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        if (currentAh != null) data.put("ah", currentAh);
        if (targetAh != null) data.put("targetAh", targetAh);
        saveEvent(utc, "balcony-door.climate.resumed", data);
    }

    private void checkRecoveryCompletion(LocalDateTime utc) {
        Appliance ac = applianceService.getApplianceByCode(AC_CODE).orElse(null);
        Appliance deh = applianceService.getApplianceByCode(DEH_CODE).orElse(null);

        Double targetAh = resolveDehTargetAh(deh);
        if (targetAh != null) {
            recoveryTargetAh = targetAh;
        }
        Double currentAh = resolveCurrentAh(deh, utc);
        Double currentTemp = resolveCurrentTemp(ac, utc);
        Double minTempFloor = resolveMinTempFloor(ac);

        String exitReason = null;
        if (ac == null || ac.getState() != ON) {
            exitReason = "ac_turned_off";
        } else if (targetAh == null) {
            exitReason = "missing_deh_target";
        } else if (currentAh != null && currentAh <= targetAh) {
            exitReason = "humidity_reached";
        } else if (minTempFloor != null && currentTemp != null && currentTemp <= minTempFloor) {
            exitReason = "min_temp_floor";
        } else if (recoveryStartedUtc != null && !utc.isBefore(recoveryStartedUtc.plusMinutes(MAX_RECOVERY_MINUTES))) {
            exitReason = "max_duration";
        }

        if (exitReason != null) {
            boolean turnOffAcIfCool = !"ac_turned_off".equals(exitReason);
            finishRecovery(utc, exitReason, currentAh, targetAh, currentTemp, turnOffAcIfCool);
        }
    }

    private void finishRecovery(LocalDateTime utc, String reason, Double currentAh, Double targetAh,
                                Double currentTemp, boolean turnOffAcIfCool) {
        Appliance ac = applianceService.getApplianceByCode(AC_CODE).orElse(null);
        Appliance deh = applianceService.getApplianceByCode(DEH_CODE).orElse(null);
        Long durationSec = recoveryStartedUtc != null ? Duration.between(recoveryStartedUtc, utc).getSeconds() : null;

        boolean shouldTurnAcOff = turnOffAcIfCool
                && ac != null
                && acLockedByDoor
                && ac.getState() == ON
                && ac.getSetting() != null
                && ac.getHysteresisOff() != null
                && currentTemp != null
                && currentTemp < ac.getSetting() - ac.getHysteresisOff();

        releaseDoorLocks(ac, deh, utc, shouldTurnAcOff);
        resetToNormal();

        log.info("Balcony door humidity recovery finished (reason={}, ah={}, targetAh={}, temp={}, durationSec={})",
                reason, currentAh, targetAh, currentTemp, durationSec);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        if (currentAh != null) data.put("ah", currentAh);
        if (targetAh != null) data.put("targetAh", targetAh);
        if (currentTemp != null) data.put("temp", currentTemp);
        if (durationSec != null) data.put("durationSeconds", durationSec);
        saveEvent(utc, "balcony-door.recovery.completed", data);
    }

    private void releaseDoorLocks(Appliance ac, Appliance deh, LocalDateTime utc, boolean turnAcOff) {
        if (ac != null && acLockedByDoor) {
            if (acPreviousLockedUntilUtc != null && acPreviousLockedUntilUtc.isAfter(utc)) {
                ac.setLocked(true);
                ac.setLockedUntilUtc(acPreviousLockedUntilUtc);
            } else {
                ac.setLocked(false);
                ac.setLockedUntilUtc(null);
            }
            if (turnAcOff && ac.getState() == ON) {
                applianceFacade.toggle(ac, OFF, utc, "balcony-door-recovery-done", true);
            }
            applianceService.saveOrUpdateAppliance(ac);
        }

        if (deh != null && dehLockedByDoor) {
            LocalDateTime minOffUntil = resolveMinOffUntil(deh);
            if (minOffUntil != null && minOffUntil.isAfter(utc)) {
                deh.setLocked(true);
                deh.setLockedUntilUtc(minOffUntil);
            } else {
                deh.setLocked(false);
                deh.setLockedUntilUtc(null);
            }
            applianceService.saveOrUpdateAppliance(deh);
        }
    }

    private void resetToNormal() {
        mode = Mode.NORMAL;
        acLockedByDoor = false;
        dehLockedByDoor = false;
        acPreviousLockedUntilUtc = null;
        closedSinceUtc = null;
        pausedSinceUtc = null;
        recoveryStartedUtc = null;
        recoveryTargetAh = null;
    }

    private LocalDateTime resolveMinOffUntil(Appliance appliance) {
        if (appliance.getState() != OFF || appliance.getMinimumOffCycleMinutes() == null || appliance.getSwitchedOff() == null) {
            return null;
        }
        return appliance.getSwitchedOff().plusMinutes(appliance.getMinimumOffCycleMinutes());
    }

    private Double resolveDehTargetAh(Appliance deh) {
        if (deh == null || deh.getSetting() == null) {
            return null;
        }
        double hystOff = deh.getHysteresisOff() != null ? deh.getHysteresisOff() : 0.0;
        return deh.getSetting() - hystOff;
    }

    private Double resolveMinTempFloor(Appliance ac) {
        if (ac == null || ac.getSetting() == null) {
            return null;
        }
        return ac.getSetting() - MIN_TEMP_MARGIN_C;
    }

    private Double resolveCurrentAh(Appliance deh, LocalDateTime utc) {
        if (deh != null && deh.getActual() != null) {
            return deh.getActual();
        }
        return indicationServiceV3.findLatestRecent(AVERAGE_LOCATION_ID, "ah", utc.minusMinutes(INDICATION_LOOKBACK_MINUTES))
                .map(IndicationV3::getValue)
                .orElse(null);
    }

    private Double resolveCurrentTemp(Appliance ac, LocalDateTime utc) {
        if (ac != null && ac.getActual() != null) {
            return ac.getActual();
        }
        return indicationServiceV3.findLatestRecent(AVERAGE_LOCATION_ID, "temp", utc.minusMinutes(INDICATION_LOOKBACK_MINUTES))
                .map(IndicationV3::getValue)
                .orElse(null);
    }

    private void saveEvent(LocalDateTime utc, String type, Map<String, Object> data) {
        eventRepository.save(Event.builder()
                .utcTime(utc)
                .type(type)
                .device(DOOR_DEVICE_ID)
                .data(data)
                .build());
    }
}
