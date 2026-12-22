package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.mqtt.MqttMessageReceivedEvent;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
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
import java.util.concurrent.atomic.AtomicBoolean;

import static com.alexsoft.smarthouse.appliance.ApplianceService.AVERAGE_LOCATION_ID;
import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

@Service
@RequiredArgsConstructor
@Slf4j
public class BalconyDoorClimateService {

    public static final String DOOR_DEVICE_ID = "BALCONY_DOOR";
    public static final String STATE_SETTING_KEY = "balcony_door_climate_state";
    public static final long OPEN_GRACE_SECONDS = 60;
    public static final long CLOSE_DEBOUNCE_SECONDS = 10;
    public static final long MAX_RECOVERY_MINUTES = 60;

    private static final String AC_CODE = "AC";
    private static final String DEH_CODE = "DEH";
    private static final String RECOVERY_PRE_OFF_SOURCE = "balcony-door-recovery";
    private static final long INDICATION_LOOKBACK_MINUTES = 10;
    private static final int PRE_OFF_TREND_WINDOW_SECONDS = 120;
    private static final double PRE_OFF_MAX_AH_DROP = 0.35;
    private static final double PRE_OFF_MAX_TEMP_DROP = 0.25;
    private static final double PRE_OFF_CANCEL_AH_MARGIN = 0.05;

    public enum Mode {
        NORMAL,
        DOOR_OPEN_GRACE,
        DOOR_OPEN_PAUSED,
        RECOVERING_HUMIDITY
    }

    public record StatusSnapshot(
            Boolean open,
            Mode mode,
            Double recoveryStartAh,
            Double recoveryTargetAh,
            Long openSeconds,
            long graceSeconds,
            boolean acLockedByDoor,
            boolean dehLockedByDoor
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PersistedState(
            Boolean doorOpen,
            String mode,
            String openSinceUtc,
            String closedSinceUtc,
            String pausedSinceUtc,
            String recoveryStartedUtc,
            boolean acLockedByDoor,
            boolean dehLockedByDoor,
            String acPreviousLockedUntilUtc,
            Double recoveryTargetAh,
            Double recoveryStartAh
    ) {
    }

    private final ApplianceRepository applianceRepository;
    private final ApplianceFacade applianceFacade;
    private final IndicationServiceV3 indicationServiceV3;
    private final EventRepository eventRepository;
    private final GlobalSettingRepository globalSettingRepository;
    private final AcControlModeService acControlModeService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // Pure in-memory lock — NEVER held across DB or MQTT calls to prevent JVM+Postgres deadlocks
    private final Object stateLock = new Object();
    private final AtomicBoolean evaluating = new AtomicBoolean(false);

    private volatile Boolean doorOpen;
    private Mode mode = Mode.NORMAL;
    private LocalDateTime openSinceUtc;
    private LocalDateTime closedSinceUtc;
    private LocalDateTime pausedSinceUtc;
    private LocalDateTime recoveryStartedUtc;
    private boolean acLockedByDoor;
    private boolean dehLockedByDoor;
    private LocalDateTime acPreviousLockedUntilUtc;
    private Double recoveryStartAh;
    private Double recoveryTargetAh;

    @PostConstruct
    public void loadPersistedState() {
        if (globalSettingRepository == null) {
            return;
        }
        try {
            Optional<GlobalSetting> settingOpt = globalSettingRepository.findById(STATE_SETTING_KEY);
            if (settingOpt.isEmpty() || settingOpt.get().getValue() == null || settingOpt.get().getValue().isBlank()) {
                return;
            }
            PersistedState saved = objectMapper.readValue(settingOpt.get().getValue(), PersistedState.class);
            synchronized (stateLock) {
                this.doorOpen = saved.doorOpen();
                this.mode = saved.mode() != null ? Mode.valueOf(saved.mode()) : Mode.NORMAL;
                this.openSinceUtc = parseTime(saved.openSinceUtc());
                this.closedSinceUtc = parseTime(saved.closedSinceUtc());
                this.pausedSinceUtc = parseTime(saved.pausedSinceUtc());
                this.recoveryStartedUtc = parseTime(saved.recoveryStartedUtc());
                this.acLockedByDoor = saved.acLockedByDoor();
                this.dehLockedByDoor = saved.dehLockedByDoor();
                this.acPreviousLockedUntilUtc = parseTime(saved.acPreviousLockedUntilUtc());
                this.recoveryStartAh = saved.recoveryStartAh();
                this.recoveryTargetAh = saved.recoveryTargetAh();
            }
            log.info("Restored BALCONY_DOOR climate state: doorOpen={}, mode={}, acLockedByDoor={}, dehLockedByDoor={}",
                    doorOpen, mode, acLockedByDoor, dehLockedByDoor);
        } catch (Exception e) {
            log.warn("Failed to restore persisted BALCONY_DOOR climate state, starting in NORMAL mode", e);
        }
    }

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

    public void onDoorContactChanged(boolean isOpen, LocalDateTime utc) {
        boolean stateChanged;
        Mode currentMode;
        PersistedState toPersist;

        synchronized (stateLock) {
            stateChanged = !Boolean.valueOf(isOpen).equals(doorOpen);
            doorOpen = isOpen;

            if (isOpen) {
                closedSinceUtc = null;
                if (openSinceUtc == null) {
                    openSinceUtc = utc;
                }
                if (mode == Mode.NORMAL) {
                    mode = Mode.DOOR_OPEN_GRACE;
                }
            } else {
                openSinceUtc = null;
                if (mode == Mode.DOOR_OPEN_GRACE) {
                    mode = Mode.NORMAL;
                    closedSinceUtc = null;
                } else if (mode == Mode.DOOR_OPEN_PAUSED && closedSinceUtc == null) {
                    closedSinceUtc = utc;
                }
            }
            currentMode = mode;
            toPersist = snapshotForPersistenceLocked();
        }

        if (stateChanged) {
            persistState(toPersist);
            if (isOpen) {
                log.info("Balcony door opened (mode={})", currentMode);
                saveEvent(utc, "balcony-door.opened", Map.of("mode", currentMode.name()));
            } else {
                log.info("Balcony door closed (mode={})", currentMode);
                saveEvent(utc, "balcony-door.closed", Map.of("mode", currentMode.name()));
            }
        }
    }

    @Transactional
    public void evaluate(LocalDateTime utc) {
        if (!evaluating.compareAndSet(false, true)) {
            return;
        }
        try {
            Boolean openSnapshot;
            Mode modeSnapshot;
            LocalDateTime openSinceSnapshot;
            LocalDateTime closedSinceSnapshot;

            synchronized (stateLock) {
                openSnapshot = doorOpen;
                modeSnapshot = mode;
                openSinceSnapshot = openSinceUtc;
                closedSinceSnapshot = closedSinceUtc;
            }

            if (Boolean.TRUE.equals(openSnapshot)) {
                if ((modeSnapshot == Mode.DOOR_OPEN_GRACE || modeSnapshot == Mode.RECOVERING_HUMIDITY)
                        && openSinceSnapshot != null
                        && !utc.isBefore(openSinceSnapshot.plusSeconds(OPEN_GRACE_SECONDS))) {
                    pauseClimateForOpenDoor(utc, modeSnapshot == Mode.RECOVERING_HUMIDITY);
                }
                return;
            }

            if (modeSnapshot == Mode.DOOR_OPEN_PAUSED) {
                if (Boolean.FALSE.equals(openSnapshot)
                        && closedSinceSnapshot != null
                        && !utc.isBefore(closedSinceSnapshot.plusSeconds(CLOSE_DEBOUNCE_SECONDS))) {
                    handleDoorClosedAfterPause(utc);
                }
            } else if (modeSnapshot == Mode.RECOVERING_HUMIDITY) {
                checkRecoveryCompletion(utc);
            }
        } finally {
            evaluating.set(false);
        }
    }

    @Transactional
    public void onManualOverride(String applianceCode, Map<String, Object> updates, LocalDateTime utc) {
        if (!AC_CODE.equals(applianceCode) && !DEH_CODE.equals(applianceCode)) {
            return;
        }
        boolean unlocked = Boolean.FALSE.equals(updates.get("locked"));
        boolean turnedOff = "OFF".equalsIgnoreCase(String.valueOf(updates.get("state")));

        boolean abortRecovery = false;
        boolean persistOnly = false;
        boolean releaseAcLock = false;
        boolean releaseDehLock = false;
        LocalDateTime acPrevUntil = null;
        LocalDateTime recoveryStart = null;
        Double targetAh = null;
        PersistedState toPersist = null;

        synchronized (stateLock) {
            if (mode == Mode.DOOR_OPEN_PAUSED) {
                if (unlocked) {
                    if (AC_CODE.equals(applianceCode)) {
                        acLockedByDoor = false;
                    } else {
                        dehLockedByDoor = false;
                    }
                    persistOnly = true;
                    toPersist = snapshotForPersistenceLocked();
                }
            } else if (mode == Mode.RECOVERING_HUMIDITY) {
                if (unlocked || (AC_CODE.equals(applianceCode) && turnedOff)) {
                    if (AC_CODE.equals(applianceCode) && unlocked) {
                        acLockedByDoor = false;
                    }
                    if (DEH_CODE.equals(applianceCode) && unlocked) {
                        dehLockedByDoor = false;
                    }
                    releaseAcLock = acLockedByDoor;
                    releaseDehLock = dehLockedByDoor;
                    acPrevUntil = acPreviousLockedUntilUtc;
                    recoveryStart = recoveryStartedUtc;
                    targetAh = recoveryTargetAh;
                    resetToNormalLocked();
                    abortRecovery = true;
                    toPersist = snapshotForPersistenceLocked();
                }
            }
        }

        if (persistOnly) {
            persistState(toPersist);
        } else if (abortRecovery) {
            log.info("Manual override on {} aborted balcony-door humidity recovery", applianceCode);
            Appliance ac = applianceRepository.findById(AC_CODE).orElse(null);
            Appliance deh = applianceRepository.findById(DEH_CODE).orElse(null);
            releaseDoorLocks(ac, deh, utc, releaseAcLock, releaseDehLock, acPrevUntil, false);
            persistState(toPersist);
            Long durationSec = recoveryStart != null ? Duration.between(recoveryStart, utc).getSeconds() : null;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", "manual_override");
            if (targetAh != null) data.put("targetAh", targetAh);
            if (durationSec != null) data.put("durationSeconds", durationSec);
            saveEvent(utc, "balcony-door.recovery.completed", data);
        }
    }

    @Transactional
    public boolean cancelRecovery(LocalDateTime utc) {
        boolean releaseAcLock;
        boolean releaseDehLock;
        LocalDateTime acPrevUntil;
        LocalDateTime recoveryStart;
        Double targetAh;
        PersistedState toPersist;

        synchronized (stateLock) {
            if (mode != Mode.RECOVERING_HUMIDITY) {
                return false;
            }
            releaseAcLock = acLockedByDoor;
            releaseDehLock = dehLockedByDoor;
            acPrevUntil = acPreviousLockedUntilUtc;
            recoveryStart = recoveryStartedUtc;
            targetAh = recoveryTargetAh;
            resetToNormalLocked();
            toPersist = snapshotForPersistenceLocked();
        }

        Appliance ac = applianceRepository.findById(AC_CODE).orElse(null);
        Appliance deh = applianceRepository.findById(DEH_CODE).orElse(null);
        Double currentTemp = resolveCurrentTemp(ac, utc);
        Double currentAh = resolveCurrentAh(deh, utc);

        boolean shouldTurnAcOff = ac != null
                && releaseAcLock
                && ac.getState() == ON
                && isAcBelowOffThreshold(ac, deh, currentTemp, currentAh);

        releaseDoorLocks(ac, deh, utc, releaseAcLock, releaseDehLock, acPrevUntil, shouldTurnAcOff);
        persistState(toPersist);

        Long durationSec = recoveryStart != null ? Duration.between(recoveryStart, utc).getSeconds() : null;
        log.info("Balcony door humidity recovery cancelled by user (ah={}, targetAh={}, temp={}, turnAcOff={})",
                currentAh, targetAh, currentTemp, shouldTurnAcOff);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", "cancelled");
        if (currentAh != null) data.put("ah", currentAh);
        if (targetAh != null) data.put("targetAh", targetAh);
        if (currentTemp != null) data.put("temp", currentTemp);
        if (durationSec != null) data.put("durationSeconds", durationSec);
        saveEvent(utc, "balcony-door.recovery.completed", data);
        return true;
    }

    public boolean isDoorOpen() {
        return Boolean.TRUE.equals(doorOpen);
    }

    public StatusSnapshot getStatus(LocalDateTime utc) {
        synchronized (stateLock) {
            Long openSecs = (Boolean.TRUE.equals(doorOpen) && openSinceUtc != null && !utc.isBefore(openSinceUtc))
                    ? Duration.between(openSinceUtc, utc).getSeconds()
                    : null;
            return new StatusSnapshot(doorOpen, mode, recoveryStartAh, recoveryTargetAh, openSecs, OPEN_GRACE_SECONDS,
                    acLockedByDoor, dehLockedByDoor);
        }
    }

    private void pauseClimateForOpenDoor(LocalDateTime utc, boolean fromRecovery) {
        boolean nextAcLockedByDoor;
        boolean nextDehLockedByDoor;
        LocalDateTime nextAcPrevUntil;

        synchronized (stateLock) {
            nextAcLockedByDoor = acLockedByDoor;
            nextDehLockedByDoor = dehLockedByDoor;
            nextAcPrevUntil = acPreviousLockedUntilUtc;
        }

        Optional<Appliance> acOpt = applianceRepository.findById(AC_CODE);
        Optional<Appliance> dehOpt = applianceRepository.findById(DEH_CODE);

        if (acOpt.isPresent()) {
            Appliance ac = acOpt.get();
            boolean acManuallyLocked = !fromRecovery && ac.isManuallyLocked();
            if (!fromRecovery) {
                nextAcLockedByDoor = !acManuallyLocked;
                nextAcPrevUntil = (!acManuallyLocked && ac.isLocked() && ac.getLockedUntilUtc() != null)
                        ? ac.getLockedUntilUtc()
                        : null;
            }
            if (!acManuallyLocked) {
                if (ac.getState() != OFF) {
                    applianceFacade.toggle(ac, OFF, utc, "balcony-door", true);
                }
                if (nextAcLockedByDoor) {
                    ac.setLocked(true);
                    ac.setLockedUntilUtc(null);
                    ac.setLockSource(Appliance.LOCK_SOURCE_DOOR);
                    applianceRepository.save(ac);
                }
            }
        }

        if (dehOpt.isPresent()) {
            Appliance deh = dehOpt.get();
            boolean dehManuallyLocked = !fromRecovery && deh.isManuallyLocked();
            if (!fromRecovery) {
                nextDehLockedByDoor = !dehManuallyLocked;
            }
            if (!dehManuallyLocked) {
                if (deh.getState() != OFF) {
                    applianceFacade.toggle(deh, OFF, utc, "balcony-door", true);
                }
                if (nextDehLockedByDoor) {
                    deh.setLocked(true);
                    deh.setLockedUntilUtc(null);
                    deh.setLockSource(Appliance.LOCK_SOURCE_DOOR);
                    applianceRepository.save(deh);
                }
            }
        }

        PersistedState toPersist;
        synchronized (stateLock) {
            acLockedByDoor = nextAcLockedByDoor;
            dehLockedByDoor = nextDehLockedByDoor;
            acPreviousLockedUntilUtc = nextAcPrevUntil;
            mode = Mode.DOOR_OPEN_PAUSED;
            pausedSinceUtc = utc;
            closedSinceUtc = Boolean.FALSE.equals(doorOpen) ? utc : null;
            recoveryStartedUtc = null;
            recoveryTargetAh = null;
            toPersist = snapshotForPersistenceLocked();
        }
        persistState(toPersist);

        log.info("Balcony door open >= {}s: paused AC (doorLock={}) and DEH (doorLock={})",
                OPEN_GRACE_SECONDS, nextAcLockedByDoor, nextDehLockedByDoor);
        saveEvent(utc, "balcony-door.climate.paused", Map.of(
                "graceSeconds", OPEN_GRACE_SECONDS,
                "acLockedByDoor", nextAcLockedByDoor,
                "dehLockedByDoor", nextDehLockedByDoor
        ));
    }

    private void handleDoorClosedAfterPause(LocalDateTime utc) {
        boolean acDoorLock;
        boolean dehDoorLock;
        LocalDateTime acPrevUntil;
        synchronized (stateLock) {
            acDoorLock = acLockedByDoor;
            dehDoorLock = dehLockedByDoor;
            acPrevUntil = acPreviousLockedUntilUtc;
        }

        Appliance ac = applianceRepository.findById(AC_CODE).orElse(null);
        Appliance deh = applianceRepository.findById(DEH_CODE).orElse(null);

        Double targetAh = resolveDehTargetAh(deh);
        Double currentAh = resolveCurrentAh(deh, utc);
        Double currentTemp = resolveCurrentTemp(ac, utc);

        boolean needsHumidityRecovery = !isAcHumidityMode()
                && ac != null
                && acDoorLock
                && targetAh != null
                && currentAh != null
                && currentAh > targetAh;

        if (needsHumidityRecovery) {
            if (deh != null && dehDoorLock) {
                deh.setLocked(true);
                deh.setLockedUntilUtc(null);
                deh.setLockSource(Appliance.LOCK_SOURCE_DOOR);
                applianceRepository.save(deh);
            }

            applianceFacade.toggle(ac, ON, utc, "balcony-door-recovery", true);
            ac.setLocked(true);
            ac.setLockedUntilUtc(null);
            ac.setLockSource(Appliance.LOCK_SOURCE_DOOR);
            applianceRepository.save(ac);

            PersistedState toPersist;
            synchronized (stateLock) {
                mode = Mode.RECOVERING_HUMIDITY;
                recoveryStartedUtc = utc;
                recoveryStartAh = currentAh;
                recoveryTargetAh = targetAh;
                closedSinceUtc = null;
                toPersist = snapshotForPersistenceLocked();
            }
            persistState(toPersist);

            log.info("Balcony door closed: starting AC humidity recovery (ah={} -> target={}, temp={})",
                    currentAh, targetAh, currentTemp);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ah", currentAh);
            data.put("targetAh", targetAh);
            if (currentTemp != null) data.put("temp", currentTemp);
            saveEvent(utc, "balcony-door.recovery.started", data);
            return;
        }

        String reason;
        if (isAcHumidityMode()) {
            reason = "ac_humidity_mode";
        } else if (!acDoorLock || ac == null) {
            reason = "ac_prelocked";
        } else if (targetAh == null || currentAh == null) {
            reason = "missing_humidity_data";
        } else {
            reason = "humidity_already_below_target";
        }

        releaseDoorLocks(ac, deh, utc, acDoorLock, dehDoorLock, acPrevUntil, false);
        PersistedState toPersist;
        synchronized (stateLock) {
            resetToNormalLocked();
            toPersist = snapshotForPersistenceLocked();
        }
        persistState(toPersist);

        log.info("Balcony door closed: resuming normal climate without AC recovery (reason={}, ah={}, targetAh={})",
                reason, currentAh, targetAh);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        if (currentAh != null) data.put("ah", currentAh);
        if (targetAh != null) data.put("targetAh", targetAh);
        saveEvent(utc, "balcony-door.climate.resumed", data);
    }

    private void checkRecoveryCompletion(LocalDateTime utc) {
        LocalDateTime recoveryStart;
        boolean acDoorLock;
        boolean dehDoorLock;
        LocalDateTime acPrevUntil;
        synchronized (stateLock) {
            if (mode != Mode.RECOVERING_HUMIDITY) {
                return;
            }
            recoveryStart = recoveryStartedUtc;
            acDoorLock = acLockedByDoor;
            dehDoorLock = dehLockedByDoor;
            acPrevUntil = acPreviousLockedUntilUtc;
        }

        Appliance ac = applianceRepository.findById(AC_CODE).orElse(null);
        Appliance deh = applianceRepository.findById(DEH_CODE).orElse(null);

        Double targetAh = resolveDehTargetAh(deh);
        Double currentAh = resolveCurrentAh(deh, utc);
        Double currentTemp = resolveCurrentTemp(ac, utc);
        boolean persistStartPeak = false;
        PersistedState peakSnapshot = null;
        synchronized (stateLock) {
            if (targetAh != null) {
                recoveryTargetAh = targetAh;
            }
            if (currentAh != null && (recoveryStartAh == null || currentAh > recoveryStartAh)) {
                recoveryStartAh = currentAh;
                persistStartPeak = true;
                peakSnapshot = snapshotForPersistenceLocked();
            }
        }
        if (persistStartPeak) {
            persistState(peakSnapshot);
        }

        String exitReason = null;
        boolean completedPreOff = false;
        if (isAcHumidityMode()) {
            exitReason = "ac_humidity_mode";
        } else if (ac == null || ac.getState() != ON) {
            exitReason = "ac_turned_off";
        } else if (targetAh == null) {
            exitReason = "missing_deh_target";
        } else if (recoveryStart != null && !utc.isBefore(recoveryStart.plusMinutes(MAX_RECOVERY_MINUTES))) {
            exitReason = "max_duration";
        } else if (currentAh != null) {
            double projectedAh = projectFallingValue(currentAh, "ah", utc, PRE_OFF_MAX_AH_DROP);
            Double projectedTemp = currentTemp != null
                    ? projectFallingValue(currentTemp, "temp", utc, PRE_OFF_MAX_TEMP_DROP)
                    : null;
            boolean wouldTurnAcOff = acDoorLock
                    && isAcBelowOffThreshold(ac, deh, projectedTemp, projectedAh);

            if (applianceFacade.isAcPreOffActiveFor(RECOVERY_PRE_OFF_SOURCE)) {
                if (applianceFacade.isAcPreOffElapsed(utc)) {
                    exitReason = "humidity_reached";
                    completedPreOff = true;
                } else if (!wouldTurnAcOff || (currentAh > targetAh && projectedAh > targetAh + PRE_OFF_CANCEL_AH_MARGIN)) {
                    applianceFacade.cancelAcPreOff(ac);
                } else {
                    return;
                }
            } else if (currentAh > targetAh && wouldTurnAcOff && projectedAh <= targetAh) {
                log.info("Balcony door recovery predictive 82s pre-off: ah={}, projectedAh={}, targetAh={}",
                        String.format("%.2f", currentAh), String.format("%.2f", projectedAh), String.format("%.2f", targetAh));
                applianceFacade.initiateAcPreOff(ac, utc, RECOVERY_PRE_OFF_SOURCE);
                return;
            } else if (currentAh <= targetAh) {
                exitReason = "humidity_reached";
            }
        }

        if (exitReason != null) {
            boolean turnOffAcIfCool = !"ac_turned_off".equals(exitReason) && !"ac_humidity_mode".equals(exitReason);
            boolean shouldTurnAcOff = turnOffAcIfCool
                    && ac != null
                    && acDoorLock
                    && ac.getState() == ON
                    && (completedPreOff || isAcBelowOffThreshold(ac, deh, currentTemp, currentAh));

            releaseDoorLocks(ac, deh, utc, acDoorLock, dehDoorLock, acPrevUntil, shouldTurnAcOff);

            PersistedState toPersist;
            synchronized (stateLock) {
                resetToNormalLocked();
                toPersist = snapshotForPersistenceLocked();
            }
            persistState(toPersist);

            Long durationSec = recoveryStart != null ? Duration.between(recoveryStart, utc).getSeconds() : null;
            log.info("Balcony door humidity recovery finished (reason={}, ah={}, targetAh={}, temp={}, durationSec={})",
                    exitReason, currentAh, targetAh, currentTemp, durationSec);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", exitReason);
            if (currentAh != null) data.put("ah", currentAh);
            if (targetAh != null) data.put("targetAh", targetAh);
            if (currentTemp != null) data.put("temp", currentTemp);
            if (durationSec != null) data.put("durationSeconds", durationSec);
            saveEvent(utc, "balcony-door.recovery.completed", data);
        }
    }

    private void releaseDoorLocks(Appliance ac, Appliance deh, LocalDateTime utc,
                                  boolean releaseAcLock, boolean releaseDehLock,
                                  LocalDateTime acPrevUntil, boolean turnAcOff) {
        if (ac != null && releaseAcLock) {
            if (acPrevUntil != null && acPrevUntil.isAfter(utc)) {
                ac.setLocked(true);
                ac.setLockedUntilUtc(acPrevUntil);
                ac.setLockSource(Appliance.LOCK_SOURCE_CYCLE);
            } else {
                ac.setLocked(false);
                ac.setLockedUntilUtc(null);
                ac.setLockSource(null);
            }
            if (turnAcOff && ac.getState() == ON) {
                applianceFacade.toggle(ac, OFF, utc, "balcony-door-recovery-done", true);
            } else if (applianceFacade.isAcPreOffActiveFor(RECOVERY_PRE_OFF_SOURCE)) {
                applianceFacade.cancelAcPreOff(ac);
            }
            applianceRepository.save(ac);
        }

        if (deh != null && releaseDehLock) {
            LocalDateTime minOffUntil = resolveMinOffUntil(deh);
            if (minOffUntil != null && minOffUntil.isAfter(utc)) {
                deh.setLocked(true);
                deh.setLockedUntilUtc(minOffUntil);
                deh.setLockSource(Appliance.LOCK_SOURCE_CYCLE);
            } else {
                deh.setLocked(false);
                deh.setLockedUntilUtc(null);
                deh.setLockSource(null);
            }
            applianceRepository.save(deh);
        }
    }

    private void resetToNormalLocked() {
        mode = Mode.NORMAL;
        acLockedByDoor = false;
        dehLockedByDoor = false;
        acPreviousLockedUntilUtc = null;
        closedSinceUtc = null;
        pausedSinceUtc = null;
        recoveryStartedUtc = null;
        recoveryStartAh = null;
        recoveryTargetAh = null;
    }

    private PersistedState snapshotForPersistenceLocked() {
        return new PersistedState(
                doorOpen,
                mode.name(),
                formatTime(openSinceUtc),
                formatTime(closedSinceUtc),
                formatTime(pausedSinceUtc),
                formatTime(recoveryStartedUtc),
                acLockedByDoor,
                dehLockedByDoor,
                formatTime(acPreviousLockedUntilUtc),
                recoveryTargetAh,
                recoveryStartAh
        );
    }

    private void persistState(PersistedState snapshot) {
        if (globalSettingRepository == null || snapshot == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(snapshot);
            globalSettingRepository.save(GlobalSetting.builder()
                    .key(STATE_SETTING_KEY)
                    .value(json)
                    .build());
        } catch (Exception e) {
            log.warn("Failed to persist BALCONY_DOOR climate state", e);
        }
    }

    private static String formatTime(LocalDateTime dt) {
        return dt != null ? dt.toString() : null;
    }

    private static LocalDateTime parseTime(String raw) {
        return (raw != null && !raw.isBlank()) ? LocalDateTime.parse(raw) : null;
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
        return deh.getSetting();
    }

    private Double resolveCurrentAh(Appliance deh, LocalDateTime utc) {
        if (deh != null && deh.getActual() != null) {
            return deh.getActual();
        }
        return indicationServiceV3.findLatestRecent(AVERAGE_LOCATION_ID, "ah", utc.minusMinutes(INDICATION_LOOKBACK_MINUTES))
                .map(IndicationV3::getValue)
                .orElse(null);
    }

    private double projectFallingValue(double currentVal, String measurementType, LocalDateTime utc, double maxDrop) {
        if (indicationServiceV3 == null || utc == null) {
            return currentVal;
        }
        Optional<Double> deltaOpt = indicationServiceV3.findTrendDelta(
                AVERAGE_LOCATION_ID, measurementType, PRE_OFF_TREND_WINDOW_SECONDS, utc);
        if (deltaOpt.isEmpty() || deltaOpt.get() >= 0.0) {
            return currentVal;
        }
        double predictedDrop = (-deltaOpt.get() / PRE_OFF_TREND_WINDOW_SECONDS)
                * ApplianceFacade.AC_PRE_OFF_DELAY_SECONDS;
        predictedDrop = Math.min(maxDrop, Math.max(0.0, predictedDrop));
        return currentVal - predictedDrop;
    }

    private Double resolveCurrentTemp(Appliance ac, LocalDateTime utc) {
        if (ac != null && ac.getActual() != null) {
            return ac.getActual();
        }
        return indicationServiceV3.findLatestRecent(AVERAGE_LOCATION_ID, "temp", utc.minusMinutes(INDICATION_LOOKBACK_MINUTES))
                .map(IndicationV3::getValue)
                .orElse(null);
    }

    private boolean isAcHumidityMode() {
        return acControlModeService != null && acControlModeService.isHumidityMode();
    }

    private boolean isAcBelowOffThreshold(Appliance ac, Appliance deh, Double tempVal, Double ahVal) {
        if (isAcHumidityMode()) {
            if (tempVal != null && tempVal < ApplianceService.AC_AH_MIN_TEMP_C) {
                return true;
            }
            return deh != null
                    && deh.getSetting() != null
                    && deh.getHysteresisOff() != null
                    && ahVal != null
                    && ahVal < deh.getSetting() - deh.getHysteresisOff();
        }
        return ac != null
                && ac.getSetting() != null
                && ac.getHysteresisOff() != null
                && tempVal != null
                && tempVal < ac.getSetting() - ac.getHysteresisOff();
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
