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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

    private static final long REMOTE_FORECAST_TTL_MINUTES = 15;
    private static final long GEO_CACHE_TTL_MINUTES = 10;
    private static final int MAX_REMOTE_FORECAST_CACHE = 64;
    private static final int MAX_GEO_CACHE = 128;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final double latitude;
    private final double longitude;
    private final String timezoneId;
    private final String apiBaseUrl;
    private final String geocodingBaseUrl;
    private final String homeLocationName;

    private final AtomicReference<WeatherForecastSnapshot> cache = new AtomicReference<>();
    private final AtomicReference<List<ChartPoint>> homeHourlyChartCache = new AtomicReference<>(List.of());
    private final Map<String, CachedChart> remoteChartCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_REMOTE_FORECAST_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedChart> eldest) {
                    return size() > MAX_REMOTE_FORECAST_CACHE;
                }
            });
    private final Map<String, CachedForecast> remoteForecastCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_REMOTE_FORECAST_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedForecast> eldest) {
                    return size() > MAX_REMOTE_FORECAST_CACHE;
                }
            });
    private final Map<String, CachedGeoResults> geoCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_GEO_CACHE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedGeoResults> eldest) {
                    return size() > MAX_GEO_CACHE;
                }
            });

    @Autowired
    public WeatherForecastService(
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            @Value("${weather.openmeteo.latitude:26.0112}") double latitude,
            @Value("${weather.openmeteo.longitude:-80.1495}") double longitude,
            @Value("${weather.openmeteo.timezone:America/New_York}") String timezoneId,
            @Value("${weather.openmeteo.baseUrl:https://api.open-meteo.com/v1/forecast}") String apiBaseUrl,
            @Value("${weather.openmeteo.geocodingUrl:https://geocoding-api.open-meteo.com/v1/search}") String geocodingBaseUrl,
            @Value("${weather.openmeteo.locationName:Hollywood, FL}") String homeLocationName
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
                apiBaseUrl,
                geocodingBaseUrl,
                homeLocationName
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
        this(restTemplate, objectMapper, latitude, longitude, timezoneId, apiBaseUrl,
                "https://geocoding-api.open-meteo.com/v1/search", "Hollywood, FL");
    }

    WeatherForecastService(
            RestTemplate restTemplate,
            ObjectMapper objectMapper,
            double latitude,
            double longitude,
            String timezoneId,
            String apiBaseUrl,
            String geocodingBaseUrl,
            String homeLocationName
    ) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.latitude = latitude;
        this.longitude = longitude;
        this.timezoneId = timezoneId;
        this.apiBaseUrl = apiBaseUrl;
        this.geocodingBaseUrl = geocodingBaseUrl;
        this.homeLocationName = (homeLocationName != null && !homeLocationName.isBlank()) ? homeLocationName : "Home";
    }

    public Optional<WeatherForecastSnapshot> getLatestForecast() {
        return Optional.ofNullable(cache.get());
    }

    public String getHomeLocationName() {
        return homeLocationName;
    }

    public String getHomeTimezoneId() {
        return timezoneId;
    }

    public String formatClockTime(LocalDateTime utc, String zoneIdStr) {
        ZoneId zone;
        try {
            zone = (zoneIdStr != null && !zoneIdStr.isBlank()) ? ZoneId.of(zoneIdStr) : ZoneId.of(timezoneId);
        } catch (Exception e) {
            zone = ZoneId.of(timezoneId);
        }
        return formatLocalClockTime(utc, zone);
    }

    public List<ChartPoint> getHomeFutureChart(int forecastDays, LocalDateTime nowUtc) {
        List<ChartPoint> all = homeHourlyChartCache.get();
        if (all == null || all.isEmpty()) {
            refreshForecast();
            all = homeHourlyChartCache.get();
        }
        if (all == null || all.isEmpty() || nowUtc == null) {
            return List.of();
        }
        long nowMs = nowUtc.atZone(ZoneId.of("UTC")).toInstant().toEpochMilli();
        long endMs = nowMs + Math.max(1, Math.min(16, forecastDays)) * 86_400_000L;
        List<ChartPoint> out = new ArrayList<>();
        for (ChartPoint pt : all) {
            if (pt.epochMs() >= nowMs && pt.epochMs() <= endMs) {
                out.add(pt);
            }
        }
        return out;
    }

    public Optional<LocationChartSeries> getHomeChartSeries(
            Duration pastDuration,
            int forecastDays,
            LocalDateTime nowUtc) {
        return getRemoteChartSeries(latitude, longitude, timezoneId, homeLocationName, pastDuration, forecastDays, nowUtc);
    }

    public Optional<LocationChartSeries> getRemoteChartSeries(
            double lat,
            double lon,
            String timezone,
            String locationName,
            Duration pastDuration,
            int forecastDays,
            LocalDateTime nowUtc) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0 || nowUtc == null) {
            return Optional.empty();
        }
        String cleanName = (locationName != null && !locationName.isBlank())
                ? locationName.trim().substring(0, Math.min(80, locationName.trim().length()))
                : String.format(Locale.US, "%.2f, %.2f", lat, lon);
        long pastHours = Math.max(1L, pastDuration != null ? pastDuration.toHours() : 48L);
        int pastDays = (int) Math.min(31L, Math.max(1L, (pastHours + 23L) / 24L));
        int clampedForecast = Math.max(1, Math.min(16, forecastDays));
        String cacheKey = String.format(Locale.US, "%.2f,%.2f:%d", lat, lon, pastDays);

        CachedChart cached = remoteChartCache.get(cacheKey);
        if (cached == null || !cached.fetchedAtUtc().isAfter(nowUtc.minusMinutes(REMOTE_FORECAST_TTL_MINUTES))) {
            String tzParam = resolveTimezoneParam(timezone);
            try {
                URI uri = buildChartUri(lat, lon, tzParam, pastDays);
                String json = restTemplate.getForObject(uri, String.class);
                if (json != null && !json.isBlank()) {
                    ZoneId resolvedZone = resolveZoneFromResponseOrParam(json, tzParam);
                    List<ChartPoint> points = parseHourlyChartPoints(json, resolvedZone);
                    cached = new CachedChart(nowUtc, resolvedZone, points);
                    remoteChartCache.put(cacheKey, cached);
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to fetch Open-Meteo chart series for {} ({}, {}, pastDays={}): {}",
                        cleanName, lat, lon, pastDays, e.getMessage());
            }
        }
        if (cached == null) {
            return Optional.empty();
        }
        long nowMs = nowUtc.atZone(ZoneId.of("UTC")).toInstant().toEpochMilli();
        long startMs = nowMs - (pastDuration != null ? pastDuration.toMillis() : 48L * 3_600_000L);
        long endMs = nowMs + clampedForecast * 86_400_000L;
        List<ChartPoint> past = new ArrayList<>();
        List<ChartPoint> future = new ArrayList<>();
        for (ChartPoint pt : cached.points()) {
            if (pt.epochMs() >= startMs && pt.epochMs() <= nowMs) {
                past.add(pt);
            } else if (pt.epochMs() > nowMs && pt.epochMs() <= endMs) {
                future.add(pt);
            }
        }
        return Optional.of(new LocationChartSeries(
                cleanName,
                cached.zone().getId(),
                formatLocalClockTime(nowUtc, cached.zone()),
                past,
                future
        ));
    }

    public List<LocationSearchResult> searchLocations(String rawQuery) {
        if (rawQuery == null) {
            return List.of();
        }
        String query = rawQuery.trim();
        if (query.length() < 2) {
            return List.of();
        }
        if (query.length() > 80) {
            query = query.substring(0, 80);
        }
        String cacheKey = query.toLowerCase(Locale.US);
        LocalDateTime nowUtc = getUtc();
        CachedGeoResults cached = geoCache.get(cacheKey);
        if (cached != null && cached.fetchedAtUtc().isAfter(nowUtc.minusMinutes(GEO_CACHE_TTL_MINUTES))) {
            return cached.results();
        }
        try {
            URI uri = buildGeocodingUri(query);
            String json = restTemplate.getForObject(uri, String.class);
            if (json == null || json.isBlank()) {
                return List.of();
            }
            List<LocationSearchResult> parsed = parseGeocodingResponse(json);
            geoCache.put(cacheKey, new CachedGeoResults(nowUtc, parsed));
            return parsed;
        } catch (Exception e) {
            LOGGER.warn("Failed to search Open-Meteo locations for '{}': {}", query, e.getMessage());
            return cached != null ? cached.results() : List.of();
        }
    }

    public Optional<WeatherForecastSnapshot> getForecastForLocation(double lat, double lon, String timezone, String locationName) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) {
            return Optional.empty();
        }
        String cleanName = (locationName != null && !locationName.isBlank())
                ? locationName.trim().substring(0, Math.min(80, locationName.trim().length()))
                : String.format(Locale.US, "%.2f, %.2f", lat, lon);
        String cacheKey = String.format(Locale.US, "%.2f,%.2f", lat, lon);
        LocalDateTime nowUtc = getUtc();
        CachedForecast cached = remoteForecastCache.get(cacheKey);
        if (cached != null && cached.fetchedAtUtc().isAfter(nowUtc.minusMinutes(REMOTE_FORECAST_TTL_MINUTES))) {
            WeatherForecastSnapshot snap = cached.snapshot();
            String refreshedLocalTime = formatLocalClockTime(nowUtc, cached.zone());
            return Optional.of(new WeatherForecastSnapshot(
                    snap.fetchedAtUtc(), snap.current(), snap.hourly(), snap.daily(), cleanName, refreshedLocalTime));
        }

        String tzParam = resolveTimezoneParam(timezone);
        try {
            URI uri = buildUri(lat, lon, tzParam);
            String json = restTemplate.getForObject(uri, String.class);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            ZoneId resolvedZone = resolveZoneFromResponseOrParam(json, tzParam);
            WeatherForecastSnapshot parsed = parseOpenMeteoResponse(json, nowUtc, resolvedZone, cleanName);
            if (parsed != null) {
                remoteForecastCache.put(cacheKey, new CachedForecast(nowUtc, resolvedZone, parsed));
                return Optional.of(parsed);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to fetch Open-Meteo forecast for {} ({}, {}): {}", cleanName, lat, lon, e.getMessage());
            if (cached != null) {
                return Optional.of(cached.snapshot());
            }
        }
        return Optional.empty();
    }

    @Scheduled(fixedDelayString = "${weather.openmeteo.refreshMs:900000}", initialDelayString = "5000")
    public void refreshForecast() {
        try {
            URI uri = buildUri();
            String json = restTemplate.getForObject(uri, String.class);
            if (json == null || json.isBlank()) {
                return;
            }
            ZoneId homeZone = ZoneId.of(timezoneId);
            WeatherForecastSnapshot parsed = parseOpenMeteoResponse(json, getUtc(), homeZone, homeLocationName);
            if (parsed != null) {
                cache.set(parsed);
                homeHourlyChartCache.set(parseHourlyChartPoints(json, homeZone));
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to refresh Open-Meteo forecast: {}", e.getMessage());
        }
    }

    URI buildUri() {
        return buildUri(latitude, longitude, timezoneId);
    }

    URI buildUri(double lat, double lon, String tzParam) {
        return UriComponentsBuilder.fromUriString(apiBaseUrl)
                .queryParam("latitude", String.format(Locale.US, "%.4f", lat))
                .queryParam("longitude", String.format(Locale.US, "%.4f", lon))
                .queryParam("current", "temperature_2m,apparent_temperature,relative_humidity_2m,is_day,weather_code,wind_speed_10m,wind_direction_10m,precipitation")
                .queryParam("hourly", "temperature_2m,relative_humidity_2m,precipitation_probability,precipitation,wind_speed_10m,weather_code,is_day")
                .queryParam("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,uv_index_max,sunrise,sunset,wind_speed_10m_max,wind_direction_10m_dominant")
                .queryParam("temperature_unit", "celsius")
                .queryParam("wind_speed_unit", "mph")
                .queryParam("timezone", tzParam)
                .queryParam("forecast_days", 16)
                .build()
                .encode()
                .toUri();
    }

    URI buildChartUri(double lat, double lon, String tzParam, int pastDays) {
        UriComponentsBuilder b = UriComponentsBuilder.fromUriString(apiBaseUrl)
                .queryParam("latitude", String.format(Locale.US, "%.4f", lat))
                .queryParam("longitude", String.format(Locale.US, "%.4f", lon))
                .queryParam("hourly", "temperature_2m,relative_humidity_2m,wind_speed_10m,precipitation")
                .queryParam("temperature_unit", "celsius")
                .queryParam("wind_speed_unit", "mph")
                .queryParam("timezone", tzParam)
                .queryParam("forecast_days", 16);
        if (pastDays > 0) {
            b.queryParam("past_days", Math.min(92, pastDays));
        }
        return b.build().encode().toUri();
    }

    List<ChartPoint> parseHourlyChartPoints(String json, ZoneId zone) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode hourly = root.path("hourly");
        JsonNode times = hourly.path("time");
        JsonNode temps = hourly.path("temperature_2m");
        JsonNode rhs = hourly.path("relative_humidity_2m");
        JsonNode winds = hourly.path("wind_speed_10m");
        JsonNode precips = hourly.path("precipitation");
        if (!times.isArray() || !temps.isArray()) {
            return List.of();
        }
        ZoneId z = zone != null ? zone : ZoneId.of("UTC");
        int count = Math.min(times.size(), temps.size());
        List<ChartPoint> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String ts = times.get(i).asText(null);
            Double tempC = nullableDouble(temps.get(i));
            Double rh = (rhs.isArray() && i < rhs.size()) ? nullableDouble(rhs.get(i)) : null;
            Double windMph = (winds.isArray() && i < winds.size()) ? nullableDouble(winds.get(i)) : null;
            Double precipMm = (precips.isArray() && i < precips.size()) ? nullableDouble(precips.get(i)) : null;
            if (ts == null) {
                continue;
            }
            try {
                long epochMs = LocalDateTime.parse(ts).atZone(z).toInstant().toEpochMilli();
                Double ah = calculateAhGm3(tempC, rh);
                out.add(new ChartPoint(epochMs, tempC, ah, windMph, precipMm));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    URI buildGeocodingUri(String query) {
        return UriComponentsBuilder.fromUriString(geocodingBaseUrl)
                .queryParam("name", query)
                .queryParam("count", 6)
                .queryParam("language", "en")
                .queryParam("format", "json")
                .build()
                .encode()
                .toUri();
    }

    List<LocationSearchResult> parseGeocodingResponse(String json) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode results = root.path("results");
        if (!results.isArray()) {
            return List.of();
        }
        List<LocationSearchResult> list = new ArrayList<>();
        for (JsonNode item : results) {
            String name = item.path("name").asText("").trim();
            Double lat = nullableDouble(item.path("latitude"));
            Double lon = nullableDouble(item.path("longitude"));
            if (name.isEmpty() || lat == null || lon == null) {
                continue;
            }
            String admin1 = item.path("admin1").asText("").trim();
            String country = item.path("country").asText("").trim();
            String countryCode = item.path("country_code").asText("").trim().toUpperCase(Locale.US);
            String tz = item.path("timezone").asText("auto").trim();
            String displayName = !countryCode.isEmpty() ? name + ", " + countryCode : name;
            list.add(new LocationSearchResult(
                    name,
                    admin1.isEmpty() ? null : admin1,
                    country.isEmpty() ? null : country,
                    countryCode.isEmpty() ? null : countryCode,
                    lat,
                    lon,
                    tz.isEmpty() ? "auto" : tz,
                    displayName
            ));
        }
        return list;
    }

    private String resolveTimezoneParam(String timezone) {
        if (timezone == null || timezone.isBlank() || "auto".equalsIgnoreCase(timezone.trim())) {
            return "auto";
        }
        try {
            return ZoneId.of(timezone.trim()).getId();
        } catch (Exception e) {
            return "auto";
        }
    }

    private ZoneId resolveZoneFromResponseOrParam(String json, String tzParam) {
        try {
            JsonNode root = objectMapper.readTree(json);
            String respTz = root.path("timezone").asText("");
            if (!respTz.isBlank()) {
                return ZoneId.of(respTz);
            }
        } catch (Exception ignored) {
        }
        if (tzParam != null && !"auto".equalsIgnoreCase(tzParam)) {
            try {
                return ZoneId.of(tzParam);
            } catch (Exception ignored) {
            }
        }
        return ZoneId.of("UTC");
    }

    private String formatLocalClockTime(LocalDateTime utc, ZoneId zone) {
        if (utc == null || zone == null) {
            return null;
        }
        return utc.atZone(ZoneId.of("UTC")).withZoneSameInstant(zone).toLocalDateTime().format(SUN_TIME_FMT);
    }

    WeatherForecastSnapshot parseOpenMeteoResponse(String json, LocalDateTime fetchedAtUtc, ZoneId zone) throws Exception {
        return parseOpenMeteoResponse(json, fetchedAtUtc, zone, homeLocationName);
    }

    WeatherForecastSnapshot parseOpenMeteoResponse(String json, LocalDateTime fetchedAtUtc, ZoneId zone, String locationName) throws Exception {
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

        // Precompute daily mean absolute humidity (g/m3) and per-day 3-hourly slots (6a..9p) from hourly arrays
        JsonNode hTimes = hourly.path("time");
        JsonNode hTemps = hourly.path("temperature_2m");
        JsonNode hRhs = hourly.path("relative_humidity_2m");
        JsonNode hRain = hourly.path("precipitation_probability");
        JsonNode hCodes = hourly.path("weather_code");
        JsonNode hIsDay = hourly.path("is_day");
        Map<String, Double> dailyAhByDate = computeDailyMeanAh(hTimes, hTemps, hRhs);
        Map<String, List<HourlyPoint>> dailyHourlyByDate = buildDailyHourlySlots(hTimes, hTemps, hRain, hCodes, hIsDay);

        // Daily forecast (up to 16 days starting today)
        List<DailyPoint> dailyList = new ArrayList<>();
        JsonNode dTimes = daily.path("time");
        JsonNode dCodes = daily.path("weather_code");
        JsonNode dMax = daily.path("temperature_2m_max");
        JsonNode dMin = daily.path("temperature_2m_min");
        JsonNode dRain = daily.path("precipitation_probability_max");
        JsonNode dPrecipSum = daily.path("precipitation_sum");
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
            Double precipMm = dPrecipSum.isArray() && i < dPrecipSum.size() ? nullableDouble(dPrecipSum.get(i)) : null;
            Double dayUvMax = dUv.isArray() && i < dUv.size() ? nullableDouble(dUv.get(i)) : null;
            String daySunrise = dSunrise.isArray() && i < dSunrise.size() ? formatSunTime(dSunrise.get(i).asText()) : null;
            String daySunset = dSunset.isArray() && i < dSunset.size() ? formatSunTime(dSunset.get(i).asText()) : null;
            Double dayWindMph = dWindMax.isArray() && i < dWindMax.size() ? nullableDouble(dWindMax.get(i)) : null;
            Double dayWindDirDeg = dWindDir.isArray() && i < dWindDir.size() ? nullableDouble(dWindDir.get(i)) : null;
            Double dayAhGm3 = dailyAhByDate.get(dateIso);
            String dayLabel = formatDayLabel(dateIso, i);
            String fullDayLabel = formatFullDayLabel(dateIso, i);
            String icon = wmoToIcon(code, true);
            String cond = wmoToCondition(code);
            List<HourlyPoint> dayHourly = dailyHourlyByDate.getOrDefault(dateIso, List.of());

            if (i == 0) {
                todayHighC = maxC;
                todayLowC = minC;
                todayRainProb = rainProb;
                todayCode = code;
                todayIcon = icon;
                todayUvMax = dayUvMax;
                sunriseStr = daySunrise;
                sunsetStr = daySunset;
            }
            dailyList.add(new DailyPoint(
                    dateIso, dayLabel, fullDayLabel, code, cond, icon, minC, maxC,
                    rainProb, precipMm, dayAhGm3, dayWindMph, dayWindDirDeg,
                    dayUvMax, daySunrise, daySunset, dayHourly
            ));
        }

        // Hourly forecast: pick 6 slots starting from current local hour, every 3 hours (Now, +3h, +6h, +9h, +12h, +15h)
        List<HourlyPoint> hourlyList = new ArrayList<>();
        LocalDateTime nowLocal = parseCurrentLocalTime(cur.path("time").asText(null), fetchedAtUtc, zone)
                .withMinute(0).withSecond(0).withNano(0);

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

        String localTime = formatLocalClockTime(fetchedAtUtc, zone);
        return new WeatherForecastSnapshot(fetchedAtUtc, current, hourlyList, dailyList, locationName, localTime);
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

    private String formatFullDayLabel(String dateIso, int index) {
        try {
            LocalDate d = LocalDate.parse(dateIso);
            String dow = d.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US);
            String mon = d.getMonth().getDisplayName(TextStyle.SHORT, Locale.US);
            return dow + ", " + mon + " " + d.getDayOfMonth();
        } catch (Exception e) {
            return index == 0 ? "Today" : dateIso;
        }
    }

    private Map<String, List<HourlyPoint>> buildDailyHourlySlots(
            JsonNode hTimes, JsonNode hTemps, JsonNode hRain, JsonNode hCodes, JsonNode hIsDay) {
        if (hTimes == null || !hTimes.isArray()) {
            return Map.of();
        }
        Map<String, List<HourlyPoint>> byDate = new HashMap<>();
        for (int i = 0; i < hTimes.size(); i++) {
            String tIso = hTimes.get(i).asText(null);
            LocalDateTime dt = parseIsoLocalDateTime(tIso);
            if (dt == null) {
                continue;
            }
            int hr = dt.getHour();
            if (hr != 6 && hr != 9 && hr != 12 && hr != 15 && hr != 18 && hr != 21) {
                continue;
            }
            String dateKey = tIso.substring(0, 10);
            Double tC = hTemps.isArray() && i < hTemps.size() ? nullableDouble(hTemps.get(i)) : null;
            Integer rP = hRain.isArray() && i < hRain.size() ? nullableInt(hRain.get(i)) : null;
            int code = hCodes.isArray() && i < hCodes.size() ? hCodes.get(i).asInt(0) : 0;
            boolean day = !hIsDay.isArray() || i >= hIsDay.size() || hIsDay.get(i).asInt(1) == 1;
            byDate.computeIfAbsent(dateKey, k -> new ArrayList<>(6))
                    .add(new HourlyPoint(formatHourLabel(dt), tIso, tC, rP, code, wmoToIcon(code, day), day));
        }
        return byDate;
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

    private record CachedForecast(LocalDateTime fetchedAtUtc, ZoneId zone, WeatherForecastSnapshot snapshot) {
    }

    private record CachedChart(LocalDateTime fetchedAtUtc, ZoneId zone, List<ChartPoint> points) {
    }

    private record CachedGeoResults(LocalDateTime fetchedAtUtc, List<LocationSearchResult> results) {
    }

    public record ChartPoint(long epochMs, Double tempC, Double ahGm3, Double windMph, Double precipMm) {
        public ChartPoint(long epochMs, Double tempC, Double ahGm3) {
            this(epochMs, tempC, ahGm3, null, null);
        }
    }

    public record LocationChartSeries(
            String locationName,
            String timezone,
            String nowLabel,
            List<ChartPoint> past,
            List<ChartPoint> future
    ) {
    }

    public record LocationSearchResult(
            String name,
            String admin1,
            String country,
            String countryCode,
            double latitude,
            double longitude,
            String timezone,
            String displayName
    ) {
    }

    public record WeatherForecastSnapshot(
            LocalDateTime fetchedAtUtc,
            CurrentWeather current,
            List<HourlyPoint> hourly,
            List<DailyPoint> daily,
            String locationName,
            String localTime
    ) {
        public WeatherForecastSnapshot(
                LocalDateTime fetchedAtUtc,
                CurrentWeather current,
                List<HourlyPoint> hourly,
                List<DailyPoint> daily
        ) {
            this(fetchedAtUtc, current, hourly, daily, null, null);
        }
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
            String fullDayLabel,
            Integer weatherCode,
            String condition,
            String icon,
            Double minC,
            Double maxC,
            Integer rainProb,
            Double precipMm,
            Double ahGm3,
            Double windMph,
            Double windDirDeg,
            Double uvMax,
            String sunrise,
            String sunset,
            List<HourlyPoint> hourly
    ) {
    }
}
