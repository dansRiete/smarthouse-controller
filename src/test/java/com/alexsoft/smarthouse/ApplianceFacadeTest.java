package com.alexsoft.smarthouse;

import com.alexsoft.smarthouse.appliance.AcConsumptionService;
import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.internal.ApplianceGroup;
import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.appliance.ApplianceState;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
import com.alexsoft.smarthouse.appliance.ApplianceFacade;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import com.alexsoft.smarthouse.core.util.DateUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static com.alexsoft.smarthouse.appliance.ApplianceService.MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ApplianceFacadeTest {

    @Mock ApplianceRepository applianceRepository;
    @Mock MessageSenderService messageSenderService;
    @Mock IndicationRepositoryV3 indicationRepositoryV3;
    @Mock EventRepository eventRepository;
    @Mock IndicationServiceV3 indicationServiceV3;
    @Mock AcConsumptionService acConsumptionService;

    @InjectMocks ApplianceFacade facade;

    private static final LocalDateTime UTC = LocalDateTime.of(2026, 4, 7, 11, 22, 0);

    private Appliance ambientGroupLight(ApplianceState initialState) {
        ApplianceGroup group = new ApplianceGroup();
        group.setId(1);
        Appliance a = new Appliance();
        a.setCode("LED_OVER_BED");
        a.setApplianceGroup(group);
        a.setState(initialState, UTC.minusHours(1));
        a.setMetricType("illuminance");
        return a;
    }

    private Appliance nonGroupAppliance(ApplianceState initialState) {
        Appliance a = new Appliance();
        a.setCode("DEH");
        a.setState(initialState, UTC.minusHours(1));
        return a;
    }



    // Rule 5: non-group appliance switched OFF with minimumOffCycleMinutes → lock for that duration
    @Test
    void rule5_nonGroupSwitchedOff_locksForMinimumOffCycle() {
        Appliance appliance = nonGroupAppliance(ON);
        appliance.setMinimumOffCycleMinutes(10);

        facade.toggle(appliance, OFF, UTC, "http-controller", false);

        assertThat(appliance.getState(), is(OFF));
        assertThat(appliance.isLocked(), is(true));
        assertThat(appliance.getLockedUntilUtc(), is(UTC.plusMinutes(10)));
        verify(eventRepository).save(argThat(e -> "locked-until".equals(e.getType())
                && Integer.valueOf(5).equals(e.getData().get("rule"))));
    }

    // Rule 6: non-group appliance switched ON with minimumOnCycleMinutes → lock for that duration
    @Test
    void rule6_nonGroupSwitchedOn_locksForMinimumOnCycle() {
        Appliance appliance = nonGroupAppliance(OFF);
        appliance.setMinimumOnCycleMinutes(30);

        facade.toggle(appliance, ON, UTC, "http-controller", false);

        assertThat(appliance.getState(), is(ON));
        assertThat(appliance.isLocked(), is(true));
        assertThat(appliance.getLockedUntilUtc(), is(UTC.plusMinutes(30)));
        verify(eventRepository).save(argThat(e -> "locked-until".equals(e.getType())
                && Integer.valueOf(6).equals(e.getData().get("rule"))));
    }

    // HTTP toggle ignores existing lock — lock is only for pwr-control
    @Test
    void httpToggle_ignoresExistingLock() {
        Appliance light = ambientGroupLight(ON);
        light.setLocked(true);
        light.setLockedUntilUtc(LocalDateTime.of(2026, 4, 8, 10, 55));

        try (MockedStatic<DateUtils> dateUtils = mockStatic(DateUtils.class, CALLS_REAL_METHODS)) {
            dateUtils.when(DateUtils::isDark).thenReturn(true);
            dateUtils.when(DateUtils::wakeUpTime).thenReturn(LocalDateTime.of(2026, 4, 8, 10, 55));

            facade.toggle(light, OFF, UTC, "http-controller", false);
        }

        assertThat(light.getState(), is(OFF));
    }

    // Zigbee toggle ignores existing lock — lock is only for pwr-control
    @Test
    void zigbeeToggle_ignoresExistingLock() {
        Appliance light = ambientGroupLight(ON);
        light.setLocked(true);
        light.setLockedUntilUtc(LocalDateTime.of(2026, 4, 8, 10, 55));

        try (MockedStatic<DateUtils> dateUtils = mockStatic(DateUtils.class, CALLS_REAL_METHODS)) {
            dateUtils.when(DateUtils::isDark).thenReturn(true);
            dateUtils.when(DateUtils::wakeUpTime).thenReturn(LocalDateTime.of(2026, 4, 8, 10, 55));

            facade.toggle(light, OFF, UTC, "zigbee2mqtt/mb-led-over-bed", false);
        }

        assertThat(light.getState(), is(OFF));
    }



    // No lock set when state doesn't change
    @Test
    void noLock_whenStateUnchanged() {
        Appliance appliance = nonGroupAppliance(OFF);
        appliance.setMinimumOffCycleMinutes(10);

        facade.toggle(appliance, OFF, UTC, "pwr-control", false);

        assertThat(appliance.getState(), is(OFF));
        assertThat(appliance.isLocked(), is(false));
        verify(eventRepository, never()).save(argThat(e -> "locked-until".equals(e.getType())));
    }

    @Test
    void sendState_savesStateIndicationForAcAndFanWithCodeAsLocationId() {
        Appliance ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON, UTC);

        Appliance fan = new Appliance();
        fan.setCode("FAN");
        fan.setState(OFF, UTC);

        facade.sendState(ac);
        facade.sendState(fan);

        verify(indicationServiceV3).save(argThat(ind ->
                "AC".equals(ind.getLocationId())
                        && "state".equals(ind.getMeasurementType())
                        && Double.valueOf(1.0).equals(ind.getValue())));
        verify(indicationServiceV3).save(argThat(ind ->
                "FAN".equals(ind.getLocationId())
                        && "state".equals(ind.getMeasurementType())
                        && Double.valueOf(0.0).equals(ind.getValue())));
    }

    @Test
    void toggle_withSendMqttTrue_savesStateIndicationOnceForFan() {
        Appliance fan = new Appliance();
        fan.setCode("FAN");
        fan.setState(OFF, UTC.minusHours(1));

        facade.toggle(fan, ON, UTC, "http-controller", true);

        verify(indicationServiceV3, times(1)).save(argThat(ind ->
                "FAN".equals(ind.getLocationId())
                        && "state".equals(ind.getMeasurementType())
                        && Double.valueOf(1.0).equals(ind.getValue())));
    }

    @Test
    void initiateAcPreOff_sendsMqttOffWhileKeepingStateOn_andSendStateReinforcesOff() {
        Appliance ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON, UTC.minusMinutes(10));

        facade.initiateAcPreOff(ac, UTC, "pwr-control");

        assertThat(ac.getState(), is(ON));
        assertThat(facade.isAcPreOffActive(), is(true));
        assertThat(facade.isAcPreOffActiveFor("pwr-control"), is(true));
        assertThat(facade.isAcPreOffActiveFor("balcony-door-recovery"), is(false));
        assertThat(facade.isAcPreOffElapsed(UTC.plusSeconds(81)), is(false));
        assertThat(facade.isAcPreOffElapsed(UTC.plusSeconds(82)), is(true));

        facade.sendState(ac);

        verify(messageSenderService, times(2))
                .sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, "{\"device\":\"AC\",\"state\":\"off\"}");
        verify(indicationServiceV3).save(argThat(ind ->
                "AC".equals(ind.getLocationId())
                        && "state".equals(ind.getMeasurementType())
                        && Double.valueOf(1.0).equals(ind.getValue())));
    }

    @Test
    void cancelAcPreOff_clearsStateAndRestoresMqttOn() {
        Appliance ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON, UTC.minusMinutes(10));

        facade.initiateAcPreOff(ac, UTC, "pwr-control");
        facade.cancelAcPreOff(ac);

        assertThat(facade.isAcPreOffActive(), is(false));
        assertThat(facade.isAcPreOffActiveFor("pwr-control"), is(false));
        verify(messageSenderService)
                .sendMessage(MQTT_SMARTHOUSE_POWER_CONTROL_TOPIC, "{\"device\":\"AC\",\"state\":\"on\"}");
    }

    @Test
    void toggleAcOff_afterPreOff_clearsPreOffAndSetsExactCompressorTailEnd() {
        Appliance ac = new Appliance();
        ac.setCode("AC");
        ac.setState(ON, UTC.minusMinutes(10));

        facade.initiateAcPreOff(ac, UTC, "pwr-control");
        LocalDateTime offUtc = UTC.plusSeconds(82);
        facade.toggle(ac, OFF, offUtc, "pwr-control", true);

        assertThat(ac.getState(), is(OFF));
        assertThat(facade.isAcPreOffActive(), is(false));
        verify(acConsumptionService).accrueBeforeStateChange(offUtc, ac, null);
        verify(acConsumptionService).setAcCompressorTailEndUtc(UTC.plusSeconds(82));
        verify(acConsumptionService).recordAfterStateChange(offUtc, ac, null);
    }
}
