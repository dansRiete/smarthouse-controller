package com.alexsoft.smarthouse.appliance.internal;

import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.appliance.GadgetPlaytimeService;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.core.PanelAuditService;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.environment.WeatherForecastService;
import com.alexsoft.smarthouse.intercom.VoiceMessageService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PanelControllerTest {

  @Mock ApplianceService applianceService;
  @Mock IndicationServiceV3 indicationServiceV3;
  @Mock BalconyDoorClimateService balconyDoorClimateService;
  @Mock WeatherForecastService weatherForecastService;
  @Mock VoiceMessageService voiceMessageService;
  @Mock NodeRedLightsClient nodeRedLightsClient;
  @Mock GadgetPlaytimeService gadgetPlaytimeService;
  @Mock PanelAuditService panelAuditService;
  @Mock GlobalSettingRepository globalSettingRepository;

  @InjectMocks PanelController panelController;

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 22, 23, 0, 0);

  private IndicationV3 reading(String loc, String type, double val, LocalDateTime utc) {
    return IndicationV3.builder()
        .locationId(loc)
        .measurementType(type)
        .value(val)
        .utcTime(utc)
        .build();
  }

  @Test
  void buildPanelState_computesTargetsRoomsOutdoorAndLockCountdown() {
    Appliance ac = new Appliance();
    ac.setCode("AC");
    ac.setDescription("Air Conditioner");
    ac.setState(ApplianceState.OFF);
    ac.setSetting(24.44);
    ac.setActual(24.5);
    ac.setHysteresisOn(0.5);
    ac.setHysteresisOff(0.5);
    ac.setLocked(true);
    ac.setLockedUntilUtc(NOW.plusMinutes(10));
    ac.setReferenceSensors(List.of("LIVING-ROOM", "BEDROOM"));

    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setDescription("Dehumidifier");
    deh.setState(ApplianceState.ON);
    deh.setSetting(10.0);
    deh.setActual(10.2);
    deh.setActualRh(52.0);
    deh.setHysteresisOn(0.5);
    deh.setHysteresisOff(0.5);
    deh.setMinimumOnCycleMinutes(30);
    deh.setMinimumOffCycleMinutes(10);
    deh.setZigbee2MqttTopic("zigbee2mqtt/lr-sp-dehumidifier/set");
    deh.setSwitchedOn(NOW.minusMinutes(20));

    when(applianceService.getAllAppliances()).thenReturn(List.of(ac, deh));

    when(indicationServiceV3.findLatestRecent(eq("LIVING-ROOM"), eq("temp"), any()))
        .thenReturn(Optional.of(reading("LIVING-ROOM", "temp", 24.6, NOW.minusSeconds(10))));
    when(indicationServiceV3.findLatestRecent(eq("LIVING-ROOM"), eq("co2"), any()))
        .thenReturn(Optional.of(reading("LIVING-ROOM", "co2", 950.0, NOW.minusSeconds(10))));
    when(indicationServiceV3.findLatestRecent(eq("BEDROOM"), eq("temp"), any()))
        .thenReturn(Optional.of(reading("BEDROOM", "temp", 24.4, NOW.minusMinutes(20))));
    when(indicationServiceV3.findLatestRecent(eq("BEDROOM"), eq("co2"), any()))
        .thenReturn(Optional.of(reading("BEDROOM", "co2", 1120.0, NOW.minusMinutes(20))));
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("temp"), any()))
        .thenReturn(Optional.of(reading("FORT-LAUDERDALE", "temp", 27.0, NOW.minusMinutes(15))));
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("rh"), any()))
        .thenReturn(Optional.of(reading("FORT-LAUDERDALE", "rh", 70.0, NOW.minusMinutes(15))));
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("ah"), any()))
        .thenReturn(Optional.of(reading("FORT-LAUDERDALE", "ah", 18.1, NOW.minusMinutes(15))));
    when(indicationServiceV3.findLatestRecent(eq("lr-sp-dehumidifier"), eq("power"), any()))
        .thenReturn(Optional.of(reading("lr-sp-dehumidifier", "power", 410.0, NOW.minusSeconds(30))));
    when(indicationServiceV3.findLastVentilatedUtc(eq("LIVING-ROOM"), any()))
        .thenReturn(Optional.of(NOW.minusMinutes(90)));
    when(indicationServiceV3.findLastVentilatedUtc(eq("BEDROOM"), any()))
        .thenReturn(Optional.of(NOW.minusMinutes(20)));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);

    PanelController.ApplianceView acView = state.appliances().get("AC");
    assertThat(acView.target(), is(24.94)); // OFF: setting + hystOn
    assertThat(acView.lockedRemainingSeconds(), is(600L));
    assertThat(acView.minimumOnCycleMinutes(), is(nullValue()));
    assertThat(acView.minimumOffCycleMinutes(), is(nullValue()));

    PanelController.ApplianceView dehView = state.appliances().get("DEH");
    assertThat(dehView.target(), is(9.5)); // ON: setting - hystOff
    assertThat(dehView.lockedRemainingSeconds(), is(nullValue()));
    assertThat(dehView.minimumOnCycleMinutes(), is(30));
    assertThat(dehView.minimumOffCycleMinutes(), is(10));

    assertThat(state.rooms(), hasSize(2));
    assertThat(state.rooms().get(0).locationId(), is("LIVING-ROOM"));
    assertThat(state.rooms().get(0).co2(), is(950.0));
    assertThat(state.rooms().get(0).stale(), is(false));
    assertThat(state.rooms().get(0).co2Stale(), is(false));
    assertThat(state.rooms().get(0).lastVentilatedUtc(), is(NOW.minusMinutes(90)));

    assertThat(state.rooms().get(1).locationId(), is("BEDROOM"));
    assertThat(state.rooms().get(1).stale(), is(true)); // 20 min old > 15 min
    assertThat(state.rooms().get(1).co2Stale(), is(true));
    assertThat(state.rooms().get(1).lastVentilatedUtc(), is(NOW.minusMinutes(20)));

    assertThat(state.outdoor(), is(notNullValue()));
    assertThat(state.outdoor().locationId(), is("FORT-LAUDERDALE"));
    assertThat(state.outdoor().temp(), is(27.0));
    assertThat(state.outdoor().rh(), is(70.0));
    assertThat(state.outdoor().ah(), is(18.1));

    assertThat(state.dehPowerWatts(), is(410.0));
    assertThat(state.dehBucketFullSuspected(), is(false));
  }

  @Test
  void buildPanelState_flagsDehBucketFullWhenOnWithLowPowerForOverFiveMinutes() {
    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setState(ApplianceState.ON);
    deh.setSetting(10.0);
    deh.setHysteresisOn(0.5);
    deh.setHysteresisOff(0.5);
    deh.setMinimumOnCycleMinutes(30);
    deh.setMinimumOffCycleMinutes(10);
    deh.setZigbee2MqttTopic("zigbee2mqtt/lr-sp-dehumidifier/set");
    deh.setSwitchedOn(NOW.minusMinutes(10));

    when(applianceService.getAllAppliances()).thenReturn(List.of(deh));
    when(indicationServiceV3.findLatestRecent(eq("lr-sp-dehumidifier"), eq("power"), any()))
        .thenReturn(Optional.of(reading("lr-sp-dehumidifier", "power", 1.2, NOW.minusSeconds(5))));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);

    assertThat(state.dehPowerWatts(), is(1.2));
    assertThat(state.dehBucketFullSuspected(), is(true));
  }

  @Test
  void buildPanelState_doesNotFlagDehBucketFullDuringFirstFiveMinutes() {
    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setState(ApplianceState.ON);
    deh.setSetting(10.0);
    deh.setHysteresisOn(0.5);
    deh.setHysteresisOff(0.5);
    deh.setMinimumOnCycleMinutes(30);
    deh.setMinimumOffCycleMinutes(10);
    deh.setZigbee2MqttTopic("zigbee2mqtt/lr-sp-dehumidifier/set");
    deh.setSwitchedOn(NOW.minusMinutes(2));

    when(applianceService.getAllAppliances()).thenReturn(List.of(deh));
    when(indicationServiceV3.findLatestRecent(eq("lr-sp-dehumidifier"), eq("power"), any()))
        .thenReturn(Optional.of(reading("lr-sp-dehumidifier", "power", 1.2, NOW.minusSeconds(5))));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);

    assertThat(state.dehBucketFullSuspected(), is(false));
  }

  @Test
  void buildPanelState_usesAverageTrendWithDeadbandAndReturnsFlatWhenStable() {
    Appliance ac = new Appliance();
    ac.setCode("AC");
    ac.setState(ApplianceState.OFF);
    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setState(ApplianceState.OFF);
    when(applianceService.getAllAppliances()).thenReturn(List.of(ac, deh));

    // Clear falling temp (-0.04 <= -0.02) and clear rising AH (+0.05 > 0.03)
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("temp"), eq(120), eq(NOW)))
        .thenReturn(Optional.of(-0.04));
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("ah"), eq(120), eq(NOW)))
        .thenReturn(Optional.of(0.05));

    PanelController.PanelStateResponse moving = panelController.buildPanelState(NOW);
    assertThat(moving.appliances().get("AC").trendDirection(), is("DOWN"));
    assertThat(moving.appliances().get("AC").trendDeltaPerMin(), is(-0.04));
    assertThat(moving.appliances().get("DEH").trendDirection(), is("UP"));
    assertThat(moving.appliances().get("DEH").trendDeltaPerMin(), is(0.05));

    // Tiny delta within deadband -> FLAT (stable, no chevron)
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("temp"), eq(120), eq(NOW)))
        .thenReturn(Optional.of(0.01));
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("ah"), eq(120), eq(NOW)))
        .thenReturn(Optional.of(-0.02));

    PanelController.PanelStateResponse stable = panelController.buildPanelState(NOW);
    assertThat(stable.appliances().get("AC").trendDirection(), is("FLAT"));
    assertThat(stable.appliances().get("DEH").trendDirection(), is("FLAT"));

    // No history yet -> FLAT
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("temp"), eq(120), eq(NOW)))
        .thenReturn(Optional.empty());
    when(indicationServiceV3.findTrendDelta(eq("AVERAGE"), eq("ah"), eq(120), eq(NOW)))
        .thenReturn(Optional.empty());

    PanelController.PanelStateResponse noHistory = panelController.buildPanelState(NOW);
    assertThat(noHistory.appliances().get("AC").trendDirection(), is("FLAT"));
    assertThat(noHistory.appliances().get("DEH").trendDirection(), is("FLAT"));
  }

  @Test
  void cancelBalconyDoorRecovery_delegatesToServiceAndReturnsFreshState() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    var response = panelController.cancelBalconyDoorRecovery(null, null);
    verify(balconyDoorClimateService).cancelRecovery(any());
    assertThat(response.getStatusCode().is2xxSuccessful(), is(true));
    assertThat(response.getBody(), is(notNullValue()));
  }

  @Test
  void buildPanelState_usesOutdoorTempWithFllHumidityAndFallsBackToOutdoorWhenFllStale() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    when(indicationServiceV3.findLatestRecent(eq("OUTDOOR"), eq("temp"), any()))
        .thenReturn(Optional.of(reading("OUTDOOR", "temp", 28.4, NOW.minusMinutes(5))));
    when(indicationServiceV3.findLatestRecent(eq("OUTDOOR"), eq("rh"), any()))
        .thenReturn(Optional.of(reading("OUTDOOR", "rh", 78.0, NOW.minusMinutes(5))));
    when(indicationServiceV3.findLatestRecent(eq("OUTDOOR"), eq("ah"), any()))
        .thenReturn(Optional.of(reading("OUTDOOR", "ah", 21.5, NOW.minusMinutes(5))));
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("rh"), any()))
        .thenReturn(Optional.of(reading("FORT-LAUDERDALE", "rh", 66.0, NOW.minusMinutes(15))));
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("ah"), any()))
        .thenReturn(Optional.of(reading("FORT-LAUDERDALE", "ah", 18.0, NOW.minusMinutes(15))));

    PanelController.PanelStateResponse withFll = panelController.buildPanelState(NOW);
    assertThat(withFll.outdoor().locationId(), is("OUTDOOR"));
    assertThat(withFll.outdoor().temp(), is(28.4));
    assertThat(withFll.outdoor().rh(), is(66.0));
    assertThat(withFll.outdoor().ah(), is(18.0));

    // When FLL is missing/stale, fall back to OUTDOOR rh/ah
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("rh"), any()))
        .thenReturn(Optional.empty());
    when(indicationServiceV3.findLatestRecent(eq("FORT-LAUDERDALE"), eq("ah"), any()))
        .thenReturn(Optional.empty());

    PanelController.PanelStateResponse fallback = panelController.buildPanelState(NOW);
    assertThat(fallback.outdoor().temp(), is(28.4));
    assertThat(fallback.outdoor().rh(), is(78.0));
    assertThat(fallback.outdoor().ah(), is(21.5));
  }

  @Test
  void buildPanelState_includesWeatherSummaryAndWeatherEndpointReturnsSnapshot() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    var current = new WeatherForecastService.CurrentWeather(
        24.6, 25.0, 78, 17.6, 2, "Partly Cloudy", "partly", true,
        9.0, "SE", 135.0, 5.5, 27.0, 22.0, 25, 2, "partly", "6:58 AM", "5:30 PM");
    var snap = new WeatherForecastService.WeatherForecastSnapshot(NOW, current, List.of(), List.of());
    when(weatherForecastService.getLatestForecast()).thenReturn(Optional.of(snap));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);
    assertThat(state.weather(), is(notNullValue()));
    assertThat(state.weather().icon(), is("partly"));
    assertThat(state.weather().condition(), is("Partly Cloudy"));
    assertThat(state.weather().todayRainProb(), is(25));

    var resp = panelController.getWeatherForecast(null, null, null, null);
    assertThat(resp.getStatusCode().is2xxSuccessful(), is(true));
    assertThat(resp.getBody(), is(snap));

    var remoteSnap = new WeatherForecastService.WeatherForecastSnapshot(
        NOW, current, List.of(), List.of(), "Bolzano, IT", "3:25 PM");
    when(weatherForecastService.getForecastForLocation(46.5, 11.35, "Europe/Rome", "Bolzano, IT"))
        .thenReturn(Optional.of(remoteSnap));
    var remoteResp = panelController.getWeatherForecast(46.5, 11.35, "Europe/Rome", "Bolzano, IT");
    assertThat(remoteResp.getStatusCode().is2xxSuccessful(), is(true));
    assertThat(remoteResp.getBody().locationName(), is("Bolzano, IT"));

    var loc = new WeatherForecastService.LocationSearchResult(
        "Bolzano", "Trentino-South Tyrol", "Italy", "IT", 46.5, 11.35, "Europe/Rome", "Bolzano, IT");
    when(weatherForecastService.searchLocations("Bolz")).thenReturn(List.of(loc));
    var searchResp = panelController.searchWeatherLocations("Bolz");
    assertThat(searchResp.getStatusCode().is2xxSuccessful(), is(true));
    assertThat(searchResp.getBody(), hasSize(1));
    assertThat(searchResp.getBody().get(0).displayName(), is("Bolzano, IT"));
  }

  @Test
  void buildPanelState_includesLightsSummary() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    when(nodeRedLightsClient.getSummary()).thenReturn(new PanelController.LightsSummaryView(5, 9, true));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);
    assertThat(state.lights(), is(notNullValue()));
    assertThat(state.lights().litCount(), is(5));
    assertThat(state.lights().totalCount(), is(9));
    assertThat(state.lights().anyLocked(), is(true));
  }

  @Test
  void controlLights_stripsTriggerBeforeForwardingAndRecordsAudit() {
    var okJson = JsonNodeFactory.instance.objectNode().put("litCount", 1);
    when(nodeRedLightsClient.sendCommand(any())).thenReturn(Optional.of(okJson));
    HttpServletRequest req = mock(HttpServletRequest.class);

    var resp = panelController.controlLights(
        Map.of("action", "set", "code", "LED_UNDER_TV", "state", "ON", "brightnessPct", 65, "trigger", "slider"),
        "linux-desktop",
        req);

    assertThat(resp.getStatusCode().is2xxSuccessful(), is(true));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> fwdCaptor = ArgumentCaptor.forClass(Map.class);
    verify(nodeRedLightsClient).sendCommand(fwdCaptor.capture());
    assertThat(fwdCaptor.getValue().containsKey("trigger"), is(false));
    assertThat(fwdCaptor.getValue().get("code"), is("LED_UNDER_TV"));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, Object>> auditCaptor = ArgumentCaptor.forClass(Map.class);
    verify(panelAuditService).recordAction(
        eq(PanelAuditService.TYPE_LIGHTS),
        eq("LED_UNDER_TV"),
        eq("lights.set"),
        eq("linux-desktop"),
        eq(req),
        auditCaptor.capture());
    assertThat(auditCaptor.getValue().get("state"), is("ON"));
    assertThat(auditCaptor.getValue().get("brightnessPct"), is(65));
    assertThat(auditCaptor.getValue().get("trigger"), is("slider"));
    assertThat(auditCaptor.getValue().get("success"), is(true));
  }

  @Test
  void cancelBalconyDoorRecovery_recordsBalconyAudit() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    HttpServletRequest req = mock(HttpServletRequest.class);

    var resp = panelController.cancelBalconyDoorRecovery("wall-panel", req);

    assertThat(resp.getStatusCode().is2xxSuccessful(), is(true));
    verify(balconyDoorClimateService).cancelRecovery(any());
    verify(panelAuditService).recordAction(
        eq(PanelAuditService.TYPE_BALCONY),
        eq("BALCONY-DOOR"),
        eq("recovery.cancel"),
        eq("wall-panel"),
        eq(req),
        eq(Map.of()));
  }

  @Test
  void recordUiAudit_delegatesValidPayloadAndIgnoresBlank() {
    HttpServletRequest req = mock(HttpServletRequest.class);

    var ok = panelController.recordUiAudit(
        new PanelController.PanelAuditRequest("charts.open", "CHARTS", "android-app", Map.of("mode", "co2")),
        "android-app",
        req);
    assertThat(ok.getStatusCode().value(), is(204));
    verify(panelAuditService).recordUiAction("charts.open", "CHARTS", "android-app", req, Map.of("mode", "co2"));

    var ignored = panelController.recordUiAudit(
        new PanelController.PanelAuditRequest("  ", "NAV", "wall-panel", Map.of()),
        "wall-panel",
        req);
    assertThat(ignored.getStatusCode().value(), is(204));
    verify(panelAuditService, never()).recordUiAction(eq("  "), any(), any(), any(), any());
  }

  @Test
  void buildWeatherChart_usesRecordedDbForHomeAndOpenMeteoHistoryForRemoteWithoutTouchingDb() {
    long nowMs = NOW.toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findBucketedSeries(eq("OUTDOOR"), eq("temp"), any(), eq(NOW), eq(900L)))
        .thenReturn(List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 3600_000L, 21.5)));
    when(indicationServiceV3.findBucketedSeries(eq("FORT-LAUDERDALE"), eq("ah"), any(), eq(NOW), eq(900L)))
        .thenReturn(List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 3600_000L, 11.2)));
    when(weatherForecastService.getHomeFutureChart(5, NOW))
        .thenReturn(List.of(new WeatherForecastService.ChartPoint(nowMs + 3600_000L, 23.0, 12.5, 14.0, 0.8)));
    when(weatherForecastService.getHomeChartSeries(eq(java.time.Duration.ofDays(2)), eq(5), eq(NOW)))
        .thenReturn(Optional.of(new WeatherForecastService.LocationChartSeries(
            "Hollywood, FL",
            "America/New_York",
            "7:00 AM",
            List.of(new WeatherForecastService.ChartPoint(nowMs - 3600_000L, 21.0, 11.0, 10.5, 0.2)),
            List.of(new WeatherForecastService.ChartPoint(nowMs + 3600_000L, 23.0, 12.5, 14.0, 0.8))
        )));
    when(weatherForecastService.getHomeLocationName()).thenReturn("Hollywood, FL");
    when(weatherForecastService.getHomeTimezoneId()).thenReturn("America/New_York");
    when(weatherForecastService.formatClockTime(NOW, "America/New_York")).thenReturn("7:00 AM");

    PanelController.OutdoorChartResponse home = panelController.buildWeatherChart("2d", 5, null, null, null, null, NOW);
    assertThat(home.pastSource(), is("recorded"));
    assertThat(home.locationName(), is("Hollywood, FL"));
    assertThat(home.nowLabel(), is("7:00 AM"));
    assertThat(home.forecastDays(), is(5));
    assertThat(home.pastTemp(), hasSize(1));
    assertThat(home.pastAh(), hasSize(1));
    assertThat(home.futureTemp(), hasSize(1));
    assertThat(home.futureAh(), hasSize(1));
    assertThat(home.pastWind(), hasSize(1));
    assertThat(home.pastPrecip(), hasSize(1));
    assertThat(home.futureWind(), hasSize(1));
    assertThat(home.futurePrecip(), hasSize(1));

    // Remote location must use Open-Meteo historical series and NEVER query Hollywood's DB
    org.mockito.Mockito.reset(indicationServiceV3);
    when(weatherForecastService.getRemoteChartSeries(
        eq(46.4983), eq(11.3548), eq("Europe/Rome"), eq("Bolzano, IT"), eq(java.time.Duration.ofDays(7)), eq(16), eq(NOW)))
        .thenReturn(Optional.of(new WeatherForecastService.LocationChartSeries(
            "Bolzano, IT",
            "Europe/Rome",
            "1:00 PM",
            List.of(new WeatherForecastService.ChartPoint(nowMs - 7200_000L, 4.0, 5.1, 6.0, 0.0)),
            List.of(new WeatherForecastService.ChartPoint(nowMs + 7200_000L, 7.5, 5.8, 11.2, 2.4))
        )));

    PanelController.OutdoorChartResponse remote = panelController.buildWeatherChart(
        "7d", 16, 46.4983, 11.3548, "Europe/Rome", "Bolzano, IT", NOW);
    assertThat(remote.pastSource(), is("historical"));
    assertThat(remote.locationName(), is("Bolzano, IT"));
    assertThat(remote.nowLabel(), is("1:00 PM"));
    assertThat(remote.forecastDays(), is(16));
    assertThat(remote.pastTemp(), hasSize(1));
    assertThat(remote.futureTemp(), hasSize(1));
    assertThat(remote.pastWind(), hasSize(1));
    assertThat(remote.futurePrecip(), hasSize(1));
    verify(indicationServiceV3, never()).findBucketedSeries(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyLong());
  }

  @Test
  void buildIndoorChart_queriesInfluxSeriesWithRangeStepsAndOrdersCanonicalKeys() {
    long nowMs = NOW.toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findIndoorChartSeries("temp", 3600L, 15L, nowMs))
        .thenReturn(Map.of(
            "TARGET", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 60_000L, 24.0)),
            "BEDROOM", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 60_000L, 23.8)),
            "AVERAGE", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 60_000L, 24.1)),
            "LIVING-ROOM", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 60_000L, 24.4))
        ));

    PanelController.IndoorChartResponse tempResp = panelController.buildIndoorChart("temp", "1h", NOW);
    assertThat(tempResp.metric(), is("temp"));
    assertThat(tempResp.unit(), is("°C"));
    assertThat(tempResp.nowEpochMs(), is(nowMs));
    assertThat(tempResp.startEpochMs(), is(nowMs - 3600_000L));
    assertThat(tempResp.stepSeconds(), is(15L));
    assertThat(List.copyOf(tempResp.series().keySet()), is(List.of("AVERAGE", "LIVING-ROOM", "BEDROOM", "TARGET")));
    assertThat(tempResp.series().get("AVERAGE").get(0).v(), is(24.1));

    when(indicationServiceV3.findIndoorChartSeries("ah", 21600L, 60L, nowMs))
        .thenReturn(Map.of(
            "AVERAGE", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 120_000L, 10.4)),
            "TARGET", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 120_000L, 10.0))
        ));
    PanelController.IndoorChartResponse ahResp = panelController.buildIndoorChart("ah", "6h", NOW);
    assertThat(ahResp.metric(), is("ah"));
    assertThat(ahResp.unit(), is("g/m³"));
    assertThat(ahResp.stepSeconds(), is(60L));
    assertThat(List.copyOf(ahResp.series().keySet()), is(List.of("AVERAGE", "TARGET")));

    when(indicationServiceV3.findIndoorChartSeries("co2", 2592000L, 10800L, nowMs))
        .thenReturn(Map.of(
            "LIVING-ROOM", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 3600_000L, 640.0))
        ));
    PanelController.IndoorChartResponse co2Resp = panelController.buildIndoorChart("co2", "30d", NOW);
    assertThat(co2Resp.metric(), is("co2"));
    assertThat(co2Resp.unit(), is("ppm"));
    assertThat(co2Resp.stepSeconds(), is(10800L));
    assertThat(List.copyOf(co2Resp.series().keySet()), is(List.of("LIVING-ROOM")));

    when(indicationServiceV3.findIndoorChartSeries("temp", 900L, 5L, nowMs))
        .thenReturn(Map.of(
            "AVERAGE", List.of(new IndicationServiceV3.TimeSeriesPoint(nowMs - 5_000L, 23.9))
        ));
    PanelController.IndoorChartResponse shortResp = panelController.buildIndoorChart("temp", "15m", NOW);
    assertThat(shortResp.startEpochMs(), is(nowMs - 900_000L));
    assertThat(shortResp.stepSeconds(), is(5L));
  }

  @Test
  void gadgetEndpoints_exposeSummaryInStateAndAuditConfigAndShutdown() {
    GadgetPlaytimeService.GadgetSummaryView summary = new GadgetPlaytimeService.GadgetSummaryView(
        "ACTIVE", "WARN", true, 6600L, 6700L, 7200L, 7200L, 600L, true, null, 72.0, 68.0, 1, 1);
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    when(gadgetPlaytimeService.getSummary(NOW)).thenReturn(summary);

    PanelController.PanelStateResponse stateResp = panelController.buildPanelState(NOW);
    assertThat(stateResp.gadgets(), is(notNullValue()));
    assertThat(stateResp.gadgets().status(), is("ACTIVE"));
    assertThat(stateResp.gadgets().budgetTier(), is("WARN"));
    assertThat(stateResp.gadgets().todayActiveSeconds(), is(6600L));

    GadgetPlaytimeService.GadgetDetailResponse detail = new GadgetPlaytimeService.GadgetDetailResponse(
        summary, 120, 0, true, null, null, 40_000L, 5_714L, 12, "Sat 19", 13_770L, List.of(), List.of());
    when(gadgetPlaytimeService.triggerCountdownOrShutdown(eq("i9-12900k"), eq("15m"), any()))
        .thenReturn(new GadgetPlaytimeService.GadgetActionResponse(true, "Sent 15m warning", detail));

    HttpServletRequest req = mock(HttpServletRequest.class);
    var actionResp = panelController.triggerGadgetShutdown(
        "i9-12900k", new PanelController.GadgetShutdownRequest("15m"), "wall-panel", req);
    assertThat(actionResp.getBody(), is(notNullValue()));
    assertThat(actionResp.getBody().ok(), is(true));
    verify(panelAuditService).recordAction(
        eq(PanelAuditService.TYPE_GADGET),
        eq("i9-12900k"),
        eq("gadget.shutdown.15m"),
        eq("wall-panel"),
        eq(req),
        any()
    );
  }

  @Test
  void climateSteps_defaultsPersistsAndRejectsInvalidValues() {
    when(applianceService.getAllAppliances()).thenReturn(List.of());
    PanelController.PanelStateResponse defaults = panelController.buildPanelState(NOW);
    assertThat(defaults.acSettingStep(), is(0.5));
    assertThat(defaults.dehSettingStep(), is(0.25));

    when(globalSettingRepository.findById("ac_setting_step"))
        .thenReturn(Optional.of(GlobalSetting.builder().key("ac_setting_step").value("0.25").build()));
    when(globalSettingRepository.findById("deh_setting_step"))
        .thenReturn(Optional.of(GlobalSetting.builder().key("deh_setting_step").value("0.5").build()));

    HttpServletRequest req = mock(HttpServletRequest.class);
    var resp = panelController.updateClimateSteps(
        new PanelController.ClimateStepsRequest(0.25, 0.5), "web-desktop", req);
    assertThat(resp.getStatusCode().value(), is(200));
    assertThat(resp.getBody().acSettingStep(), is(0.25));
    assertThat(resp.getBody().dehSettingStep(), is(0.5));

    var badResp = panelController.updateClimateSteps(
        new PanelController.ClimateStepsRequest(0.33, null), "web-desktop", req);
    assertThat(badResp.getStatusCode().value(), is(400));
  }
}
