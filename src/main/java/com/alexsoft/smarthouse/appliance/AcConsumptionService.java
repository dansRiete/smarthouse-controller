package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.toLocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class AcConsumptionService {

    public static final String AC_CODE = "AC";
    public static final String FAN_CODE = "FAN";
    public static final String PUBLISHER_ID = "i7-4770k";
    public static final String FPL_RATE_SETTING_KEY = "fpl_rate_usd_per_kwh";

    /**
     * Default estimated cooling power for 1.5-ton R-410A split system
     * (outdoor condenser ~1.35 kW + FMA4X1800AL 1/3 HP ECM indoor blower ~0.20 kW).
     * Overridden by main.appliance.consumption_kwh for AC when populated.
     */
    public static final double DEFAULT_AC_POWER_KW = 1.55;

    /**
     * Default estimated blower-only power for FMA4X1800AL (1/3 HP, 1.9A FLA @ 208/230V ECM blower).
     * Overridden by main.appliance.consumption_kwh for FAN when populated.
     */
    public static final double DEFAULT_FAN_POWER_KW = 0.20;

    /**
     * Default FPL 2026 RS-1 Tier 1 (<=1,000 kWh/mo) marginal all-in rate for Hollywood, FL (33020):
     * 12.258c base+fuel+riders + FL gross receipts (2.564%) + Hollywood franchise (5.9%) + utility tax (10% non-fuel).
     * Overridden by main.global_settings key 'fpl_rate_usd_per_kwh'.
     */
    public static final double DEFAULT_FPL_RATE_USD_PER_KWH = 0.1433;

    /**
     * Matches COMPRESSOR_OFF_DELAY_MS in iot/ac-controller/src/main.cpp (82 seconds).
     */
    public static final long COMPRESSOR_OFF_DELAY_SECONDS = 82L;

    private static final long RATE_CACHE_TTL_MINUTES = 5L;
    private static final double MAX_INTERVAL_SECONDS = 600.0;

    private final ApplianceRepository applianceRepository;
    private final IndicationServiceV3 indicationServiceV3;
    private final GlobalSettingRepository globalSettingRepository;

    // Pure in-memory lock — never held across DB or InfluxDB I/O
    private final Object stateLock = new Object();

    private LocalDateTime lastAccountedUtc = null;
    private double pendingEnergyKwh = 0.0;
    private double pendingCostUsd = 0.0;
    private volatile LocalDateTime acOffTailEndOverrideUtc = null;

    /**
     * Records the exact timestamp when the ESP8266 compressor off-delay tail ends (e.g., preOffStart + 82s)
     * so pre-off shutoffs never double-count the 82-second compressor tail. Pass {@code null} to use the
     * default {@code switchedOff + 82s} calculation.
     */
    public void setAcCompressorTailEndUtc(LocalDateTime tailEndUtc) {
        this.acOffTailEndOverrideUtc = tailEndUtc;
    }

    private volatile double cachedRateUsdPerKwh = DEFAULT_FPL_RATE_USD_PER_KWH;
    private volatile LocalDateTime rateCacheExpiryUtc = LocalDateTime.MIN;

    /**
     * Periodic 60-second tick: integrates energy/cost consumed since the previous checkpoint and records
     * instantaneous power (W) plus per-interval energy (kWh) and money (usd) deltas to indication_v3 (+ InfluxDB).
     */
    public void recordTick(LocalDateTime utc) {
        if (utc == null) {
            return;
        }
        Appliance ac = applianceRepository.findByIdForRead(AC_CODE).orElse(null);
        Appliance fan = applianceRepository.findByIdForRead(FAN_CODE).orElse(null);
        double rate = getRateUsdPerKwh(utc);

        double energyDelta;
        double costDelta;
        synchronized (stateLock) {
            accrueLocked(utc, ac, fan, rate);
            energyDelta = pendingEnergyKwh;
            costDelta = pendingCostUsd;
            pendingEnergyKwh = 0.0;
            pendingCostUsd = 0.0;
        }

        double powerWatts = computeInstantPowerWatts(utc, ac, fan);
        saveIndications(utc, powerWatts, energyDelta, costDelta);
    }

    /**
     * Called right before AC or FAN changes state so elapsed runtime up to {@code utc}
     * is accounted under the previous state and buffered for flush.
     */
    public void accrueBeforeStateChange(LocalDateTime utc, Appliance ac, Appliance fan) {
        if (utc == null) {
            return;
        }
        Appliance resolvedAc = ac != null ? ac : applianceRepository.findByIdForRead(AC_CODE).orElse(null);
        Appliance resolvedFan = fan != null ? fan : applianceRepository.findByIdForRead(FAN_CODE).orElse(null);
        double rate = getRateUsdPerKwh(utc);

        synchronized (stateLock) {
            accrueLocked(utc, resolvedAc, resolvedFan, rate);
        }
    }

    /**
     * Called right after AC or FAN changes state so buffered interval energy/cost and
     * the new instantaneous wattage are immediately recorded at the transition timestamp.
     */
    public void recordAfterStateChange(LocalDateTime utc, Appliance ac, Appliance fan) {
        if (utc == null) {
            return;
        }
        Appliance resolvedAc = ac != null ? ac : applianceRepository.findByIdForRead(AC_CODE).orElse(null);
        Appliance resolvedFan = fan != null ? fan : applianceRepository.findByIdForRead(FAN_CODE).orElse(null);

        double energyDelta;
        double costDelta;
        synchronized (stateLock) {
            if (lastAccountedUtc == null || utc.isAfter(lastAccountedUtc)) {
                lastAccountedUtc = utc;
            }
            energyDelta = pendingEnergyKwh;
            costDelta = pendingCostUsd;
            pendingEnergyKwh = 0.0;
            pendingCostUsd = 0.0;
        }

        double powerWatts = computeInstantPowerWatts(utc, resolvedAc, resolvedFan);
        saveIndications(utc, powerWatts, energyDelta, costDelta);
    }

    private void accrueLocked(LocalDateTime utc, Appliance ac, Appliance fan, double rateUsdPerKwh) {
        if (lastAccountedUtc == null) {
            lastAccountedUtc = utc;
            return;
        }
        if (!utc.isAfter(lastAccountedUtc)) {
            return;
        }

        double totalSeconds = Duration.between(lastAccountedUtc, utc).toMillis() / 1000.0;
        LocalDateTime effectiveFrom = lastAccountedUtc;
        if (totalSeconds > MAX_INTERVAL_SECONDS) {
            log.warn("AC consumption interval {}s exceeded {}s cap; clamping to avoid bogus jump",
                    totalSeconds, MAX_INTERVAL_SECONDS);
            effectiveFrom = utc.minusSeconds((long) MAX_INTERVAL_SECONDS);
        }

        double deltaKwh = computeIntervalEnergyKwh(effectiveFrom, utc, ac, fan);
        if (deltaKwh > 0.0) {
            pendingEnergyKwh += deltaKwh;
            pendingCostUsd += deltaKwh * rateUsdPerKwh;
        }
        lastAccountedUtc = utc;
    }

    double computeIntervalEnergyKwh(LocalDateTime fromUtc, LocalDateTime toUtc, Appliance ac, Appliance fan) {
        if (fromUtc == null || toUtc == null || !toUtc.isAfter(fromUtc)) {
            return 0.0;
        }
        double totalSeconds = Duration.between(fromUtc, toUtc).toMillis() / 1000.0;
        double acKw = resolvePowerKw(ac, DEFAULT_AC_POWER_KW);
        double fanKw = resolvePowerKw(fan, DEFAULT_FAN_POWER_KW);

        double acActiveSeconds = 0.0;
        if (ac != null && ac.getState() == ON) {
            acActiveSeconds = totalSeconds;
        } else if (ac != null && ac.getState() == OFF && ac.getSwitchedOff() != null) {
            LocalDateTime tailStart = ac.getSwitchedOff();
            LocalDateTime tailEnd = resolveAcTailEndUtc(ac);
            if (tailEnd != null && tailEnd.isAfter(tailStart)) {
                LocalDateTime overlapStart = fromUtc.isAfter(tailStart) ? fromUtc : tailStart;
                LocalDateTime overlapEnd = toUtc.isBefore(tailEnd) ? toUtc : tailEnd;
                if (overlapEnd.isAfter(overlapStart)) {
                    acActiveSeconds = Duration.between(overlapStart, overlapEnd).toMillis() / 1000.0;
                }
            }
        }

        double nonAcSeconds = Math.max(0.0, totalSeconds - acActiveSeconds);
        double fanOnlySeconds = (fan != null && fan.getState() == ON) ? nonAcSeconds : 0.0;

        return (acActiveSeconds * acKw + fanOnlySeconds * fanKw) / 3600.0;
    }

    double computeInstantPowerWatts(LocalDateTime utc, Appliance ac, Appliance fan) {
        double acKw = resolvePowerKw(ac, DEFAULT_AC_POWER_KW);
        double fanKw = resolvePowerKw(fan, DEFAULT_FAN_POWER_KW);

        if (ac != null && ac.getState() == ON) {
            return acKw * 1000.0;
        }
        if (ac != null && ac.getState() == OFF && ac.getSwitchedOff() != null && utc != null) {
            LocalDateTime tailEnd = resolveAcTailEndUtc(ac);
            if (tailEnd != null && !utc.isBefore(ac.getSwitchedOff()) && utc.isBefore(tailEnd)) {
                return acKw * 1000.0;
            }
        }
        if (fan != null && fan.getState() == ON) {
            return fanKw * 1000.0;
        }
        return 0.0;
    }

    double getRateUsdPerKwh(LocalDateTime utc) {
        if (utc != null && !utc.isAfter(rateCacheExpiryUtc)) {
            return cachedRateUsdPerKwh;
        }
        double resolved = DEFAULT_FPL_RATE_USD_PER_KWH;
        if (globalSettingRepository != null) {
            try {
                Optional<GlobalSetting> settingOpt = globalSettingRepository.findById(FPL_RATE_SETTING_KEY);
                if (settingOpt.isPresent() && settingOpt.get().getValue() != null
                        && !settingOpt.get().getValue().isBlank()) {
                    double parsed = Double.parseDouble(settingOpt.get().getValue().trim());
                    if (parsed > 0.0 && Double.isFinite(parsed)) {
                        resolved = parsed;
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to parse {} from global_settings, using default {}: {}",
                        FPL_RATE_SETTING_KEY, DEFAULT_FPL_RATE_USD_PER_KWH, e.getMessage());
            }
        }
        cachedRateUsdPerKwh = resolved;
        if (utc != null) {
            rateCacheExpiryUtc = utc.plusMinutes(RATE_CACHE_TTL_MINUTES);
        }
        return resolved;
    }

    private LocalDateTime resolveAcTailEndUtc(Appliance ac) {
        LocalDateTime override = acOffTailEndOverrideUtc;
        if (override != null) {
            return override;
        }
        return (ac != null && ac.getSwitchedOff() != null)
                ? ac.getSwitchedOff().plusSeconds(COMPRESSOR_OFF_DELAY_SECONDS)
                : null;
    }

    private double resolvePowerKw(Appliance appliance, double defaultKw) {
        if (appliance != null && appliance.getConsumptionKwh() != null
                && appliance.getConsumptionKwh() > 0.0 && Double.isFinite(appliance.getConsumptionKwh())) {
            return appliance.getConsumptionKwh();
        }
        return defaultKw;
    }

    private void saveIndications(LocalDateTime utc, double powerWatts, double energyKwhDelta, double costUsdDelta) {
        LocalDateTime local = toLocalDateTime(utc);
        List<IndicationV3> indications = List.of(
                IndicationV3.builder()
                        .publisherId(PUBLISHER_ID)
                        .locationId(AC_CODE)
                        .measurementType("power")
                        .unit("W")
                        .utcTime(utc)
                        .localTime(local)
                        .value(round2(powerWatts))
                        .build(),
                IndicationV3.builder()
                        .publisherId(PUBLISHER_ID)
                        .locationId(AC_CODE)
                        .measurementType("energy")
                        .unit("kWh")
                        .utcTime(utc)
                        .localTime(local)
                        .value(round6(energyKwhDelta))
                        .build(),
                IndicationV3.builder()
                        .publisherId(PUBLISHER_ID)
                        .locationId(AC_CODE)
                        .measurementType("money")
                        .unit("usd")
                        .utcTime(utc)
                        .localTime(local)
                        .value(round6(costUsdDelta))
                        .build()
        );
        indicationServiceV3.saveAll(indications);
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }
}
