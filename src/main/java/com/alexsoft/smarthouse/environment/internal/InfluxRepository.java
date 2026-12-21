package com.alexsoft.smarthouse.environment.internal;

import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.InfluxDBClientFactory;
import com.influxdb.client.WriteApiBlocking;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.Point;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.springframework.context.annotation.Profile;

import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.influxdb.query.FluxRecord;
import com.influxdb.query.FluxTable;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
@Profile("!local")
@RequiredArgsConstructor
public class InfluxRepository {

    private static final Logger LOGGER = LoggerFactory.getLogger(InfluxRepository.class);

    @Value("${influxdb.url}")
    private String influxDbUrl;

    @Value("${influxdb.token}")
    private String influxDbToken;

    @Value("${influxdb.org}")
    private String influxDbOrg;

    @Value("${influxdb.bucket}")
    private String influxDbBucket;

    private InfluxDBClient influxDBClient;

    private final IndicationRepositoryV3 indicationRepositoryV3;

    @PersistenceContext
    private EntityManager entityManager;

    @PostConstruct
    private void initializeInfluxDbClient() {
        this.influxDBClient = InfluxDBClientFactory.create(influxDbUrl, influxDbToken.toCharArray());
    }

    public int syncAllFromPostgresBy1Days(LocalDateTime startDate, LocalDateTime endDate) {

        if (startDate == null) {
            startDate = indicationRepositoryV3.findMinUtcTime();
        }

        if (endDate == null) {
            endDate = indicationRepositoryV3.findMaxUtcTime();
        }

        int totalSynced = 0;
        LocalDateTime chunkStart = startDate;

        while (!chunkStart.isAfter(endDate)) {
            LocalDateTime chunkEnd = chunkStart.plusDays(1);
            if (chunkEnd.isAfter(endDate)) {
                chunkEnd = endDate;
            }

            LOGGER.info("Syncing indications from {} to {}", chunkStart, chunkEnd);

            List<IndicationV3> indications =
                    indicationRepositoryV3.findByUtcTimeBetween(chunkStart, chunkEnd);

            totalSynced += saveAll(indications);

            entityManager.clear();

            // move to next 1‑day window, avoid overlap
            chunkStart = chunkEnd.plusNanos(1);
        }

        return totalSynced;
    }

    public int saveAll(List<IndicationV3> indications) {

        List<Point> points = indications.stream().map(this::convertToPoint).toList();

        WriteApiBlocking writeApi = influxDBClient.getWriteApiBlocking();
        try {
            writeApi.writePoints(influxDbBucket, influxDbOrg, points);
        } catch (Exception e) {
            LOGGER.error("Failed to batch write IndicationV3 to InfluxDB", e);
        }

        return points.size();

    }

    Point convertToPoint(IndicationV3 indication) {
        Point point;

        try {
            point = Point.measurement("mqtt")
                    .addTag("host", "smarthouse-server")
                    .addTag("location_id", indication.getLocationId())
                    .addTag("publisher_id", indication.getPublisherId())
                    .addTag("mqtt_topic", indication.getMqttTopic());
            if (indication.getUnit() != null) {
                point.addTag("unit", indication.getUnit());
            }
            point.addField(
                            indication.getMeasurementType(),
                            indication.getValue()
                    )
                    .time(indication.getUtcTime().atZone(java.time.ZoneOffset.UTC).toInstant(), WritePrecision.NS);
        } catch (Exception e) {
            LOGGER.error("Failed to convert IndicationV3 to Point: {}", indication, e);
            throw e; // Rethrow to handle upstream
        }

        return point;
    }

    /**
     * Builds the Flux query used by the native indoor charts. Mirrors the Grafana "smarthouse-panel"
     * panels 1 (temp), 2 (ah) and 3 (co2), including legacy location aliases, but keeps temperature in °C.
     */
    String buildIndoorFlux(String metric, long rangeSeconds, long stepSeconds) {
        String field = switch (metric) {
            case "ah" -> "ah";
            case "co2" -> "co2";
            default -> "temp";
        };
        String bucket = influxDbBucket != null ? influxDbBucket : "smarthouse-bucket";
        StringBuilder flux = new StringBuilder();
        flux.append("rooms = from(bucket: \"").append(bucket).append("\")\n")
                .append("  |> range(start: -").append(rangeSeconds).append("s)\n")
                .append("  |> filter(fn: (r) => r[\"_field\"] == \"").append(field).append("\")\n")
                .append("  |> filter(fn: (r) => r[\"location_id\"] == \"AVERAGE\" or r[\"location_id\"] == \"1809-JACKSON-ST-AVG\""
                        + " or r[\"location_id\"] == \"BEDROOM\" or r[\"location_id\"] == \"935-CORKWOOD-B\""
                        + " or r[\"location_id\"] == \"LIVING-ROOM\")\n")
                .append("  |> map(fn: (r) => ({ r with location_id: if r.location_id == \"1809-JACKSON-ST-AVG\" then \"AVERAGE\""
                        + " else if r.location_id == \"935-CORKWOOD-B\" then \"BEDROOM\" else r.location_id }))\n")
                .append("  |> group(columns: [\"location_id\"])\n")
                .append("  |> aggregateWindow(every: ").append(stepSeconds).append("s, fn: mean, createEmpty: false)\n")
                .append("  |> keep(columns: [\"_time\", \"_value\", \"location_id\"])\n");
        if ("co2".equals(field)) {
            flux.append("rooms |> yield(name: \"rooms\")\n");
            return flux.toString();
        }
        String thresholdPrefix = "ah".equals(field) ? "DEH" : "AC";
        flux.append("target = from(bucket: \"").append(bucket).append("\")\n")
                .append("  |> range(start: -").append(rangeSeconds).append("s)\n")
                .append("  |> filter(fn: (r) => r[\"_field\"] == \"").append(field).append("\")\n")
                .append("  |> filter(fn: (r) => r[\"location_id\"] == \"TARGET\" or r[\"location_id\"] == \"")
                .append(thresholdPrefix).append("-THRESHOLD-ON\" or r[\"location_id\"] == \"")
                .append(thresholdPrefix).append("-THRESHOLD-OFF\")\n")
                .append("  |> map(fn: (r) => ({ r with location_id: \"TARGET\" }))\n")
                .append("  |> group(columns: [\"location_id\"])\n")
                .append("  |> aggregateWindow(every: ").append(stepSeconds).append("s, fn: last, createEmpty: false)\n")
                .append("  |> keep(columns: [\"_time\", \"_value\", \"location_id\"])\n")
                .append("union(tables: [rooms, target]) |> yield(name: \"series\")\n");
        return flux.toString();
    }

    public Map<String, List<IndicationServiceV3.TimeSeriesPoint>> queryIndoorSeries(String metric, long rangeSeconds, long stepSeconds) {
        Map<String, List<IndicationServiceV3.TimeSeriesPoint>> out = new LinkedHashMap<>();
        if (influxDBClient == null) {
            return out;
        }
        try {
            List<FluxTable> tables = influxDBClient.getQueryApi().query(buildIndoorFlux(metric, rangeSeconds, stepSeconds), influxDbOrg);
            for (FluxTable table : tables) {
                for (FluxRecord record : table.getRecords()) {
                    Object loc = record.getValueByKey("location_id");
                    Instant time = record.getTime();
                    Object value = record.getValue();
                    if (loc == null || time == null || !(value instanceof Number num)) {
                        continue;
                    }
                    double v = num.doubleValue();
                    if (!Double.isFinite(v)) {
                        continue;
                    }
                    out.computeIfAbsent(loc.toString(), k -> new ArrayList<>())
                            .add(new IndicationServiceV3.TimeSeriesPoint(time.toEpochMilli(), v));
                }
            }
            out.values().forEach(list -> list.sort((a, b) -> Long.compare(a.epochMs(), b.epochMs())));
        } catch (Exception e) {
            LOGGER.error("Failed to query indoor {} series from InfluxDB", metric, e);
        }
        return out;
    }

    public void saveIndicationV3ToInflux(IndicationV3 indication) {
        if (indication.getLocationId().equals("935-CORKWOOD-DEH")) {
            return;
        }
        try {
            WriteApiBlocking writeApi = influxDBClient.getWriteApiBlocking();
            Point point = convertToPoint(indication);
            writeApi.writePoint(influxDbBucket, influxDbOrg, point);
        } catch (Exception e) {
            LOGGER.error("Failed to save IndicationV3 to InfluxDB: {}", indication, e);
        }
    }

    /**
     * Builds the Flux query for Denys's PC GPU load samples (mirrors ~/Scripts/playtime.py).
     */
    public String buildPcGpuLoadFlux(String publisherId, Instant startUtc, Instant stopUtc) {
        String bucket = influxDbBucket != null ? influxDbBucket : "smarthouse-bucket";
        String startIso = DateTimeFormatter.ISO_INSTANT.format(startUtc);
        String stopIso = DateTimeFormatter.ISO_INSTANT.format(stopUtc);
        return "from(bucket: \"" + bucket + "\")\n"
                + "  |> range(start: time(v: \"" + startIso + "\"), stop: time(v: \"" + stopIso + "\"))\n"
                + "  |> filter(fn: (r) => r[\"publisher_id\"] == \"" + publisherId + "\")\n"
                + "  |> filter(fn: (r) => r[\"_field\"] == \"load\" or r[\"_field\"] == \"load_percentage\")\n"
                + "  |> filter(fn: (r) => r[\"location_id\"] == \"pc-gpu\" or r[\"location_id\"] == \"PC-GPU_Core_Load\")\n"
                + "  |> filter(fn: (r) => r[\"unit\"] == \"%\" or r[\"unit\"] == \"val\")\n"
                + "  |> keep(columns: [\"_time\", \"_value\"])\n"
                + "  |> yield(name: \"raw\")\n";
    }

    public List<IndicationServiceV3.TimeSeriesPoint> queryPcGpuLoadPoints(String publisherId, Instant startUtc, Instant stopUtc) {
        List<IndicationServiceV3.TimeSeriesPoint> out = new ArrayList<>();
        if (influxDBClient == null || publisherId == null || startUtc == null || stopUtc == null || !stopUtc.isAfter(startUtc)) {
            return out;
        }
        try {
            List<FluxTable> tables = influxDBClient.getQueryApi().query(buildPcGpuLoadFlux(publisherId, startUtc, stopUtc), influxDbOrg);
            for (FluxTable table : tables) {
                for (FluxRecord record : table.getRecords()) {
                    Instant time = record.getTime();
                    Object value = record.getValue();
                    if (time == null || !(value instanceof Number num)) {
                        continue;
                    }
                    double v = num.doubleValue();
                    if (Double.isFinite(v)) {
                        out.add(new IndicationServiceV3.TimeSeriesPoint(time.toEpochMilli(), v));
                    }
                }
            }
            out.sort(Comparator.comparingLong(IndicationServiceV3.TimeSeriesPoint::epochMs));
        } catch (Exception e) {
            LOGGER.error("Failed to query PC GPU load points for {} from InfluxDB", publisherId, e);
        }
        return out;
    }

    public Double queryLatestPcGpuTemp(String publisherId) {
        if (influxDBClient == null || publisherId == null) {
            return null;
        }
        String bucket = influxDbBucket != null ? influxDbBucket : "smarthouse-bucket";
        String flux = "from(bucket: \"" + bucket + "\")\n"
                + "  |> range(start: -5m)\n"
                + "  |> filter(fn: (r) => r[\"publisher_id\"] == \"" + publisherId + "\")\n"
                + "  |> filter(fn: (r) => r[\"_field\"] == \"temp\")\n"
                + "  |> filter(fn: (r) => r[\"location_id\"] == \"PC-GPU_Core\" or r[\"location_id\"] == \"pc-gpu\")\n"
                + "  |> last()\n"
                + "  |> keep(columns: [\"_value\"])\n";
        try {
            List<FluxTable> tables = influxDBClient.getQueryApi().query(flux, influxDbOrg);
            for (FluxTable table : tables) {
                for (FluxRecord record : table.getRecords()) {
                    if (record.getValue() instanceof Number num && Double.isFinite(num.doubleValue())) {
                        return num.doubleValue();
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Failed to query latest PC GPU temp for {}: {}", publisherId, e.getMessage());
        }
        return null;
    }

}
