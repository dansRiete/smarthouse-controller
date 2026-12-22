package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceGroupRepository;
import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.appliance.internal.NodeRedLightsClient;
import com.alexsoft.smarthouse.appliance.internal.PanelController;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.core.PanelAuditService;
import com.alexsoft.smarthouse.core.RequestRepository;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.environment.WeatherForecastService;
import com.alexsoft.smarthouse.intercom.VoiceMessageService;
import com.alexsoft.smarthouse.watchdog.internal.ScheduledService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AcControlModeTest {

  private static final LocalDateTime DAYTIME_UTC = LocalDateTime.of(2026, 7, 15, 18, 0, 0);

  @Mock ApplianceRepository applianceRepository;
  @Mock IndicationRepositoryV3 indicationRepositoryV3;
  @Mock ApplianceGroupRepository applianceGroupRepository;
  @Mock IndicationServiceV3 indicationServiceV3;
  @Mock RequestRepository requestRepository;
  @Mock ApplianceFacade applianceFacade;
  @Mock EventRepository eventRepository;
  @Mock BalconyDoorClimateService balconyDoorClimateService;
  @Mock GlobalSettingRepository globalSettingRepository;

  private Appliance buildAc(ApplianceState state) {
    Appliance a = new Appliance();
    a.setCode("AC");
    a.setDescription("Air Conditioner");
    a.setState(state, DAYTIME_UTC.minusMinutes(30));
    a.setSetting(25.0);
    a.setHysteresisOn(0.5);
    a.setHysteresisOff(0.5);
    a.setReferenceSensors(List.of("LIVING-ROOM", "BEDROOM"));
    a.setMeasurementType("temp");
    a.setMetricType("temp");
    a.setAveragePeriodMinutes(1);
    return a;
  }

  private Appliance buildDeh(ApplianceState state) {
    Appliance d = new Appliance();
    d.setCode("DEH");
    d.setDescription("Dehumidifier");
    d.setState(state, DAYTIME_UTC.minusMinutes(30));
    d.setSetting(10.0);
    d.setHysteresisOn(0.5);
    d.setHysteresisOff(0.5);
    d.setReferenceSensors(List.of("LIVING-ROOM", "BEDROOM"));
    d.setMeasurementType("ah");
    d.setMetricType("humidity");
    d.setAveragePeriodMinutes(1);
    return d;
  }

  private ApplianceService createService(AcControlModeService modeService) {
    return new ApplianceService(
        applianceRepository,
        indicationRepositoryV3,
        applianceGroupRepository,
        indicationServiceV3,
        requestRepository,
        applianceFacade,
        eventRepository,
        balconyDoorClimateService,
        modeService);
  }

  @Test
  void acControlModeService_persistsAndRestoresMode() {
    AcControlModeService service = new AcControlModeService(globalSettingRepository, eventRepository);
    assertThat(service.getMode(), is(AcControlMode.TEMP));

    service.setMode(AcControlMode.AH, DAYTIME_UTC);
    assertThat(service.getMode(), is(AcControlMode.AH));
    assertThat(service.isHumidityMode(), is(true));
    verify(globalSettingRepository).save(any(GlobalSetting.class));
    verify(eventRepository).save(any());

    AcControlModeService restored = new AcControlModeService(globalSettingRepository, eventRepository);
    when(globalSettingRepository.findById(AcControlModeService.SETTING_KEY))
        .thenReturn(Optional.of(GlobalSetting.builder().key(AcControlModeService.SETTING_KEY).value("AH").build()));
    restored.loadPersistedMode();
    assertThat(restored.getMode(), is(AcControlMode.AH));
  }

  @Test
  void acHumidityMode_turnsAcOnWhenAhAboveThresholdAndTempAboveFloor() {
    AcControlModeService modeService = new AcControlModeService(globalSettingRepository, eventRepository);
    modeService.setMode(AcControlMode.AH, DAYTIME_UTC);
    ApplianceService service = createService(modeService);

    Appliance ac = buildAc(OFF);
    Appliance deh = buildDeh(OFF);
    when(applianceRepository.findById("AC")).thenReturn(Optional.of(ac));
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("temp")))
        .thenReturn(Optional.of(22.5)); // below AC temp setting (25), above 20C floor
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("ah")))
        .thenReturn(Optional.of(10.8)); // above 10.0 + 0.5

    service.powerControl("AC", DAYTIME_UTC);

    assertThat(ac.getActual(), is(22.5));
    verify(applianceFacade).toggle(ac, ON, DAYTIME_UTC, "pwr-control", true);
  }

  @Test
  void acHumidityMode_turnsAcOffWhenAhBelowThreshold() {
    AcControlModeService modeService = new AcControlModeService(globalSettingRepository, eventRepository);
    modeService.setMode(AcControlMode.AH, DAYTIME_UTC);
    ApplianceService service = createService(modeService);

    Appliance ac = buildAc(ON);
    Appliance deh = buildDeh(OFF);
    when(applianceRepository.findById("AC")).thenReturn(Optional.of(ac));
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("temp")))
        .thenReturn(Optional.of(26.5)); // hot, but AH is low
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("ah")))
        .thenReturn(Optional.of(9.2)); // below 10.0 - 0.5

    service.powerControl("AC", DAYTIME_UTC);

    verify(applianceFacade).toggle(ac, OFF, DAYTIME_UTC, "pwr-control", true);
  }

  @Test
  void acHumidityMode_respects20CMinTempFloor_blocksOnAndForcesOff() {
    AcControlModeService modeService = new AcControlModeService(globalSettingRepository, eventRepository);
    modeService.setMode(AcControlMode.AH, DAYTIME_UTC);
    ApplianceService service = createService(modeService);

    Appliance acOff = buildAc(OFF);
    Appliance deh = buildDeh(OFF);
    when(applianceRepository.findById("AC")).thenReturn(Optional.of(acOff));
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("temp")))
        .thenReturn(Optional.of(19.9)); // below 20C floor
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("ah")))
        .thenReturn(Optional.of(12.0)); // high humidity

    service.powerControl("AC", DAYTIME_UTC);
    verify(applianceFacade, never()).toggle(eq(acOff), eq(ON), any(), anyString(), anyBoolean());

    Appliance acOn = buildAc(ON);
    when(applianceRepository.findById("AC")).thenReturn(Optional.of(acOn));
    service.powerControl("AC", DAYTIME_UTC);
    verify(applianceFacade).toggle(acOn, OFF, DAYTIME_UTC, "pwr-control", true);
  }

  @Test
  void acHumidityMode_suppressesDehOnAndTurnsRunningDehOff() {
    AcControlModeService modeService = new AcControlModeService(globalSettingRepository, eventRepository);
    modeService.setMode(AcControlMode.AH, DAYTIME_UTC);
    ApplianceService service = createService(modeService);

    Appliance dehOff = buildDeh(OFF);
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(dehOff));
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("ah")))
        .thenReturn(Optional.of(12.5));
    when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(anyList(), any(), eq("rh")))
        .thenReturn(Optional.of(65.0));

    service.powerControl("DEH", DAYTIME_UTC);
    verify(applianceFacade, never()).toggle(eq(dehOff), eq(ON), any(), anyString(), anyBoolean());

    Appliance dehOn = buildDeh(ON);
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(dehOn));
    service.powerControl("DEH", DAYTIME_UTC);
    verify(applianceFacade).toggle(dehOn, OFF, DAYTIME_UTC, "ac-humidity-mode", true);
  }

  @Test
  void setAcControlModeToAh_immediatelyTurnsOffCycleLockedDeh() {
    AcControlModeService modeService = new AcControlModeService(globalSettingRepository, eventRepository);
    ApplianceService service = createService(modeService);

    Appliance ac = buildAc(OFF);
    Appliance deh = buildDeh(ON);
    deh.setLocked(true);
    deh.setLockSource(Appliance.LOCK_SOURCE_CYCLE);
    deh.setLockedUntilUtc(DAYTIME_UTC.plusMinutes(15));
    when(applianceRepository.findById("AC")).thenReturn(Optional.of(ac));
    when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));

    service.setAcControlMode(AcControlMode.AH, DAYTIME_UTC);

    assertThat(deh.isLocked(), is(false));
    verify(applianceFacade).toggle(deh, OFF, DAYTIME_UTC, "ac-humidity-mode", true);
  }

  @Test
  void scheduledService_saveAcThresholds_usesAcStateForAhTargetInAhMode() {
    ApplianceService mockApplianceService = mock(ApplianceService.class);
    ScheduledService scheduledService = new ScheduledService(
        mockApplianceService, null, null, null, null, null, indicationServiceV3, null, null);

    Appliance ac = buildAc(ON);
    Appliance deh = buildDeh(OFF);
    when(mockApplianceService.getApplianceByCode("AC")).thenReturn(Optional.of(ac));
    when(mockApplianceService.getApplianceByCode("DEH")).thenReturn(Optional.of(deh));
    when(mockApplianceService.isAcHumidityMode()).thenReturn(true);

    scheduledService.saveAcThresholds();

    ArgumentCaptor<IndicationV3> captor = ArgumentCaptor.forClass(IndicationV3.class);
    verify(indicationServiceV3, org.mockito.Mockito.times(2)).save(captor.capture());
    IndicationV3 ahTarget = captor.getAllValues().stream()
        .filter(i -> "ah".equals(i.getMeasurementType()))
        .findFirst()
        .orElseThrow();
    assertThat(ahTarget.getLocationId(), is("TARGET"));
    // Because AC is ON in AH mode, active AH target is setting - hystOff = 9.5 (not 10.5)
    assertThat(ahTarget.getValue(), is(9.5));
  }

  @Test
  void panelController_setAcControlMode_updatesModeAndReturnsState() {
    ApplianceService mockApplianceService = mock(ApplianceService.class);
    PanelAuditService mockAudit = mock(PanelAuditService.class);
    PanelController controller = new PanelController(
        mockApplianceService,
        indicationServiceV3,
        balconyDoorClimateService,
        mock(WeatherForecastService.class),
        mock(VoiceMessageService.class),
        mock(NodeRedLightsClient.class),
        mock(GadgetPlaytimeService.class),
        mockAudit,
        globalSettingRepository);

    when(mockApplianceService.getAllAppliances()).thenReturn(List.of(buildAc(OFF), buildDeh(OFF)));
    when(mockApplianceService.getAcControlMode()).thenReturn(AcControlMode.AH);

    ResponseEntity<PanelController.PanelStateResponse> resp = controller.setAcControlMode(
        new PanelController.AcControlModeRequest("AH"),
        "test-panel",
        mock(HttpServletRequest.class));

    assertThat(resp.getStatusCode(), is(HttpStatus.OK));
    assertThat(resp.getBody().acControlMode(), is("AH"));
    verify(mockApplianceService).setAcControlMode(eq(AcControlMode.AH), any());
    verify(mockApplianceService).powerControl(eq("AC"), any());

    ResponseEntity<PanelController.PanelStateResponse> badResp = controller.setAcControlMode(
        new PanelController.AcControlModeRequest("INVALID"),
        "test-panel",
        mock(HttpServletRequest.class));
    assertThat(badResp.getStatusCode(), is(HttpStatus.BAD_REQUEST));
  }
}
