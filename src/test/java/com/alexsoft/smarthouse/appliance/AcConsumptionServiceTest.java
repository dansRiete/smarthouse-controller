package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.ApplianceRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationRepositoryV3;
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
    private IndicationRepositoryV3 indicationRepositoryV3;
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
                indicationRepositoryV3,
                indicationServiceV3,
                globalSettingRepository
        );
        lenient().when(indicationRepositoryV3.findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc("AC", "energy"))
                .thenReturn(Optional.empty());
        lenient().when(indicationRepositoryV3.findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc("AC", "money"))
                .thenReturn(Optional.empty());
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
    void coolingCycleAndCompressorOffDelayTailAccrueExactKwhAndUsd() {
        Appliance ac = appliance("AC", ON, 1.55, T0.minusMinutes(5));
        Appliance fan = appliance("FAN", OFF, 0.20, T0.minusHours(1));
        when(applianceRepository.findByIdForRead("AC")).thenReturn(Optional.of(ac));
        when(applianceRepository.findByIdForRead("FAN")).thenReturn(Optional.of(fan));

        // First tick initializes baseline at T0 (no bogus elapsed runtime)
        service.recordTick(T0);
        Map<String, IndicationV3> baseline = captureLastSaved();
        assertThat(baseline.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(baseline.get("power").getUnit(), is("W"));
        assertThat(baseline.get("energy").getValue(), closeTo(0.0, 1e-6));
        assertThat(baseline.get("energy").getUnit(), is("kWh"));
        assertThat(baseline.get("money").getValue(), closeTo(0.0, 1e-6));
        assertThat(baseline.get("money").getUnit(), is("usd"));
        reset(indicationServiceV3);

        // AC switches OFF at T0 + 60s
        LocalDateTime switchOffUtc = T0.plusSeconds(60);
        service.accrueBeforeStateChange(switchOffUtc, ac, null);
        ac.setState(OFF, switchOffUtc);
        service.recordAfterStateChange(switchOffUtc, ac, null);

        Map<String, IndicationV3> atSwitchOff = captureLastSaved();
        double expectedKwh1 = 1.55 * (60.0 / 3600.0);
        // Right at switchOff, 82s compressor off-delay is active so power is still 1550W
        assertThat(atSwitchOff.get("power").getValue(), closeTo(1550.0, 0.01));
        assertThat(atSwitchOff.get("energy").getValue(), closeTo(expectedKwh1, 1e-5));
        assertThat(atSwitchOff.get("money").getValue(), closeTo(expectedKwh1 * 0.1433, 1e-5));
        reset(indicationServiceV3);

        // Next tick at T0 + 180s (120s after switchOff: 82s compressor tail + 38s idle)
        service.recordTick(T0.plusSeconds(180));
        Map<String, IndicationV3> afterTail = captureLastSaved();
        double expectedTotalKwh = 1.55 * (142.0 / 3600.0);
        assertThat(afterTail.get("power").getValue(), closeTo(0.0, 0.01));
        assertThat(afterTail.get("energy").getValue(), closeTo(expectedTotalKwh, 1e-5));
        assertThat(afterTail.get("money").getValue(), closeTo(expectedTotalKwh * 0.1433, 1e-5));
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
    void resumesCumulativeCountersFromDatabaseOnStartupAndAppliesCustomRate() {
        when(indicationRepositoryV3.findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc("AC", "energy"))
                .thenReturn(Optional.of(IndicationV3.builder().value(12.5).build()));
        when(indicationRepositoryV3.findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc("AC", "money"))
                .thenReturn(Optional.of(IndicationV3.builder().value(1.79125).build()));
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
        assertThat(saved.get("energy").getValue(), closeTo(12.5 + deltaKwh, 1e-5));
        assertThat(saved.get("money").getValue(), closeTo(1.79125 + deltaKwh * 0.1665, 1e-5));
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
}
