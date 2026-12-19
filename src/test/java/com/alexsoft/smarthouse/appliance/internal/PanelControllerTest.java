package com.alexsoft.smarthouse.appliance.internal;

import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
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
  @Mock PanelAuditService panelAuditService;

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

    PanelController.ApplianceView dehView = state.appliances().get("DEH");
    assertThat(dehView.target(), is(9.5)); // ON: setting - hystOff
    assertThat(dehView.lockedRemainingSeconds(), is(nullValue()));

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
    deh.setZigbee2MqttTopic("zigbee2mqtt/lr-sp-dehumidifier/set");
    deh.setSwitchedOn(NOW.minusMinutes(2));

    when(applianceService.getAllAppliances()).thenReturn(List.of(deh));
    when(indicationServiceV3.findLatestRecent(eq("lr-sp-dehumidifier"), eq("power"), any()))
        .thenReturn(Optional.of(reading("lr-sp-dehumidifier", "power", 1.2, NOW.minusSeconds(5))));

    PanelController.PanelStateResponse state = panelController.buildPanelState(NOW);

    assertThat(state.dehBucketFullSuspected(), is(false));
  }

  @Test
  void buildPanelState_usesMeasuredTrendDirectionWhenAvailableAndFallsBackToState() {
    Appliance ac = new Appliance();
    ac.setCode("AC");
    ac.setState(ApplianceState.OFF);
    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setState(ApplianceState.OFF);
    when(applianceService.getAllAppliances()).thenReturn(List.of(ac, deh));

    // Measured trend DOWN while both OFF -> uses measured DOWN and exposes delta
    when(indicationServiceV3.findCombinedTrendDelta(any(), eq("temp"), eq(15), eq(NOW)))
        .thenReturn(Optional.of(-0.04));
    when(indicationServiceV3.resolveCombinedTrendDirection(eq("AC-ROOMS"), any(), eq("temp"), eq(15), eq(0.01), eq(NOW)))
        .thenReturn("DOWN");
    when(indicationServiceV3.findCombinedTrendDelta(any(), eq("ah"), eq(15), eq(NOW)))
        .thenReturn(Optional.of(0.05));
    when(indicationServiceV3.resolveCombinedTrendDirection(eq("DEH-ROOMS"), any(), eq("ah"), eq(15), eq(0.015), eq(NOW)))
        .thenReturn("UP");

    PanelController.PanelStateResponse measured = panelController.buildPanelState(NOW);
    assertThat(measured.appliances().get("AC").trendDirection(), is("DOWN"));
    assertThat(measured.appliances().get("AC").trendDeltaPerMin(), is(-0.04));
    assertThat(measured.appliances().get("DEH").trendDirection(), is("UP"));
    assertThat(measured.appliances().get("DEH").trendDeltaPerMin(), is(0.05));

    // When measured trend is null -> falls back to AC/DEH state
    when(indicationServiceV3.resolveCombinedTrendDirection(eq("AC-ROOMS"), any(), eq("temp"), eq(15), eq(0.01), eq(NOW)))
        .thenReturn(null);
    when(indicationServiceV3.resolveCombinedTrendDirection(eq("DEH-ROOMS"), any(), eq("ah"), eq(15), eq(0.015), eq(NOW)))
        .thenReturn(null);

    // Both OFF -> both UP
    PanelController.PanelStateResponse bothOff = panelController.buildPanelState(NOW);
    assertThat(bothOff.appliances().get("AC").trendDirection(), is("UP"));
    assertThat(bothOff.appliances().get("DEH").trendDirection(), is("UP"));

    // AC ON, DEH OFF -> both DOWN (AC cools and dehumidifies)
    ac.setState(ApplianceState.ON);
    deh.setState(ApplianceState.OFF);
    PanelController.PanelStateResponse acOnOnly = panelController.buildPanelState(NOW);
    assertThat(acOnOnly.appliances().get("AC").trendDirection(), is("DOWN"));
    assertThat(acOnOnly.appliances().get("DEH").trendDirection(), is("DOWN"));

    // AC OFF, DEH ON -> AC UP, DEH DOWN
    ac.setState(ApplianceState.OFF);
    deh.setState(ApplianceState.ON);
    PanelController.PanelStateResponse dehOnOnly = panelController.buildPanelState(NOW);
    assertThat(dehOnOnly.appliances().get("AC").trendDirection(), is("UP"));
    assertThat(dehOnOnly.appliances().get("DEH").trendDirection(), is("DOWN"));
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
}
