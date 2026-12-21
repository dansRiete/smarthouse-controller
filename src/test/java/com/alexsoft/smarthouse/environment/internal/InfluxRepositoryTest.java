package com.alexsoft.smarthouse.environment.internal;

import com.alexsoft.smarthouse.environment.IndicationV3;
import com.influxdb.client.write.Point;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InfluxRepositoryTest {

  @Test
  void convertToPointIncludesUnitTagWhenPresent() {
    InfluxRepository repository = new InfluxRepository(null);
    IndicationV3 indication = IndicationV3.builder()
        .locationId("pc-cpu-fan")
        .publisherId("i9-12900k")
        .mqttTopic("mqtt.smarthouse")
        .measurementType("speed")
        .unit("rpm")
        .value(920.0)
        .utcTime(LocalDateTime.of(2026, 10, 17, 19, 0, 0))
        .build();

    Point point = repository.convertToPoint(indication);
    String lineProtocol = point.toLineProtocol();

    assertThat(lineProtocol).contains("location_id=pc-cpu-fan");
    assertThat(lineProtocol).contains("unit=rpm");
    assertThat(lineProtocol).contains("speed=920.0");
  }

  @Test
  void buildIndoorFlux_tempIncludesLegacyAliasesAndAcTargetUnion() {
    InfluxRepository repository = new InfluxRepository(null);
    String flux = repository.buildIndoorFlux("temp", 3600L, 15L);

    assertThat(flux).contains("range(start: -3600s)");
    assertThat(flux).contains("r[\"_field\"] == \"temp\"");
    assertThat(flux).contains("1809-JACKSON-ST-AVG");
    assertThat(flux).contains("935-CORKWOOD-B");
    assertThat(flux).contains("aggregateWindow(every: 15s, fn: mean, createEmpty: false)");
    assertThat(flux).contains("AC-THRESHOLD-ON");
    assertThat(flux).contains("AC-THRESHOLD-OFF");
    assertThat(flux).contains("union(tables: [rooms, target])");
  }

  @Test
  void buildIndoorFlux_ahUsesDehThresholdsAndCo2OmitsTarget() {
    InfluxRepository repository = new InfluxRepository(null);

    String ahFlux = repository.buildIndoorFlux("ah", 21600L, 60L);
    assertThat(ahFlux).contains("r[\"_field\"] == \"ah\"");
    assertThat(ahFlux).contains("DEH-THRESHOLD-ON");
    assertThat(ahFlux).contains("DEH-THRESHOLD-OFF");
    assertThat(ahFlux).contains("aggregateWindow(every: 60s, fn: last, createEmpty: false)");

    String co2Flux = repository.buildIndoorFlux("co2", 86400L, 300L);
    assertThat(co2Flux).contains("r[\"_field\"] == \"co2\"");
    assertThat(co2Flux).contains("aggregateWindow(every: 300s, fn: mean, createEmpty: false)");
    assertThat(co2Flux).contains("rooms |> yield(name: \"rooms\")");
    assertThat(co2Flux).doesNotContain("TARGET");
  }

  @Test
  void queryIndoorSeries_returnsEmptyMapWhenClientNotInitialized() {
    InfluxRepository repository = new InfluxRepository(null);
    assertThat(repository.queryIndoorSeries("temp", 3600L, 15L)).isEmpty();
  }

  @Test
  void buildPcGpuLoadFlux_matchesPlaytimeScriptFilters() {
    InfluxRepository repository = new InfluxRepository(null);
    java.time.Instant start = java.time.Instant.parse("2026-12-21T05:00:00Z");
    java.time.Instant stop = java.time.Instant.parse("2026-12-21T22:00:00Z");

    String flux = repository.buildPcGpuLoadFlux("i9-12900k", start, stop);
    assertThat(flux).contains("r[\"publisher_id\"] == \"i9-12900k\"");
    assertThat(flux).contains("PC-GPU_Core_Load");
    assertThat(flux).contains("pc-gpu");
    assertThat(flux).contains("load_percentage");
    assertThat(repository.queryPcGpuLoadPoints("i9-12900k", start, stop)).isEmpty();
  }
}
