package com.alexsoft.smarthouse.appliance.internal;

import com.alexsoft.smarthouse.appliance.AcControlMode;
import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.appliance.GadgetPlaytimeService;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
    private static final int TREND_WINDOW_SECONDS = 120;
    private static final double TEMP_TREND_DEADBAND_C = 0.02;
    private static final double AH_TREND_DEADBAND = 0.03;
    private static final String SETTING_KEY_AC_STEP = "ac_setting_step";
    private static final String SETTING_KEY_DEH_STEP = "deh_setting_step";
    private static final double DEFAULT_AC_STEP = 0.5;
    private static final double DEFAULT_DEH_STEP = 0.25;
    private static final List<Double> ALLOWED_AC_STEPS = List.of(0.25, 0.5, 1.0);
    private static final List<Double> ALLOWED_DEH_STEPS = List.of(0.1, 0.25, 0.5, 1.0);

    private final ApplianceService applianceService;
    private final IndicationServiceV3 indicationServiceV3;
    private final BalconyDoorClimateService balconyDoorClimateService;
    private final WeatherForecastService weatherForecastService;
    private final VoiceMessageService voiceMessageService;
    private final NodeRedLightsClient nodeRedLightsClient;
    private final GadgetPlaytimeService gadgetPlaytimeService;
    private final PanelAuditService panelAuditService;
    private final GlobalSettingRepository globalSettingRepository;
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

    @GetMapping("/weather/chart")
    public ResponseEntity<OutdoorChartResponse> getWeatherChart(
            @RequestParam(name = "range", defaultValue = "2d") String range,
            @RequestParam(name = "forecastDays", defaultValue = "5") int forecastDays,
            @RequestParam(name = "lat", required = false) Double lat,
            @RequestParam(name = "lon", required = false) Double lon,
            @RequestParam(name = "tz", required = false) String tz,
            @RequestParam(name = "name", required = false) String name) {
        return ResponseEntity.ok(buildWeatherChart(range, forecastDays, lat, lon, tz, name, getUtc()));
    }

    OutdoorChartResponse buildWeatherChart(
            String range,
            int forecastDays,
            Double lat,
            Double lon,
            String tz,
            String name,
            LocalDateTime utc) {
        int clampedForecast = forecastDays >= 16 ? 16 : 5;
        RangeSpec spec = parseChartRange(range);
        long nowMs = utc.toInstant(ZoneOffset.UTC).toEpochMilli();
        long startMs = nowMs - spec.duration().toMillis();
        long endMs = nowMs + clampedForecast * 86_400_000L;

        if (lat != null && lon != null) {
            if (weatherForecastService == null) {
                return new OutdoorChartResponse(
                        name != null ? name : "",
                        tz != null ? tz : "UTC",
                        nowMs,
                        null,
                        startMs,
                        endMs,
                        "historical",
                        clampedForecast,
                        List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of(), List.of(), List.of()
                );
            }
            Optional<WeatherForecastService.LocationChartSeries> remoteOpt = weatherForecastService.getRemoteChartSeries(
                    lat, lon, tz, name, spec.duration(), clampedForecast, utc);
            if (remoteOpt.isEmpty()) {
                return new OutdoorChartResponse(
                        name != null ? name : "",
                        tz != null ? tz : "UTC",
                        nowMs,
                        null,
                        startMs,
                        endMs,
                        "historical",
                        clampedForecast,
                        List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of(), List.of(), List.of()
                );
            }
            WeatherForecastService.LocationChartSeries s = remoteOpt.get();
            return new OutdoorChartResponse(
                    s.locationName(),
                    s.timezone(),
                    nowMs,
                    s.nowLabel(),
                    startMs,
                    endMs,
                    "historical",
                    clampedForecast,
                    toTempPoints(s.past()),
                    toAhPoints(s.past()),
                    toTempPoints(s.future()),
                    toAhPoints(s.future()),
                    toWindPoints(s.past()),
                    toPrecipPoints(s.past()),
                    toWindPoints(s.future()),
                    toPrecipPoints(s.future())
            );
        }

        LocalDateTime afterUtc = utc.minus(spec.duration());
        List<IndicationServiceV3.TimeSeriesPoint> recordedTemp = indicationServiceV3 != null
                ? indicationServiceV3.findBucketedSeries("OUTDOOR", "temp", afterUtc, utc, spec.bucketSeconds())
                : List.of();
        if (recordedTemp.isEmpty() && indicationServiceV3 != null) {
            recordedTemp = indicationServiceV3.findBucketedSeries(FLL_LOCATION, "temp", afterUtc, utc, spec.bucketSeconds());
        }
        List<IndicationServiceV3.TimeSeriesPoint> recordedAh = indicationServiceV3 != null
                ? indicationServiceV3.findBucketedSeries(FLL_LOCATION, "ah", afterUtc, utc, spec.bucketSeconds())
                : List.of();
        if (recordedAh.isEmpty() && indicationServiceV3 != null) {
            recordedAh = indicationServiceV3.findBucketedSeries("OUTDOOR", "ah", afterUtc, utc, spec.bucketSeconds());
        }

        List<WeatherForecastService.ChartPoint> homeFuture = weatherForecastService != null
                ? weatherForecastService.getHomeFutureChart(clampedForecast, utc)
                : List.of();
        Optional<WeatherForecastService.LocationChartSeries> homeSeriesOpt = weatherForecastService != null
                ? weatherForecastService.getHomeChartSeries(spec.duration(), clampedForecast, utc)
                : Optional.empty();
        List<WeatherForecastService.ChartPoint> homePastApi = homeSeriesOpt.map(WeatherForecastService.LocationChartSeries::past).orElse(List.of());
        List<WeatherForecastService.ChartPoint> homeFutureWindSource = homeSeriesOpt
                .map(WeatherForecastService.LocationChartSeries::future)
                .filter(list -> !list.isEmpty())
                .orElse(homeFuture);
        String homeName = weatherForecastService != null ? weatherForecastService.getHomeLocationName() : "Home";
        String homeTz = weatherForecastService != null ? weatherForecastService.getHomeTimezoneId() : "America/New_York";
        String nowLabel = weatherForecastService != null ? weatherForecastService.formatClockTime(utc, homeTz) : null;

        return new OutdoorChartResponse(
                homeName,
                homeTz,
                nowMs,
                nowLabel,
                startMs,
                endMs,
                "recorded",
                clampedForecast,
                toChartPoints(recordedTemp),
                toChartPoints(recordedAh),
                toTempPoints(homeFuture),
                toAhPoints(homeFuture),
                toWindPoints(homePastApi),
                toPrecipPoints(homePastApi),
                toWindPoints(homeFutureWindSource),
                toPrecipPoints(homeFutureWindSource)
        );
    }

    private record RangeSpec(Duration duration, long bucketSeconds) {
    }

    static final List<String> INDOOR_SERIES_KEYS = List.of("AVERAGE", "LIVING-ROOM", "BEDROOM", "TARGET");

    @GetMapping("/indoor/chart")
    public ResponseEntity<IndoorChartResponse> getIndoorChart(
            @RequestParam(name = "metric", defaultValue = "temp") String metric,
            @RequestParam(name = "range", defaultValue = "6h") String range) {
        return ResponseEntity.ok(buildIndoorChart(metric, range, getUtc()));
    }

    IndoorChartResponse buildIndoorChart(String metric, String range, LocalDateTime utc) {
        String m = metric == null ? "temp" : metric.trim().toLowerCase();
        if (!m.equals("ah") && !m.equals("co2")) {
            m = "temp";
        }
        RangeSpec spec = parseIndoorRange(range);
        long nowMs = utc.toInstant(ZoneOffset.UTC).toEpochMilli();
        long rangeSeconds = spec.duration().toSeconds();
        Map<String, List<IndicationServiceV3.TimeSeriesPoint>> raw = indicationServiceV3 != null
                ? indicationServiceV3.findIndoorChartSeries(m, rangeSeconds, spec.bucketSeconds(), nowMs)
                : Map.of();
        Map<String, List<ChartPointView>> series = new LinkedHashMap<>();
        for (String key : INDOOR_SERIES_KEYS) {
            List<ChartPointView> pts = toChartPoints(raw == null ? null : raw.get(key));
            if (!pts.isEmpty()) {
                series.put(key, pts);
            }
        }
        String unit = switch (m) {
            case "ah" -> "g/m³";
            case "co2" -> "ppm";
            default -> "°C";
        };
        return new IndoorChartResponse(m, unit, nowMs, nowMs - spec.duration().toMillis(), spec.bucketSeconds(), series);
    }

    private static RangeSpec parseIndoorRange(String raw) {
        String r = raw == null ? "" : raw.trim().toLowerCase();
        return switch (r) {
            case "15m" -> new RangeSpec(Duration.ofMinutes(15), 5L);
            case "1h" -> new RangeSpec(Duration.ofHours(1), 15L);
            case "3h" -> new RangeSpec(Duration.ofHours(3), 30L);
            case "12h" -> new RangeSpec(Duration.ofHours(12), 120L);
            case "24h" -> new RangeSpec(Duration.ofHours(24), 300L);
            case "2d" -> new RangeSpec(Duration.ofDays(2), 600L);
            case "7d" -> new RangeSpec(Duration.ofDays(7), 1800L);
            case "30d" -> new RangeSpec(Duration.ofDays(30), 10800L);
            default -> new RangeSpec(Duration.ofHours(6), 60L);
        };
    }

    private static RangeSpec parseChartRange(String raw) {
        if (raw == null) {
            return new RangeSpec(Duration.ofDays(2), 900L);
        }
        return switch (raw.trim().toLowerCase()) {
            case "15m" -> new RangeSpec(Duration.ofMinutes(15), 60L);
            case "1h" -> new RangeSpec(Duration.ofHours(1), 300L);
            case "3h" -> new RangeSpec(Duration.ofHours(3), 300L);
            case "6h" -> new RangeSpec(Duration.ofHours(6), 300L);
            case "12h" -> new RangeSpec(Duration.ofHours(12), 900L);
            case "24h" -> new RangeSpec(Duration.ofHours(24), 900L);
            case "7d" -> new RangeSpec(Duration.ofDays(7), 3600L);
            case "14d" -> new RangeSpec(Duration.ofDays(14), 10800L);
            case "30d" -> new RangeSpec(Duration.ofDays(30), 10800L);
            default -> new RangeSpec(Duration.ofDays(2), 900L);
        };
    }

    private static List<ChartPointView> toChartPoints(List<IndicationServiceV3.TimeSeriesPoint> pts) {
        if (pts == null || pts.isEmpty()) {
            return List.of();
        }
        List<ChartPointView> out = new ArrayList<>(pts.size());
        for (IndicationServiceV3.TimeSeriesPoint p : pts) {
            out.add(new ChartPointView(p.epochMs(), p.value()));
        }
        return out;
    }

    private static List<ChartPointView> toTempPoints(List<WeatherForecastService.ChartPoint> pts) {
        if (pts == null || pts.isEmpty()) {
            return List.of();
        }
        List<ChartPointView> out = new ArrayList<>(pts.size());
        for (WeatherForecastService.ChartPoint p : pts) {
            if (p.tempC() != null) {
                out.add(new ChartPointView(p.epochMs(), p.tempC()));
            }
        }
        return out;
    }

    private static List<ChartPointView> toAhPoints(List<WeatherForecastService.ChartPoint> pts) {
        if (pts == null || pts.isEmpty()) {
            return List.of();
        }
        List<ChartPointView> out = new ArrayList<>(pts.size());
        for (WeatherForecastService.ChartPoint p : pts) {
            if (p.ahGm3() != null) {
                out.add(new ChartPointView(p.epochMs(), p.ahGm3()));
            }
        }
        return out;
    }

    private static List<ChartPointView> toWindPoints(List<WeatherForecastService.ChartPoint> pts) {
        if (pts == null || pts.isEmpty()) {
            return List.of();
        }
        List<ChartPointView> out = new ArrayList<>(pts.size());
        for (WeatherForecastService.ChartPoint p : pts) {
            if (p.windMph() != null) {
                out.add(new ChartPointView(p.epochMs(), p.windMph()));
            }
        }
        return out;
    }

    private static List<ChartPointView> toPrecipPoints(List<WeatherForecastService.ChartPoint> pts) {
        if (pts == null || pts.isEmpty()) {
            return List.of();
        }
        List<ChartPointView> out = new ArrayList<>(pts.size());
        for (WeatherForecastService.ChartPoint p : pts) {
            if (p.precipMm() != null) {
                out.add(new ChartPointView(p.epochMs(), p.precipMm()));
            }
        }
        return out;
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

    @PostMapping("/ac/control-mode")
    public ResponseEntity<PanelStateResponse> setAcControlMode(
            @RequestBody(required = false) AcControlModeRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (body == null || body.mode() == null || body.mode().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        AcControlMode mode;
        try {
            mode = AcControlMode.fromString(body.mode());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        LocalDateTime utc = getUtc();
        applianceService.setAcControlMode(mode, utc);
        applianceService.powerControl("AC", utc);
        if (mode == AcControlMode.TEMP) {
            applianceService.powerControl("DEH", utc);
        }
        if (panelAuditService != null) {
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_UI,
                    "AC",
                    "ac.controlMode",
                    requesterId,
                    request,
                    Map.of("mode", mode.name())
            );
        }
        return ResponseEntity.ok(buildPanelState(utc));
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

    @GetMapping("/gadgets")
    public ResponseEntity<GadgetPlaytimeService.GadgetDetailResponse> getGadgets(
            @RequestParam(name = "days", defaultValue = "7") int days) {
        if (gadgetPlaytimeService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(gadgetPlaytimeService.getDetail(days, getUtc()));
    }

    @PostMapping("/gadgets/config")
    public ResponseEntity<GadgetPlaytimeService.GadgetDetailResponse> updateGadgetsConfig(
            @RequestBody(required = false) GadgetConfigRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (gadgetPlaytimeService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        LocalDateTime utc = getUtc();
        GadgetConfigRequest req = body != null ? body : new GadgetConfigRequest(null, null, null, null);
        GadgetPlaytimeService.GadgetDetailResponse detail = gadgetPlaytimeService.updateConfig(
                req.dailyLimitMinutes(),
                req.autoShutdownEnabled(),
                req.addBonusMinutes(),
                req.resetBonus(),
                utc
        );
        if (panelAuditService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            if (req.dailyLimitMinutes() != null) {
                details.put("dailyLimitMinutes", req.dailyLimitMinutes());
            }
            if (req.autoShutdownEnabled() != null) {
                details.put("autoShutdownEnabled", req.autoShutdownEnabled());
            }
            if (req.addBonusMinutes() != null) {
                details.put("addBonusMinutes", req.addBonusMinutes());
            }
            if (req.resetBonus() != null) {
                details.put("resetBonus", req.resetBonus());
            }
            panelAuditService.recordAction(PanelAuditService.TYPE_GADGET, "GADGETS", "gadget.config", requesterId, request, details);
        }
        return ResponseEntity.ok(detail);
    }

    @PostMapping("/gadgets/{deviceId}/shutdown")
    public ResponseEntity<GadgetPlaytimeService.GadgetActionResponse> triggerGadgetShutdown(
            @PathVariable("deviceId") String deviceId,
            @RequestBody(required = false) GadgetShutdownRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (gadgetPlaytimeService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String mode = body != null && body.mode() != null ? body.mode() : "now";
        LocalDateTime utc = getUtc();
        GadgetPlaytimeService.GadgetActionResponse resp = gadgetPlaytimeService.triggerCountdownOrShutdown(deviceId, mode, utc);
        if (panelAuditService != null) {
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_GADGET,
                    deviceId,
                    "gadget.shutdown." + mode,
                    requesterId,
                    request,
                    Map.of("ok", resp.ok(), "message", resp.message())
            );
        }
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/gadgets/{deviceId}/banner")
    public ResponseEntity<GadgetPlaytimeService.GadgetActionResponse> sendGadgetBanner(
            @PathVariable("deviceId") String deviceId,
            @RequestBody(required = false) GadgetBannerRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (gadgetPlaytimeService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String msg = body != null ? body.message() : null;
        LocalDateTime utc = getUtc();
        GadgetPlaytimeService.GadgetActionResponse resp = gadgetPlaytimeService.sendCustomBanner(deviceId, msg, utc);
        if (panelAuditService != null) {
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_GADGET,
                    deviceId,
                    "gadget.banner",
                    requesterId,
                    request,
                    Map.of("ok", resp.ok(), "message", msg != null ? msg : "")
            );
        }
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/climate-steps")
    public ResponseEntity<ClimateStepsResponse> updateClimateSteps(
            @RequestBody(required = false) ClimateStepsRequest body,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        if (body == null) {
            return ResponseEntity.badRequest().build();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        if (body.acSettingStep() != null) {
            Double matched = matchAllowedStep(body.acSettingStep(), ALLOWED_AC_STEPS);
            if (matched == null) {
                return ResponseEntity.badRequest().build();
            }
            saveClimateStep(SETTING_KEY_AC_STEP, matched);
            details.put("acSettingStep", matched);
        }
        if (body.dehSettingStep() != null) {
            Double matched = matchAllowedStep(body.dehSettingStep(), ALLOWED_DEH_STEPS);
            if (matched == null) {
                return ResponseEntity.badRequest().build();
            }
            saveClimateStep(SETTING_KEY_DEH_STEP, matched);
            details.put("dehSettingStep", matched);
        }
        double acStep = resolveClimateStep(SETTING_KEY_AC_STEP, DEFAULT_AC_STEP, ALLOWED_AC_STEPS);
        double dehStep = resolveClimateStep(SETTING_KEY_DEH_STEP, DEFAULT_DEH_STEP, ALLOWED_DEH_STEPS);
        if (panelAuditService != null && !details.isEmpty()) {
            panelAuditService.recordAction("panel.settings", "SETTINGS", "climate.steps", requesterId, request, details);
        }
        return ResponseEntity.ok(new ClimateStepsResponse(acStep, dehStep));
    }

    private double resolveClimateStep(String key, double defaultVal, List<Double> allowed) {
        if (globalSettingRepository == null) {
            return defaultVal;
        }
        try {
            Optional<GlobalSetting> settingOpt = globalSettingRepository.findById(key);
            if (settingOpt.isPresent() && settingOpt.get().getValue() != null) {
                double parsed = Double.parseDouble(settingOpt.get().getValue().trim());
                Double matched = matchAllowedStep(parsed, allowed);
                if (matched != null) {
                    return matched;
                }
            }
        } catch (Exception ignored) {
        }
        return defaultVal;
    }

    private void saveClimateStep(String key, double value) {
        if (globalSettingRepository != null) {
            globalSettingRepository.save(GlobalSetting.builder()
                    .key(key)
                    .value(String.valueOf(value))
                    .build());
        }
    }

    private static Double matchAllowedStep(double value, List<Double> allowed) {
        if (!Double.isFinite(value)) {
            return null;
        }
        for (Double option : allowed) {
            if (Math.abs(option - value) < 1e-6) {
                return option;
            }
        }
        return null;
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
        GadgetPlaytimeService.GadgetSummaryView gadgets = gadgetPlaytimeService != null ? gadgetPlaytimeService.getSummary(utc) : null;
        Double dehPowerWatts = resolveDehPowerWatts(deh, utc);
        boolean dehBucketFullSuspected = isDehBucketFullSuspected(deh, dehPowerWatts, utc);
        BalconyDoorView balconyDoor = buildBalconyDoorView(utc);
        String acControlMode = applianceService.getAcControlMode() != null
                ? applianceService.getAcControlMode().name()
                : AcControlMode.TEMP.name();
        double acSettingStep = resolveClimateStep(SETTING_KEY_AC_STEP, DEFAULT_AC_STEP, ALLOWED_AC_STEPS);
        double dehSettingStep = resolveClimateStep(SETTING_KEY_DEH_STEP, DEFAULT_DEH_STEP, ALLOWED_DEH_STEPS);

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
                lights,
                gadgets,
                acControlMode,
                acSettingStep,
                dehSettingStep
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
        if ("AC".equals(appliance.getCode())) {
            trendDeltaPerMin = indicationServiceV3
                    .findTrendDelta(ApplianceService.AVERAGE_LOCATION_ID, "temp", TREND_WINDOW_SECONDS, utc)
                    .orElse(null);
            trendDirection = resolveStableTrendDirection(trendDeltaPerMin, TEMP_TREND_DEADBAND_C);
        } else if ("DEH".equals(appliance.getCode())) {
            trendDeltaPerMin = indicationServiceV3
                    .findTrendDelta(ApplianceService.AVERAGE_LOCATION_ID, "ah", TREND_WINDOW_SECONDS, utc)
                    .orElse(null);
            trendDirection = resolveStableTrendDirection(trendDeltaPerMin, AH_TREND_DEADBAND);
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
                appliance.getMinimumOnCycleMinutes(),
                appliance.getMinimumOffCycleMinutes(),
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

    private static String resolveStableTrendDirection(Double delta, double deadband) {
        if (delta == null || Math.abs(delta) <= deadband) {
            return "FLAT";
        }
        return delta > 0 ? "UP" : "DOWN";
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

    public record GadgetConfigRequest(
            Integer dailyLimitMinutes,
            Boolean autoShutdownEnabled,
            Integer addBonusMinutes,
            Boolean resetBonus
    ) {
    }

    public record GadgetShutdownRequest(
            String mode
    ) {
    }

    public record GadgetBannerRequest(
            String message
    ) {
    }

    public record AcControlModeRequest(
            String mode
    ) {
    }

    public record ClimateStepsRequest(
            Double acSettingStep,
            Double dehSettingStep
    ) {
    }

    public record ClimateStepsResponse(
            double acSettingStep,
            double dehSettingStep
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
            LightsSummaryView lights,
            GadgetPlaytimeService.GadgetSummaryView gadgets,
            String acControlMode,
            double acSettingStep,
            double dehSettingStep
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

    public record ChartPointView(long t, double v) {
    }

    public record IndoorChartResponse(
            String metric,
            String unit,
            long nowEpochMs,
            long startEpochMs,
            long stepSeconds,
            Map<String, List<ChartPointView>> series
    ) {
    }

    public record OutdoorChartResponse(
            String locationName,
            String timezone,
            long nowEpochMs,
            String nowLabel,
            long startEpochMs,
            long endEpochMs,
            String pastSource,
            int forecastDays,
            List<ChartPointView> pastTemp,
            List<ChartPointView> pastAh,
            List<ChartPointView> futureTemp,
            List<ChartPointView> futureAh,
            List<ChartPointView> pastWind,
            List<ChartPointView> pastPrecip,
            List<ChartPointView> futureWind,
            List<ChartPointView> futurePrecip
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
            Integer minimumOnCycleMinutes,
            Integer minimumOffCycleMinutes,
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
