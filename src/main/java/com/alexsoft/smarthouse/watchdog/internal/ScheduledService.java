package com.alexsoft.smarthouse.watchdog.internal;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import com.alexsoft.smarthouse.appliance.AcConsumptionService;
import com.alexsoft.smarthouse.appliance.ApplianceFacade;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.appliance.GadgetPlaytimeService;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.appliance.ApplianceService;

import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import jakarta.transaction.Transactional;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.getLocalDateTime;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;
import static com.alexsoft.smarthouse.core.util.DateUtils.toLocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class ScheduledService {

    public static final List<String> TREND_DEVICE_IDS = List.of("935-CORKWOOD-MB", "935-CORKWOOD-LR");
    public static final List<String> TREND_MEASURE_TYPES = List.of("ah", "temp");
    public static final String TARGET_LOCATION_ID = "TARGET";
    private static final double DEH_OPERATING_POWER_THRESHOLD_WATTS = 50.0;
    private static final int DEH_FAN_MIN_CONTINUOUS_MINUTES = 20;
    private static final int DEH_ANOMALY_DELAY_MINUTES = 5;
    private static final int DEH_FCM_REMINDER_MINUTES = 30;

    private final ApplianceService applianceService;
    private final ApplianceFacade applianceFacade;
    private final AcConsumptionService acConsumptionService;
    private final BalconyDoorClimateService balconyDoorClimateService;
    private final GadgetPlaytimeService gadgetPlaytimeService;
    private final IndicationRepositoryV3 indicationRepositoryV3;
    private final IndicationServiceV3 indicationServiceV3;
    private final MessageSenderService messageSenderService;
    private final FcmService fcmService;

    private LocalDateTime dehLowPowerSinceUtc;
    private LocalDateTime lastDehFcmAlertUtc;


    @Scheduled(cron = "*/5 * * * * *")
    @Transactional
    public void checkDehPowerAnomaly() {
        checkDehPowerAnomaly(getUtc());
    }

    public void checkDehPowerAnomaly(LocalDateTime utc) {
        int localHour = toLocalDateTime(utc).getHour();
        if (localHour < 9 || localHour >= 23) {
            dehLowPowerSinceUtc = null;
            lastDehFcmAlertUtc = null;
            return;
        }
        Optional<Appliance> dehOpt = applianceService.getApplianceByCode("DEH");
        if (dehOpt.isEmpty() || dehOpt.get().getState() != ON) {
            dehLowPowerSinceUtc = null;
            lastDehFcmAlertUtc = null;
            return;
        }
        Appliance deh = dehOpt.get();
        if (dehLowPowerSinceUtc != null && deh.getSwitchedOn() != null
                && dehLowPowerSinceUtc.isBefore(deh.getSwitchedOn())) {
            dehLowPowerSinceUtc = null;
            lastDehFcmAlertUtc = null;
        }
        String powerLocationId = resolveDehPowerLocationId(deh.getZigbee2MqttTopic());
        Optional<IndicationV3> lastOpt = indicationRepositoryV3
                .findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc(powerLocationId, "power");
        if (lastOpt.isEmpty() || lastOpt.get().getValue() >= DEH_OPERATING_POWER_THRESHOLD_WATTS) {
            dehLowPowerSinceUtc = null;
            lastDehFcmAlertUtc = null;
            return;
        }
        if (dehLowPowerSinceUtc == null) {
            dehLowPowerSinceUtc = utc;
            return;
        }
        if (utc.isBefore(dehLowPowerSinceUtc.plusMinutes(DEH_ANOMALY_DELAY_MINUTES))) {
            return;
        }
        log.warn("deh.power.anomaly: state=ON and power reading={}W for >= {}m — alerting",
                lastOpt.get().getValue(), DEH_ANOMALY_DELAY_MINUTES);
        messageSenderService.sendMessage("zigbee2mqtt/LED_UNDER_TV/set", "{\"effect\": \"blink\"}");
        if (lastDehFcmAlertUtc == null || !utc.isBefore(lastDehFcmAlertUtc.plusMinutes(DEH_FCM_REMINDER_MINUTES))) {
            fcmService.sendAlert(
                    "Dehumidifier Bucket Full",
                    "Please empty the bucket",
                    "gentle");
            lastDehFcmAlertUtc = utc;
        }
    }

    @Scheduled(cron = "0 * * * * *")
    public void recordAcConsumption() {
        if (acConsumptionService != null) {
            acConsumptionService.recordTick(getUtc());
        }
    }

    @Scheduled(cron = "*/5 * * * * *")
    public void evaluateBalconyDoorClimate() {
        balconyDoorClimateService.evaluate(getUtc());
    }

    @Scheduled(cron = "*/15 * * * * *")
    public void evaluateGadgetPlaytime() {
        if (gadgetPlaytimeService != null) {
            gadgetPlaytimeService.evaluateEnforcementAsync(getUtc());
        }
    }

    @Scheduled(cron = "0/10 * * * * ?")
    public void powerControl() {
        applianceService.getAllAppliances().forEach(app -> applianceService.powerControl(app.getCode()));
    }

    @Scheduled(cron = "${smarthouse.deh-fan-cron:-}")
    @Transactional
    public void controlFanForDeh() {
        controlFanForDeh(getUtc());
    }

    public void controlFanForDeh(LocalDateTime utc) {
        applianceService.getApplianceByCodeReadOnly("AC").ifPresent(ac -> {
            if (ac.getState() != OFF) {
                return;
            }

            LocalDateTime twentyMinutesAgo = utc.minusMinutes(DEH_FAN_MIN_CONTINUOUS_MINUTES);
            boolean acOffForAtLeast20Min = ac.getSwitchedOff() == null || !ac.getSwitchedOff().isAfter(twentyMinutesAgo);

            LocalDateTime now = toLocalDateTime(utc);
            int minute = now.getMinute();
            boolean fanNeedsToBeTurnedOn = (minute < 10) || (minute >= 30 && minute < 40);

            Optional<Appliance> dehOpt = applianceService.getApplianceByCode("DEH");
            boolean dehOnForAtLeast20Min = dehOpt
                    .map(deh -> deh.getState() == ON
                            && deh.getSwitchedOn() != null
                            && !deh.getSwitchedOn().isAfter(twentyMinutesAgo))
                    .orElse(false);

            String dehLocationId = dehOpt
                    .map(deh -> resolveDehPowerLocationId(deh.getZigbee2MqttTopic()))
                    .orElse("DEH");
            int periodMin = ac.getAveragePeriodMinutes() != null ? ac.getAveragePeriodMinutes() : 1;
            LocalDateTime averageStart = utc.minus(Duration.ofMinutes(periodMin));
            OptionalDouble avgDehPower = indicationRepositoryV3.findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(
                    List.of(dehLocationId), averageStart, "power").stream().mapToDouble(IndicationV3::getValue).average();

            applianceService.getApplianceByCode("FAN").ifPresent(fan -> {
                if (fan.isLocked() || Boolean.FALSE.equals(fan.getSensorControlled())) {
                    return;
                }
                ApplianceState target = acOffForAtLeast20Min
                        && dehOnForAtLeast20Min
                        && avgDehPower.isPresent()
                        && avgDehPower.getAsDouble() > DEH_OPERATING_POWER_THRESHOLD_WATTS
                        && fanNeedsToBeTurnedOn ? ON : OFF;
                applianceFacade.toggle(fan, target, utc, "deh-on", true);
            });
        });
    }

    private String resolveDehPowerLocationId(String zigbeeTopic) {
        if (zigbeeTopic != null && zigbeeTopic.startsWith("zigbee2mqtt/")) {
            String[] parts = zigbeeTopic.split("/");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1];
            }
        }
        return "DEH";
    }

    @Scheduled(cron = "*/5 * * * * *")
    @Transactional
    public void saveAcThresholds() {
        LocalDateTime utc = getUtc();
        LocalDateTime local = getLocalDateTime();
        Optional<Appliance> acOpt = applianceService.getApplianceByCode("AC");
        acOpt.ifPresent(ac -> saveThresholdForAppliance(ac, ac.getState(), "temp", utc, local));

        Optional<Appliance> dehOpt = applianceService.getApplianceByCode("DEH");
        if (dehOpt.isPresent()) {
            Appliance deh = dehOpt.get();
            ApplianceState ahControlState = applianceService.isAcHumidityMode() && acOpt.isPresent()
                    ? acOpt.get().getState()
                    : deh.getState();
            saveThresholdForAppliance(deh, ahControlState, "ah", utc, local);
        }
    }

    private void saveThresholdForAppliance(Appliance appliance, ApplianceState effectiveState,
                                           String measurementType, LocalDateTime utc, LocalDateTime local) {
        if (appliance.getSetting() == null) {
            return;
        }
        double target = effectiveState == ON
                ? appliance.getSetting() - appliance.getHysteresisOff()
                : appliance.getSetting() + appliance.getHysteresisOn();
        indicationServiceV3.save(IndicationV3.builder().publisherId("i7-4770k").measurementType(measurementType)
                .locationId(TARGET_LOCATION_ID).utcTime(utc).localTime(local)
                .value(target).build());
    }

    @Scheduled(cron = "*/3 * * * * *")
    @Transactional
    public void calculateTrends() {
        LocalDateTime utcDateTime = getUtc();
        TREND_MEASURE_TYPES.forEach(measurementType -> {
            calculateTrendAndSend(utcDateTime, 1, measurementType, TREND_DEVICE_IDS);
            calculateTrendAndSend(utcDateTime, 5, measurementType, TREND_DEVICE_IDS);
        });
    }


    public void calculateTrendAndSend(LocalDateTime utcDateTime, int minutes, String measurementType, List<String> deviceIds) {
        Comparator<IndicationV3> comparator = Comparator.comparing(IndicationV3::getUtcTime);
        List<IndicationV3> averages = indicationRepositoryV3.findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(
                deviceIds, utcDateTime.minusMinutes(minutes), measurementType);
        Optional<IndicationV3> first = averages.stream().max(comparator);
        Optional<IndicationV3> second = averages.stream().min(comparator);
        if (first.map(IndicationV3::getValue).isEmpty() || second.map(IndicationV3::getValue).isEmpty()) {
            return;
        }
        long secondsDifference = Duration.between(second.get().getLocalTime(), first.get().getLocalTime()).toSeconds();
        if (secondsDifference < ((long) minutes * 60 * 0.85)) {
            return;
        }
        Double trend = (first.get().getValue() - second.get().getValue()) / secondsDifference * 3600;
        indicationServiceV3.save(IndicationV3.builder().locationId("935-CORKWOOD-TREND%d".formatted(minutes)).localTime(getLocalDateTime()).utcTime(getUtc())
                .publisherId("i7-4770k").measurementType(measurementType.equals("ah") ? "ah" : "temp").value(trend).build());
    }

}
