package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.alexsoft.smarthouse.appliance.ApplianceState.OFF;
import static com.alexsoft.smarthouse.appliance.ApplianceState.ON;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AcConsumptionServiceTest {

    @Mock
    private ApplianceRepository applianceRepository;
    @Mock
    private IndicationServiceV3 indicationServiceV3;
    @Mock
    private GlobalSettingRepository globalSettingRepository;

    private AcConsumptionService service;

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 7, 1, 0, 0);

    @BeforeEach
    void setUp() {
        service = new AcConsumptionService(
                applianceRepository,
                indicationServiceV3,
                globalSettingRepository
        );
        lenient().when(globalSettingRepository.findById(AcConsumptionService.FPL_RATE_SETTING_KEY))
                .thenReturn(Optional.of(GlobalSetting.builder()
                        .key(AcConsumptionService.FPL_RATE_SETTING_KEY)
                        .value("0.1433")
                        .build()));
    }

    private Appliance appliance(String code, ApplianceState state, Double kw, LocalDateTime switchedAt) {
        Appliance a = new Appliance();
        a.setCode(code);
        a.setConsumptionKwh(kw);
        a.setState(state, switchedAt);
        return a;
    }

    @SuppressWarnings("unchecked")
    private Map<String, IndicationV3> captureLastSaved() {
        ArgumentCaptor<Iterable<IndicationV3>> captor = ArgumentCaptor.forClass(Iterable.class);
        verify(indicationServiceV3).saveAll(captor.capture());
        List<IndicationV3> list = (List<IndicationV3>) captor.getValue();
        return list.stream().collect(Collectors.toMap(IndicationV3::getMeasurementType, i -> i));
    }

    @Test
    void coolingCycleCompressorTailAndIdleRecordExactPerIntervalDeltas() {
        Appliance ac = appliance("AC", ON, 1.55, T0.minusMinutes(5));
        Appliance fan = appliance("FAN", OFF, 0.20, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        // First tick initializes baseline at T0 (delta = 0)
        service.recordTick(T0);
        Map<String, IndicationV3> baseline = captureLastSaved();
        assertThat(baseline.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(baseline.get("power").getUnit(), is("W"));
        assertThat(baseline.get("energy").getValue(), closeTo(0.0, 1e-6));
        assertThat(baseline.get("energy").getUnit(), is("kWh"));
        assertThat(baseline.get("money").getValue(), closeTo(0.0, 1e-6));
        assertThat(baseline.get("money").getUnit(), is("usd"));
        reset(indicationServiceV3);

        // AC switches OFF at T0 + 60s -> delta covers exact 60s of cooling
        LocalDateTime switchOffUtc = T0.plusSeconds(60);
        service.accrueBeforeStateChange(switchOffUtc, ac, null);
        ac.setState(OFF, switchOffUtc);
        service.recordAfterStateChange(switchOffUtc, ac, null);

        Map<String, IndicationV3> atSwitchOff = captureLastSaved();
        double expectedDelta1 = 1.55 * (60.0 / 3600.0);
        assertThat(atSwitchOff.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(atSwitchOff.get("energy").getValue(), closeTo(expectedDelta1, 1e-5));
        assertThat(atSwitchOff.get("money").getValue(), closeTo(expectedDelta1 * 0.1433, 1e-5));
        reset(indicationServiceV3);

        // Next tick at T0 + 180s (120s after switchOff: 82s compressor tail + 38s idle)
        service.recordTick(T0.plusSeconds(180));
        Map<String, IndicationV3> afterTail = captureLastSaved();
        double expectedDelta2 = 1.55 * (82.0 / 3600.0);
        assertThat(afterTail.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(afterTail.get("energy").getValue(), closeTo(expectedDelta2, 1e-5));
        assertThat(afterTail.get("money").getValue(), closeTo(expectedDelta2 * 0.1433, 1e-5));
        reset(indicationServiceV3);

        // Next idle tick at T0 + 240s records 0 power, 0 kWh, 0 usd
        service.recordTick(T0.plusSeconds(240));
        Map<String, IndicationV3> idle = captureLastSaved();
        assertThat(idle.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(idle.get("energy").getValue(), closeTo(0.0, 1e-6));
        assertThat(idle.get("money").getValue(), closeTo(0.0, 1e-6));
    }

    @Test
    void fanOnlyRunUsesFanPowerRatingWhenAcIsIdle() {
        Appliance ac = appliance("AC", OFF, 1.55, T0.minusHours(1));
        Appliance fan = appliance("FAN", ON, 0.20, T0.minusMinutes(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.recordTick(T0);
        reset(indicationServiceV3);

        service.recordTick(T0.plusMinutes(5));
        Map<String, IndicationV3> saved = captureLastSaved();
        double expectedKwh = 0.20 * (5.0 / 60.0);
        assertThat(saved.get("power").getValue(), closeTo(200.0, 0.01));
        assertThat(saved.get("energy").getValue(), closeTo(expectedKwh, 1e-5));
        assertThat(saved.get("money").getValue(), closeTo(expectedKwh * 0.1433, 1e-5));
    }

    @Test
    void appliesCustomRateAndCustomPowerRating() {
        when(globalSettingRepository.findById(AcConsumptionService.FPL_RATE_SETTING_KEY))
                .thenReturn(Optional.of(GlobalSetting.builder()
                        .key(AcConsumptionService.FPL_RATE_SETTING_KEY)
                        .value("0.1665")
                        .build()));

        Appliance ac = appliance("AC", ON, 1.80, T0.minusMinutes(1));
        Appliance fan = appliance("FAN", OFF, 0.20, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.recordTick(T0);
        reset(indicationServiceV3);

        service.recordTick(T0.plusMinutes(10));
        Map<String, IndicationV3> saved = captureLastSaved();
        double deltaKwh = 1.80 * (10.0 / 60.0); // 0.30 kWh
        assertThat(saved.get("power").getValue(), closeTo(1800.0, 0.01));
        assertThat(saved.get("energy").getValue(), closeTo(deltaKwh, 1e-5));
        assertThat(saved.get("money").getValue(), closeTo(deltaKwh * 0.1665, 1e-5));
    }

    @Test
    void fallsBackToDefaultsWhenConsumptionKwhAndGlobalSettingMissing() {
        when(globalSettingRepository.findById(AcConsumptionService.FPL_RATE_SETTING_KEY))
                .thenReturn(Optional.empty());
        Appliance ac = appliance("AC", ON, null, T0.minusMinutes(1));
        Appliance fan = appliance("FAN", OFF, null, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.recordTick(T0);
        reset(indicationServiceV3);

        service.recordTick(T0.plusSeconds(60));
        Map<String, IndicationV3> saved = captureLastSaved();
        double deltaKwh = AcConsumptionService.DEFAULT_AC_POWER_KW * (60.0 / 3600.0);
        assertThat(saved.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(saved.get("energy").getValue(), closeTo(deltaKwh, 1e-5));
        assertThat(saved.get("money").getValue(), closeTo(deltaKwh * AcConsumptionService.DEFAULT_FPL_RATE_USD_PER_KWH, 1e-5));
    }

    @Test
    void preOffSwitchOff_usesOverriddenTailEndWithoutDoubleCounting82SecondTail() {
        Appliance ac = appliance("AC", ON, 1.55, T0.minusMinutes(5));
        Appliance fan = appliance("FAN", OFF, 0.20, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.recordTick(T0);
        reset(indicationServiceV3);

        // Pre-off started at T0 + 60s; AC flips OFF at T0 + 142s (full 82s already ran while ON)
        LocalDateTime preOffStart = T0.plusSeconds(60);
        LocalDateTime switchOffUtc = preOffStart.plusSeconds(82);
        service.accrueBeforeStateChange(switchOffUtc, ac, null);
        ac.setState(OFF, switchOffUtc);
        service.setAcCompressorTailEndUtc(preOffStart.plusSeconds(82));
        service.recordAfterStateChange(switchOffUtc, ac, null);

        Map<String, IndicationV3> atSwitchOff = captureLastSaved();
        double expectedRunKwh = 1.55 * (142.0 / 3600.0);
        assertThat(atSwitchOff.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(atSwitchOff.get("energy").getValue(), closeTo(expectedRunKwh, 1e-5));
        reset(indicationServiceV3);

        // Next tick 98s later: zero extra compressor tail energy
        service.recordTick(switchOffUtc.plusSeconds(98));
        Map<String, IndicationV3> afterOff = captureLastSaved();
        assertThat(afterOff.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(afterOff.get("energy").getValue(), closeTo(0.0, 1e-6));
        assertThat(afterOff.get("money").getValue(), closeTo(0.0, 1e-6));
    }

    @Test
    void midPreOffManualSwitchOff_countsOnlyRemainingCompressorTailSeconds() {
        Appliance ac = appliance("AC", ON, 1.55, T0.minusMinutes(5));
        Appliance fan = appliance("FAN", OFF, 0.20, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        service.recordTick(T0);
        reset(indicationServiceV3);

        // Pre-off started at T0 + 60s (tail ends T0 + 142s), manual OFF at T0 + 100s (42s left)
        LocalDateTime preOffStart = T0.plusSeconds(60);
        LocalDateTime manualOffUtc = T0.plusSeconds(100);
        service.accrueBeforeStateChange(manualOffUtc, ac, null);
        ac.setState(OFF, manualOffUtc);
        service.setAcCompressorTailEndUtc(preOffStart.plusSeconds(82));
        service.recordAfterStateChange(manualOffUtc, ac, null);

        Map<String, IndicationV3> atManualOff = captureLastSaved();
        double expectedRunKwh = 1.55 * (100.0 / 3600.0);
        assertThat(atManualOff.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(atManualOff.get("energy").getValue(), closeTo(expectedRunKwh, 1e-5));
        reset(indicationServiceV3);

        // Next tick at T0 + 200s -> counts only remaining 42s of compressor tail
        service.recordTick(T0.plusSeconds(200));
        Map<String, IndicationV3> afterTail = captureLastSaved();
        double expectedRemainingTailKwh = 1.55 * (42.0 / 3600.0);
        assertThat(afterTail.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(afterTail.get("energy").getValue(), closeTo(expectedRemainingTailKwh, 1e-5));
    }
}
