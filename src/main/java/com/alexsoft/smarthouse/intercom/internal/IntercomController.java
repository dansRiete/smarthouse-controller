package com.alexsoft.smarthouse.intercom.internal;

import com.alexsoft.smarthouse.core.PanelAuditService;
import com.alexsoft.smarthouse.intercom.VoiceMessageService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/panel/voice-messages")
@RequiredArgsConstructor
public class IntercomController {

    private final VoiceMessageService voiceMessageService;
    private final PanelAuditService panelAuditService;

    @GetMapping
    public ResponseEntity<VoiceMessagesResponse> listMessages(
            @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        return ResponseEntity.ok(new VoiceMessagesResponse(
                voiceMessageService.listRecent(limit),
                voiceMessageService.getRecipients(),
                voiceMessageService.isTelegramConfigured()
        ));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<VoiceMessageService.VoiceMessageSummary> uploadVoiceMessage(
            @RequestParam("audio") MultipartFile audio,
            @RequestParam(name = "durationSeconds", required = false) Integer durationSeconds,
            @RequestParam(name = "sender", required = false, defaultValue = "Home Panel") String sender,
            @RequestParam(name = "recipientId", required = false) String recipientId,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request
    ) throws IOException {
        byte[] bytes = audio.getBytes();
        VoiceMessageService.VoiceMessageSummary saved = voiceMessageService.saveFromPanel(
                bytes,
                audio.getContentType(),
                durationSeconds,
                sender,
                recipientId
        );
        if (panelAuditService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            if (saved != null && saved.id() != null) details.put("messageId", saved.id());
            if (sender != null && !sender.isBlank()) details.put("sender", sender);
            if (recipientId != null && !recipientId.isBlank()) details.put("recipientId", recipientId);
            if (durationSeconds != null) details.put("durationSeconds", durationSeconds);
            if (audio.getContentType() != null) details.put("mimeType", audio.getContentType());
            details.put("bytes", bytes.length);
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_INTERCOM,
                    "INTERCOM",
                    "voice.send",
                    requesterId,
                    request,
                    details
            );
        }
        return ResponseEntity.ok(saved);
    }

    @GetMapping("/{id}/audio")
    public ResponseEntity<byte[]> streamAudio(@PathVariable("id") Long id) {
        return voiceMessageService.getAudio(id)
                .map(payload -> {
                    MediaType mt;
                    try {
                        mt = MediaType.parseMediaType(payload.mimeType());
                    } catch (Exception e) {
                        mt = MediaType.APPLICATION_OCTET_STREAM;
                    }
                    return ResponseEntity.ok()
                            .contentType(mt)
                            .contentLength(payload.data().length)
                            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                            .cacheControl(CacheControl.noCache())
                            .body(payload.data());
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/played")
    public ResponseEntity<Map<String, Object>> markPlayed(
            @PathVariable("id") Long id,
            @RequestParam(name = "requesterId", required = false) String requesterId,
            HttpServletRequest request) {
        boolean updated = voiceMessageService.markPlayed(id);
        if (panelAuditService != null) {
            panelAuditService.recordAction(
                    PanelAuditService.TYPE_INTERCOM,
                    "INTERCOM",
                    "voice.play",
                    requesterId,
                    request,
                    Map.of("messageId", id, "updated", updated)
            );
        }
        return ResponseEntity.ok(Map.of("id", id, "played", updated));
    }

    public record VoiceMessagesResponse(
            List<VoiceMessageService.VoiceMessageSummary> messages,
            List<VoiceMessageService.RecipientView> recipients,
            boolean telegramConfigured
    ) {
    }
}
