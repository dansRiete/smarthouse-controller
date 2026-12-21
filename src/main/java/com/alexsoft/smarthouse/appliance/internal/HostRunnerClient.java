package com.alexsoft.smarthouse.appliance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class HostRunnerClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(HostRunnerClient.class);

    public record RunnerResult(boolean ok, String message) {
    }

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    @Autowired
    public HostRunnerClient(
            ObjectMapper objectMapper,
            @Value("${smarthouse.hostRunnerUrl:http://192.168.0.201:24879}") String baseUrl
    ) {
        this(buildRestTemplate(), objectMapper, baseUrl);
    }

    HostRunnerClient(RestTemplate restTemplate, ObjectMapper objectMapper, String baseUrl) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl != null ? baseUrl.replaceAll("/+$", "") : "http://192.168.0.201:24879";
    }

    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(12000);
        return new RestTemplate(factory);
    }

    public RunnerResult sendWinBanner(String message, String position, int seconds, boolean sound) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("pos", position != null ? position : "top-center");
        body.put("seconds", seconds > 0 ? seconds : 12);
        body.put("sound", sound);
        return postJson("/api/pc/win-msg", body);
    }

    public RunnerResult triggerPcShutdown(int delaySeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "shutdown");
        body.put("delaySeconds", Math.max(0, delaySeconds));
        return postJson("/api/pc/shutdown", body);
    }

    public RunnerResult cancelPcShutdown() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "cancel");
        return postJson("/api/pc/shutdown", body);
    }

    private RunnerResult postJson(String path, Map<String, Object> body) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set(HttpHeaders.CONNECTION, "close");
            // Serialize up front so the request carries an explicit Content-Length; the default
            // streaming request factory otherwise uses chunked encoding, which the stdlib
            // http.server runner reads as an empty body.
            byte[] raw = objectMapper.writeValueAsBytes(body);
            headers.setContentLength(raw.length);
            HttpEntity<byte[]> req = new HttpEntity<>(raw, headers);
            ResponseEntity<String> resp = restTemplate.postForEntity(baseUrl + path, req, String.class);
            JsonNode root = resp.getBody() != null && !resp.getBody().isBlank()
                    ? objectMapper.readTree(resp.getBody())
                    : null;
            boolean ok = root != null && root.path("ok").asBoolean(resp.getStatusCode().is2xxSuccessful());
            String out = root != null ? root.path("output").asText(root.path("error").asText("")) : "";
            return new RunnerResult(ok, out);
        } catch (HttpStatusCodeException e) {
            String errBody = e.getResponseBodyAsString();
            String msg = errBody != null && !errBody.isBlank() ? errBody : e.getMessage();
            LOGGER.warn("Host runner {} returned {}: {}", path, e.getStatusCode(), msg);
            return new RunnerResult(false, msg);
        } catch (Exception e) {
            LOGGER.warn("Host runner {} call failed: {}", path, e.getMessage());
            return new RunnerResult(false, e.getMessage());
        }
    }
}
