package com.alexsoft.smarthouse.intercom.internal;

import com.alexsoft.smarthouse.core.PanelAuditService;
import com.alexsoft.smarthouse.intercom.VoiceMessageService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.time.LocalDateTime;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntercomControllerTest {

    @Mock
    VoiceMessageService voiceMessageService;

    @Mock
    PanelAuditService panelAuditService;

    @InjectMocks
    IntercomController intercomController;

    @Test
    void uploadVoiceMessage_recordsIntercomSendAudit() throws Exception {
        byte[] audioBytes = new byte[]{1, 2, 3, 4};
        MockMultipartFile file = new MockMultipartFile("audio", "voice.webm", "audio/webm", audioBytes);
        var summary = new VoiceMessageService.VoiceMessageSummary(
                42L, "FROM_PANEL", "Linux", "Alex", "audio/webm", 7, true, LocalDateTime.of(2026, 12, 18, 5, 0));
        when(voiceMessageService.saveFromPanel(audioBytes, "audio/webm", 7, "Linux", "alex")).thenReturn(summary);

        HttpServletRequest req = mock(HttpServletRequest.class);
        var resp = intercomController.uploadVoiceMessage(file, 7, "Linux", "alex", "linux-desktop", req);

        assertThat(resp.getStatusCode().is2xxSuccessful(), is(true));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detailsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(panelAuditService).recordAction(
                eq(PanelAuditService.TYPE_INTERCOM),
                eq("INTERCOM"),
                eq("voice.send"),
                eq("linux-desktop"),
                eq(req),
                detailsCaptor.capture()
        );
        assertThat(detailsCaptor.getValue().get("messageId"), is(42L));
        assertThat(detailsCaptor.getValue().get("sender"), is("Linux"));
        assertThat(detailsCaptor.getValue().get("recipientId"), is("alex"));
        assertThat(detailsCaptor.getValue().get("durationSeconds"), is(7));
        assertThat(detailsCaptor.getValue().get("bytes"), is(4));
    }

    @Test
    void markPlayed_recordsIntercomPlayAudit() {
        when(voiceMessageService.markPlayed(99L)).thenReturn(true);
        HttpServletRequest req = mock(HttpServletRequest.class);

        var resp = intercomController.markPlayed(99L, "android-app", req);

        assertThat(resp.getStatusCode().is2xxSuccessful(), is(true));
        verify(panelAuditService).recordAction(
                eq(PanelAuditService.TYPE_INTERCOM),
                eq("INTERCOM"),
                eq("voice.play"),
                eq("android-app"),
                eq(req),
                eq(Map.of("messageId", 99L, "updated", true))
        );
    }
}
