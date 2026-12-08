package com.alexsoft.smarthouse.environment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IndicationServiceV3TrendTest {

    @Mock
    private IndicationRepositoryV3 indicationRepositoryV3;

    private IndicationServiceV3 service;

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 7, 17, 40, 0);

    @BeforeEach
    void setUp() {
        service = new IndicationServiceV3(indicationRepositoryV3, Optional.empty());
        lenient().when(indicationRepositoryV3.save(any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(indicationRepositoryV3.findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(any(), any(), any()))
                .thenReturn(List.of());
    }

    private void saveAvg(String type, double value, LocalDateTime utc) {
        service.save(IndicationV3.builder()
                .locationId("AVERAGE")
                .measurementType(type)
                .value(value)
                .utcTime(utc)
                .localTime(utc)
                .build());
    }

    @Test
    void detectsRisingFallingAndStickyDeadbandOverOneMinute() {
        saveAvg("temp", 24.00, T0);
        saveAvg("temp", 24.03, T0.plusSeconds(30));
        saveAvg("temp", 24.06, T0.plusSeconds(60));

        assertThat(service.findTrendDelta("AVERAGE", "temp", 60, T0.plusSeconds(60)).orElseThrow(), closeTo(0.06, 1e-6));
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 60, 0.005, T0.plusSeconds(60)), is("UP"));

        // Flat within deadband keeps sticky "UP"
        saveAvg("temp", 24.061, T0.plusSeconds(120));
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 60, 0.005, T0.plusSeconds(120)), is("UP"));

        // Drops below -deadband flips to "DOWN"
        saveAvg("temp", 24.02, T0.plusSeconds(180));
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 60, 0.005, T0.plusSeconds(180)), is("DOWN"));
    }

    @Test
    void seedsTrendHistoryFromDatabaseOnColdStart() {
        when(indicationRepositoryV3.findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(
                eq(List.of("AVERAGE")), any(), eq("ah")))
                .thenReturn(List.of(
                        IndicationV3.builder().locationId("AVERAGE").measurementType("ah").value(11.40).utcTime(T0).build(),
                        IndicationV3.builder().locationId("AVERAGE").measurementType("ah").value(11.25).utcTime(T0.plusSeconds(60)).build()
                ));

        assertThat(service.resolveTrendDirection("AVERAGE", "ah", 60, 0.008, T0.plusSeconds(65)), is("DOWN"));
        assertThat(service.findTrendDelta("AVERAGE", "ah", 60, T0.plusSeconds(65)).orElseThrow(), closeTo(-0.15, 1e-6));
    }

    @Test
    void flipsQuicklyWithinFifteenSecondWindowOnTenSecondSamples() {
        saveAvg("temp", 24.00, T0);
        saveAvg("temp", 23.98, T0.plusSeconds(10));
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 15, 0.0015, T0.plusSeconds(10)), is("DOWN"));

        saveAvg("temp", 23.99, T0.plusSeconds(20));
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 15, 0.0015, T0.plusSeconds(20)), is("UP"));
    }

    private void saveRoom(String locationId, String type, double value, LocalDateTime utc) {
        service.save(IndicationV3.builder()
                .locationId(locationId)
                .measurementType(type)
                .value(value)
                .utcTime(utc)
                .localTime(utc)
                .build());
    }

    @Test
    void combinesRawRoomSensorDeltasOverFifteenSecondsAndFallsBackWhenOneOffline() {
        List<String> rooms = List.of("LIVING-ROOM", "BEDROOM");
        saveRoom("LIVING-ROOM", "temp", 24.00, T0);
        saveRoom("BEDROOM", "temp", 23.50, T0);
        saveRoom("LIVING-ROOM", "temp", 24.06, T0.plusSeconds(15));
        saveRoom("BEDROOM", "temp", 23.52, T0.plusSeconds(15));

        // Average delta = (0.06 + 0.02) / 2 = +0.04
        assertThat(service.findCombinedTrendDelta(rooms, "temp", 15, T0.plusSeconds(15)).orElseThrow(), closeTo(0.04, 1e-6));
        assertThat(service.resolveCombinedTrendDirection("AC-ROOMS", rooms, "temp", 15, 0.01, T0.plusSeconds(15)), is("UP"));

        // Rapid turnaround on both raw rooms -> flips DOWN immediately
        saveRoom("LIVING-ROOM", "temp", 24.02, T0.plusSeconds(30));
        saveRoom("BEDROOM", "temp", 23.48, T0.plusSeconds(30));
        assertThat(service.resolveCombinedTrendDirection("AC-ROOMS", rooms, "temp", 15, 0.01, T0.plusSeconds(30)), is("DOWN"));

        // Single-room fallback (only LIVING-ROOM has AH samples)
        saveRoom("LIVING-ROOM", "ah", 11.00, T0);
        saveRoom("LIVING-ROOM", "ah", 10.95, T0.plusSeconds(15));
        assertThat(service.resolveCombinedTrendDirection("DEH-ROOMS", rooms, "ah", 15, 0.015, T0.plusSeconds(15)), is("DOWN"));
    }

    @Test
    void returnsNullDirectionWhenNoHistoryAvailable() {
        assertThat(service.resolveTrendDirection("AVERAGE", "temp", 60, 0.005, T0), is(nullValue()));
    }
}
