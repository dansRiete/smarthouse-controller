package com.alexsoft.smarthouse.intercom;

import com.alexsoft.smarthouse.intercom.internal.TelegramVoiceBridgeService;
import com.alexsoft.smarthouse.intercom.internal.VoiceMessage;
import com.alexsoft.smarthouse.intercom.internal.VoiceMessageRepository;
import com.alexsoft.smarthouse.intercom.internal.WebmToOggOpusRemuxer;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

@Service
@RequiredArgsConstructor
public class VoiceMessageService {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoiceMessageService.class);
    private static final int DEFAULT_RECENT_LIMIT = 20;
    private static final int MAX_AUDIO_BYTES = 10 * 1024 * 1024; // 10 MB

    private final VoiceMessageRepository voiceMessageRepository;
    private final TelegramVoiceBridgeService telegramBridge;

    public List<RecipientView> getRecipients() {
        List<TelegramVoiceBridgeService.TelegramRecipient> configured = telegramBridge.getRecipients();
        if (configured.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Long> unreadBySender = new HashMap<>();
        List<VoiceMessageRepository.SenderUnreadCount> rows =
                voiceMessageRepository.countUnplayedBySender(VoiceMessage.Direction.FROM_TELEGRAM);
        if (rows != null) {
            for (VoiceMessageRepository.SenderUnreadCount row : rows) {
                if (row.getSender() != null) {
                    unreadBySender.put(row.getSender().toLowerCase(Locale.US), row.getUnreadCount());
                }
            }
        }
        return configured.stream()
                .map(r -> new RecipientView(
                        r.id(),
                        r.name(),
                        unreadBySender.getOrDefault(r.name().toLowerCase(Locale.US), 0L)
                ))
                .toList();
    }

    public boolean isTelegramConfigured() {
        return telegramBridge.isConfigured();
    }

    public List<VoiceMessageSummary> listRecent(int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit > 0 ? limit : DEFAULT_RECENT_LIMIT));
        return voiceMessageRepository.findRecentMetadata(PageRequest.of(0, safeLimit)).stream()
                .map(this::toSummary)
                .toList();
    }

    public IntercomSummary getSummary() {
        long unread = voiceMessageRepository.countByDirectionAndPlayedFalse(VoiceMessage.Direction.FROM_TELEGRAM);
        VoiceMessageSummary latestUnread = null;
        if (unread > 0) {
            List<VoiceMessageRepository.VoiceMessageMetadata> unplayed =
                    voiceMessageRepository.findUnplayedMetadataByDirection(
                            VoiceMessage.Direction.FROM_TELEGRAM, PageRequest.of(0, 1));
            if (!unplayed.isEmpty()) {
                latestUnread = toSummary(unplayed.get(0));
            }
        }
        return new IntercomSummary(unread, latestUnread, getRecipients(), telegramBridge.isConfigured());
    }

    @Transactional
    public VoiceMessageSummary saveFromPanel(
            byte[] rawAudioBytes,
            String rawMimeType,
            Integer durationSeconds,
            String sender,
            String recipientId
    ) {
        if (rawAudioBytes == null || rawAudioBytes.length == 0) {
            throw new IllegalArgumentException("Audio payload is empty");
        }
        if (rawAudioBytes.length > MAX_AUDIO_BYTES) {
            throw new IllegalArgumentException("Audio payload exceeds 10 MB limit");
        }

        byte[] storedBytes = rawAudioBytes;
        String storedMime = normalizeMimeType(rawMimeType);

        // Remux WebM/Opus -> OGG/Opus so Telegram displays a native voice note waveform
        if (storedMime.contains("webm")) {
            Optional<byte[]> ogg = WebmToOggOpusRemuxer.remux(rawAudioBytes);
            if (ogg.isPresent()) {
                storedBytes = ogg.get();
                storedMime = "audio/ogg";
            }
        }

        Optional<TelegramVoiceBridgeService.TelegramRecipient> targetOpt = telegramBridge.resolveRecipient(recipientId);
        String recipientName = targetOpt.map(TelegramVoiceBridgeService.TelegramRecipient::name).orElse("Home");
        String targetChatId = targetOpt.map(TelegramVoiceBridgeService.TelegramRecipient::chatId).orElse(null);
        String senderLabel = (sender != null && !sender.isBlank()) ? sender.trim() : "Home Panel";

        VoiceMessage entity = VoiceMessage.builder()
                .direction(VoiceMessage.Direction.FROM_PANEL)
                .sender(senderLabel)
                .recipient(recipientName)
                .mimeType(storedMime)
                .durationSeconds(durationSeconds != null && durationSeconds > 0 ? durationSeconds : null)
                .audioData(storedBytes)
                .played(true)
                .telegramChatId(targetChatId)
                .createdAtUtc(getUtc())
                .build();

        VoiceMessage saved = voiceMessageRepository.save(entity);
        LOGGER.info("Saved outbound panel voice message id={} -> {} ({}s, {}, {} bytes)",
                saved.getId(), recipientName, saved.getDurationSeconds(), storedMime, storedBytes.length);

        if (targetOpt.isPresent() && telegramBridge.isConfigured()) {
            final Long messageId = saved.getId();
            final TelegramVoiceBridgeService.TelegramRecipient recipient = targetOpt.get();
            final byte[] bytesToSend = storedBytes;
            final String mimeToSend = storedMime;
            final Integer durToSend = saved.getDurationSeconds();
            final String caption = "From " + senderLabel;
            CompletableFuture.runAsync(() ->
                    telegramBridge.sendVoiceToRecipient(recipient, bytesToSend, mimeToSend, durToSend, caption)
                            .ifPresent(tgId -> updateTelegramMessageId(messageId, tgId))
            );
        }

        return new VoiceMessageSummary(
                saved.getId(),
                saved.getDirection().name(),
                saved.getSender(),
                saved.getRecipient(),
                saved.getMimeType(),
                saved.getDurationSeconds(),
                saved.isPlayed(),
                saved.getCreatedAtUtc()
        );
    }

    private void updateTelegramMessageId(Long id, Long telegramMessageId) {
        try {
            voiceMessageRepository.findById(id).ifPresent(vm -> {
                vm.setTelegramMessageId(telegramMessageId);
                voiceMessageRepository.save(vm);
            });
        } catch (Exception e) {
            LOGGER.debug("Failed to record telegramMessageId on voice message {}: {}", id, e.getMessage());
        }
    }

    @Transactional(readOnly = true)
    public Optional<AudioPayload> getAudio(Long id) {
        return voiceMessageRepository.findWithAudioById(id)
                .map(v -> new AudioPayload(v.getAudioData(), v.getMimeType()));
    }

    @Transactional
    public boolean markPlayed(Long id) {
        return voiceMessageRepository.markPlayed(id) > 0;
    }

    private VoiceMessageSummary toSummary(VoiceMessageRepository.VoiceMessageMetadata m) {
        return new VoiceMessageSummary(
                m.getId(),
                m.getDirection().name(),
                m.getSender(),
                m.getRecipient(),
                m.getMimeType(),
                m.getDurationSeconds(),
                m.isPlayed(),
                m.getCreatedAtUtc()
        );
    }

    private String normalizeMimeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "audio/webm";
        }
        String base = raw.split(";")[0].trim().toLowerCase(Locale.US);
        return base.isEmpty() ? "audio/webm" : base;
    }

    public record RecipientView(String id, String name, long unreadCount) {
    }

    public record VoiceMessageSummary(
            Long id,
            String direction,
            String sender,
            String recipient,
            String mimeType,
            Integer durationSeconds,
            boolean played,
            LocalDateTime createdAtUtc
    ) {
    }

    public record IntercomSummary(
            long unreadCount,
            VoiceMessageSummary latestUnread,
            List<RecipientView> recipients,
            boolean telegramConfigured
    ) {
    }

    public record AudioPayload(byte[] data, String mimeType) {
    }
}
