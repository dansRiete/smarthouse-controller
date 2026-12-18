package com.alexsoft.smarthouse.core;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PanelAuditServiceTest {

    @Mock
    EventRepository eventRepository;

    @InjectMocks
    PanelAuditService panelAuditService;

    @Test
    void recordAction_savesEventWithCfIpRequesterAndDetails() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("CF-Connecting-IP")).thenReturn("203.0.113.42");
        when(req.getHeader("User-Agent")).thenReturn("SmartHouseAndroid/2.0");

        panelAuditService.recordAction(
                PanelAuditService.TYPE_LIGHTS,
                "LED_UNDER_TV",
                "lights.set",
                "android-app",
                req,
                Map.of("state", "ON", "brightnessPct", 80, "trigger", "slider")
        );

        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(eventRepository).save(captor.capture());

        Event saved = captor.getValue();
        assertThat(saved.getUtcTime(), is(notNullValue()));
        assertThat(saved.getType(), is("panel.lights"));
        assertThat(saved.getDevice(), is("LED_UNDER_TV"));
        assertThat(saved.getData().get("action"), is("lights.set"));
        assertThat(saved.getData().get("requesterId"), is("android-app"));
        assertThat(saved.getData().get("ip"), is("203.0.113.42"));
        assertThat(saved.getData().get("userAgent"), is("SmartHouseAndroid/2.0"));
        assertThat(saved.getData().get("state"), is("ON"));
        assertThat(saved.getData().get("brightnessPct"), is(80));
        assertThat(saved.getData().get("trigger"), is("slider"));
    }

    @Test
    void resolveRequesterId_fallsBackToHeaderThenUnknown() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Requester-Id")).thenReturn("linux-desktop");

        assertThat(PanelAuditService.resolveRequesterId(null, req), is("linux-desktop"));
        assertThat(PanelAuditService.resolveRequesterId("  ", req), is("linux-desktop"));
        assertThat(PanelAuditService.resolveRequesterId("wall-panel", req), is("wall-panel"));

        HttpServletRequest bare = mock(HttpServletRequest.class);
        assertThat(PanelAuditService.resolveRequesterId(null, bare), is("unknown"));
    }

    @Test
    void extractClientIp_prefersCfThenForwardedForThenRemoteAddr() {
        HttpServletRequest req1 = mock(HttpServletRequest.class);
        when(req1.getHeader("X-Forwarded-For")).thenReturn("198.51.100.7, 10.0.0.1");
        assertThat(PanelAuditService.extractClientIp(req1), is("198.51.100.7"));

        HttpServletRequest req2 = mock(HttpServletRequest.class);
        when(req2.getRemoteAddr()).thenReturn("192.168.0.55");
        assertThat(PanelAuditService.extractClientIp(req2), is("192.168.0.55"));
    }

    @Test
    void recordUiAction_ignoresBlankActionAndSanitizesOversizedPayloads() {
        panelAuditService.recordUiAction("   ", "NAV", "wall-panel", null, Map.of());
        verify(eventRepository, never()).save(any());

        Map<String, Object> hugeDetails = new LinkedHashMap<>();
        for (int i = 0; i < 25; i++) {
            hugeDetails.put("k" + i, "x".repeat(400));
        }
        panelAuditService.recordUiAction("charts.open", "CHARTS", "linux-desktop", null, hugeDetails);

        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(eventRepository).save(captor.capture());

        Event saved = captor.getValue();
        assertThat(saved.getType(), is("panel.ui"));
        assertThat(saved.getDevice(), is("CHARTS"));
        assertThat(((String) saved.getData().get("k0")).length(), is(lessThanOrEqualTo(256)));
        // action + requesterId + at most 16 detail entries = 18
        assertThat(saved.getData().size(), is(lessThanOrEqualTo(18)));
    }

    @Test
    void recordAction_swallowsRepositoryException() {
        when(eventRepository.save(any())).thenThrow(new RuntimeException("db down"));

        panelAuditService.recordAction(PanelAuditService.TYPE_UI, "UNIT", "unit.toggle", "wall-panel", null, Map.of("unit", "C"));

        verify(eventRepository).save(any());
    }
}
