package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.mqtt.MqttMessageReceivedEvent;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BalconyDoorClimateServiceTest {

    @Mock ApplianceRepository applianceRepository;
    @Mock ApplianceFacade applianceFacade;
    @Mock IndicationServiceV3 indicationServiceV3;
    @Mock EventRepository eventRepository;
    @Mock GlobalSettingRepository globalSettingRepository;
    @Mock AcControlModeService acControlModeService;

    @InjectMocks BalconyDoorClimateService service;

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 3, 21, 0, 0);

    private Appliance ac;
    private Appliance deh;

    @BeforeEach
    void setUp() {
        ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON);
        ac.setSetting(24.0);
        ac.setActual(24.2);
        ac.setHysteresisOn(0.5);
        ac.setHysteresisOff(0.5);
        ac.setLocked(false);

        deh = new Appliance();
        deh.setCode("DEH");
        deh.setState(ON);
        deh.setSetting(10.0);
        deh.setActual(11.2);
        deh.setHysteresisOn(0.5);
        deh.setHysteresisOff(0.5);
        deh.setMinimumOffCycleMinutes(10);
        deh.setLocked(false);

        when(applianceRepository.findById("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findById("DEH")).thenReturn(Optional.of(deh));
        when(applianceRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        doAnswer(inv -> {
            Appliance app = inv.getArgument(0);
            ApplianceState next = inv.getArgument(1);
            LocalDateTime ts = inv.getArgument(2);
            app.setState(next, ts);
            return null;
        }).when(applianceFacade).toggle(any(), any(), any(), anyString(), anyBoolean());
    }

    @Test
    void briefDoorOpenUnderOneMinute_doesNotTouchAcOrDeh() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(55));
        assertThat(service.getStatus(T0.plusSeconds(55)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_GRACE));
        verify(applianceFacade, never()).toggle(any(), any(), any(), anyString(), anyBoolean());

        service.onDoorContactChanged(false, T0.plusSeconds(58));
        service.evaluate(T0.plusSeconds(65));
        assertThat(service.getStatus(T0.plusSeconds(65)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void doorOpenOverOneMinute_pausesAcAndDeh_thenRecoversHumidityWithAcUntilDehTarget() {
        // Open and exceed 60s grace
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));

        assertThat(service.getStatus(T0.plusSeconds(60)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_PAUSED));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(true));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));

        // Close door at T0 + 180s (AH still high at 11.2 > 10.0)
        service.onDoorContactChanged(false, T0.plusSeconds(180));
        // Still inside 10s close debounce
        service.evaluate(T0.plusSeconds(185));
        assertThat(service.getStatus(T0.plusSeconds(185)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_PAUSED));

        // After 10s close debounce -> AC turns ON (locked), DEH stays OFF (locked)
        service.evaluate(T0.plusSeconds(190));
        assertThat(service.getStatus(T0.plusSeconds(190)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(service.getStatus(T0.plusSeconds(190)).recoveryStartAh(), is(11.2));
        assertThat(service.getStatus(T0.plusSeconds(190)).recoveryTargetAh(), is(10.0));
        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(true));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));

        // Humidity drops to 10.2 (still > 10.0), temp drops below AC normal off threshold (23.3 < 23.5) -> AC stays ON!
        deh.setActual(10.2);
        ac.setActual(23.3);
        service.evaluate(T0.plusMinutes(12));
        assertThat(service.getStatus(T0.plusMinutes(12)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(service.getStatus(T0.plusMinutes(12)).recoveryStartAh(), is(11.2));
        assertThat(ac.getState(), is(ON));
        assertThat(deh.isLocked(), is(true));

        // Humidity reaches 10.0 (DEH target setting, not 9.5 off threshold) -> recovery completes!
        deh.setActual(10.0);
        service.evaluate(T0.plusMinutes(15));
        assertThat(service.getStatus(T0.plusMinutes(15)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(service.getStatus(T0.plusMinutes(15)).recoveryStartAh(), is(nullValue()));
        assertThat(ac.isLocked(), is(false));
        assertThat(ac.getState(), is(OFF));
        assertThat(deh.isLocked(), is(false));
        assertThat(deh.getLockedUntilUtc(), is(nullValue()));
    }

    @Test
    void doorClosedWhenHumidityAlreadyBelowTarget_skipsAcRecoveryAndResumes() {
        deh.setActual(9.2);
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        assertThat(service.getStatus(T0.plusSeconds(60)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_PAUSED));

        service.onDoorContactChanged(false, T0.plusMinutes(15));
        service.evaluate(T0.plusMinutes(15).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(15).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void recoveryContinuesBelowNormalTempUntilHumidityReached() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(5).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));

        // Temp drops well below AC.setting (21.5°C vs 24.0°C) while AH is still 10.4 -> AC keeps dehumidifying
        ac.setActual(21.5);
        deh.setActual(10.4);
        service.evaluate(T0.plusMinutes(20));
        assertThat(service.getStatus(T0.plusMinutes(20)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
        assertThat(deh.isLocked(), is(true));

        // Once AH reaches 10.0 -> finishes and turns AC off
        deh.setActual(10.0);
        service.evaluate(T0.plusMinutes(25));
        assertThat(service.getStatus(T0.plusMinutes(25)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void recoveryAbortsOnMaxDurationSafety() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(2));
        service.evaluate(T0.plusMinutes(2).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(2).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));

        // 60 minutes later, AH still > 9.5 and temp above floor
        ac.setActual(23.8);
        deh.setActual(10.1);
        service.evaluate(T0.plusMinutes(62).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(62).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void preservesIndefiniteManualOffLockOnAc() {
        ac.setState(OFF, T0.minusHours(1));
        ac.setLocked(true);
        ac.setLockedUntilUtc(null);

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(15));
        service.evaluate(T0.plusMinutes(15).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(15).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.isLocked(), is(true));
        assertThat(ac.getState(), is(OFF));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void timedLockOnAcAndMinOnLockOnDeh_stillRunsAcRecoveryAndKeepsDehLocked() {
        // Reproduces real scenario: AC had a timed lock expiring shortly, DEH had a 30m min-on lock
        ac.setState(ON, T0.minusMinutes(1));
        ac.setLocked(true);
        ac.setLockedUntilUtc(T0.plusMinutes(21));
        deh.setState(ON, T0.minusMinutes(5));
        deh.setLocked(true);
        deh.setLockedUntilUtc(T0.plusMinutes(25));

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        assertThat(ac.getState(), is(OFF));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));
        assertThat(deh.getLockedUntilUtc(), is(nullValue()));

        // Close door 1 min before old AC lock would expire, with AH=14.4 > 9.5
        deh.setActual(14.4);
        service.onDoorContactChanged(false, T0.plusMinutes(20));
        service.evaluate(T0.plusMinutes(20).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(20).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(true));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));

        // Humidity drops to 10.0 after old AC timed lock has passed -> both unlock cleanly
        deh.setActual(10.0);
        ac.setActual(23.0);
        service.evaluate(T0.plusMinutes(35));
        assertThat(service.getStatus(T0.plusMinutes(35)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void manualOverrideDuringRecoveryAbortsAndUnlocksDeh() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(12));
        service.evaluate(T0.plusMinutes(12).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(12).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));

        ac.setState(OFF, T0.plusMinutes(15));
        service.onManualOverride("AC", Map.of("state", "OFF"), T0.plusMinutes(15));

        assertThat(service.getStatus(T0.plusMinutes(15)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(service.getStatus(T0.plusMinutes(15)).recoveryStartAh(), is(nullValue()));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void mqttMessageParsesBalconyDoorContactBoolean() {
        service.handleMqttMessage(new MqttMessageReceivedEvent(this, "zigbee2mqtt/BALCONY_DOOR", "{\"contact\":false,\"battery\":100}"));
        assertThat(service.getStatus(LocalDateTime.now()).open(), is(true));
        assertThat(service.getStatus(LocalDateTime.now()).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_GRACE));

        service.handleMqttMessage(new MqttMessageReceivedEvent(this, "zigbee2mqtt/BALCONY_DOOR", "{\"contact\":true,\"battery\":100}"));
        assertThat(service.getStatus(LocalDateTime.now()).open(), is(false));
        assertThat(service.getStatus(LocalDateTime.now()).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
    }

    @Test
    void dehMinOffCycleIsPreservedWhenResumingEarly() {
        deh.setActual(9.0);
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60)); // DEH switched OFF at T0 + 1m (minOff = 10m -> T0 + 11m)

        service.onDoorContactChanged(false, T0.plusMinutes(2));
        service.evaluate(T0.plusMinutes(2).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(2).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(deh.isLocked(), is(true));
        assertThat(deh.getLockedUntilUtc(), is(T0.plusMinutes(11)));
    }

    @Test
    void persistedStateSurvivesRestartAndTriggersAcRecoveryOnClose() {
        AtomicReference<GlobalSetting> stored = new AtomicReference<>();
        when(globalSettingRepository.save(any())).thenAnswer(inv -> {
            GlobalSetting gs = inv.getArgument(0);
            stored.set(gs);
            return gs;
        });
        when(globalSettingRepository.findById(BalconyDoorClimateService.STATE_SETTING_KEY))
                .thenAnswer(inv -> Optional.ofNullable(stored.get()));

        // Instance 1 opens door and pauses AC + DEH
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(true));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));

        // Simulate pod restart: brand new instance restores persisted state
        BalconyDoorClimateService restarted = new BalconyDoorClimateService(
                applianceRepository, applianceFacade, indicationServiceV3, eventRepository, globalSettingRepository, null);
        restarted.loadPersistedState();

        assertThat(restarted.isDoorOpen(), is(true));
        assertThat(restarted.getStatus(T0.plusMinutes(5)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_PAUSED));

        // Close door after restart -> starts AC humidity recovery instead of stranding locks!
        deh.setActual(13.8);
        restarted.onDoorContactChanged(false, T0.plusMinutes(10));
        restarted.evaluate(T0.plusMinutes(10).plusSeconds(10));

        assertThat(restarted.getStatus(T0.plusMinutes(10).plusSeconds(10)).mode(),
                is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(true));
        assertThat(deh.getState(), is(OFF));
        assertThat(deh.isLocked(), is(true));
    }

    @Test
    void cancelRecovery_releasesDoorLocksAndTurnsAcOffWhenBelowOffThreshold() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        deh.setActual(13.8);
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(6)).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));

        // Indoor temp already below AC.setting - hystOff (24.0 - 0.5 = 23.5)
        // Past DEH 10m minimum off-cycle (switched off at T0+1m -> min-off ends T0+11m)
        ac.setActual(23.1);
        boolean cancelled = service.cancelRecovery(T0.plusMinutes(12));

        assertThat(cancelled, is(true));
        assertThat(service.getStatus(T0.plusMinutes(12)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
        assertThat(deh.getLockedUntilUtc(), is(nullValue()));
    }

    @Test
    void cancelRecovery_keepsAcOnWhenStillWarmRespectsDehMinOffAndReturnsFalseWhenNotRecovering() {
        assertThat(service.cancelRecovery(T0), is(false));

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        deh.setActual(13.8);
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));

        // Indoor temp still warm (above AC.setting - hystOff = 23.5); within DEH 10m min-off window
        ac.setActual(24.2);
        boolean cancelled = service.cancelRecovery(T0.plusMinutes(8));

        assertThat(cancelled, is(true));
        assertThat(service.getStatus(T0.plusMinutes(8)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(true));
        assertThat(deh.getLockedUntilUtc(), is(T0.plusMinutes(11)));
    }

    @Test
    void recovery_predictivePreOff_starts82SecondsEarlyThenCompletesAndTurnsAcOff() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(5).plusSeconds(10)).mode(),
                is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));

        // Temp already below AC off threshold (23.2 < 23.5); AH slightly above target (10.06 > 10.0)
        // with falling trend -0.15 / 120s -> projected 82s AH = 9.9575 <= 10.0
        LocalDateTime tPreOff = T0.plusMinutes(15);
        ac.setActual(23.2);
        deh.setActual(10.06);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "ah", 120, tPreOff))
                .thenReturn(Optional.of(-0.15));

        service.evaluate(tPreOff);

        verify(applianceFacade).initiateAcPreOff(ac, tPreOff, "balcony-door-recovery");
        assertThat(service.getStatus(tPreOff).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));

        // Mid-pre-off (40s later): stays in recovery with AC state ON
        LocalDateTime tMid = tPreOff.plusSeconds(40);
        when(applianceFacade.isAcPreOffActiveFor("balcony-door-recovery")).thenReturn(true);
        when(applianceFacade.isAcPreOffElapsed(tMid)).thenReturn(false);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "ah", 120, tMid))
                .thenReturn(Optional.of(-0.12));

        service.evaluate(tMid);

        assertThat(service.getStatus(tMid).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
        verify(applianceFacade, never()).cancelAcPreOff(ac);

        // 82s elapsed: exits recovery, unlocks DEH, and flips AC to OFF
        LocalDateTime tDone = tPreOff.plusSeconds(82);
        when(applianceFacade.isAcPreOffElapsed(tDone)).thenReturn(true);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "ah", 120, tDone))
                .thenReturn(Optional.of(-0.10));

        service.evaluate(tDone);

        assertThat(service.getStatus(tDone).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.isLocked(), is(false));
    }

    @Test
    void recovery_predictivePreOff_cancelsWhenDehTargetOrAcSetpointLowered() {
        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));

        LocalDateTime tCheck = T0.plusMinutes(15);
        ac.setActual(23.2);
        deh.setActual(10.06);
        deh.setSetting(9.5); // lowered target -> projected 9.9575 > 9.5 + 0.05
        when(applianceFacade.isAcPreOffActiveFor("balcony-door-recovery")).thenReturn(true);
        when(applianceFacade.isAcPreOffElapsed(tCheck)).thenReturn(false);
        when(indicationServiceV3.findTrendDelta("AVERAGE", "ah", 120, tCheck))
                .thenReturn(Optional.of(-0.15));

        service.evaluate(tCheck);

        verify(applianceFacade).cancelAcPreOff(ac);
        assertThat(service.getStatus(tCheck).mode(), is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
    }

    @Test
    void manualLockOnDehOrAc_ignoresOpenBalconyDoorWhileCycleLockStillPauses() {
        // DEH has a manual timed ON lock; AC has an automatic min-on cycle lock
        deh.setState(ON, T0.minusMinutes(5));
        deh.setLocked(true);
        deh.setLockedUntilUtc(T0.plusHours(2));
        deh.setLockSource(Appliance.LOCK_SOURCE_MANUAL);

        ac.setState(ON, T0.minusMinutes(2));
        ac.setLocked(true);
        ac.setLockedUntilUtc(T0.plusMinutes(15));
        ac.setLockSource(Appliance.LOCK_SOURCE_CYCLE);

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));

        // Manually locked DEH ignores the open door and stays ON with its manual lock intact
        assertThat(deh.getState(), is(ON));
        assertThat(deh.isLocked(), is(true));
        assertThat(deh.getLockSource(), is(Appliance.LOCK_SOURCE_MANUAL));
        assertThat(service.getStatus(T0.plusSeconds(60)).dehLockedByDoor(), is(false));

        // Cycle-locked AC is paused by the open door as normal
        assertThat(ac.getState(), is(OFF));
        assertThat(ac.getLockSource(), is(Appliance.LOCK_SOURCE_DOOR));
        assertThat(service.getStatus(T0.plusSeconds(60)).acLockedByDoor(), is(true));

        // Closing the door does not touch the manual lock on DEH
        deh.setActual(9.0);
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));
        assertThat(deh.getState(), is(ON));
        assertThat(deh.isLocked(), is(true));
        assertThat(deh.getLockSource(), is(Appliance.LOCK_SOURCE_MANUAL));
    }

    @Test
    void manualIndefiniteLockOnAcOn_ignoresOpenBalconyDoor() {
        ac.setState(ON, T0.minusMinutes(10));
        ac.setLocked(true);
        ac.setLockedUntilUtc(null);
        ac.setLockSource(Appliance.LOCK_SOURCE_MANUAL);

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));

        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(true));
        assertThat(service.getStatus(T0.plusSeconds(60)).acLockedByDoor(), is(false));
    }

    @Test
    void doorClosedWithHighHumidityInAcHumidityMode_skipsRecoveryAndResumesNormalClimate() {
        when(acControlModeService.isHumidityMode()).thenReturn(true);

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        assertThat(service.getStatus(T0.plusSeconds(60)).mode(), is(BalconyDoorClimateService.Mode.DOOR_OPEN_PAUSED));
        assertThat(ac.isLocked(), is(true));

        // High humidity above target when door closes
        deh.setActual(11.5);
        deh.setSetting(10.0);
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));

        assertThat(service.getStatus(T0.plusMinutes(5).plusSeconds(10)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.getLockSource(), is(Appliance.LOCK_SOURCE_CYCLE));
        verify(applianceFacade, never()).toggle(eq(ac), eq(ON), any(), eq("balcony-door-recovery"), anyBoolean());
    }

    @Test
    void switchingToAcHumidityModeDuringActiveRecovery_exitsRecoveryAndReleasesLocks() {
        when(acControlModeService.isHumidityMode()).thenReturn(false);

        service.onDoorContactChanged(true, T0);
        service.evaluate(T0.plusSeconds(60));
        deh.setActual(11.5);
        deh.setSetting(10.0);
        service.onDoorContactChanged(false, T0.plusMinutes(5));
        service.evaluate(T0.plusMinutes(5).plusSeconds(10));
        assertThat(service.getStatus(T0.plusMinutes(5).plusSeconds(10)).mode(),
                is(BalconyDoorClimateService.Mode.RECOVERING_HUMIDITY));
        assertThat(ac.getState(), is(ON));
        assertThat(ac.isLocked(), is(true));

        // User switches AC to AH mode while recovery is active
        when(acControlModeService.isHumidityMode()).thenReturn(true);
        service.evaluate(T0.plusMinutes(7));

        assertThat(service.getStatus(T0.plusMinutes(7)).mode(), is(BalconyDoorClimateService.Mode.NORMAL));
        assertThat(ac.isLocked(), is(false));
        assertThat(deh.getLockSource(), is(Appliance.LOCK_SOURCE_CYCLE));
        // AC stays ON for normal AH powerControl to manage
        assertThat(ac.getState(), is(ON));
    }
}
