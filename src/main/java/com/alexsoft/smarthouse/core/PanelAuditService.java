package com.alexsoft.smarthouse.core;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.alexsoft.smarthouse.core.util.DateUtils.getUtc;

/**
 * Records panel and client interaction audit events into {@code main.event}.
 */
@Service
@RequiredArgsConstructor
public class PanelAuditService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PanelAuditService.class);

    public static final String TYPE_UI = "panel.ui";
    public static final String TYPE_LIGHTS = "panel.lights";
    public static final String TYPE_INTERCOM = "panel.intercom";
    public static final String TYPE_BALCONY = "panel.balcony";
    public static final String TYPE_GADGET = "panel.gadget";

    private static final int MAX_ACTION_LEN = 64;
    private static final int MAX_DEVICE_LEN = 64;
    private static final int MAX_REQUESTER_LEN = 64;
    private static final int MAX_KEY_LEN = 48;
    private static final int MAX_STRING_VALUE_LEN = 256;
    private static final int MAX_UA_LEN = 180;
    private static final int MAX_DETAILS_ENTRIES = 16;

    private final EventRepository eventRepository;

    public void recordAction(String type,
                             String device,
                             String action,
                             String requesterId,
                             HttpServletRequest request,
                             Map<String, Object> details) {
        if (type == null || type.isBlank()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        String cleanAction = sanitizeText(action, MAX_ACTION_LEN);
        if (cleanAction != null) {
            data.put("action", cleanAction);
        }
        data.put("requesterId", resolveRequesterId(requesterId, request));

        String ip = extractClientIp(request);
        if (ip != null) {
            data.put("ip", ip);
        }
        if (request != null) {
            String ua = sanitizeText(request.getHeader("User-Agent"), MAX_UA_LEN);
            if (ua != null) {
                data.put("userAgent", ua);
            }
        }

        if (details != null && !details.isEmpty()) {
            int added = 0;
            for (Map.Entry<String, Object> entry : details.entrySet()) {
                if (added >= MAX_DETAILS_ENTRIES) {
                    break;
                }
                String key = sanitizeText(entry.getKey(), MAX_KEY_LEN);
                if (key == null || data.containsKey(key)) {
                    continue;
                }
                Object value = sanitizeValue(entry.getValue());
                if (value != null) {
                    data.put(key, value);
                    added++;
                }
            }
        }

        try {
            eventRepository.save(Event.builder()
                    .utcTime(getUtc())
                    .type(type.trim())
                    .device(sanitizeText(device, MAX_DEVICE_LEN))
                    .data(data)
                    .build());
        } catch (Exception e) {
            LOGGER.warn("Failed to persist audit event type={} action={}: {}", type, cleanAction, e.getMessage());
        }
    }

    public void recordUiAction(String action,
                               String device,
                               String requesterId,
                               HttpServletRequest request,
                               Map<String, Object> details) {
        String cleanAction = sanitizeText(action, MAX_ACTION_LEN);
        if (cleanAction == null) {
            return;
        }
        recordAction(TYPE_UI, device, cleanAction, requesterId, request, details);
    }

    public static String resolveRequesterId(String requesterId, HttpServletRequest request) {
        String clean = sanitizeText(requesterId, MAX_REQUESTER_LEN);
        if (clean != null) {
            return clean;
        }
        if (request != null) {
            String header = sanitizeText(request.getHeader("X-Requester-Id"), MAX_REQUESTER_LEN);
            if (header != null) {
                return header;
            }
        }
        return "unknown";
    }

    public static String extractClientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String cfIp = request.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) {
            return cfIp.trim();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String remote = request.getRemoteAddr();
        return (remote != null && !remote.isBlank()) ? remote.trim() : null;
    }

    private static String sanitizeText(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Object sanitizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean || value instanceof Number) {
            return value;
        }
        return sanitizeText(String.valueOf(value), MAX_STRING_VALUE_LEN);
    }
}
