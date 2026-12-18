package com.alexsoft.smarthouse.environment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

@Service
public class WeatherForecastService {

    private static final Logger LOGGER = LoggerFactory.getLogger(WeatherForecastService.class);
    private static final String[] COMPASS_8 = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    private static final DateTimeFormatter HOUR_12_FMT = DateTimeFormatter.ofPattern("ha", Locale.US);
    private static final DateTimeFormatter SUN_TIME_FMT = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final double latitude;
    private final double longitude;
    private final String timezoneId;
    private final String apiBaseUrl;

    private final AtomicReference<WeatherForecastSnapshot> cache = new AtomicReference<>();

    @Autowired
    public WeatherForecastService(
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            @Value("${weather.openmeteo.latitude:26.0112}") double latitude,
            @Value("${weather.openmeteo.longitude:-80.1495}") double longitude,
            @Value("${weather.openmeteo.timezone:America/New_York}") String timezoneId,
            @Value("${weather.openmeteo.baseUrl:https://api.open-meteo.com/v1/forecast}") String apiBaseUrl
    ) {
        this(
                restTemplateBuilder
                        .connectTimeout(Duration.ofSeconds(5))
                        .readTimeout(Duration.ofSeconds(8))
                        .build(),
                objectMapper,
                latitude,
                longitude,
                timezoneId,
                apiBaseUrl
        );
    }

    WeatherForecastService(
            RestTemplate restTemplate,
            ObjectMapper objectMapper,
            double latitude,
            double longitude,
            String timezoneId,
            String apiBaseUrl
    ) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.latitude = latitude;
        this.longitude = longitude;
        this.timezoneId = timezoneId;
        this.apiBaseUrl = apiBaseUrl;
    }

    public Optional<WeatherForecastSnapshot> getLatestForecast() {
        return Optional.ofNullable(cache.get());
    }

    @Scheduled(fixedDelayString = "${weather.openmeteo.refreshMs:900000}", initialDelayString = "5000")
    public void refreshForecast() {
        try {
            URI uri = buildUri();
            String json = restTemplate.getForObject(uri, String.class);
            if (json == null || json.isBlank()) {
                return;
            }
            WeatherForecastSnapshot parsed = parseOpenMeteoResponse(json, getUtc(), ZoneId.of(timezoneId));
            if (parsed != null) {
                cache.set(parsed);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to refresh Open-Meteo forecast: {}", e.getMessage());
        }
    }

    URI buildUri() {
        return UriComponentsBuilder.fromUriString(apiBaseUrl)
                .queryParam("latitude", String.format(Locale.US, "%.4f", latitude))
                .queryParam("longitude", String.format(Locale.US, "%.4f", longitude))
                .queryParam("current", "temperature_2m,apparent_temperature,relative_humidity_2m,is_day,weather_code,wind_speed_10m,wind_direction_10m,precipitation")
                .queryParam("hourly", "temperature_2m,relative_humidity_2m,precipitation_probability,weather_code,is_day")
                .queryParam("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,uv_index_max,sunrise,sunset,wind_speed_10m_max,wind_direction_10m_dominant")
                .queryParam("temperature_unit", "celsius")
                .queryParam("wind_speed_unit", "mph")
                .queryParam("timezone", timezoneId)
                .queryParam("forecast_days", 16)
                .build()
                .encode()
                .toUri();
    }

    WeatherForecastSnapshot parseOpenMeteoResponse(String json, LocalDateTime fetchedAtUtc, ZoneId zone) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode cur = root.path("current");
        JsonNode daily = root.path("daily");
        JsonNode hourly = root.path("hourly");
        if (cur.isMissingNode() || daily.isMissingNode()) {
            return null;
        }

        int curCode = cur.path("weather_code").asInt(0);
        boolean curIsDay = cur.path("is_day").asInt(1) == 1;
        Double curTempC = nullableDouble(cur.path("temperature_2m"));
        Double feelsC = nullableDouble(cur.path("apparent_temperature"));
        Integer curRh = nullableInt(cur.path("relative_humidity_2m"));
        Double curAhGm3 = calculateAhGm3(curTempC, curRh != null ? curRh.doubleValue() : null);
        Double windMph = nullableDouble(cur.path("wind_speed_10m"));
        Double windDirDeg = nullableDouble(cur.path("wind_direction_10m"));
        String windDir = toCompass(windDirDeg);

        // Precompute daily mean absolute humidity (g/m3) from hourly temperature + relative humidity
        JsonNode hTimes = hourly.path("time");
        JsonNode hTemps = hourly.path("temperature_2m");
        JsonNode hRhs = hourly.path("relative_humidity_2m");
        Map<String, Double> dailyAhByDate = computeDailyMeanAh(hTimes, hTemps, hRhs);

        // Daily forecast (up to 16 days starting today)
        List<DailyPoint> dailyList = new ArrayList<>();
        JsonNode dTimes = daily.path("time");
        JsonNode dCodes = daily.path("weather_code");
        JsonNode dMax = daily.path("temperature_2m_max");
        JsonNode dMin = daily.path("temperature_2m_min");
        JsonNode dRain = daily.path("precipitation_probability_max");
        JsonNode dUv = daily.path("uv_index_max");
        JsonNode dSunrise = daily.path("sunrise");
        JsonNode dSunset = daily.path("sunset");
        JsonNode dWindMax = daily.path("wind_speed_10m_max");
        JsonNode dWindDir = daily.path("wind_direction_10m_dominant");

        Double todayHighC = null;
        Double todayLowC = null;
        Integer todayRainProb = null;
        Double todayUvMax = null;
        String sunriseStr = null;
        String sunsetStr = null;
        Integer todayCode = null;
        String todayIcon = null;

        int dCount = dTimes.isArray() ? Math.min(16, dTimes.size()) : 0;
        for (int i = 0; i < dCount; i++) {
            String dateIso = dTimes.get(i).asText();
            Double maxC = dMax.isArray() && i < dMax.size() ? nullableDouble(dMax.get(i)) : null;
            Double minC = dMin.isArray() && i < dMin.size() ? nullableDouble(dMin.get(i)) : null;
            if (maxC == null && minC == null) {
                continue;
            }
            int code = dCodes.isArray() && i < dCodes.size() ? dCodes.get(i).asInt(0) : 0;
            Integer rainProb = dRain.isArray() && i < dRain.size() ? nullableInt(dRain.get(i)) : null;
            Double dayWindMph = dWindMax.isArray() && i < dWindMax.size() ? nullableDouble(dWindMax.get(i)) : null;
            Double dayWindDirDeg = dWindDir.isArray() && i < dWindDir.size() ? nullableDouble(dWindDir.get(i)) : null;
            Double dayAhGm3 = dailyAhByDate.get(dateIso);
            String dayLabel = formatDayLabel(dateIso, i);
            String icon = wmoToIcon(code, true);
            String cond = wmoToCondition(code);

            if (i == 0) {
                todayHighC = maxC;
                todayLowC = minC;
                todayRainProb = rainProb;
                todayCode = code;
                todayIcon = icon;
                todayUvMax = dUv.isArray() && i < dUv.size() ? nullableDouble(dUv.get(i)) : null;
                sunriseStr = dSunrise.isArray() && i < dSunrise.size() ? formatSunTime(dSunrise.get(i).asText()) : null;
                sunsetStr = dSunset.isArray() && i < dSunset.size() ? formatSunTime(dSunset.get(i).asText()) : null;
            }
            dailyList.add(new DailyPoint(dateIso, dayLabel, code, cond, icon, minC, maxC, rainProb, dayAhGm3, dayWindMph, dayWindDirDeg));
        }

        // Hourly forecast: pick 6 slots starting from current local hour, every 3 hours (Now, +3h, +6h, +9h, +12h, +15h)
        List<HourlyPoint> hourlyList = new ArrayList<>();
        LocalDateTime nowLocal = parseCurrentLocalTime(cur.path("time").asText(null), fetchedAtUtc, zone)
                .withMinute(0).withSecond(0).withNano(0);
        JsonNode hRain = hourly.path("precipitation_probability");
        JsonNode hCodes = hourly.path("weather_code");
        JsonNode hIsDay = hourly.path("is_day");

        if (hTimes.isArray()) {
            int startIdx = -1;
            for (int i = 0; i < hTimes.size(); i++) {
                LocalDateTime slotTime = parseIsoLocalDateTime(hTimes.get(i).asText());
                if (slotTime != null && !slotTime.isBefore(nowLocal)) {
                    startIdx = i;
                    break;
                }
            }
            if (startIdx >= 0) {
                for (int step = 0; step < 6; step++) {
                    int idx = startIdx + step * 3;
                    if (idx >= hTimes.size()) {
                        break;
                    }
                    String tIso = hTimes.get(idx).asText();
                    LocalDateTime slotTime = parseIsoLocalDateTime(tIso);
                    String label = step == 0 ? "Now" : (slotTime != null ? formatHourLabel(slotTime) : tIso);
                    Double tC = hTemps.isArray() && idx < hTemps.size() ? nullableDouble(hTemps.get(idx)) : null;
                    Integer rP = hRain.isArray() && idx < hRain.size() ? nullableInt(hRain.get(idx)) : null;
                    int code = hCodes.isArray() && idx < hCodes.size() ? hCodes.get(idx).asInt(0) : 0;
                    boolean day = !hIsDay.isArray() || idx >= hIsDay.size() || hIsDay.get(idx).asInt(1) == 1;
                    hourlyList.add(new HourlyPoint(label, tIso, tC, rP, code, wmoToIcon(code, day), day));
                }
            }
        }

        CurrentWeather current = new CurrentWeather(
                curTempC,
                feelsC,
                curRh,
                curAhGm3,
                curCode,
                wmoToCondition(curCode),
                wmoToIcon(curCode, curIsDay),
                curIsDay,
                windMph,
                windDir,
                windDirDeg,
                todayUvMax,
                todayHighC,
                todayLowC,
                todayRainProb,
                todayCode,
                todayIcon,
                sunriseStr,
                sunsetStr
        );

        return new WeatherForecastSnapshot(fetchedAtUtc, current, hourlyList, dailyList);
    }

    private LocalDateTime parseCurrentLocalTime(String iso, LocalDateTime fetchedAtUtc, ZoneId zone) {
        LocalDateTime parsed = parseIsoLocalDateTime(iso);
        if (parsed != null) {
            return parsed;
        }
        return fetchedAtUtc.atZone(ZoneId.of("UTC")).withZoneSameInstant(zone).toLocalDateTime();
    }

    private LocalDateTime parseIsoLocalDateTime(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(iso);
        } catch (Exception e) {
            return null;
        }
    }

    private String formatDayLabel(String dateIso, int index) {
        if (index == 0) {
            return "Today";
        }
        try {
            LocalDate d = LocalDate.parse(dateIso);
            return d.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.US) + " " + d.getDayOfMonth();
        } catch (Exception e) {
            return dateIso;
        }
    }

    private Map<String, Double> computeDailyMeanAh(JsonNode hTimes, JsonNode hTemps, JsonNode hRhs) {
        Map<String, double[]> accum = new HashMap<>();
        if (hTimes == null || !hTimes.isArray() || hTemps == null || !hTemps.isArray() || hRhs == null || !hRhs.isArray()) {
            return Map.of();
        }
        int len = Math.min(hTimes.size(), Math.min(hTemps.size(), hRhs.size()));
        for (int i = 0; i < len; i++) {
            String tIso = hTimes.get(i).asText(null);
            if (tIso == null || tIso.length() < 10) {
                continue;
            }
            Double ah = calculateAhGm3(nullableDouble(hTemps.get(i)), nullableDouble(hRhs.get(i)));
            if (ah == null) {
                continue;
            }
            String dateKey = tIso.substring(0, 10);
            double[] bucket = accum.computeIfAbsent(dateKey, k -> new double[2]);
            bucket[0] += ah;
            bucket[1] += 1.0;
        }
        Map<String, Double> result = new HashMap<>(accum.size());
        for (Map.Entry<String, double[]> e : accum.entrySet()) {
            if (e.getValue()[1] > 0) {
                result.put(e.getKey(), Math.round((e.getValue()[0] / e.getValue()[1]) * 10.0) / 10.0);
            }
        }
        return result;
    }

    static Double calculateAhGm3(Double tempC, Double rhPercent) {
        if (tempC == null || rhPercent == null || !Double.isFinite(tempC) || !Double.isFinite(rhPercent) || rhPercent < 0.0) {
            return null;
        }
        double es = 6.112 * Math.exp((17.67 * tempC) / (tempC + 243.5));
        double ah = (es * rhPercent * 2.1674) / (273.15 + tempC);
        return Math.round(ah * 10.0) / 10.0;
    }

    private String formatHourLabel(LocalDateTime dt) {
        return dt.format(HOUR_12_FMT).toLowerCase(Locale.US).replace("am", "a").replace("pm", "p");
    }

    private String formatSunTime(String iso) {
        LocalDateTime dt = parseIsoLocalDateTime(iso);
        return dt != null ? dt.format(SUN_TIME_FMT) : iso;
    }

    private Double nullableDouble(JsonNode node) {
        return (node == null || node.isNull() || node.isMissingNode() || !node.isNumber()) ? null : node.asDouble();
    }

    private Integer nullableInt(JsonNode node) {
        return (node == null || node.isNull() || node.isMissingNode() || !node.isNumber()) ? null : node.asInt();
    }

    static String toCompass(Double degrees) {
        if (degrees == null || !Double.isFinite(degrees)) {
            return null;
        }
        double norm = ((degrees % 360.0) + 360.0) % 360.0;
        int idx = (int) Math.round(norm / 45.0) % 8;
        return COMPASS_8[idx];
    }

    public static String wmoToIcon(int code, boolean isDay) {
        if (code == 0 || code == 1) {
            return isDay ? "sun" : "night";
        }
        if (code == 2) {
            return isDay ? "partly" : "partly-night";
        }
        if (code == 3) {
            return "cloud";
        }
        if (code == 45 || code == 48) {
            return "fog";
        }
        if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) {
            return "rain";
        }
        if (code >= 71 && code <= 77 || code == 85 || code == 86) {
            return "snow";
        }
        if (code >= 95) {
            return "storm";
        }
        return isDay ? "partly" : "cloud";
    }

    public static String wmoToCondition(int code) {
        return switch (code) {
            case 0 -> "Clear";
            case 1 -> "Mostly Clear";
            case 2 -> "Partly Cloudy";
            case 3 -> "Overcast";
            case 45, 48 -> "Fog";
            case 51, 53, 55 -> "Drizzle";
            case 56, 57 -> "Freezing Drizzle";
            case 61 -> "Light Rain";
            case 63 -> "Rain";
            case 65 -> "Heavy Rain";
            case 66, 67 -> "Freezing Rain";
            case 71, 73, 75, 77 -> "Snow";
            case 80 -> "Light Showers";
            case 81 -> "Showers";
            case 82 -> "Heavy Showers";
            case 85, 86 -> "Snow Showers";
            case 95 -> "Thunderstorm";
            case 96, 99 -> "Severe Storm";
            default -> "Cloudy";
        };
    }

    public record WeatherForecastSnapshot(
            LocalDateTime fetchedAtUtc,
            CurrentWeather current,
            List<HourlyPoint> hourly,
            List<DailyPoint> daily
    ) {
    }

    public record CurrentWeather(
            Double tempC,
            Double feelsLikeC,
            Integer rh,
            Double ahGm3,
            Integer weatherCode,
            String condition,
            String icon,
            boolean isDay,
            Double windMph,
            String windDir,
            Double windDirDeg,
            Double uvMax,
            Double todayHighC,
            Double todayLowC,
            Integer todayRainProb,
            Integer todayWeatherCode,
            String todayIcon,
            String sunrise,
            String sunset
    ) {
    }

    public record HourlyPoint(
            String label,
            String timeIso,
            Double tempC,
            Integer rainProb,
            Integer weatherCode,
            String icon,
            boolean isDay
    ) {
    }

    public record DailyPoint(
            String dateIso,
            String dayLabel,
            Integer weatherCode,
            String condition,
            String icon,
            Double minC,
            Double maxC,
            Integer rainProb,
            Double ahGm3,
            Double windMph,
            Double windDirDeg
    ) {
    }
}
