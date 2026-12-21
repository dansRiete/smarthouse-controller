package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.HostRunnerClient;
import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GadgetPlaytimeServiceTest {

  @Mock IndicationServiceV3 indicationServiceV3;
  @Mock GlobalSettingRepository globalSettingRepository;
  @Mock HostRunnerClient hostRunnerClient;
  @Mock EventRepository eventRepository;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final AtomicReference<GlobalSetting> storedSetting = new AtomicReference<>();
  private GadgetPlaytimeService service;

  @BeforeEach
  void setUp() {
    storedSetting.set(null);
    when(globalSettingRepository.findById(GadgetPlaytimeService.CONFIG_KEY))
        .thenAnswer(inv -> Optional.ofNullable(storedSetting.get()));
    when(globalSettingRepository.save(any(GlobalSetting.class)))
        .thenAnswer(inv -> {
          GlobalSetting gs = inv.getArgument(0);
          storedSetting.set(gs);
          return gs;
        });
    when(hostRunnerClient.sendWinBanner(anyString(), anyString(), anyInt(), anyBoolean()))
        .thenReturn(new HostRunnerClient.RunnerResult(true, "Sent banner"));
    when(hostRunnerClient.triggerPcShutdown(anyInt()))
        .thenReturn(new HostRunnerClient.RunnerResult(true, "Shutdown scheduled"));
    when(hostRunnerClient.cancelPcShutdown())
        .thenReturn(new HostRunnerClient.RunnerResult(true, "Cancelled"));

    service = new GadgetPlaytimeService(
        indicationServiceV3,
        globalSettingRepository,
        hostRunnerClient,
        eventRepository,
        objectMapper
    );
  }

  private static List<IndicationServiceV3.TimeSeriesPoint> sampleRun(long startMs, int seconds, int stepSec, double load) {
    List<IndicationServiceV3.TimeSeriesPoint> pts = new ArrayList<>();
    for (int s = 0; s <= seconds; s += stepSec) {
      pts.add(new IndicationServiceV3.TimeSeriesPoint(startMs + s * 1000L, load));
    }
    return pts;
  }

  @Test
  void detectGamingSessions_mergesShortBreaksFiltersShortSpikesAndFlagsOngoing() {
    long base = Instant.parse("2026-12-21T19:00:00Z").toEpochMilli();
    List<IndicationServiceV3.TimeSeriesPoint> pts = new ArrayList<>();
    // 1) Isolated 15s spike (>30%) -> must be ignored (<30s minSession)
    pts.addAll(sampleRun(base, 15, 5, 70.0));
    // 2) Session 1: 10m gaming + 60s idle break (<120s) + 10m gaming -> merged into 21m session
    long s1 = base + 300_000L;
    pts.addAll(sampleRun(s1, 600, 10, 65.0));
    pts.addAll(sampleRun(s1 + 610_000L, 50, 10, 10.0)); // short break <= 120s
    pts.addAll(sampleRun(s1 + 660_000L, 600, 10, 75.0));
    // 3) 5-minute break (>120s) -> splits into Session 2 (ongoing)
    long s2 = s1 + 1_260_000L + 300_000L;
    pts.addAll(sampleRun(s2, 900, 10, 80.0));

    long nowMs = s2 + 900_000L + 10_000L;
    List<GadgetPlaytimeService.PlaySession> sessions = GadgetPlaytimeService.detectGamingSessions(
        pts, 30.0, 120L, 30L, nowMs);

    assertThat(sessions).hasSize(2);
    assertThat(sessions.get(0).durationSeconds()).isEqualTo(1260L);
    assertThat(sessions.get(0).ongoing()).isFalse();
    assertThat(sessions.get(1).durationSeconds()).isEqualTo(900L);
    assertThat(sessions.get(1).ongoing()).isTrue();
    assertThat(sessions.get(1).endLabel()).isEqualTo("now");
  }

  @Test
  void evaluateEnforcement_fires15m5m1mWarningsOnceAndAutoShutsDownAtZero() {
    LocalDateTime t0 = LocalDateTime.of(2026, 12, 21, 21, 0, 0);
    long nowMs = t0.toInstant(ZoneOffset.UTC).toEpochMilli();

    // 106 minutes played out of 120m limit -> 14m left -> fires "15 minutes left"
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any()))
        .thenReturn(sampleRun(nowMs - 106 * 60_000L, 106 * 60, 15, 72.0));
    service.evaluateEnforcement(t0);
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("15 minutes left"), eq("top-center"), eq(12), eq(true));
    verify(hostRunnerClient, never()).triggerPcShutdown(anyInt());

    // Re-evaluating at same playtime must NOT re-send 15m banner
    service.evaluateEnforcement(t0.plusSeconds(15));
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("15 minutes left"), anyString(), anyInt(), anyBoolean());

    // 116 minutes played -> 4m left -> fires "5 minutes left"
    LocalDateTime t1 = t0.plusMinutes(10);
    long t1Ms = t1.toInstant(ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any()))
        .thenReturn(sampleRun(t1Ms - 116 * 60_000L, 116 * 60, 15, 72.0));
    service.evaluateEnforcement(t1);
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("5 minutes left"), eq("top-center"), eq(12), eq(true));

    // 119.5 minutes played -> 30s left -> fires "1 minute left"
    LocalDateTime t2 = t1.plusMinutes(4);
    long t2Ms = t2.toInstant(ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any()))
        .thenReturn(sampleRun(t2Ms - 7170_000L, 7170, 15, 72.0));
    service.evaluateEnforcement(t2);
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("1 minute left"), eq("top-center"), eq(12), eq(true));

    // 120.5 minutes played -> 0 left -> sends final banner + triggers shutdown
    LocalDateTime t3 = t2.plusMinutes(1);
    long t3Ms = t3.toInstant(ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any()))
        .thenReturn(sampleRun(t3Ms - 7230_000L, 7230, 15, 72.0));
    service.evaluateEnforcement(t3);
    verify(hostRunnerClient, times(1)).triggerPcShutdown(15);

    ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);
    verify(eventRepository, times(5)).save(eventCaptor.capture());
    assertThat(eventCaptor.getAllValues()).extracting(Event::getType)
        .contains("gadget.warning.sent", "gadget.shutdown");
  }

  @Test
  void nextMilestone_neverFiresLargerWarningAfterSmallerOne() {
    java.util.Set<Integer> fired = new java.util.LinkedHashSet<>();
    assertThat(GadgetPlaytimeService.nextMilestone(1000, fired)).isNull();
    // First evaluation already below 5m -> "5 minutes left", and 15m is marked as consumed
    assertThat(GadgetPlaytimeService.nextMilestone(240, fired)).isEqualTo(5);
    assertThat(GadgetPlaytimeService.nextMilestone(230, fired)).isNull();
    assertThat(fired).contains(5, 15).doesNotContain(1);
    assertThat(GadgetPlaytimeService.nextMilestone(45, fired)).isEqualTo(1);
    assertThat(GadgetPlaytimeService.nextMilestone(30, fired)).isNull();
  }

  @Test
  void evaluateEnforcement_doesNotSend15mBannerWhenFirstSeenBelow5m() {
    LocalDateTime t0 = LocalDateTime.of(2026, 12, 21, 21, 0, 0);
    long nowMs = t0.toInstant(ZoneOffset.UTC).toEpochMilli();
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any()))
        .thenReturn(sampleRun(nowMs - 116 * 60_000L, 116 * 60, 15, 72.0));
    service.evaluateEnforcement(t0);
    service.evaluateEnforcement(t0.plusSeconds(15));
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("5 minutes left"), anyString(), anyInt(), anyBoolean());
    verify(hostRunnerClient, never()).sendWinBanner(eq("15 minutes left"), anyString(), anyInt(), anyBoolean());
  }

  @Test
  void resolveBudgetTier_okWarnOverAroundTwoHourBudget() {
    assertThat(GadgetPlaytimeService.resolveBudgetTier(80 * 60, 7200)).isEqualTo("OK");
    assertThat(GadgetPlaytimeService.resolveBudgetTier(95 * 60, 7200)).isEqualTo("WARN");
    assertThat(GadgetPlaytimeService.resolveBudgetTier(7200, 7200)).isEqualTo("OVER");
  }

  @Test
  void manualCountdown_sendsImmediateWarningStepsThroughMilestonesAndCancelsCleanly() {
    LocalDateTime t0 = LocalDateTime.of(2026, 12, 21, 18, 0, 0);
    when(indicationServiceV3.findPcGpuLoadPoints(eq("i9-12900k"), any(), any())).thenReturn(List.of());

    GadgetPlaytimeService.GadgetActionResponse startResp =
        service.triggerCountdownOrShutdown("i9-12900k", "15m", t0);
    assertThat(startResp.ok()).isTrue();
    assertThat(startResp.detail().manualCountdownRemainingSec()).isEqualTo(900L);
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("15 minutes left"), eq("top-center"), eq(12), eq(true));

    // 10m30s later -> 4m30s remaining -> fires "5 minutes left"
    service.evaluateEnforcement(t0.plusMinutes(10).plusSeconds(30));
    verify(hostRunnerClient, times(1)).sendWinBanner(eq("5 minutes left"), eq("top-center"), eq(12), eq(true));

    // Cancel before expiry clears countdown and calls cancelPcShutdown
    GadgetPlaytimeService.GadgetActionResponse cancelResp =
        service.triggerCountdownOrShutdown("i9-12900k", "cancel", t0.plusMinutes(11));
    assertThat(cancelResp.ok()).isTrue();
    assertThat(cancelResp.detail().manualCountdownRemainingSec()).isNull();
    verify(hostRunnerClient, times(1)).cancelPcShutdown();
  }
}
