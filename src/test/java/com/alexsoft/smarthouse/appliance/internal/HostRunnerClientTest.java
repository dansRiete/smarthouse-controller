package com.alexsoft.smarthouse.appliance.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class HostRunnerClientTest {

  private final ObjectMapper objectMapper = new ObjectMapper();

  @Test
  void triggerPcShutdown_sendsJsonWithExplicitContentLengthAndDelay() {
    RestTemplate rt = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(rt).build();
    String expected = "{\"action\":\"shutdown\",\"delaySeconds\":15}";
    server.expect(requestTo("http://runner:1/api/pc/shutdown"))
        .andExpect(method(HttpMethod.POST))
        .andExpect(header("Content-Length", String.valueOf(expected.length())))
        .andExpect(content().json(expected, true))
        .andRespond(withSuccess("{\"ok\":true,\"output\":\"Triggered\"}", MediaType.APPLICATION_JSON));

    HostRunnerClient client = new HostRunnerClient(rt, objectMapper, "http://runner:1/");
    HostRunnerClient.RunnerResult res = client.triggerPcShutdown(15);

    server.verify();
    assertThat(res.ok()).isTrue();
    assertThat(res.message()).isEqualTo("Triggered");
  }

  @Test
  void sendWinBanner_includesMessageAndReportsRunnerErrors() {
    RestTemplate rt = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(rt).build();
    server.expect(requestTo("http://runner:1/api/pc/win-msg"))
        .andExpect(content().json("{\"message\":\"5 minutes left\",\"pos\":\"top-center\",\"seconds\":12,\"sound\":true}", true))
        .andRespond(withBadRequest().body("{\"ok\":false,\"error\":\"invalid_message\"}"));

    HostRunnerClient client = new HostRunnerClient(rt, objectMapper, "http://runner:1");
    HostRunnerClient.RunnerResult res = client.sendWinBanner("5 minutes left", "top-center", 12, true);

    server.verify();
    assertThat(res.ok()).isFalse();
    assertThat(res.message()).contains("invalid_message");
  }
}
