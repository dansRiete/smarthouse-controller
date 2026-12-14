package com.alexsoft.smarthouse.intercom.internal;

import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

@Service
public class TelegramVoiceBridgeService {

    private static final Logger LOGGER = LoggerFactory.getLogger(TelegramVoiceBridgeService.class);
    static final String LAST_UPDATE_ID_KEY = "intercom.telegram.last_update_id";

    public record TelegramRecipient(String id, String name, String chatId) {
    }

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final VoiceMessageRepository voiceMessageRepository;
    private final GlobalSettingRepository globalSettingRepository;
    private final String botToken;
    private final String apiBaseUrl;
    private final List<TelegramRecipient> recipients;
    private final Map<String, TelegramRecipient> recipientsById;
    private final Map<String, TelegramRecipient> recipientsByChatId;
    private final AtomicLong lastUpdateId = new AtomicLong(-1L);

    @Autowired
    public TelegramVoiceBridgeService(
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            VoiceMessageRepository voiceMessageRepository,
            GlobalSettingRepository globalSettingRepository,
            @Value("${telegram.bot-token:}") String botToken,
            @Value("${telegram.recipients:}") String recipientsSpec,
            @Value("${telegram.chat-id:}") String legacyChatId,
            @Value("${telegram.default-recipient-name:Alex}") String defaultRecipientName,
            @Value("${telegram.api-base-url:https://api.telegram.org}") String apiBaseUrl
    ) {
        this(
                restTemplateBuilder
                        .connectTimeout(Duration.ofSeconds(5))
                        .readTimeout(Duration.ofSeconds(15))
                        .build(),
                objectMapper,
                voiceMessageRepository,
                globalSettingRepository,
                botToken,
                recipientsSpec,
                legacyChatId,
                defaultRecipientName,
                apiBaseUrl
        );
    }

    TelegramVoiceBridgeService(
            RestTemplate restTemplate,
            ObjectMapper objectMapper,
            VoiceMessageRepository voiceMessageRepository,
            GlobalSettingRepository globalSettingRepository,
            String botToken,
            String recipientsSpec,
            String legacyChatId,
            String defaultRecipientName,
            String apiBaseUrl
    ) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.voiceMessageRepository = voiceMessageRepository;
        this.globalSettingRepository = globalSettingRepository;
        this.botToken = botToken != null ? botToken.trim() : "";
        this.apiBaseUrl = (apiBaseUrl != null ? apiBaseUrl.trim() : "https://api.telegram.org").replaceAll("/+$", "");

        List<TelegramRecipient> parsed = parseRecipients(recipientsSpec, legacyChatId, defaultRecipientName);
        this.recipients = Collections.unmodifiableList(parsed);
        Map<String, TelegramRecipient> byId = new LinkedHashMap<>();
        Map<String, TelegramRecipient> byChat = new LinkedHashMap<>();
        for (TelegramRecipient r : parsed) {
            byId.put(r.id(), r);
            byChat.put(r.chatId(), r);
        }
        this.recipientsById = Collections.unmodifiableMap(byId);
        this.recipientsByChatId = Collections.unmodifiableMap(byChat);
    }

    static List<TelegramRecipient> parseRecipients(String recipientsSpec, String legacyChatId, String defaultName) {
        List<TelegramRecipient> result = new ArrayList<>();
        if (recipientsSpec != null && !recipientsSpec.isBlank()) {
            for (String entry : recipientsSpec.split(",")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) continue;
                String name;
                String chatId;
                int colon = trimmed.indexOf(':');
                if (colon > 0 && colon < trimmed.length() - 1) {
                    name = trimmed.substring(0, colon).trim();
                    chatId = trimmed.substring(colon + 1).trim();
                } else {
                    name = defaultName != null && !defaultName.isBlank() ? defaultName.trim() : "Alex";
                    chatId = trimmed;
                }
                if (!chatId.isEmpty()) {
                    String id = slugify(name, result.size() + 1);
                    result.add(new TelegramRecipient(id, name, chatId));
                }
            }
        }
        if (result.isEmpty() && legacyChatId != null && !legacyChatId.isBlank()) {
            String name = defaultName != null && !defaultName.isBlank() ? defaultName.trim() : "Alex";
            result.add(new TelegramRecipient(slugify(name, 1), name, legacyChatId.trim()));
        }
        return result;
    }

    private static String slugify(String name, int fallbackIdx) {
        String slug = name.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return slug.isEmpty() ? "recipient-" + fallbackIdx : slug;
    }

    public boolean isConfigured() {
        return !botToken.isEmpty() && !recipients.isEmpty();
    }

    public List<TelegramRecipient> getRecipients() {
        return recipients;
    }

    public Optional<TelegramRecipient> resolveRecipient(String recipientId) {
        if (recipients.isEmpty()) {
            return Optional.empty();
        }
        if (recipientId != null && !recipientId.isBlank()) {
            TelegramRecipient exact = recipientsById.get(recipientId.trim().toLowerCase(Locale.US));
            if (exact != null) {
                return Optional.of(exact);
            }
        }
        return Optional.of(recipients.get(0));
    }

    public Optional<Long> sendVoiceToRecipient(
            TelegramRecipient recipient,
            byte[] audioBytes,
            String mimeType,
            Integer durationSeconds,
            String caption
    ) {
        if (botToken.isEmpty() || recipient == null || audioBytes == null || audioBytes.length == 0) {
            return Optional.empty();
        }
        boolean isOgg = mimeType != null && mimeType.toLowerCase(Locale.US).contains("ogg");
        String endpoint = isOgg ? "sendVoice" : "sendAudio";
        String fieldName = isOgg ? "voice" : "audio";
        String filename = isOgg ? "voice.ogg" : "voice.webm";

        try {
            String url = String.format("%s/bot%s/%s", apiBaseUrl, botToken, endpoint);

            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("chat_id", recipient.chatId());
            if (durationSeconds != null && durationSeconds > 0) {
                body.add("duration", String.valueOf(durationSeconds));
            }
            if (caption != null && !caption.isBlank()) {
                body.add("caption", caption);
            }

            ByteArrayResource resource = new ByteArrayResource(audioBytes) {
                @Override
                public String getFilename() {
                    return filename;
                }
            };
            HttpHeaders fileHeaders = new HttpHeaders();
            fileHeaders.setContentType(MediaType.parseMediaType(
                    mimeType != null && !mimeType.isBlank() ? mimeType : "audio/ogg"));
            body.add(fieldName, new HttpEntity<>(resource, fileHeaders));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            ResponseEntity<String> resp = restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);

            if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null) {
                JsonNode root = objectMapper.readTree(resp.getBody());
                if (root.path("ok").asBoolean(false)) {
                    long msgId = root.path("result").path("message_id").asLong(-1L);
                    return msgId > 0 ? Optional.of(msgId) : Optional.empty();
                }
            }
            LOGGER.warn("Telegram {} returned non-ok response for {}: {}", endpoint, recipient.name(), resp.getBody());
        } catch (Exception e) {
            LOGGER.warn("Failed sending voice message to Telegram recipient {}: {}", recipient.name(), e.getMessage());
        }
        return Optional.empty();
    }

    @Scheduled(fixedDelayString = "${telegram.poll-ms:4000}", initialDelayString = "10000")
    public void pollIncomingMessages() {
        if (!isConfigured()) {
            return;
        }
        try {
            ensureLastUpdateIdLoaded();
            long currentOffset = lastUpdateId.get();
            String url = currentOffset >= 0
                    ? String.format("%s/bot%s/getUpdates?timeout=0&allowed_updates=[\"message\"]&offset=%d",
                    apiBaseUrl, botToken, currentOffset + 1)
                    : String.format("%s/bot%s/getUpdates?timeout=0&allowed_updates=[\"message\"]",
                    apiBaseUrl, botToken);

            String json = restTemplate.getForObject(url, String.class);
            if (json == null || json.isBlank()) {
                return;
            }
            processUpdatesJson(json);
        } catch (Exception e) {
            LOGGER.debug("Telegram getUpdates poll failed: {}", e.getMessage());
        }
    }

    void processUpdatesJson(String json) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        if (!root.path("ok").asBoolean(false)) {
            return;
        }
        JsonNode results = root.path("result");
        if (!results.isArray() || results.isEmpty()) {
            return;
        }

        long maxUpdateId = lastUpdateId.get();
        for (JsonNode update : results) {
            long updateId = update.path("update_id").asLong(-1L);
            if (updateId > maxUpdateId) {
                maxUpdateId = updateId;
            }
            handleUpdate(update);
        }

        if (maxUpdateId > lastUpdateId.get()) {
            lastUpdateId.set(maxUpdateId);
            saveLastUpdateId(maxUpdateId);
        }
    }

    private void handleUpdate(JsonNode update) {
        JsonNode msg = update.path("message");
        if (msg.isMissingNode()) {
            return;
        }
        String chatId = msg.path("chat").path("id").asText("");
        TelegramRecipient known = recipientsByChatId.get(chatId);
        if (known == null) {
            return;
        }

        JsonNode voice = msg.path("voice");
        JsonNode audio = msg.path("audio");
        JsonNode media = !voice.isMissingNode() ? voice : (!audio.isMissingNode() ? audio : null);
        if (media == null) {
            return;
        }

        long telegramMsgId = msg.path("message_id").asLong(-1L);
        if (telegramMsgId > 0 && voiceMessageRepository.existsByTelegramChatIdAndTelegramMessageId(chatId, telegramMsgId)) {
            return;
        }

        String fileId = media.path("file_id").asText("");
        if (fileId.isBlank()) {
            return;
        }

        byte[] audioBytes = downloadTelegramFile(fileId);
        if (audioBytes == null || audioBytes.length == 0) {
            return;
        }

        String mimeType = media.path("mime_type").asText("audio/ogg");
        int duration = media.path("duration").asInt(0);
        long epochSec = msg.path("date").asLong(0L);
        LocalDateTime createdUtc = epochSec > 0
                ? LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSec), ZoneOffset.UTC)
                : getUtc();

        VoiceMessage saved = VoiceMessage.builder()
                .direction(VoiceMessage.Direction.FROM_TELEGRAM)
                .sender(known.name())
                .recipient("Home Panel")
                .mimeType(mimeType)
                .durationSeconds(duration > 0 ? duration : null)
                .audioData(audioBytes)
                .played(false)
                .telegramChatId(chatId)
                .telegramMessageId(telegramMsgId > 0 ? telegramMsgId : null)
                .createdAtUtc(createdUtc)
                .build();
        voiceMessageRepository.save(saved);
        LOGGER.info("Saved incoming Telegram voice message id={} from {} ({}s, {} bytes)",
                saved.getId(), known.name(), duration, audioBytes.length);
    }

    private byte[] downloadTelegramFile(String fileId) {
        try {
            String getFileUrl = String.format("%s/bot%s/getFile?file_id=%s", apiBaseUrl, botToken, fileId);
            String json = restTemplate.getForObject(getFileUrl, String.class);
            if (json == null) return null;
            JsonNode root = objectMapper.readTree(json);
            String filePath = root.path("result").path("file_path").asText("");
            if (filePath.isBlank()) return null;

            String downloadUrl = String.format("%s/file/bot%s/%s", apiBaseUrl, botToken, filePath);
            return restTemplate.getForObject(downloadUrl, byte[].class);
        } catch (Exception e) {
            LOGGER.warn("Failed downloading Telegram voice file {}: {}", fileId, e.getMessage());
            return null;
        }
    }

    private void ensureLastUpdateIdLoaded() {
        if (lastUpdateId.get() >= 0L || globalSettingRepository == null) {
            return;
        }
        globalSettingRepository.findById(LAST_UPDATE_ID_KEY)
                .map(GlobalSetting::getValue)
                .ifPresent(v -> {
                    try {
                        lastUpdateId.compareAndSet(-1L, Long.parseLong(v.trim()));
                    } catch (NumberFormatException ignored) {
                    }
                });
    }

    private void saveLastUpdateId(long updateId) {
        if (globalSettingRepository == null) {
            return;
        }
        try {
            globalSettingRepository.save(GlobalSetting.builder()
                    .key(LAST_UPDATE_ID_KEY)
                    .value(String.valueOf(updateId))
                    .build());
        } catch (Exception e) {
            LOGGER.warn("Failed saving Telegram last_update_id: {}", e.getMessage());
        }
    }
}
