package com.alexsoft.smarthouse.environment.internal;

import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.alexsoft.smarthouse.environment.IndicationV3;
import com.alexsoft.smarthouse.environment.MetarLocationsConfig;
import com.alexsoft.smarthouse.environment.model.avwx.metar.Dewpoint;
import com.alexsoft.smarthouse.environment.model.avwx.metar.DewpointDecimal;
import com.alexsoft.smarthouse.environment.model.avwx.metar.Metar;
import com.alexsoft.smarthouse.environment.model.avwx.metar.RemarksInfo;
import com.alexsoft.smarthouse.environment.model.avwx.metar.Temperature;
import com.alexsoft.smarthouse.environment.model.avwx.metar.TemperatureDecimal;
import com.alexsoft.smarthouse.environment.model.avwx.metar.Time;
import com.alexsoft.smarthouse.mqtt.MessageSenderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class MetarServiceDecimalParsingTest {

    @Mock MetarLocationsConfig metarLocationsConfig;
    @Mock IndicationServiceV3 indicationServiceV3;
    @Mock AirspaceActivityRepository airspaceActivityRepository;
    @Mock MessageSenderService messageSenderService;

    private MetarService metarService;

    @BeforeEach
    void setUp() {
        metarService = new MetarService(
                metarLocationsConfig,
                new RestTemplateBuilder(),
                indicationServiceV3,
                airspaceActivityRepository,
                messageSenderService,
                Runnable::run
        );
    }

    @Test
    void parseRmkTempGroup_handlesPositiveAndNegativeTenths() {
        Double[] kfll = MetarService.parseRmkTempGroup("RMK AO2 SLP189 T02610222 53006");
        assertThat(kfll[0], is(26.1));
        assertThat(kfll[1], is(22.2));

        Double[] khwo = MetarService.parseRmkTempGroup("METAR KHWO 090253Z AUTO 24/23 RMK AO2 SLP193 T02390228");
        assertThat(khwo[0], is(23.9));
        assertThat(khwo[1], is(22.8));

        Double[] neg = MetarService.parseRmkTempGroup("RMK AO2 T10151042");
        assertThat(neg[0], is(-1.5));
        assertThat(neg[1], is(-4.2));
    }

    @Test
    void resolvePreciseTempAndDewpoint_prefersRemarksInfoThenRawTGroupThenIntegers() {
        Metar withRemarksInfo = new Metar();
        RemarksInfo ri = new RemarksInfo();
        TemperatureDecimal td = new TemperatureDecimal();
        td.setValue(25.6);
        DewpointDecimal dd = new DewpointDecimal();
        dd.value = 22.2;
        ri.setTemperatureDecimal(td);
        ri.setDewpointDecimal(dd);
        withRemarksInfo.setRemarksInfo(ri);
        withRemarksInfo.setTemperature(Temperature.builder().value(26).build());
        withRemarksInfo.setDewpoint(Dewpoint.builder().value(22).build());

        Double[] res1 = MetarService.resolvePreciseTempAndDewpoint(withRemarksInfo);
        assertThat(res1[0], is(25.6));
        assertThat(res1[1], is(22.2));

        Metar withRawOnly = new Metar();
        withRawOnly.setRaw("METAR KHWO 090253Z AUTO 00000KT 10SM CLR 24/23 A3010 RMK AO2 SLP193 T02390228 53007");
        withRawOnly.setTemperature(Temperature.builder().value(24).build());
        withRawOnly.setDewpoint(Dewpoint.builder().value(23).build());

        Double[] res2 = MetarService.resolvePreciseTempAndDewpoint(withRawOnly);
        assertThat(res2[0], is(23.9));
        assertThat(res2[1], is(22.8));

        Metar speciIntegerOnly = new Metar();
        speciIntegerOnly.setRaw("SPECI KFLL 090318Z 14012KT 5SM -RA 25/23 A3008 RMK AO2");
        speciIntegerOnly.setTemperature(Temperature.builder().value(25).build());
        speciIntegerOnly.setDewpoint(Dewpoint.builder().value(23).build());

        Double[] res3 = MetarService.resolvePreciseTempAndDewpoint(speciIntegerOnly);
        assertThat(res3[0], is(25.0));
        assertThat(res3[1], is(23.0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void processMetarForLocation_savesDecimalMetricsAndSkipsDuplicateIssueTime() {
        ZonedDateTime issue1 = ZonedDateTime.now().minusMinutes(7);
        Metar m1 = new Metar();
        m1.setTime(Time.builder().issueDateTime(issue1).build());
        m1.setRaw("METAR KHWO 090253Z AUTO 24/23 RMK AO2 SLP193 T02390228");
        m1.setTemperature(Temperature.builder().value(24).build());
        m1.setDewpoint(Dewpoint.builder().value(23).build());

        metarService.processMetarForLocation("NORTH-PERRY", "KHWO", Optional.of("America/New_York"), m1);
        // Second poll with identical issueDateTime must be skipped
        metarService.processMetarForLocation("NORTH-PERRY", "KHWO", Optional.of("America/New_York"), m1);

        ArgumentCaptor<List<IndicationV3>> captor = ArgumentCaptor.forClass(List.class);
        verify(indicationServiceV3, times(1)).saveAll(captor.capture());

        Map<String, Double> saved = captor.getValue().stream()
                .collect(Collectors.toMap(IndicationV3::getMeasurementType, IndicationV3::getValue));
        assertThat(saved.get("temp"), is(23.9));
        assertThat(saved.get("rh"), closeTo(93.6, 0.05));
        assertThat(saved.get("ah"), closeTo(20.26, 0.02));

        // New issueDateTime saves again
        Metar m2 = new Metar();
        m2.setTime(Time.builder().issueDateTime(issue1.plusMinutes(20)).build());
        m2.setRaw("SPECI KHWO 090313Z AUTO 24/22 RMK AO2");
        m2.setTemperature(Temperature.builder().value(24).build());
        m2.setDewpoint(Dewpoint.builder().value(22).build());

        metarService.processMetarForLocation("NORTH-PERRY", "KHWO", Optional.of("America/New_York"), m2);
        verify(indicationServiceV3, times(2)).saveAll(anyList());
    }
}
