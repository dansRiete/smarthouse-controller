package com.alexsoft.smarthouse.appliance.internal;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alexsoft.smarthouse.appliance.Appliance;
import com.alexsoft.smarthouse.appliance.ApplianceFacade;
import com.alexsoft.smarthouse.appliance.ApplianceService;
import com.alexsoft.smarthouse.appliance.BalconyDoorClimateService;
import com.alexsoft.smarthouse.core.EventRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class ApplianceControllerTest {

  private ApplianceService applianceService;
  private ApplianceFacade applianceFacade;
  private EventRepository eventRepository;
  private BalconyDoorClimateService balconyDoorClimateService;
  private ApplianceController controller;
  private HttpServletRequest request;

  @BeforeEach
  void setUp() {
    applianceService = mock(ApplianceService.class);
    applianceFacade = mock(ApplianceFacade.class);
    eventRepository = mock(EventRepository.class);
    balconyDoorClimateService = mock(BalconyDoorClimateService.class);
    controller = new ApplianceController(
        applianceService, applianceFacade, balconyDoorClimateService, eventRepository);
    request = mock(HttpServletRequest.class);
    when(request.getRemoteAddr()).thenReturn("192.168.0.50");
    when(applianceService.saveOrUpdateAppliance(any(Appliance.class)))
        .thenAnswer(inv -> inv.getArgument(0));
  }

  @Test
  void partialUpdate_updatesHysteresisAndCycleMinutes() {
    Appliance ac = new Appliance();
    ac.setCode("AC");
    ac.setHysteresisOn(0.5);
    ac.setHysteresisOff(0.5);
    when(applianceService.getApplianceByCode("AC")).thenReturn(Optional.of(ac));

    Map<String, Object> updates = Map.of(
        "hysteresisOn", 0.7,
        "hysteresisOff", 0.4,
        "minimumOnCycleMinutes", 12,
        "minimumOffCycleMinutes", 15
    );

    ResponseEntity<Appliance> response = controller.partiallyUpdateAppliance("AC", updates, "web-ui", request);

    assertThat(response.getStatusCode().value(), is(200));
    assertThat(ac.getHysteresisOn(), is(0.7));
    assertThat(ac.getHysteresisOff(), is(0.4));
    assertThat(ac.getMinimumOnCycleMinutes(), is(12));
    assertThat(ac.getMinimumOffCycleMinutes(), is(15));
    verify(applianceService).powerControl("AC");
  }

  @Test
  void partialUpdate_clearsCycleMinutesWhenZeroOrNull() {
    Appliance deh = new Appliance();
    deh.setCode("DEH");
    deh.setMinimumOnCycleMinutes(30);
    deh.setMinimumOffCycleMinutes(10);
    when(applianceService.getApplianceByCode("DEH")).thenReturn(Optional.of(deh));

    Map<String, Object> updates = new HashMap<>();
    updates.put("minimumOnCycleMinutes", 0);
    updates.put("minimumOffCycleMinutes", null);

    controller.partiallyUpdateAppliance("DEH", updates, "web-ui", request);

    assertThat(deh.getMinimumOnCycleMinutes(), is(nullValue()));
    assertThat(deh.getMinimumOffCycleMinutes(), is(nullValue()));
  }

  @Test
  void partialUpdate_rejectsInvalidHysteresisOrCycleMinutes() {
    Appliance ac = new Appliance();
    ac.setCode("AC");
    when(applianceService.getApplianceByCode("AC")).thenReturn(Optional.of(ac));

    assertThrows(IllegalArgumentException.class, () ->
        controller.partiallyUpdateAppliance("AC", Map.of("hysteresisOn", -0.1), "web-ui", request));
    assertThrows(IllegalArgumentException.class, () ->
        controller.partiallyUpdateAppliance("AC", Map.of("minimumOnCycleMinutes", -5), "web-ui", request));
    assertThrows(IllegalArgumentException.class, () ->
        controller.partiallyUpdateAppliance("AC", Map.of("minimumOffCycleMinutes", 300), "web-ui", request));
  }
}
