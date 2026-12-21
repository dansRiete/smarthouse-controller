package com.alexsoft.smarthouse.environment;

import com.alexsoft.smarthouse.environment.internal.InfluxRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Service
@RequiredArgsConstructor
public class IndicationServiceV3 {

    public static final double CO2_BREEZE_THRESHOLD_PPM = 600.0;
    private static final String TREND_LOCATION_AVERAGE = "AVERAGE";

    public record TimeSeriesPoint(long epochMs, double value) {
    }

    private record TrendSample(LocalDateTime utcTime, double value) {
    }

    private final IndicationRepositoryV3 indicationRepositoryV3;
    private final Optional<InfluxRepository> influxRepository;
    private final ConcurrentMap<String, IndicationV3> latestCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LocalDateTime> missUntilCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LocalDateTime> lastVentilatedCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LocalDateTime> lastVentilatedMissUntilCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<TrendSample>> trendHistoryCache = new ConcurrentHashMap<>();
    private final Set<String> seededTrendKeys = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, String> lastTrendDirectionCache = new ConcurrentHashMap<>();

    private record IndoorChartCacheEntry(long fetchedAtMs, Map<String, List<TimeSeriesPoint>> series) {
    }

    private final ConcurrentMap<String, IndoorChartCacheEntry> indoorChartCache = new ConcurrentHashMap<>();

    /**
     * Indoor chart series (AVERAGE, LIVING-ROOM, BEDROOM, TARGET) from InfluxDB, aggregated per step.
     * Results are cached briefly so several clients polling every 5 seconds share one Influx query.
     */
    public Map<String, List<TimeSeriesPoint>> findIndoorChartSeries(String metric, long rangeSeconds, long stepSeconds, long nowMs) {
        if (influxRepository.isEmpty() || metric == null || rangeSeconds <= 0 || stepSeconds <= 0) {
            return Map.of();
        }
        String key = metric + "|" + rangeSeconds + "|" + stepSeconds;
        long ttlMs = indoorChartCacheTtlMs(stepSeconds);
        IndoorChartCacheEntry cached = indoorChartCache.get(key);
        if (cached != null && nowMs - cached.fetchedAtMs() < ttlMs) {
            return cached.series();
        }
        Map<String, List<TimeSeriesPoint>> series = new LinkedHashMap<>(
                influxRepository.get().queryIndoorSeries(metric, rangeSeconds, stepSeconds));
        if ("co2".equals(metric) && !series.containsKey(TREND_LOCATION_AVERAGE)) {
            List<TimeSeriesPoint> avg = averageByTimestamp(series.get("LIVING-ROOM"), series.get("BEDROOM"));
            if (!avg.isEmpty()) {
                series.put(TREND_LOCATION_AVERAGE, avg);
            }
        }
        Map<String, List<TimeSeriesPoint>> frozen = Map.copyOf(series);
        indoorChartCache.put(key, new IndoorChartCacheEntry(nowMs, frozen));
        return frozen;
    }

    static long indoorChartCacheTtlMs(long stepSeconds) {
        if (stepSeconds <= 300L) {
            return 4_000L;
        }
        return Math.min(15_000L, stepSeconds * 1000L / 40);
    }

    static List<TimeSeriesPoint> averageByTimestamp(List<TimeSeriesPoint> a, List<TimeSeriesPoint> b) {
        Map<Long, double[]> sums = new TreeMap<>();
        for (List<TimeSeriesPoint> list : List.of(a != null ? a : List.<TimeSeriesPoint>of(), b != null ? b : List.<TimeSeriesPoint>of())) {
            for (TimeSeriesPoint p : list) {
                double[] acc = sums.computeIfAbsent(p.epochMs(), k -> new double[2]);
                acc[0] += p.value();
                acc[1] += 1;
            }
        }
        List<TimeSeriesPoint> out = new java.util.ArrayList<>(sums.size());
        sums.forEach((t, acc) -> out.add(new TimeSeriesPoint(t, acc[0] / acc[1])));
        return out;
    }

    public IndicationV3 save(IndicationV3 indication) {
        cacheLatest(indication);
        influxRepository.ifPresent(r -> r.saveAll(List.of(indication)));
        return indicationRepositoryV3.save(indication);
    }

    public void saveAll(Iterable<IndicationV3> indications) {
        for (IndicationV3 indication : indications) {
            cacheLatest(indication);
        }
        indicationRepositoryV3.saveAll(indications);
        influxRepository.ifPresent(r -> r.saveAll((List) indications));
    }

    public Optional<IndicationV3> findLatestRecent(String locationId, String measurementType, LocalDateTime sinceUtc) {
        String key = cacheKey(locationId, measurementType);
        IndicationV3 cached = latestCache.get(key);
        if (cached != null) {
            return Optional.of(cached);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime missUntil = missUntilCache.get(key);
        if (missUntil != null && now.isBefore(missUntil)) {
            return Optional.empty();
        }
        Optional<IndicationV3> fromDb = indicationRepositoryV3
                .findTopByLocationIdAndMeasurementTypeAndUtcTimeAfterOrderByUtcTimeDesc(locationId, measurementType, sinceUtc);
        if (fromDb.isPresent()) {
            cacheLatest(fromDb.get());
        } else {
            missUntilCache.put(key, now.plusSeconds(60));
        }
        return fromDb;
    }

    public List<TimeSeriesPoint> findBucketedSeries(
            String locationId,
            String measurementType,
            LocalDateTime afterUtc,
            LocalDateTime beforeUtc,
            long bucketSeconds) {
        if (locationId == null || measurementType == null || afterUtc == null || beforeUtc == null || bucketSeconds <= 0) {
            return List.of();
        }
        List<Object[]> rows = indicationRepositoryV3.findBucketedAverages(
                locationId, measurementType, afterUtc, beforeUtc, bucketSeconds);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<TimeSeriesPoint> points = new java.util.ArrayList<>(rows.size());
        for (Object[] row : rows) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) {
                continue;
            }
            long bucketSec = ((Number) row[0]).longValue();
            double avgVal = ((Number) row[1]).doubleValue();
            if (Double.isFinite(avgVal)) {
                points.add(new TimeSeriesPoint(bucketSec * 1000L, avgVal));
            }
        }
        return points;
    }

    public Optional<LocalDateTime> findLastVentilatedUtc(String locationId, LocalDateTime sinceUtc) {
        if (locationId == null) {
            return Optional.empty();
        }
        LocalDateTime cached = lastVentilatedCache.get(locationId);
        if (cached != null) {
            return Optional.of(cached);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime missUntil = lastVentilatedMissUntilCache.get(locationId);
        if (missUntil != null && now.isBefore(missUntil)) {
            return Optional.empty();
        }
        Optional<IndicationV3> fromDb = indicationRepositoryV3
                .findTopByLocationIdAndMeasurementTypeAndValueLessThanAndUtcTimeAfterOrderByUtcTimeDesc(
                        locationId, "co2", CO2_BREEZE_THRESHOLD_PPM, sinceUtc);
        if (fromDb.isPresent() && fromDb.get().getUtcTime() != null) {
            cacheLastVentilated(locationId, fromDb.get().getUtcTime());
            return Optional.of(fromDb.get().getUtcTime());
        }
        lastVentilatedMissUntilCache.put(locationId, now.plusMinutes(5));
        return Optional.empty();
    }

    private void cacheLatest(IndicationV3 indication) {
        if (indication == null || indication.getLocationId() == null || indication.getMeasurementType() == null) {
            return;
        }
        String key = cacheKey(indication.getLocationId(), indication.getMeasurementType());
        missUntilCache.remove(key);
        latestCache.merge(key, indication, (existing, incoming) -> {
            if (existing.getUtcTime() == null || incoming.getUtcTime() == null) {
                return incoming;
            }
            return incoming.getUtcTime().isBefore(existing.getUtcTime()) ? existing : incoming;
        });
        if ("co2".equals(indication.getMeasurementType())
                && indication.getValue() != null
                && indication.getValue() < CO2_BREEZE_THRESHOLD_PPM
                && indication.getUtcTime() != null) {
            cacheLastVentilated(indication.getLocationId(), indication.getUtcTime());
        }
        if (("temp".equals(indication.getMeasurementType()) || "ah".equals(indication.getMeasurementType()))
                && indication.getValue() != null
                && indication.getUtcTime() != null) {
            recordTrendSample(key, indication.getUtcTime(), indication.getValue());
        }
    }

    public Optional<Double> findTrendDelta(String locationId, String measurementType, int windowSeconds, LocalDateTime nowUtc) {
        if (locationId == null || measurementType == null || nowUtc == null || windowSeconds <= 0) {
            return Optional.empty();
        }
        String key = cacheKey(locationId, measurementType);
        Deque<TrendSample> deque = trendHistoryCache.computeIfAbsent(key, k -> new ArrayDeque<>());
        if (seededTrendKeys.add(key)) {
            seedTrendHistory(key, locationId, measurementType, windowSeconds, nowUtc, deque);
        }

        synchronized (deque) {
            LocalDateTime pruneCutoff = nowUtc.minusSeconds(Math.max(180L, windowSeconds * 3L));
            while (!deque.isEmpty() && deque.peekFirst().utcTime().isBefore(pruneCutoff)) {
                deque.pollFirst();
            }
            if (deque.size() < 2) {
                return Optional.empty();
            }
            TrendSample latest = deque.peekLast();
            if (latest == null || latest.utcTime().isBefore(nowUtc.minusMinutes(5))) {
                return Optional.empty();
            }
            LocalDateTime targetPast = latest.utcTime().minusSeconds(windowSeconds);
            long minSpanSeconds = Math.max(5L, windowSeconds / 3L);
            TrendSample baseline = null;
            long bestDiffMs = Long.MAX_VALUE;
            for (TrendSample sample : deque) {
                long spanSec = Duration.between(sample.utcTime(), latest.utcTime()).getSeconds();
                if (spanSec < minSpanSeconds) {
                    continue;
                }
                long diffMs = Math.abs(Duration.between(sample.utcTime(), targetPast).toMillis());
                if (diffMs <= bestDiffMs) {
                    bestDiffMs = diffMs;
                    baseline = sample;
                }
            }
            if (baseline == null) {
                return Optional.empty();
            }
            return Optional.of(latest.value() - baseline.value());
        }
    }

    public Optional<Double> findCombinedTrendDelta(List<String> locationIds, String measurementType,
                                                   int windowSeconds, LocalDateTime nowUtc) {
        if (locationIds == null || locationIds.isEmpty() || measurementType == null || nowUtc == null) {
            return Optional.empty();
        }
        double sum = 0.0;
        int count = 0;
        for (String loc : locationIds) {
            Optional<Double> d = findTrendDelta(loc, measurementType, windowSeconds, nowUtc);
            if (d.isPresent()) {
                sum += d.get();
                count++;
            }
        }
        return count > 0 ? Optional.of(sum / count) : Optional.empty();
    }

    public String resolveCombinedTrendDirection(String cacheId, List<String> locationIds, String measurementType,
                                                int windowSeconds, double deadband, LocalDateTime nowUtc) {
        if (cacheId == null || measurementType == null) {
            return null;
        }
        String key = cacheKey(cacheId, measurementType);
        Optional<Double> deltaOpt = findCombinedTrendDelta(locationIds, measurementType, windowSeconds, nowUtc);
        if (deltaOpt.isPresent()) {
            double delta = deltaOpt.get();
            if (delta > deadband) {
                lastTrendDirectionCache.put(key, "UP");
                return "UP";
            }
            if (delta < -deadband) {
                lastTrendDirectionCache.put(key, "DOWN");
                return "DOWN";
            }
        }
        return lastTrendDirectionCache.get(key);
    }

    public String resolveTrendDirection(String locationId, String measurementType, int windowSeconds,
                                        double deadband, LocalDateTime nowUtc) {
        if (locationId == null || measurementType == null) {
            return null;
        }
        String key = cacheKey(locationId, measurementType);
        Optional<Double> deltaOpt = findTrendDelta(locationId, measurementType, windowSeconds, nowUtc);
        if (deltaOpt.isPresent()) {
            double delta = deltaOpt.get();
            if (delta > deadband) {
                lastTrendDirectionCache.put(key, "UP");
                return "UP";
            }
            if (delta < -deadband) {
                lastTrendDirectionCache.put(key, "DOWN");
                return "DOWN";
            }
        }
        return lastTrendDirectionCache.get(key);
    }

    private void seedTrendHistory(String key, String locationId, String measurementType,
                                  int windowSeconds, LocalDateTime nowUtc, Deque<TrendSample> deque) {
        try {
            LocalDateTime lookback = nowUtc.minusSeconds(Math.max(180L, windowSeconds * 3L));
            List<IndicationV3> rows = indicationRepositoryV3
                    .findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(List.of(locationId), lookback, measurementType);
            if (rows == null || rows.isEmpty()) {
                return;
            }
            List<TrendSample> sorted = rows.stream()
                    .filter(r -> r.getUtcTime() != null && r.getValue() != null)
                    .sorted(Comparator.comparing(IndicationV3::getUtcTime))
                    .map(r -> new TrendSample(r.getUtcTime(), r.getValue()))
                    .toList();
            synchronized (deque) {
                LocalDateTime existingEarliest = deque.isEmpty() ? null : deque.peekFirst().utcTime();
                Deque<TrendSample> merged = new ArrayDeque<>(sorted.size() + deque.size());
                for (TrendSample s : sorted) {
                    if (existingEarliest == null || s.utcTime().isBefore(existingEarliest)) {
                        merged.addLast(s);
                    }
                }
                merged.addAll(deque);
                deque.clear();
                deque.addAll(merged);
            }
        } catch (Exception ignored) {
            // Fall back to live in-memory samples if DB seed fails
        }
    }

    private void recordTrendSample(String key, LocalDateTime utcTime, double value) {
        Deque<TrendSample> deque = trendHistoryCache.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (deque) {
            if (!deque.isEmpty() && utcTime.isBefore(deque.peekLast().utcTime())) {
                return;
            }
            deque.addLast(new TrendSample(utcTime, value));
            LocalDateTime cutoff = utcTime.minusMinutes(3);
            while (!deque.isEmpty() && deque.peekFirst().utcTime().isBefore(cutoff)) {
                deque.pollFirst();
            }
        }
    }

    private void cacheLastVentilated(String locationId, LocalDateTime utcTime) {
        lastVentilatedMissUntilCache.remove(locationId);
        lastVentilatedCache.merge(locationId, utcTime,
                (existing, incoming) -> incoming.isBefore(existing) ? existing : incoming);
    }

    public List<TimeSeriesPoint> findPcGpuLoadPoints(String publisherId, Instant startUtc, Instant stopUtc) {
        if (influxRepository.isEmpty() || publisherId == null || startUtc == null || stopUtc == null) {
            return List.of();
        }
        return influxRepository.get().queryPcGpuLoadPoints(publisherId, startUtc, stopUtc);
    }

    public Double findLatestPcGpuTemp(String publisherId) {
        if (influxRepository.isEmpty() || publisherId == null) {
            return null;
        }
        return influxRepository.get().queryLatestPcGpuTemp(publisherId);
    }

    private static String cacheKey(String locationId, String measurementType) {
        return locationId + "|" + measurementType;
    }
}
