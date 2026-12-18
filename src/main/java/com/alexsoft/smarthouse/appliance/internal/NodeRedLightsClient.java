package com.alexsoft.smarthouse.appliance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class NodeRedLightsClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(NodeRedLightsClient.class);
    private static final long SUMMARY_CACHE_TTL_MS = 3000L;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String lightsUrl;
    private final AtomicReference<CachedSummary> summaryCache = new AtomicReference<>();

    @Autowired
    public NodeRedLightsClient(
            ObjectMapper objectMapper,
            @Value("${nodered.lightsUrl:http://nodered.smarthouse.svc.cluster.local:1880/api/panel/lights}") String lightsUrl
    ) {
        this(buildNoKeepAliveRestTemplate(), objectMapper, lightsUrl);
    }

    private static RestTemplate buildNoKeepAliveRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        return new RestTemplate(factory);
    }

    NodeRedLightsClient(RestTemplate restTemplate, ObjectMapper objectMapper, String lightsUrl) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.lightsUrl = lightsUrl;
    }

    public Optional<JsonNode> fetchLights() {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONNECTION, "close");
            ResponseEntity<String> resp = restTemplate.exchange(lightsUrl, HttpMethod.GET, new HttpEntity<>(headers), String.class);
            String raw = resp.getBody();
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(raw);
            cacheSummaryFrom(root);
            return Optional.of(root);
        } catch (Exception e) {
            LOGGER.warn("Failed to fetch lights from Node-RED ({}): {}", lightsUrl, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<JsonNode> sendCommand(Map<String, Object> body) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set(HttpHeaders.CONNECTION, "close");
            HttpEntity<Map<String, Object>> req = new HttpEntity<>(body, headers);
            String raw = restTemplate.postForObject(lightsUrl, req, String.class);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(raw);
            cacheSummaryFrom(root);
            return Optional.of(root);
        } catch (Exception e) {
            LOGGER.warn("Failed to send light command to Node-RED ({}): {}", lightsUrl, e.getMessage());
            return Optional.empty();
        }
    }

    public PanelController.LightsSummaryView getSummary() {
        long now = System.currentTimeMillis();
        CachedSummary cached = summaryCache.get();
        if (cached != null && (now - cached.fetchedAtMs) < SUMMARY_CACHE_TTL_MS) {
            return cached.summary;
        }
        Optional<JsonNode> fresh = fetchLights();
        if (fresh.isPresent()) {
            CachedSummary updated = summaryCache.get();
            return updated != null ? updated.summary : null;
        }
        return cached != null ? cached.summary : null;
    }

    private void cacheSummaryFrom(JsonNode root) {
        if (root == null || !root.isObject()) {
            return;
        }
        int litCount = root.path("litCount").asInt(0);
        int totalCount = root.path("totalCount").asInt(0);
        boolean anyLocked = root.path("anyLocked").asBoolean(false);
        summaryCache.set(new CachedSummary(
                new PanelController.LightsSummaryView(litCount, totalCount, anyLocked),
                System.currentTimeMillis()
        ));
    }

    private record CachedSummary(PanelController.LightsSummaryView summary, long fetchedAtMs) {
    }
}
