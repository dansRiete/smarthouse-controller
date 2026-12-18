package com.alexsoft.smarthouse.appliance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NodeRedLightsClientTest {

    private static final String LIGHTS_URL = "http://nodered.smarthouse.svc.cluster.local:1880/api/panel/lights";

    @Mock
    RestTemplate restTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void fetchLights_usesConnectionCloseAndUpdatesCachedSummary() {
        String payload = """
                {"lights":[{"code":"LED_UNDER_TV","on":true}],"litCount":3,"totalCount":4,"anyLocked":true}
                """;
        @SuppressWarnings("unchecked")
        ArgumentCaptor<HttpEntity<Void>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq(LIGHTS_URL), eq(HttpMethod.GET), entityCaptor.capture(), eq(String.class)))
                .thenReturn(ResponseEntity.ok(payload));

        NodeRedLightsClient client = new NodeRedLightsClient(restTemplate, objectMapper, LIGHTS_URL);
        Optional<JsonNode> res = client.fetchLights();

        assertThat(res.isPresent(), is(true));
        assertThat(res.get().path("litCount").asInt(), is(3));
        assertThat(entityCaptor.getValue().getHeaders().getFirst(HttpHeaders.CONNECTION), is("close"));

        PanelController.LightsSummaryView summary = client.getSummary();
        assertThat(summary, is(notNullValue()));
        assertThat(summary.litCount(), is(3));
        assertThat(summary.totalCount(), is(4));
        assertThat(summary.anyLocked(), is(true));
    }

    @Test
    void sendCommand_allOffAndAllOn_updatesSummaryCache() {
        String offPayload = """
                {"lights":[],"litCount":0,"totalCount":4,"anyLocked":true}
                """;
        String onPayload = """
                {"lights":[],"litCount":4,"totalCount":4,"anyLocked":true}
                """;
        when(restTemplate.postForObject(eq(LIGHTS_URL), any(HttpEntity.class), eq(String.class)))
                .thenReturn(offPayload)
                .thenReturn(onPayload);

        NodeRedLightsClient client = new NodeRedLightsClient(restTemplate, objectMapper, LIGHTS_URL);

        Optional<JsonNode> offResp = client.sendCommand(Map.of("action", "all", "state", "OFF"));
        assertThat(offResp.isPresent(), is(true));
        assertThat(client.getSummary().litCount(), is(0));

        Optional<JsonNode> onResp = client.sendCommand(Map.of("action", "all", "state", "ON"));
        assertThat(onResp.isPresent(), is(true));
        assertThat(client.getSummary().litCount(), is(4));
    }

    @Test
    void fetchLights_returnsEmptyWhenNodeRedFails() {
        when(restTemplate.exchange(eq(LIGHTS_URL), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new RuntimeException("connection reset"));

        NodeRedLightsClient client = new NodeRedLightsClient(restTemplate, objectMapper, LIGHTS_URL);
        assertThat(client.fetchLights().isEmpty(), is(true));
    }
}
