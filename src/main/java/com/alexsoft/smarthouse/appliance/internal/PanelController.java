package com.alexsoft.smarthouse.appliance.internal;

import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.core.PanelAuditService;
import com.alexsoft.smarthouse.core.util.TempUtils;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.environment.WeatherForecastService;
import com.alexsoft.smarthouse.intercom.VoiceMessageService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;
import static com.alexsoft.smarthouse.core.util.DateUtils.toLocalDateTime;

@RestController
@RequestMapping("/panel")
@RequiredArgsConstructor
public class PanelController {

    private static final List<String> DEFAULT_ROOMS = List.of("LIVING-ROOM", "BEDROOM");
    private static final String FLL_LOCATION = "FORT-LAUDERDALE";
    private static final List<String> OUTDOOR_LOCATIONS = List.of("OUTDOOR", FLL_LOCATION);
    private static final long ROOM_STALE_MINUTES = 15;
    private static final long OUTDOOR_STALE_MINUTES = 90;
    private static final long VENTILATED_LOOKBACK_DAYS = 14;
    private static final double DEH_OPERATING_POWER_WATTS = 50.0;
    private static final long DEH_ANOMALY_DELAY_MINUTES = 5;
    private static final int TREND_WINDOW_SECONDS = 15;
    private static final double TEMP_TREND_DEADBAND_C = 0.01;
    private static final double AH_TREND_DEADBAND = 0.015;

    private final ApplianceService applianceService;
    private final IndicationServiceV3 indicationServiceV3;
    private final BalconyDoorClimateService balconyDoorClimateService;
    private final WeatherForecastService weatherForecastService;
    private final VoiceMessageService voiceMessageService;
    private final NodeRedLightsClient nodeRedLightsClient;
    private final PanelAuditService panelAuditService;
    private final TempUtils tempUtils = new TempUtils();

    @GetMapping("/state")
    public ResponseEntity<PanelStateResponse> getPanelState() {
        return ResponseEntity.ok(buildPanelState(getUtc()));
    }

    @GetMapping("/weather")
    public ResponseEntity<WeatherForecastService.WeatherForecastSnapshot> getWeatherForecast(
            @RequestParam(name = "lat", required = false) Double lat,
            @RequestParam(name = "lon", required = false) Double lon,
            @RequestParam(name = "tz", required = false) String tz,
            @RequestParam(name = "name", required = false) String name) {
        if (weatherForecastService == null) {
            return ResponseEntity.noContent().build();
        }
        Optional<WeatherForecastService.WeatherForecastSnapshot> forecast = (lat != null && lon != null)
                ? weatherForecastService.getForecastForLocation(lat, lon, tz, name)
                : weatherForecastService.getLatestForecast();
        return forecast
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/weather/search")
    public ResponseEntity<List<WeatherForecastService.LocationSearchResult>> searchWeatherLocations(
            @RequestParam(name = "q", required = false) String q) {
        if (weatherForecastService == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(weatherForecastService.searchLocations(q));
    }

    @GetMapping("/lights")
    public ResponseEntity<JsonNode> getLights() {
        if (nodeRedLightsClient == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return nodeRedLightsClient.fetchLights()
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build());
    }

    @PostMapping("/lights")
    public ResponseEntity<JsonNode> controlLights(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        Map<String, Object> payload = body != null ? body : Map.of();
        Map<String, Object> forwardPayload = new LinkedHashMap<>(payload);
        Object trigger = forwardPayload.remove("trigger");

        if (nodeRedLightsClient == null) {
            auditLightsAction(payload, trigger, requesterId, request, false);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Optional<JsonNode> result = nodeRedLightsClient.sendCommand(forwardPayload);
        auditLightsAction(payload, trigger, requesterId, request, result.isPresent());
        return result
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build());
    }

    @PostMapping("/balcony-door/recovery/cancel")
    public ResponseEntity<PanelStateResponse> cancelBalconyDoorRecovery(
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        LocalDateTime utc = getUtc();
        if (balconyDoorClimateService != null) {
            balconyDoorClimateService.cancelRecovery(utc);
        }
        if (panelAuditService != null) {
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_BALCONY,
                    "BALCONY-DOOR",
                    "recovery.cancel",
                    requesterId,
                    request,
                    Map.of()
            );
        }
        return ResponseEntity.ok(buildPanelState(utc));
    }

    @PostMapping("/audit")
    public ResponseEntity<Void> recordUiAudit(
            @RequestBody(required = false) PanelAuditRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (panelAuditService != null && body != null && body.action() != null && !body.action().isBlank()) {
            String effectiveRequester = (requesterId != null && !requesterId.isBlank()) ? requesterId : body.requesterId();
            panelAuditService.recordUiAction(body.action(), body.device(), effectiveRequester, request, body.details());
        }
        return ResponseEntity.noContent().build();
    }

    private void auditLightsAction(Map<String, Object> payload,
                                   Object trigger,
                                   String requesterId,
                                   HttpServletRequest request,
                                   boolean success) {
        if (panelAuditService == null) {
            return;
        }
        String rawAction = payload.get("action") != null ? String.valueOf(payload.get("action")).trim() : "command";
        Object rawDevice = payload.get("code") != null ? payload.get("code") : payload.get("id");
        String device = (rawDevice != null && !String.valueOf(rawDevice).isBlank())
                ? String.valueOf(rawDevice).trim()
                : "ALL";
        Map<String, Object> details = new LinkedHashMap<>();
        if (payload.get("state") != null) {
            details.put("state", payload.get("state"));
        }
        Object brightness = payload.get("brightnessPct") != null ? payload.get("brightnessPct") : payload.get("brightness");
        if (brightness != null) {
            details.put("brightnessPct", brightness);
        }
        if (trigger != null) {
            details.put("trigger", trigger);
        }
        details.put("success", success);
        panelAuditService.recordAction(
                PanelAuditService.TYPE_LIGHTS,
                device,
                "lights." + rawAction,
                requesterId,
                request,
                details
        );
    }

    PanelStateResponse buildPanelState(LocalDateTime utc) {
        LocalDateTime local = toLocalDateTime(utc);
        List<Appliance> allAppliances = applianceService.getAllAppliances();

        Map<String, ApplianceView> applianceViews = new LinkedHashMap<>();
        Appliance ac = null;
        Appliance deh = null;
        for (Appliance appliance : allAppliances) {
            if ("AC".equals(appliance.getCode())) {
                ac = appliance;
            } else if ("DEH".equals(appliance.getCode())) {
                deh = appliance;
            }
        }
        boolean acOn = ac != null && ac.getState() == ON;
        for (Appliance appliance : allAppliances) {
            applianceViews.put(appliance.getCode(), toApplianceView(appliance, utc, acOn));
        }

        List<String> roomLocations = resolveRoomLocations(ac);
        List<RoomReadingView> rooms = new ArrayList<>();
        for (String locationId : roomLocations) {
            rooms.add(buildRoomReading(locationId, utc, ROOM_STALE_MINUTES));
        }

        OutdoorReadingView outdoor = buildOutdoorReading(utc);
        WeatherSummaryView weather = buildWeatherSummary();
        VoiceMessageService.IntercomSummary intercom = voiceMessageService != null ? voiceMessageService.getSummary() : null;
        LightsSummaryView lights = nodeRedLightsClient != null ? nodeRedLightsClient.getSummary() : null;
        Double dehPowerWatts = resolveDehPowerWatts(deh, utc);
        boolean dehBucketFullSuspected = isDehBucketFullSuspected(deh, dehPowerWatts, utc);
        BalconyDoorView balconyDoor = buildBalconyDoorView(utc);

        return new PanelStateResponse(
                utc,
                local,
                applianceViews,
                rooms,
                outdoor,
                dehPowerWatts,
                dehBucketFullSuspected,
                balconyDoor,
                weather,
                intercom,
                lights
        );
    }

    private WeatherSummaryView buildWeatherSummary() {
        if (weatherForecastService == null) {
            return null;
        }
        return weatherForecastService.getLatestForecast()
                .map(WeatherForecastService.WeatherForecastSnapshot::current)
                .map(cur -> new WeatherSummaryView(
                        cur.weatherCode(),
                        cur.condition(),
                        cur.icon(),
                        cur.isDay(),
                        cur.todayRainProb(),
                        cur.todayWeatherCode(),
                        cur.todayIcon()
                ))
                .orElse(null);
    }

    private BalconyDoorView buildBalconyDoorView(LocalDateTime utc) {
        if (balconyDoorClimateService == null) {
            return new BalconyDoorView(null, BalconyDoorClimateService.Mode.NORMAL.name(), null, null, null,
                    BalconyDoorClimateService.OPEN_GRACE_SECONDS, false, false);
        }
        BalconyDoorClimateService.StatusSnapshot snap = balconyDoorClimateService.getStatus(utc);
        if (snap == null) {
            return new BalconyDoorView(null, BalconyDoorClimateService.Mode.NORMAL.name(), null, null, null,
                    BalconyDoorClimateService.OPEN_GRACE_SECONDS, false, false);
        }
        return new BalconyDoorView(
                snap.open(),
                snap.mode().name(),
                snap.recoveryStartAh(),
                snap.recoveryTargetAh(),
                snap.openSeconds(),
                snap.graceSeconds(),
                snap.acLockedByDoor(),
                snap.dehLockedByDoor()
        );
    }

    private ApplianceView toApplianceView(Appliance appliance, LocalDateTime utc, boolean acOn) {
        Double target = null;
        if (appliance.getSetting() != null) {
            Double hystOn = appliance.getHysteresisOn();
            Double hystOff = appliance.getHysteresisOff();
            if (appliance.getState() == ON && hystOff != null) {
                target = appliance.getSetting() - hystOff;
            } else if (appliance.getState() != ON && hystOn != null) {
                target = appliance.getSetting() + hystOn;
            }
        }

        Long lockedRemainingSeconds = null;
        if (appliance.isLocked() && appliance.getLockedUntilUtc() != null && appliance.getLockedUntilUtc().isAfter(utc)) {
            lockedRemainingSeconds = Duration.between(utc, appliance.getLockedUntilUtc()).getSeconds();
        }

        String trendDirection = null;
        Double trendDeltaPerMin = null;
        List<String> trendSensors = (appliance.getReferenceSensors() != null && !appliance.getReferenceSensors().isEmpty())
                ? appliance.getReferenceSensors()
                : DEFAULT_ROOMS;
        if ("AC".equals(appliance.getCode())) {
            trendDeltaPerMin = indicationServiceV3
                    .findCombinedTrendDelta(trendSensors, "temp", TREND_WINDOW_SECONDS, utc)
                    .orElse(null);
            trendDirection = indicationServiceV3.resolveCombinedTrendDirection(
                    "AC-ROOMS", trendSensors, "temp", TREND_WINDOW_SECONDS, TEMP_TREND_DEADBAND_C, utc);
            if (trendDirection == null) {
                trendDirection = appliance.getState() == ON ? "DOWN" : "UP";
            }
        } else if ("DEH".equals(appliance.getCode())) {
            trendDeltaPerMin = indicationServiceV3
                    .findCombinedTrendDelta(trendSensors, "ah", TREND_WINDOW_SECONDS, utc)
                    .orElse(null);
            trendDirection = indicationServiceV3.resolveCombinedTrendDirection(
                    "DEH-ROOMS", trendSensors, "ah", TREND_WINDOW_SECONDS, AH_TREND_DEADBAND, utc);
            if (trendDirection == null) {
                trendDirection = (appliance.getState() == ON || acOn) ? "DOWN" : "UP";
            }
        }

        return new ApplianceView(
                appliance.getCode(),
                appliance.getDescription(),
                appliance.getState(),
                appliance.getSetting(),
                appliance.getActual(),
                appliance.getActualRh(),
                appliance.getHysteresisOn(),
                appliance.getHysteresisOff(),
                target,
                appliance.isLocked(),
                appliance.getLockedUntilUtc(),
                lockedRemainingSeconds,
                appliance.getReferenceSensors(),
                appliance.getUnits(),
                appliance.getMetricType(),
                trendDirection,
                trendDeltaPerMin
        );
    }

    private List<String> resolveRoomLocations(Appliance ac) {
        Set<String> locations = new LinkedHashSet<>();
        if (ac != null && ac.getReferenceSensors() != null && !ac.getReferenceSensors().isEmpty()) {
            locations.addAll(ac.getReferenceSensors());
        } else {
            locations.addAll(DEFAULT_ROOMS);
        }
        return new ArrayList<>(locations);
    }

    private RoomReadingView buildRoomReading(String locationId, LocalDateTime utc, long staleMinutes) {
        LocalDateTime lookback = utc.minusMinutes(staleMinutes * 2);
        Optional<IndicationV3> temp = indicationServiceV3.findLatestRecent(locationId, "temp", lookback);
        Optional<IndicationV3> rh = indicationServiceV3.findLatestRecent(locationId, "rh", lookback);
        Optional<IndicationV3> ah = indicationServiceV3.findLatestRecent(locationId, "ah", lookback);
        Optional<IndicationV3> co2 = indicationServiceV3.findLatestRecent(locationId, "co2", lookback);
        Optional<LocalDateTime> lastVentilated = indicationServiceV3.findLastVentilatedUtc(
                locationId, utc.minusDays(VENTILATED_LOOKBACK_DAYS));

        LocalDateTime latestUpdate = latestTimestamp(temp, rh, ah, co2);
        boolean stale = latestUpdate == null || latestUpdate.isBefore(utc.minusMinutes(staleMinutes));
        boolean co2Stale = co2.map(IndicationV3::getUtcTime)
                .map(t -> t.isBefore(utc.minusMinutes(staleMinutes)))
                .orElse(true);

        return new RoomReadingView(
                locationId,
                formatRoomLabel(locationId),
                temp.map(IndicationV3::getValue).orElse(null),
                rh.map(IndicationV3::getValue).orElse(null),
                ah.map(IndicationV3::getValue).orElse(null),
                co2.map(IndicationV3::getValue).orElse(null),
                latestUpdate,
                stale,
                co2Stale,
                lastVentilated.orElse(null)
        );
    }

    private OutdoorReadingView buildOutdoorReading(LocalDateTime utc) {
        LocalDateTime cutoff = utc.minusMinutes(OUTDOOR_STALE_MINUTES);
        for (String loc : OUTDOOR_LOCATIONS) {
            Optional<IndicationV3> temp = indicationServiceV3.findLatestRecent(loc, "temp", cutoff);
            if (temp.isPresent() && temp.get().getUtcTime() != null && !temp.get().getUtcTime().isBefore(cutoff)) {
                Double tempVal = temp.get().getValue();
                Optional<IndicationV3> fllAh = indicationServiceV3.findLatestRecent(FLL_LOCATION, "ah", cutoff);
                Optional<IndicationV3> fllRh = indicationServiceV3.findLatestRecent(FLL_LOCATION, "rh", cutoff);
                Optional<IndicationV3> locAh = FLL_LOCATION.equals(loc) ? fllAh : indicationServiceV3.findLatestRecent(loc, "ah", cutoff);
                Optional<IndicationV3> locRh = FLL_LOCATION.equals(loc) ? fllRh : indicationServiceV3.findLatestRecent(loc, "rh", cutoff);

                Double ahVal = fllAh.map(IndicationV3::getValue).orElseGet(() -> locAh.map(IndicationV3::getValue).orElse(null));
                Double rhVal = fllRh.map(IndicationV3::getValue).orElseGet(() -> locRh.map(IndicationV3::getValue).orElse(null));
                if (ahVal == null && tempVal != null && rhVal != null) {
                    ahVal = tempUtils.calculateAbsoluteHumidity(tempVal.floatValue(), (int) Math.round(rhVal)).doubleValue();
                }
                return new OutdoorReadingView(
                        loc,
                        tempVal,
                        rhVal,
                        ahVal,
                        temp.get().getUtcTime()
                );
            }
        }
        return null;
    }

    private Double resolveDehPowerWatts(Appliance deh, LocalDateTime utc) {
        if (deh == null) {
            return null;
        }
        String locationId = resolveDehPowerLocationId(deh.getZigbee2MqttTopic());
        LocalDateTime cutoff = utc.minusMinutes(ROOM_STALE_MINUTES);
        Optional<IndicationV3> power = indicationServiceV3.findLatestRecent(locationId, "power", cutoff);
        if (power.isEmpty() || power.get().getUtcTime() == null
                || power.get().getUtcTime().isBefore(cutoff)) {
            return null;
        }
        return power.get().getValue();
    }

    private boolean isDehBucketFullSuspected(Appliance deh, Double dehPowerWatts, LocalDateTime utc) {
        if (deh == null || deh.getState() != ON || dehPowerWatts == null) {
            return false;
        }
        if (dehPowerWatts >= DEH_OPERATING_POWER_WATTS) {
            return false;
        }
        return deh.getSwitchedOn() == null || !utc.isBefore(deh.getSwitchedOn().plusMinutes(DEH_ANOMALY_DELAY_MINUTES));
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

    @SafeVarargs
    private LocalDateTime latestTimestamp(Optional<IndicationV3>... readings) {
        LocalDateTime latest = null;
        for (Optional<IndicationV3> reading : readings) {
            if (reading.isPresent() && reading.get().getUtcTime() != null) {
                LocalDateTime t = reading.get().getUtcTime();
                if (latest == null || t.isAfter(latest)) {
                    latest = t;
                }
            }
        }
        return latest;
    }

    private String formatRoomLabel(String locationId) {
        return switch (locationId) {
            case "LIVING-ROOM" -> "Living Room";
            case "BEDROOM" -> "Bedroom";
            case "MASTER-BEDROOM" -> "Master Bedroom";
            default -> locationId;
        };
    }

    public record PanelAuditRequest(
            String action,
            String device,
            String requesterId,
            Map<String, Object> details
    ) {
    }

    public record PanelStateResponse(
            LocalDateTime serverTimeUtc,
            LocalDateTime serverTimeLocal,
            Map<String, ApplianceView> appliances,
            List<RoomReadingView> rooms,
            OutdoorReadingView outdoor,
            Double dehPowerWatts,
            boolean dehBucketFullSuspected,
            BalconyDoorView balconyDoor,
            WeatherSummaryView weather,
            VoiceMessageService.IntercomSummary intercom,
            LightsSummaryView lights
    ) {
    }

    public record LightsSummaryView(
            int litCount,
            int totalCount,
            boolean anyLocked
    ) {
    }

    public record WeatherSummaryView(
            Integer weatherCode,
            String condition,
            String icon,
            boolean isDay,
            Integer todayRainProb,
            Integer todayWeatherCode,
            String todayIcon
    ) {
    }

    public record BalconyDoorView(
            Boolean open,
            String mode,
            Double recoveryStartAh,
            Double recoveryTargetAh,
            Long openSeconds,
            long graceSeconds,
            boolean acLockedByDoor,
            boolean dehLockedByDoor
    ) {
    }

    public record ApplianceView(
            String code,
            String description,
            ApplianceState state,
            Double setting,
            Double actual,
            Double actualRh,
            Double hysteresisOn,
            Double hysteresisOff,
            Double target,
            boolean locked,
            LocalDateTime lockedUntilUtc,
            Long lockedRemainingSeconds,
            List<String> referenceSensors,
            String units,
            String metricType,
            String trendDirection,
            Double trendDeltaPerMin
    ) {
    }

    public record RoomReadingView(
            String locationId,
            String label,
            Double temp,
            Double rh,
            Double ah,
            Double co2,
            LocalDateTime updatedAtUtc,
            boolean stale,
            boolean co2Stale,
            LocalDateTime lastVentilatedUtc
    ) {
    }

    public record OutdoorReadingView(
            String locationId,
            Double temp,
            Double rh,
            Double ah,
            LocalDateTime updatedAtUtc
    ) {
    }
}
