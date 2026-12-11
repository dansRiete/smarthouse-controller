package com.alexsoft.smarthouse;

import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.internal.ApplianceGroupRepository;
import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import com.alexsoft.smarthouse.core.RequestRepository;
import com.alexsoft.smarthouse.appliance.ApplianceFacade;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.appliance.internal.ApartmentDetailsService;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ApplianceServicePwrControlTest {

    @Mock ApplianceRepository applianceRepository;
    @Mock IndicationRepositoryV3 indicationRepositoryV3;
    @Mock ApplianceGroupRepository applianceGroupRepository;
    @Mock IndicationServiceV3 indicationServiceV3;
    @Mock RequestRepository requestRepository;
    @Mock ApplianceFacade applianceFacade;
    @Mock EventRepository eventRepository;
    @Mock BalconyDoorClimateService balconyDoorClimateService;

    @InjectMocks ApplianceService applianceService;

    private Appliance acOn() {
        Appliance a = new Appliance();
        a.setCode("AC");
        a.setState(ON, LocalDateTime.now());
        a.setSetting(25.0);
        a.setHysteresisOn(0.5);
        a.setHysteresisOff(1.0);
        a.setReferenceSensors(List.of("mb-sensor"));
        a.setMeasurementType("temperature");
        a.setAveragePeriodMinutes(60);
        a.setMetricType("temperature");
        return a;
    }

    private Appliance acOff() {
        Appliance a = acOn();
        a.setState(OFF, LocalDateTime.now());
        return a;
    }

    private void mockAcAvg(Appliance ac, double value) {
        when(applianceRepository.findById("AC")).thenReturn(Optional.of(ac));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(value));
    }

    private Appliance lightOff() {
        Appliance a = new Appliance();
        a.setCode("LED_OVER_BED");
        a.setState(OFF, LocalDateTime.now());
        a.setSetting(75.0);
        a.setHysteresisOn(25.0);
        a.setHysteresisOff(25.0);
        a.setInverted(true);
        a.setReferenceSensors(List.of("mb-lis-outdoor"));
        a.setMeasurementType("illuminance");
        a.setAveragePeriodMinutes(60);
        a.setMetricType("illuminance");
        return a;
    }

    private Appliance lightOn() {
        Appliance a = lightOff();
        a.setState(ON, LocalDateTime.now());
        return a;
    }

    // avg = 58.75 (hysteresis zone 50–100): state was OFF, must stay OFF — the bug that hit on 2026-04-07
    @Test
    void invertedAppliance_hysteresisZone_doesNotToggle() {
        when(applianceRepository.findById("LED_OVER_BED")).thenReturn(Optional.of(lightOff()));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(58.75));

        applianceService.powerControl("LED_OVER_BED");

        verify(applianceFacade, never()).toggle(any(), eq(ON), any(), any(), anyBoolean());
    }

    // avg = 30 (below threshold 50): dark enough → turn ON
    @Test
    void invertedAppliance_belowThreshold_triggersOn() {
        when(applianceRepository.findById("LED_OVER_BED")).thenReturn(Optional.of(lightOff()));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(30.0));

        applianceService.powerControl("LED_OVER_BED");

        verify(applianceFacade).toggle(any(), eq(ON), any(), eq("pwr-control"), eq(true));
    }

    // avg = 150 (above threshold 100): bright enough → turn OFF
    @Test
    void invertedAppliance_aboveThreshold_triggersOff() {
        when(applianceRepository.findById("LED_OVER_BED")).thenReturn(Optional.of(lightOn()));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(150.0));

        applianceService.powerControl("LED_OVER_BED");

        verify(applianceFacade).toggle(any(), eq(OFF), any(), eq("pwr-control"), eq(true));
    }

    // checkLock: expired lock is cleared and power control resumes normally
    @Test
    void checkLock_expiredLock_clearsLockAndResumesPwrControl() {
        Appliance light = lightOff();
        light.setLocked(true);
        light.setLockedUntilUtc(LocalDateTime.of(2020, 1, 1, 0, 0)); // clearly in the past

        when(applianceRepository.findById("LED_OVER_BED")).thenReturn(Optional.of(light));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(5.0)); // dark → would turn ON

        applianceService.powerControl("LED_OVER_BED");

        assertThat(light.isLocked(), is(false));
        assertThat(light.getLockedUntilUtc(), is(nullValue()));
        verify(eventRepository).save(argThat(e -> "lock.expired".equals(e.getType())));
        verify(applianceFacade).toggle(any(), eq(ON), any(), eq("pwr-control"), eq(true));
    }

    // AC locked ON — sendState must be called every cycle so custom MQTT reinforces physical state
    @Test
    void ac_lockedOn_sendStateCalledEachCycle() {
        Appliance ac = acOn();
        ac.setLocked(true);
        ac.setLockedUntilUtc(LocalDateTime.of(9999, 12, 31, 23, 59));

        mockAcAvg(ac, 26.0); // above threshold, irrelevant — locked

        applianceService.powerControl("AC");

        verify(applianceFacade).sendState(ac);
        verify(applianceFacade, never()).toggle(any(), any(), any(), any(), anyBoolean());
    }

    // AC locked OFF — same: sendState must reinforce the OFF state every cycle
    @Test
    void ac_lockedOff_sendStateCalledEachCycle() {
        Appliance ac = acOff();
        ac.setLocked(true);
        ac.setLockedUntilUtc(LocalDateTime.of(9999, 12, 31, 23, 59));

        mockAcAvg(ac, 23.0); // below threshold, irrelevant — locked

        applianceService.powerControl("AC");

        verify(applianceFacade).sendState(ac);
        verify(applianceFacade, never()).toggle(any(), any(), any(), any(), anyBoolean());
    }

    // AC unlocked, avg above on-threshold, already ON — sendState reinforces without toggling
    @Test
    void ac_unlocked_onCondition_stateAlreadyOn_callsSendState() {
        Appliance ac = acOn();

        mockAcAvg(ac, 26.0); // avg 26 > setting 25 + hysteresisOn 0.5 → onCondition

        applianceService.powerControl("AC");

        verify(applianceFacade).sendState(ac);
        verify(applianceFacade, never()).toggle(any(), eq(ON), any(), any(), anyBoolean());
    }

    @Test
    void lockExpiry_brightIlluminance_callsSendStateWithoutToggle() {
        Appliance light = lightOff();
        light.setLocked(true);
        light.setLockedUntilUtc(LocalDateTime.of(2020, 1, 1, 0, 0)); // expired

        when(applianceRepository.findById("LED_OVER_BED")).thenReturn(Optional.of(light));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), anyString()))
                .thenReturn(Optional.of(150.0)); // bright → offCondition met, state already OFF

        applianceService.powerControl("LED_OVER_BED");

        verify(applianceFacade, times(1)).sendState(any());
        verify(applianceFacade, never()).toggle(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void ahAppliance_calculatesAverageRhAndPassesToAndroid() {
        Appliance deh = new Appliance();
        deh.setCode("DEH");
        deh.setState(OFF, LocalDateTime.now());
        deh.setSetting(10.0); // ah
        deh.setHysteresisOn(0.5);
        deh.setHysteresisOff(0.5);
        deh.setReferenceSensors(List.of("mb-sensor", "lr-sensor"));
        deh.setMeasurementType("ah");
        deh.setAveragePeriodMinutes(60);
        deh.setMetricType("humidity");

        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));

        // Mock average AH
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("ah")))
                .thenReturn(Optional.of(12.5));

        // Mock average RH
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("rh")))
                .thenReturn(Optional.of(65.0));

        applianceService.powerControl("DEH");

        // Verify AH was set as actual
        assertThat(deh.getActual(), is(12.5));

        // Verify RH was calculated and passed to the entity (which goes to Android)
        assertThat(deh.getActualRh(), is(65.0));

        // Verify both average indications (AH and RH) were saved
        verify(indicationServiceV3, atLeastOnce()).save(argThat(ind ->
                ind.getLocationId().equals("AVERAGE") &&
                "rh".equals(ind.getMeasurementType()) &&
                ind.getValue() == 65.0
        ));

        verify(indicationServiceV3, atLeastOnce()).save(argThat(ind ->
                ind.getLocationId().equals("AVERAGE") &&
                "ah".equals(ind.getMeasurementType()) &&
                ind.getValue() == 12.5
        ));
    }

    @Test
    void multiSensorAverage_equalWeightsAndFallbackForSlowerSensor() {
        Appliance deh = new Appliance();
        deh.setCode("DEH");
        deh.setState(OFF, LocalDateTime.now());
        deh.setSetting(12.0);
        deh.setHysteresisOn(0.5);
        deh.setHysteresisOff(0.5);
        deh.setReferenceSensors(List.of("LIVING-ROOM", "BEDROOM"));
        deh.setMeasurementType("ah");
        deh.setAveragePeriodMinutes(1);
        deh.setMetricType("humidity");

        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));

        // LIVING-ROOM has readings inside the 1-minute window (10.7), BEDROOM has none in the last 1 min
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                eq(List.of("LIVING-ROOM")), any(), eq("ah")))
                .thenReturn(Optional.of(10.7));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                eq(List.of("BEDROOM")), any(), eq("ah")))
                .thenReturn(Optional.empty());

        // BEDROOM's latest reading was ~75 seconds ago (within the 5-minute fallback window): 11.5
        IndicationV3 recentBedroomAh = IndicationV3.builder()
                .locationId("BEDROOM")
                .measurementType("ah")
                .value(11.5)
                .utcTime(com.alexsoft.smarthouse.core.util.DateUtils.getUtc().minusSeconds(75))
                .build();
        when(indicationRepositoryV3.findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc("BEDROOM", "ah"))
                .thenReturn(Optional.of(recentBedroomAh));

        // RH averages for both sensors
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                eq(List.of("LIVING-ROOM")), any(), eq("rh")))
                .thenReturn(Optional.of(50.0));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                eq(List.of("BEDROOM")), any(), eq("rh")))
                .thenReturn(Optional.of(54.0));

        applianceService.powerControl("DEH");

        // Equal-weighted mean of 10.7 and 11.5 = 11.1
        assertThat(deh.getActual(), is(11.1));
        assertThat(deh.getActualRh(), is(52.0));
    }

    @Test
    void deh_quietHours22To09_neverTurnsOnAndTurnsOffIfRunning() {
        Appliance dehOff = new Appliance();
        dehOff.setCode("DEH");
        dehOff.setState(OFF, LocalDateTime.of(2026, 12, 4, 2, 0));
        dehOff.setSetting(10.0);
        dehOff.setHysteresisOn(0.5);
        dehOff.setHysteresisOff(0.5);
        dehOff.setReferenceSensors(List.of("LIVING-ROOM"));
        dehOff.setMeasurementType("ah");
        dehOff.setAveragePeriodMinutes(1);
        dehOff.setMetricType("humidity");

        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(dehOff));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("ah"))).thenReturn(Optional.of(14.0));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("rh"))).thenReturn(Optional.of(68.0));

        // 22:00 EST = 03:00 UTC and 08:59 EST = 13:59 UTC -> must NOT turn ON
        applianceService.powerControl("DEH", LocalDateTime.of(2026, 12, 4, 3, 0));
        applianceService.powerControl("DEH", LocalDateTime.of(2026, 12, 4, 13, 59));
        verify(applianceFacade, never()).toggle(any(), eq(ON), any(), any(), anyBoolean());

        // If DEH is ON and unlocked at 22:00 EST -> turns OFF via quiet-hours
        dehOff.setState(ON, LocalDateTime.of(2026, 12, 4, 2, 0));
        applianceService.powerControl("DEH", LocalDateTime.of(2026, 12, 4, 3, 0));
        verify(applianceFacade).toggle(eq(dehOff), eq(OFF), any(), eq("quiet-hours"), eq(true));
    }

    @Test
    void deh_outsideQuietHours09To22_turnsOnNormally() {
        Appliance deh = new Appliance();
        deh.setCode("DEH");
        deh.setState(OFF, LocalDateTime.of(2026, 12, 4, 13, 0));
        deh.setSetting(10.0);
        deh.setHysteresisOn(0.5);
        deh.setHysteresisOff(0.5);
        deh.setReferenceSensors(List.of("LIVING-ROOM"));
        deh.setMeasurementType("ah");
        deh.setAveragePeriodMinutes(1);
        deh.setMetricType("humidity");

        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("ah"))).thenReturn(Optional.of(14.0));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("rh"))).thenReturn(Optional.of(68.0));

        // 09:00 EST = 14:00 UTC -> allowed to turn ON
        applianceService.powerControl("DEH", LocalDateTime.of(2026, 12, 4, 14, 0));
        verify(applianceFacade).toggle(eq(deh), eq(ON), any(), eq("pwr-control"), eq(true));
    }

    @Test
    void acAndDeh_doNotTurnOnWhileBalconyDoorIsOpen() {
        Appliance ac = acOff();
        mockAcAvg(ac, 26.5); // above 25.5 ON threshold
        when(balconyDoorClimateService.isDoorOpen()).thenReturn(true);

        applianceService.powerControl("AC", LocalDateTime.of(2026, 12, 4, 15, 0));
        verify(applianceFacade, never()).toggle(eq(ac), eq(ON), any(), any(), anyBoolean());

        // Same for DEH during daytime
        Appliance deh = new Appliance();
        deh.setCode("DEH");
        deh.setState(OFF, LocalDateTime.of(2026, 12, 4, 14, 0));
        deh.setSetting(10.0);
        deh.setHysteresisOn(0.5);
        deh.setHysteresisOff(0.5);
        deh.setReferenceSensors(List.of("LIVING-ROOM"));
        deh.setMeasurementType("ah");
        deh.setAveragePeriodMinutes(1);
        deh.setMetricType("humidity");
        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("ah"))).thenReturn(Optional.of(14.0));
        when(indicationRepositoryV3.findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
                anyList(), any(), eq("rh"))).thenReturn(Optional.of(68.0));

        applianceService.powerControl("DEH", LocalDateTime.of(2026, 12, 4, 15, 0));
        verify(applianceFacade, never()).toggle(eq(deh), eq(ON), any(), any(), anyBoolean());

        // Once door closes, AC turns ON normally
        when(balconyDoorClimateService.isDoorOpen()).thenReturn(false);
        applianceService.powerControl("AC", LocalDateTime.of(2026, 12, 4, 15, 1));
        verify(applianceFacade).toggle(eq(ac), eq(ON), any(), eq("pwr-control"), eq(true));
    }

    @Test
    void ac_predictivePreOff_starts82SecondsEarlyThenCompletesToggleOff() {
        Appliance ac = acOn(); // setting 25.0, hystOff 1.0 -> offThreshold 24.0
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 10, 20, 12, 0);
        mockAcAvg(ac, 24.05);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "temp", 120, t0))
                .thenReturn(Optional.of(-0.12)); // 82s drop = 0.082 -> projected 23.968 < 24.0

        applianceService.powerControl("AC", t0);

        verify(applianceFacade).initiateAcPreOff(ac, t0, "pwr-control");
        verify(applianceFacade, never()).toggle(eq(ac), eq(OFF), any(), any(), anyBoolean());
        verify(applianceFacade).sendState(ac);

        // Mid-pre-off (40s later): still waiting, do not cancel or toggle OFF yet
        LocalDateTime tMid = t0.plusSeconds(40);
        mockAcAvg(ac, 24.02);
        when(applianceFacade.isAcPreOffActiveFor("pwr-control")).thenReturn(true);
        when(applianceFacade.isAcPreOffElapsed(tMid)).thenReturn(false);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "temp", 120, tMid))
                .thenReturn(Optional.of(-0.10));

        applianceService.powerControl("AC", tMid);

        verify(applianceFacade, never()).cancelAcPreOff(ac);
        verify(applianceFacade, never()).toggle(eq(ac), eq(OFF), any(), any(), anyBoolean());

        // 82s elapsed -> flip AC state to OFF
        LocalDateTime tDone = t0.plusSeconds(82);
        mockAcAvg(ac, 24.00);
        when(applianceFacade.isAcPreOffElapsed(tDone)).thenReturn(true);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "temp", 120, tDone))
                .thenReturn(Optional.of(-0.08));

        applianceService.powerControl("AC", tDone);

        verify(applianceFacade).toggle(ac, OFF, tDone, "pwr-control", true);
    }

    @Test
    void ac_predictivePreOff_cancelsWhenSetpointLoweredOrAcLocked() {
        Appliance ac = acOn(); // setting 25.0, hystOff 1.0 -> offThreshold 24.0
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 10, 20, 12, 30);
        ac.setSetting(24.5); // lowered -> offThreshold 23.5
        mockAcAvg(ac, 24.05);
        when(applianceFacade.isAcPreOffActiveFor("pwr-control")).thenReturn(true);
        when(applianceFacade.isAcPreOffElapsed(t0)).thenReturn(false);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "temp", 120, t0))
                .thenReturn(Optional.of(-0.12)); // projected 23.968 >= 23.5 + 0.05

        applianceService.powerControl("AC", t0);

        verify(applianceFacade).cancelAcPreOff(ac);
        verify(applianceFacade, never()).toggle(eq(ac), eq(OFF), any(), any(), anyBoolean());

        // Locking AC while pre-off is active also cancels pre-off
        reset(applianceFacade);
        ac.setLocked(true);
        ac.setLockedUntilUtc(LocalDateTime.of(9999, 12, 31, 23, 59));
        when(applianceFacade.isAcPreOffActiveFor("pwr-control")).thenReturn(true);

        applianceService.powerControl("AC", t0.plusSeconds(10));

        verify(applianceFacade).cancelAcPreOff(ac);
        verify(applianceFacade).sendState(ac);
        verify(applianceFacade, never()).toggle(eq(ac), any(), any(), any(), anyBoolean());
    }

    @Test
    void ac_alreadyBelowOffThresholdWithoutPreOff_turnsOffImmediately() {
        Appliance ac = acOn(); // offThreshold 24.0
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 10, 20, 13, 0);
        mockAcAvg(ac, 23.90);
        when(applianceFacade.isAcPreOffActiveFor("pwr-control")).thenReturn(false);

        applianceService.powerControl("AC", t0);

        verify(applianceFacade).toggle(ac, OFF, t0, "pwr-control", true);
        verify(applianceFacade, never()).initiateAcPreOff(any(), any(), any());
    }
}
