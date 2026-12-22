package com.alexsoft.smarthouse.appliance;
import com.alexsoft.smarthouse.appliance.internal.*;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.RequestRepository;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;

import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.core.Request;

import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;
import static com.alexsoft.smarthouse.core.util.DateUtils.toLocalDateTime;

@Service
@RequiredArgsConstructor
public class ApplianceService {

    public static final String MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC = "mqtt.smarthouse.power.control";
    public static final String AVERAGE_LOCATION_ID = "AVERAGE";
    public static final int DEH_QUIET_START_HOUR = 22;
    public static final int DEH_QUIET_END_HOUR = 9;
    public static final double AC_AH_MIN_TEMP_C = 20.0;
    static final int AC_PRE_OFF_TREND_WINDOW_SECONDS = 120;
    static final double AC_PRE_OFF_MAX_DROP_C = 0.25;
    static final double AC_PRE_OFF_CANCEL_MARGIN_C = 0.05;
    static final double AC_PRE_OFF_MAX_AH_DROP = 0.35;
    static final double AC_PRE_OFF_CANCEL_MARGIN_AH = 0.05;

    private static final Logger LOGGER = LoggerFactory.getLogger(ApplianceService.class);

    private final ApplianceRepository applianceRepository;
    private final IndicationRepositoryV3 indicationRepositoryV3;
    private final ApplianceGroupRepository applianceGroupRepository;
    private final IndicationServiceV3 indicationServiceV3;
    private final RequestRepository requestRepository;
    private final ApplianceFacade applianceFacade;
    private final EventRepository eventRepository;
    private final BalconyDoorClimateService balconyDoorClimateService;
    private final AcControlModeService acControlModeService;

    public AcControlMode getAcControlMode() {
        return acControlModeService != null ? acControlModeService.getMode() : AcControlMode.TEMP;
    }

    public boolean isAcHumidityMode() {
        return getAcControlMode() == AcControlMode.AH;
    }

    @Transactional
    public AcControlMode setAcControlMode(AcControlMode newMode, LocalDateTime utc) {
        AcControlMode target = newMode != null ? newMode : AcControlMode.TEMP;
        if (acControlModeService != null) {
            target = acControlModeService.setMode(target, utc);
        }
        applianceRepository.findById("AC").ifPresent(applianceFacade::cancelAcPreOff);
        if (target == AcControlMode.AH) {
            applianceRepository.findById("DEH").ifPresent(deh -> {
                if (deh.getState() == ON && !deh.isManuallyLocked()) {
                    deh.setLocked(false);
                    deh.setLockedUntilUtc(null);
                    deh.setLockSource(null);
                    LOGGER.info("AC switched to humidity (AH) mode: turning DEH OFF");
                    applianceFacade.toggle(deh, OFF, utc, "ac-humidity-mode", true);
                }
            });
        }
        return target;
    }

    @Transactional
    public void powerControl(String applianceCode) {
        powerControl(applianceCode, getUtc());
    }

    @Transactional
    public void powerControl(String applianceCode, LocalDateTime utc) {
        Appliance appliance = applianceRepository.findById(applianceCode).orElseThrow();
        appliance.setActual(null);
        checkScheduledSetting(appliance);
        checkLock(appliance, utc);

        OptionalDouble averageOptional = calculateAverage(appliance, utc);
        if (averageOptional.isPresent()) {
            double average = averageOptional.getAsDouble();
            appliance.setActual(average);
            saveAverageIndication(appliance, average, utc, toLocalDateTime(utc));

            if ("ah".equals(appliance.getMeasurementType()) && !CollectionUtils.isEmpty(appliance.getReferenceSensors())) {
                OptionalDouble avgRhOpt = calculateEqualWeightedAverage(
                        appliance.getReferenceSensors(), appliance.getAveragePeriodMinutes(), utc, "rh");
                if (avgRhOpt.isPresent()) {
                    double avgRh = avgRhOpt.getAsDouble();
                    appliance.setActualRh(avgRh);
                    indicationServiceV3.save(IndicationV3.builder().locationId(AVERAGE_LOCATION_ID).localTime(toLocalDateTime(utc)).utcTime(utc)
                            .publisherId("i7-4770k").value(avgRh).measurementType("rh").build());
                }
            }
            if ("AC".equals(appliance.getCode()) && appliance.isLocked()
                    && applianceFacade.isAcPreOffActiveFor("pwr-control")) {
                applianceFacade.cancelAcPreOff(appliance);
            }
            if (!appliance.isLocked() && appliance.getSetting() != null) {
                if ("DEH".equals(appliance.getCode()) && isDehQuietHours(utc)) {
                    if (appliance.getState() != OFF) {
                        LOGGER.info("DEH quiet hours (22:00-09:00): turning DEH OFF");
                        applianceFacade.toggle(appliance, OFF, utc, "quiet-hours", true);
                    }
                } else if ("DEH".equals(appliance.getCode()) && isAcHumidityMode()) {
                    if (appliance.getState() != OFF) {
                        LOGGER.info("AC controlling humidity (AH mode): turning DEH OFF");
                        applianceFacade.toggle(appliance, OFF, utc, "ac-humidity-mode", true);
                    }
                } else if ("AC".equals(appliance.getCode()) && isAcHumidityMode()) {
                    controlAcByHumidity(appliance, average, utc);
                } else {
                    boolean onCondition = average > appliance.getSetting() + appliance.getHysteresisOn();
                    boolean offCondition = average < appliance.getSetting() - appliance.getHysteresisOff();
                    boolean blockedByOpenDoor = ("AC".equals(appliance.getCode()) || "DEH".equals(appliance.getCode()))
                            && balconyDoorClimateService != null
                            && balconyDoorClimateService.isDoorOpen();
                    if ("AC".equals(appliance.getCode()) && !Boolean.TRUE.equals(appliance.getInverted())
                            && appliance.getState() == ON) {
                        handleAcCoolingShutoff(appliance, average, offCondition, utc);
                    } else if (Boolean.TRUE.equals(appliance.getInverted()) ? offCondition : onCondition) {
                        if (blockedByOpenDoor && appliance.getState() != ON) {
                            LOGGER.info("Skipping {} ON because BALCONY_DOOR is open", appliance.getCode());
                        } else {
                            logPwrControlDecision(appliance, ON, average, utc);
                            if (appliance.getState() != ON) {
                                applianceFacade.toggle(appliance, ON, utc, "pwr-control", true);
                            }
                        }
                    } else if (Boolean.TRUE.equals(appliance.getInverted()) ? onCondition : offCondition) {
                        logPwrControlDecision(appliance, OFF, average, utc);
                        if (appliance.getState() != OFF) {
                            applianceFacade.toggle(appliance, OFF, utc, "pwr-control", true);
                        }
                    }
                }
            }
        }

        applianceFacade.sendState(appliance);
    }

    private void controlAcByHumidity(Appliance ac, double avgTemp, LocalDateTime utc) {
        Optional<Appliance> dehOpt = applianceRepository.findById("DEH");
        if (dehOpt.isEmpty() || dehOpt.get().getSetting() == null) {
            return;
        }
        Appliance deh = dehOpt.get();
        List<String> sensors = !CollectionUtils.isEmpty(deh.getReferenceSensors())
                ? deh.getReferenceSensors()
                : ac.getReferenceSensors();
        Integer period = deh.getAveragePeriodMinutes() != null
                ? deh.getAveragePeriodMinutes()
                : ac.getAveragePeriodMinutes();
        OptionalDouble avgAhOpt = calculateEqualWeightedAverage(sensors, period, utc, "ah");
        if (avgAhOpt.isEmpty()) {
            return;
        }
        double avgAh = avgAhOpt.getAsDouble();
        double setting = deh.getSetting();
        double hystOn = deh.getHysteresisOn() != null ? deh.getHysteresisOn() : 0.5;
        double hystOff = deh.getHysteresisOff() != null ? deh.getHysteresisOff() : 0.5;

        if (avgTemp < AC_AH_MIN_TEMP_C) {
            if (ac.getState() == ON) {
                LOGGER.info("AC humidity mode min temp floor ({}°C) reached (temp={}°C, ah={}): turning AC OFF",
                        AC_AH_MIN_TEMP_C, String.format("%.2f", avgTemp), String.format("%.2f", avgAh));
                eventRepository.save(Event.builder().utcTime(utc)
                        .type("pwr-control.trigger").device(ac.getCode())
                        .data(Map.of(
                                "decision", "off",
                                "controlMode", AcControlMode.AH.name(),
                                "reason", "min-temp-floor",
                                "temp", avgTemp,
                                "minTemp", AC_AH_MIN_TEMP_C,
                                "avg", avgAh,
                                "setting", setting)).build());
                applianceFacade.toggle(ac, OFF, utc, "pwr-control", true);
            }
            return;
        }

        boolean onCondition = avgAh > setting + hystOn;
        boolean offCondition = avgAh < setting - hystOff;
        boolean blockedByOpenDoor = balconyDoorClimateService != null && balconyDoorClimateService.isDoorOpen();

        if (ac.getState() == ON) {
            handleAcHumidityShutoff(ac, avgAh, setting, hystOn, hystOff, offCondition, utc);
        } else if (onCondition) {
            if (blockedByOpenDoor) {
                LOGGER.info("Skipping AC ON (AH mode) because BALCONY_DOOR is open");
            } else {
                logAcHumidityDecision(ac, ON, avgAh, setting, hystOn, hystOff, utc);
                applianceFacade.toggle(ac, ON, utc, "pwr-control", true);
            }
        } else if (offCondition) {
            logAcHumidityDecision(ac, OFF, avgAh, setting, hystOn, hystOff, utc);
        }
    }

    private void handleAcHumidityShutoff(Appliance ac, double avgAh, double setting, double hystOn, double hystOff,
                                         boolean offCondition, LocalDateTime utc) {
        double offThreshold = setting - hystOff;
        double projectedAh = projectAcAfterPreOff(avgAh, "ah", AC_PRE_OFF_MAX_AH_DROP, utc);

        if (applianceFacade.isAcPreOffActiveFor("pwr-control")) {
            if (applianceFacade.isAcPreOffElapsed(utc)) {
                logAcHumidityDecision(ac, OFF, avgAh, setting, hystOn, hystOff, utc);
                applianceFacade.toggle(ac, OFF, utc, "pwr-control", true);
            } else if (!offCondition && projectedAh >= offThreshold + AC_PRE_OFF_CANCEL_MARGIN_AH) {
                applianceFacade.cancelAcPreOff(ac);
            }
            return;
        }

        if (offCondition) {
            logAcHumidityDecision(ac, OFF, avgAh, setting, hystOn, hystOff, utc);
            applianceFacade.toggle(ac, OFF, utc, "pwr-control", true);
        } else if (projectedAh < offThreshold) {
            LOGGER.info("AC predictive pre-off (AH mode): actualAh={}, projected82s={}, offThreshold={}",
                    String.format("%.3f", avgAh), String.format("%.3f", projectedAh), String.format("%.3f", offThreshold));
            applianceFacade.initiateAcPreOff(ac, utc, "pwr-control");
        }
    }

    private void logAcHumidityDecision(Appliance ac, ApplianceState decision, double avgAh,
                                       double setting, double hystOn, double hystOff, LocalDateTime utc) {
        String type = ac.getState() != decision ? "pwr-control.trigger" : "pwr-control.check";
        eventRepository.save(Event.builder().utcTime(utc)
                .type(type).device(ac.getCode())
                .data(Map.of(
                        "decision", decision.name().toLowerCase(),
                        "controlMode", AcControlMode.AH.name(),
                        "avg", avgAh,
                        "setting", setting,
                        "hysteresisOn", hystOn,
                        "hysteresisOff", hystOff)).build());
    }

    private void handleAcCoolingShutoff(Appliance ac, double average, boolean offCondition, LocalDateTime utc) {
        double offThreshold = ac.getSetting() - ac.getHysteresisOff();
        double projectedTemp = projectAcAfterPreOff(average, "temp", AC_PRE_OFF_MAX_DROP_C, utc);

        if (applianceFacade.isAcPreOffActiveFor("pwr-control")) {
            if (applianceFacade.isAcPreOffElapsed(utc)) {
                logPwrControlDecision(ac, OFF, average, utc);
                applianceFacade.toggle(ac, OFF, utc, "pwr-control", true);
            } else if (!offCondition && projectedTemp >= offThreshold + AC_PRE_OFF_CANCEL_MARGIN_C) {
                applianceFacade.cancelAcPreOff(ac);
            }
            return;
        }

        if (offCondition) {
            logPwrControlDecision(ac, OFF, average, utc);
            applianceFacade.toggle(ac, OFF, utc, "pwr-control", true);
        } else if (projectedTemp < offThreshold) {
            LOGGER.info("AC predictive pre-off: actual={}, projected82s={}, offThreshold={}",
                    String.format("%.3f", average), String.format("%.3f", projectedTemp), String.format("%.3f", offThreshold));
            applianceFacade.initiateAcPreOff(ac, utc, "pwr-control");
        }
    }

    private double projectAcAfterPreOff(double currentAvg, String measurementType, double maxDrop, LocalDateTime utc) {
        if (indicationServiceV3 == null || utc == null) {
            return currentAvg;
        }
        Optional<Double> deltaOpt = indicationServiceV3.findTrendDelta(
                AVERAGE_LOCATION_ID, measurementType, AC_PRE_OFF_TREND_WINDOW_SECONDS, utc);
        if (deltaOpt.isEmpty() || deltaOpt.get() >= 0.0) {
            return currentAvg;
        }
        double predictedDrop = (-deltaOpt.get() / AC_PRE_OFF_TREND_WINDOW_SECONDS)
                * ApplianceFacade.AC_PRE_OFF_DELAY_SECONDS;
        predictedDrop = Math.min(maxDrop, Math.max(0.0, predictedDrop));
        return currentAvg - predictedDrop;
    }

    public static boolean isDehQuietHours(LocalDateTime utc) {
        int localHour = toLocalDateTime(utc).getHour();
        return localHour >= DEH_QUIET_START_HOUR || localHour < DEH_QUIET_END_HOUR;
    }

    public List<Appliance> getAllAppliances() {
        return applianceRepository.findAll();
    }

    public List<Appliance> getAllAppliances(String requesterId) {
        if (requesterId != null) {
            requestRepository.save(Request.builder().requesterId(requesterId).utcTime(getUtc()).build());
        } else {
            requestRepository.save(Request.builder().requesterId("UNKNOWN").utcTime(getUtc()).build());
        }
        return applianceRepository.findAll();
    }

    @Transactional
    public Optional<Appliance> getApplianceByCode(String code) {
        return applianceRepository.findById(code);
    }

    @Transactional
    public Optional<Appliance> getApplianceByCodeReadOnly(String code) {
        return applianceRepository.findByIdForRead(code);
    }

    @Transactional
    public Optional<Appliance> getApplianceByZigbeeTopic(String topic) {
        return applianceRepository.findByZigbee2MqttTopicStartingWith(topic);
    }

    public Appliance saveOrUpdateAppliance(Appliance appliance) {
        return applianceRepository.save(appliance);
    }

    private void checkScheduledSetting(Appliance appliance) {
        //  todo doublecheck this logic, seemed like didn't work well with AC heating mode
        Double scheduledSetting = appliance.determineScheduledSetting();
        if (scheduledSetting != null && !Objects.equals(appliance.getScheduledSetting(), scheduledSetting)) {
            appliance.setScheduledSetting(scheduledSetting);
            appliance.setSetting(scheduledSetting);
        }

    }

    private static final int FALLBACK_MAX_AGE_MINUTES = 5;

    private OptionalDouble calculateAverage(Appliance appliance, LocalDateTime utc) {
        return calculateEqualWeightedAverage(
                appliance.getReferenceSensors(),
                appliance.getAveragePeriodMinutes(),
                utc,
                appliance.getMeasurementType());
    }

    private OptionalDouble calculateEqualWeightedAverage(
            List<String> referenceSensors, Integer averagePeriodMinutes, LocalDateTime utc, String measurementType) {
        if (CollectionUtils.isEmpty(referenceSensors)) {
            return OptionalDouble.empty();
        }
        int periodMin = averagePeriodMinutes != null ? averagePeriodMinutes : 1;
        LocalDateTime averageStart = utc.minus(Duration.ofMinutes(periodMin));
        LocalDateTime fallbackCutoff = utc.minus(Duration.ofMinutes(Math.max(periodMin, FALLBACK_MAX_AGE_MINUTES)));

        double sum = 0.0;
        int count = 0;
        for (String sensorLocationId : referenceSensors) {
            Optional<Double> sensorAvg = indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                    List.of(sensorLocationId), averageStart, measurementType);
            if (sensorAvg.isPresent()) {
                sum += sensorAvg.get();
                count++;
            } else {
                Optional<IndicationV3> latest = indicationRepositoryV3
                        .findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc(sensorLocationId, measurementType);
                if (latest.isPresent()
                        && latest.get().getValue() != null
                        && latest.get().getUtcTime() != null
                        && latest.get().getUtcTime().isAfter(fallbackCutoff)) {
                    sum += latest.get().getValue();
                    count++;
                }
            }
        }
        return count > 0 ? OptionalDouble.of(sum / count) : OptionalDouble.empty();
    }

    private void checkLock(Appliance appliance, LocalDateTime utc) {
        if (appliance.getLockedUntilUtc() != null && utc.isAfter(appliance.getLockedUntilUtc())) {
            LocalDateTime wasLockedUntil = appliance.getLockedUntilUtc();
            appliance.setLocked(false);
            appliance.setLockedUntilUtc(null);
            appliance.setLockSource(null);
            LOGGER.info("pwr-control '{}' has been unlocked", appliance.getDescription());
            eventRepository.save(Event.builder().utcTime(utc)
                    .type("lock.expired").device(appliance.getCode())
                    .data(Map.of("wasLockedUntil", wasLockedUntil.toString())).build());
        }
    }

    private void logPwrControlDecision(Appliance appliance, ApplianceState decision, double average, LocalDateTime utc) {
        String type = appliance.getState() != decision ? "pwr-control.trigger" : "pwr-control.check";
        eventRepository.save(Event.builder().utcTime(utc)
                .type(type).device(appliance.getCode())
                .data(Map.of("decision", decision.name().toLowerCase(), "avg", average, "setting", appliance.getSetting(), "hysteresisOn", appliance.getHysteresisOn(), "hysteresisOff", appliance.getHysteresisOff())).build());
    }

    private void saveAverageIndication(Appliance appliance, Double average, LocalDateTime utc, LocalDateTime now) {
        String metricType = appliance.getMetricType();
        if (metricType.equals("temp") || metricType.equals("humidity")) {
            String type = metricType.equals("humidity") ? "ah" : "temp";
            indicationServiceV3.save(IndicationV3.builder().locationId(AVERAGE_LOCATION_ID).localTime(now).utcTime(utc).publisherId("i7-4770k").value(average)
                    .measurementType(type).build());
        }
    }
}


