package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.appliance.internal.HostRunnerClient;
import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.alexsoft.smarthouse.core.util.DateUtils;
import com.alexsoft.smarthouse.environment.IndicationServiceV3;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class GadgetPlaytimeService {

    private static final Logger LOGGER = LoggerFactory.getLogger(GadgetPlaytimeService.class);

    public static final String DEVICE_PC_ID = "i9-12900k";
    public static final String DEVICE_PC_NAME = "Gaming PC";
    public static final String CONFIG_KEY = "gadget_playtime_config";

    public static final double DEFAULT_GPU_THRESHOLD_PCT = 30.0;
    public static final long DEFAULT_MIN_BREAK_SEC = 120L;
    public static final long DEFAULT_MIN_SESSION_SEC = 30L;
    public static final long ONGOING_WINDOW_SEC = 45L;
    public static final int DEFAULT_DAILY_LIMIT_MINUTES = 120;

    private static final long SUMMARY_CACHE_TTL_MS = 12_000L;
    private static final long DETAIL_CACHE_TTL_MS = 12_000L;
    private static final long SHUTDOWN_RETRY_COOLDOWN_MS = 90_000L;
    private static final ZoneId APP_ZONE = ZoneId.of(DateUtils.APPLICATION_OPERATION_TIMEZONE);
    private static final DateTimeFormatter DAY_LABEL_FMT = DateTimeFormatter.ofPattern("EEE d", Locale.US);
    private static final DateTimeFormatter TIME_HM_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.US);

    public record PlaySession(
            long startEpochMs,
            long endEpochMs,
            long durationSeconds,
            double avgLoadPct,
            double maxLoadPct,
            boolean ongoing,
            String startLabel,
            String endLabel
    ) {
    }

    public record TimelineBlock(
            String type,
            long startEpochMs,
            long endEpochMs,
            double startHourFrac,
            double durationHourFrac
    ) {
    }

    public record DayHistory(
            String date,
            String dayLabel,
            boolean today,
            long gamingSeconds,
            long pcOnSeconds,
            int sessionCount
    ) {
    }

    public record GadgetDeviceView(
            String id,
            String name,
            String kind,
            String status,
            boolean online,
            boolean supportsShutdown,
            boolean supportsBanner,
            long todayActiveSeconds,
            long todayOnSeconds,
            int todaySessionCount,
            Double gpuLoadPct,
            Double gpuTempC,
            List<PlaySession> todaySessions,
            List<TimelineBlock> todayTimeline
    ) {
    }

    public record GadgetSummaryView(
            String status,
            String budgetTier,
            boolean anyOnline,
            long todayActiveSeconds,
            long todayPcOnSeconds,
            long dailyLimitSeconds,
            long effectiveLimitSeconds,
            long remainingSeconds,
            boolean autoShutdownEnabled,
            Long manualCountdownRemainingSec,
            Double gpuLoadPct,
            Double gpuTempC,
            int onlineDeviceCount,
            int totalDeviceCount
    ) {
    }

    public record GadgetDetailResponse(
            GadgetSummaryView summary,
            int dailyLimitMinutes,
            int bonusMinutesToday,
            boolean autoShutdownEnabled,
            Long manualShutdownAtEpochMs,
            Long manualCountdownRemainingSec,
            long weekTotalSeconds,
            long weekDailyAvgSeconds,
            int weekSessionCount,
            String peakDayLabel,
            long peakDaySeconds,
            List<GadgetDeviceView> devices,
            List<DayHistory> history
    ) {
    }

    public record GadgetActionResponse(
            boolean ok,
            String message,
            GadgetDetailResponse detail
    ) {
    }

    public static class PlaytimeConfig {
        public int dailyLimitMinutes = DEFAULT_DAILY_LIMIT_MINUTES;
        public boolean autoShutdownEnabled = true;
        public String bonusDate = "";
        public int bonusMinutesToday = 0;
        public String firedDate = "";
        public Set<Integer> firedDailyMilestones = new LinkedHashSet<>();
        public Long manualShutdownAtEpochMs = null;
        public Set<Integer> firedManualMilestones = new LinkedHashSet<>();
    }

    private record CachedSummary(long fetchedAtMs, GadgetSummaryView summary) {
    }

    private record CachedDetail(long fetchedAtMs, int days, GadgetDetailResponse detail) {
    }

    private final IndicationServiceV3 indicationServiceV3;
    private final GlobalSettingRepository globalSettingRepository;
    private final HostRunnerClient hostRunnerClient;
    private final EventRepository eventRepository;
    private final ObjectMapper objectMapper;

    private final Object configLock = new Object();
    private final AtomicReference<CachedSummary> summaryCache = new AtomicReference<>();
    private final ConcurrentMap<Integer, CachedDetail> detailCache = new ConcurrentHashMap<>();
    private volatile long lastAutoShutdownAttemptMs = 0L;

    @Autowired
    public GadgetPlaytimeService(
            IndicationServiceV3 indicationServiceV3,
            GlobalSettingRepository globalSettingRepository,
            HostRunnerClient hostRunnerClient,
            EventRepository eventRepository,
            ObjectMapper objectMapper
    ) {
        this.indicationServiceV3 = indicationServiceV3;
        this.globalSettingRepository = globalSettingRepository;
        this.hostRunnerClient = hostRunnerClient;
        this.eventRepository = eventRepository;
        this.objectMapper = objectMapper;
    }

    public GadgetSummaryView getSummary(LocalDateTime nowUtc) {
        long nowMs = nowUtc.toInstant(ZoneOffset.UTC).toEpochMilli();
        CachedSummary cached = summaryCache.get();
        if (cached != null && (nowMs - cached.fetchedAtMs()) < SUMMARY_CACHE_TTL_MS) {
            return withLiveManualCountdown(cached.summary(), nowMs);
        }
        GadgetSummaryView fresh = computeTodaySummary(nowUtc);
        summaryCache.set(new CachedSummary(nowMs, fresh));
        return fresh;
    }

    public GadgetDetailResponse getDetail(int requestedDays, LocalDateTime nowUtc) {
        int days = Math.max(1, Math.min(30, requestedDays));
        long nowMs = nowUtc.toInstant(ZoneOffset.UTC).toEpochMilli();
        CachedDetail cached = detailCache.get(days);
        if (cached != null && (nowMs - cached.fetchedAtMs()) < DETAIL_CACHE_TTL_MS) {
            return cached.detail();
        }
        GadgetDetailResponse fresh = computeDetail(days, nowUtc);
        detailCache.put(days, new CachedDetail(nowMs, days, fresh));
        summaryCache.set(new CachedSummary(nowMs, fresh.summary()));
        return fresh;
    }

    public void invalidateCaches() {
        summaryCache.set(null);
        detailCache.clear();
    }

    public GadgetDetailResponse updateConfig(
            Integer dailyLimitMinutes,
            Boolean autoShutdownEnabled,
            Integer addBonusMinutes,
            Boolean resetBonus,
            LocalDateTime nowUtc
    ) {
        String todayIso = toAppZoned(nowUtc).toLocalDate().toString();
        synchronized (configLock) {
            PlaytimeConfig cfg = loadConfigLocked(todayIso);
            long oldEffectiveMin = cfg.dailyLimitMinutes + cfg.bonusMinutesToday;

            if (dailyLimitMinutes != null) {
                cfg.dailyLimitMinutes = Math.max(15, Math.min(720, dailyLimitMinutes));
            }
            if (autoShutdownEnabled != null) {
                cfg.autoShutdownEnabled = autoShutdownEnabled;
            }
            if (Boolean.TRUE.equals(resetBonus)) {
                cfg.bonusMinutesToday = 0;
                cfg.bonusDate = todayIso;
            }
            if (addBonusMinutes != null && addBonusMinutes != 0) {
                cfg.bonusDate = todayIso;
                cfg.bonusMinutesToday = Math.max(0, Math.min(480, cfg.bonusMinutesToday + addBonusMinutes));
            }

            long newEffectiveMin = cfg.dailyLimitMinutes + cfg.bonusMinutesToday;
            if (newEffectiveMin > oldEffectiveMin) {
                cfg.firedDailyMilestones.clear();
                lastAutoShutdownAttemptMs = 0L;
            }
            saveConfigLocked(cfg);
        }
        invalidateCaches();
        return getDetail(7, nowUtc);
    }

    public GadgetActionResponse triggerCountdownOrShutdown(String deviceId, String mode, LocalDateTime nowUtc) {
        if (deviceId != null && !deviceId.isBlank() && !DEVICE_PC_ID.equalsIgnoreCase(deviceId.trim())) {
            return new GadgetActionResponse(false, "Unsupported device: " + deviceId, getDetail(7, nowUtc));
        }
        long nowMs = nowUtc.toInstant(ZoneOffset.UTC).toEpochMilli();
        String todayIso = toAppZoned(nowUtc).toLocalDate().toString();
        String cleanMode = mode == null ? "now" : mode.trim().toLowerCase(Locale.US);

        return switch (cleanMode) {
            case "cancel" -> {
                synchronized (configLock) {
                    PlaytimeConfig cfg = loadConfigLocked(todayIso);
                    cfg.manualShutdownAtEpochMs = null;
                    cfg.firedManualMilestones.clear();
                    saveConfigLocked(cfg);
                }
                HostRunnerClient.RunnerResult res = hostRunnerClient != null
                        ? hostRunnerClient.cancelPcShutdown()
                        : new HostRunnerClient.RunnerResult(true, "Cancelled countdown");
                recordGadgetEvent("gadget.shutdown.cancelled", Map.of("ok", res.ok(), "message", res.message()), nowUtc);
                invalidateCaches();
                yield new GadgetActionResponse(true, "Shutdown countdown cancelled", getDetail(7, nowUtc));
            }
            case "15m", "5m", "1m" -> {
                int mins = "15m".equals(cleanMode) ? 15 : ("5m".equals(cleanMode) ? 5 : 1);
                long targetMs = nowMs + mins * 60_000L;
                Set<Integer> initialFired = new LinkedHashSet<>();
                if (mins <= 15) {
                    initialFired.add(15);
                }
                if (mins <= 5) {
                    initialFired.add(5);
                }
                if (mins <= 1) {
                    initialFired.add(1);
                }
                synchronized (configLock) {
                    PlaytimeConfig cfg = loadConfigLocked(todayIso);
                    cfg.manualShutdownAtEpochMs = targetMs;
                    cfg.firedManualMilestones = initialFired;
                    saveConfigLocked(cfg);
                }
                String bannerText = mins == 1 ? "1 minute left" : (mins + " minutes left");
                HostRunnerClient.RunnerResult res = sendWarningBanner(bannerText, "manual." + cleanMode, nowUtc);
                invalidateCaches();
                String msg = res.ok()
                        ? ("Sent \"" + bannerText + "\" — auto-shutdown in " + mins + "m")
                        : ("Scheduled shutdown in " + mins + "m (banner warning: " + res.message() + ")");
                yield new GadgetActionResponse(true, msg, getDetail(7, nowUtc));
            }
            default -> {
                synchronized (configLock) {
                    PlaytimeConfig cfg = loadConfigLocked(todayIso);
                    cfg.manualShutdownAtEpochMs = null;
                    cfg.firedManualMilestones.clear();
                    saveConfigLocked(cfg);
                }
                HostRunnerClient.RunnerResult res = executePcShutdown(5, "manual.now", nowUtc);
                invalidateCaches();
                String msg = res.ok() ? "Shutdown command sent to Denys's PC" : ("Shutdown failed: " + res.message());
                yield new GadgetActionResponse(res.ok(), msg, getDetail(7, nowUtc));
            }
        };
    }

    public GadgetActionResponse sendCustomBanner(String deviceId, String message, LocalDateTime nowUtc) {
        if (deviceId != null && !deviceId.isBlank() && !DEVICE_PC_ID.equalsIgnoreCase(deviceId.trim())) {
            return new GadgetActionResponse(false, "Unsupported device: " + deviceId, getDetail(7, nowUtc));
        }
        String clean = message == null ? "" : message.trim();
        if (clean.isEmpty() || clean.length() > 140) {
            return new GadgetActionResponse(false, "Message must be 1–140 characters", getDetail(7, nowUtc));
        }
        HostRunnerClient.RunnerResult res = sendWarningBanner(clean, "manual.banner", nowUtc);
        String reply = res.ok() ? ("Sent screen banner: \"" + clean + "\"") : ("Banner failed: " + res.message());
        return new GadgetActionResponse(res.ok(), reply, getDetail(7, nowUtc));
    }

    /**
     * Evaluates both manual countdowns and automatic daily playtime limit milestones (15m, 5m, 1m, 0 -> shutdown).
     */
    @Async("ioTaskExecutor")
    public void evaluateEnforcementAsync(LocalDateTime nowUtc) {
        evaluateEnforcement(nowUtc);
    }

    public void evaluateEnforcement(LocalDateTime nowUtc) {
        GadgetSummaryView summary = computeTodaySummary(nowUtc);
        long nowMs = nowUtc.toInstant(ZoneOffset.UTC).toEpochMilli();
        summaryCache.set(new CachedSummary(nowMs, summary));
        String todayIso = toAppZoned(nowUtc).toLocalDate().toString();

        Integer manualBannerMilestone = null;
        boolean fireManualShutdown = false;
        Integer dailyBannerMilestone = null;
        boolean fireDailyShutdown = false;

        synchronized (configLock) {
            PlaytimeConfig cfg = loadConfigLocked(todayIso);
            boolean dirty = false;

            if (cfg.manualShutdownAtEpochMs != null) {
                long remSec = (cfg.manualShutdownAtEpochMs - nowMs) / 1000L;
                if (remSec <= 0) {
                    cfg.manualShutdownAtEpochMs = null;
                    cfg.firedManualMilestones.clear();
                    dirty = true;
                    fireManualShutdown = true;
                } else {
                    manualBannerMilestone = nextMilestone(remSec, cfg.firedManualMilestones);
                    dirty = manualBannerMilestone != null;
                }
            }

            if (cfg.autoShutdownEnabled && summary.anyOnline()) {
                long effectiveLimitSec = (cfg.dailyLimitMinutes + cfg.bonusMinutesToday) * 60L;
                long remSec = effectiveLimitSec - summary.todayActiveSeconds();

                if (remSec <= 0) {
                    if (cfg.firedDailyMilestones.add(0)) {
                        dirty = true;
                        fireDailyShutdown = true;
                        lastAutoShutdownAttemptMs = nowMs;
                    } else if (nowMs - lastAutoShutdownAttemptMs >= SHUTDOWN_RETRY_COOLDOWN_MS) {
                        // PC is still online (or was turned back on) after limit reached
                        fireDailyShutdown = true;
                        lastAutoShutdownAttemptMs = nowMs;
                    }
                } else if ("ACTIVE".equals(summary.status())) {
                    dailyBannerMilestone = nextMilestone(remSec, cfg.firedDailyMilestones);
                    if (dailyBannerMilestone != null) {
                        dirty = true;
                    }
                }
            }

            if (dirty) {
                saveConfigLocked(cfg);
            }
        }

        if (fireManualShutdown) {
            sendWarningBanner("Time is up — shutting down now", "manual.countdown.expired", nowUtc);
            executePcShutdown(10, "manual.countdown.expired", nowUtc);
            invalidateCaches();
            return;
        }
        if (manualBannerMilestone != null) {
            String msg = manualBannerMilestone == 1 ? "1 minute left" : (manualBannerMilestone + " minutes left");
            sendWarningBanner(msg, "manual.countdown." + manualBannerMilestone + "m", nowUtc);
        }

        if (fireDailyShutdown) {
            sendWarningBanner("Daily playtime limit reached — shutting down", "auto.daily_limit", nowUtc);
            executePcShutdown(15, "auto.daily_limit", nowUtc);
            invalidateCaches();
        } else if (dailyBannerMilestone != null) {
            String msg = dailyBannerMilestone == 1 ? "1 minute left" : (dailyBannerMilestone + " minutes left");
            sendWarningBanner(msg, "auto.daily_limit." + dailyBannerMilestone + "m", nowUtc);
        }
    }

    private static final int[] WARNING_MILESTONES_MIN = {1, 5, 15};

    /**
     * Returns the smallest not-yet-fired warning milestone (in minutes) reached by {@code remSec},
     * marking it and every larger milestone as fired so a later check never sends a stale
     * "15 minutes left" after "5 minutes left" was already shown.
     */
    static Integer nextMilestone(long remSec, Set<Integer> fired) {
        for (int m : WARNING_MILESTONES_MIN) {
            if (remSec <= m * 60L) {
                if (fired.contains(m)) {
                    return null;
                }
                for (int bigger : WARNING_MILESTONES_MIN) {
                    if (bigger >= m) {
                        fired.add(bigger);
                    }
                }
                return m;
            }
        }
        return null;
    }

    private HostRunnerClient.RunnerResult sendWarningBanner(String message, String reason, LocalDateTime nowUtc) {
        if (hostRunnerClient == null) {
            return new HostRunnerClient.RunnerResult(false, "hostRunnerClient unavailable");
        }
        HostRunnerClient.RunnerResult res = hostRunnerClient.sendWinBanner(message, "top-center", 12, true);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("message", message);
        data.put("reason", reason);
        data.put("ok", res.ok());
        if (!res.ok() && res.message() != null && !res.message().isBlank()) {
            data.put("error", res.message());
        }
        recordGadgetEvent("gadget.warning.sent", data, nowUtc);
        return res;
    }

    private HostRunnerClient.RunnerResult executePcShutdown(int delaySeconds, String reason, LocalDateTime nowUtc) {
        if (hostRunnerClient == null) {
            return new HostRunnerClient.RunnerResult(false, "hostRunnerClient unavailable");
        }
        HostRunnerClient.RunnerResult res = hostRunnerClient.triggerPcShutdown(delaySeconds);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("delaySeconds", delaySeconds);
        data.put("reason", reason);
        data.put("ok", res.ok());
        if (!res.ok() && res.message() != null && !res.message().isBlank()) {
            data.put("error", res.message());
        }
        recordGadgetEvent("gadget.shutdown", data, nowUtc);
        return res;
    }

    private void recordGadgetEvent(String type, Map<String, Object> data, LocalDateTime nowUtc) {
        if (eventRepository == null) {
            return;
        }
        try {
            eventRepository.save(Event.builder()
                    .utcTime(nowUtc)
                    .type(type)
                    .device(DEVICE_PC_ID)
                    .data(data)
                    .build());
        } catch (Exception e) {
            LOGGER.warn("Failed to record gadget event {}: {}", type, e.getMessage());
        }
    }

    private GadgetSummaryView computeTodaySummary(LocalDateTime nowUtc) {
        ZonedDateTime nowZoned = toAppZoned(nowUtc);
        LocalDate today = nowZoned.toLocalDate();
        Instant dayStart = today.atStartOfDay(APP_ZONE).toInstant();
        Instant nowInstant = nowUtc.toInstant(ZoneOffset.UTC);

        List<IndicationServiceV3.TimeSeriesPoint> points = indicationServiceV3 != null
                ? indicationServiceV3.findPcGpuLoadPoints(DEVICE_PC_ID, dayStart, nowInstant)
                : List.of();
        Double gpuTemp = indicationServiceV3 != null ? indicationServiceV3.findLatestPcGpuTemp(DEVICE_PC_ID) : null;

        PlaytimeConfig cfg;
        synchronized (configLock) {
            cfg = copyConfig(loadConfigLocked(today.toString()));
        }

        GadgetDeviceView pcDevice = buildPcDeviceView(points, gpuTemp, today, nowInstant.toEpochMilli());
        return buildSummaryFromDevices(List.of(pcDevice), cfg, nowInstant.toEpochMilli());
    }

    private GadgetDetailResponse computeDetail(int days, LocalDateTime nowUtc) {
        ZonedDateTime nowZoned = toAppZoned(nowUtc);
        LocalDate today = nowZoned.toLocalDate();
        LocalDate startDay = today.minusDays(days - 1L);
        Instant rangeStart = startDay.atStartOfDay(APP_ZONE).toInstant();
        Instant nowInstant = nowUtc.toInstant(ZoneOffset.UTC);
        long nowMs = nowInstant.toEpochMilli();

        List<IndicationServiceV3.TimeSeriesPoint> allPoints = indicationServiceV3 != null
                ? indicationServiceV3.findPcGpuLoadPoints(DEVICE_PC_ID, rangeStart, nowInstant)
                : List.of();
        Double gpuTemp = indicationServiceV3 != null ? indicationServiceV3.findLatestPcGpuTemp(DEVICE_PC_ID) : null;

        PlaytimeConfig cfg;
        synchronized (configLock) {
            cfg = copyConfig(loadConfigLocked(today.toString()));
        }

        List<DayHistory> history = new ArrayList<>(days);
        List<IndicationServiceV3.TimeSeriesPoint> todayPoints = List.of();
        long weekTotalSec = 0L;
        int weekSessions = 0;
        String peakDayLabel = "--";
        long peakDaySec = 0L;

        for (int i = 0; i < days; i++) {
            LocalDate d = startDay.plusDays(i);
            long dStartMs = d.atStartOfDay(APP_ZONE).toInstant().toEpochMilli();
            long dEndMs = Math.min(nowMs, d.plusDays(1).atStartOfDay(APP_ZONE).toInstant().toEpochMilli());
            List<IndicationServiceV3.TimeSeriesPoint> dayPts = slicePoints(allPoints, dStartMs, dEndMs);
            boolean isToday = d.equals(today);
            if (isToday) {
                todayPoints = dayPts;
            }
            List<PlaySession> sessions = detectGamingSessions(
                    dayPts,
                    DEFAULT_GPU_THRESHOLD_PCT,
                    DEFAULT_MIN_BREAK_SEC,
                    DEFAULT_MIN_SESSION_SEC,
                    isToday ? nowMs : -1L
            );
            long dayGamingSec = sessions.stream().mapToLong(PlaySession::durationSeconds).sum();
            long dayOnSec = computeDeviceOnSeconds(dayPts, DEFAULT_MIN_BREAK_SEC, DEFAULT_MIN_SESSION_SEC);

            weekTotalSec += dayGamingSec;
            weekSessions += sessions.size();
            String label = isToday ? "Today" : DAY_LABEL_FMT.format(d);
            if (dayGamingSec > peakDaySec) {
                peakDaySec = dayGamingSec;
                peakDayLabel = DAY_LABEL_FMT.format(d);
            }
            history.add(new DayHistory(d.toString(), label, isToday, dayGamingSec, dayOnSec, sessions.size()));
        }

        GadgetDeviceView pcDevice = buildPcDeviceView(todayPoints, gpuTemp, today, nowMs);
        List<GadgetDeviceView> devices = List.of(pcDevice);
        GadgetSummaryView summary = buildSummaryFromDevices(devices, cfg, nowMs);
        long avgSec = days > 0 ? Math.round((double) weekTotalSec / days) : 0L;
        Long manualRem = computeManualCountdownRemainingSec(cfg.manualShutdownAtEpochMs, nowMs);

        return new GadgetDetailResponse(
                summary,
                cfg.dailyLimitMinutes,
                cfg.bonusMinutesToday,
                cfg.autoShutdownEnabled,
                cfg.manualShutdownAtEpochMs,
                manualRem,
                weekTotalSec,
                avgSec,
                weekSessions,
                peakDayLabel,
                peakDaySec,
                devices,
                history
        );
    }

    private GadgetDeviceView buildPcDeviceView(
            List<IndicationServiceV3.TimeSeriesPoint> todayPoints,
            Double gpuTemp,
            LocalDate today,
            long nowMs
    ) {
        List<PlaySession> sessions = detectGamingSessions(
                todayPoints,
                DEFAULT_GPU_THRESHOLD_PCT,
                DEFAULT_MIN_BREAK_SEC,
                DEFAULT_MIN_SESSION_SEC,
                nowMs
        );
        long gamingSec = sessions.stream().mapToLong(PlaySession::durationSeconds).sum();
        long pcOnSec = computeDeviceOnSeconds(todayPoints, DEFAULT_MIN_BREAK_SEC, DEFAULT_MIN_SESSION_SEC);

        IndicationServiceV3.TimeSeriesPoint lastPt = todayPoints.isEmpty() ? null : todayPoints.get(todayPoints.size() - 1);
        boolean online = lastPt != null && (nowMs - lastPt.epochMs()) <= ONGOING_WINDOW_SEC * 1000L;
        boolean ongoingSession = !sessions.isEmpty() && sessions.get(sessions.size() - 1).ongoing();
        boolean activeNow = online && (ongoingSession || lastPt.value() > DEFAULT_GPU_THRESHOLD_PCT);

        String status = !online ? "OFFLINE" : (activeNow ? "ACTIVE" : "IDLE");
        Double liveLoad = online ? lastPt.value() : null;
        Double liveTemp = online ? gpuTemp : null;

        long dayStartMs = today.atStartOfDay(APP_ZONE).toInstant().toEpochMilli();
        List<TimelineBlock> timeline = buildTimelineBlocks(todayPoints, sessions, dayStartMs);

        return new GadgetDeviceView(
                DEVICE_PC_ID,
                DEVICE_PC_NAME,
                "PC",
                status,
                online,
                true,
                true,
                gamingSec,
                Math.max(pcOnSec, gamingSec),
                sessions.size(),
                liveLoad,
                liveTemp,
                sessions,
                timeline
        );
    }

    private GadgetSummaryView buildSummaryFromDevices(List<GadgetDeviceView> devices, PlaytimeConfig cfg, long nowMs) {
        long totalActiveSec = 0L;
        long totalOnSec = 0L;
        int onlineCount = 0;
        boolean anyActive = false;
        Double gpuLoad = null;
        Double gpuTemp = null;

        for (GadgetDeviceView d : devices) {
            totalActiveSec += d.todayActiveSeconds();
            totalOnSec += d.todayOnSeconds();
            if (d.online()) {
                onlineCount++;
            }
            if ("ACTIVE".equals(d.status())) {
                anyActive = true;
            }
            if (DEVICE_PC_ID.equals(d.id())) {
                gpuLoad = d.gpuLoadPct();
                gpuTemp = d.gpuTempC();
            }
        }

        String status = anyActive ? "ACTIVE" : (onlineCount > 0 ? "IDLE" : "OFFLINE");
        long dailyLimitSec = cfg.dailyLimitMinutes * 60L;
        long effectiveLimitSec = (cfg.dailyLimitMinutes + cfg.bonusMinutesToday) * 60L;
        long remainingSec = Math.max(0L, effectiveLimitSec - totalActiveSec);
        String budgetTier = resolveBudgetTier(totalActiveSec, effectiveLimitSec);
        Long manualRem = computeManualCountdownRemainingSec(cfg.manualShutdownAtEpochMs, nowMs);

        return new GadgetSummaryView(
                status,
                budgetTier,
                onlineCount > 0,
                totalActiveSec,
                totalOnSec,
                dailyLimitSec,
                effectiveLimitSec,
                remainingSec,
                cfg.autoShutdownEnabled,
                manualRem,
                gpuLoad,
                gpuTemp,
                onlineCount,
                devices.size()
        );
    }

    public static String resolveBudgetTier(long activeSeconds, long effectiveLimitSeconds) {
        if (effectiveLimitSeconds <= 0) {
            return "OK";
        }
        if (activeSeconds >= effectiveLimitSeconds) {
            return "OVER";
        }
        long warnThreshold = Math.max(effectiveLimitSeconds - 1800L, Math.round(effectiveLimitSeconds * 0.75));
        if (activeSeconds >= warnThreshold) {
            return "WARN";
        }
        return "OK";
    }

    private static Long computeManualCountdownRemainingSec(Long targetEpochMs, long nowMs) {
        if (targetEpochMs == null) {
            return null;
        }
        long rem = (targetEpochMs - nowMs) / 1000L;
        return rem > 0 ? rem : 0L;
    }

    private static GadgetSummaryView withLiveManualCountdown(GadgetSummaryView s, long nowMs) {
        return s;
    }

    /**
     * Exact Java port of detect_sessions() in ~/Scripts/playtime.py.
     */
    public static List<PlaySession> detectGamingSessions(
            List<IndicationServiceV3.TimeSeriesPoint> points,
            double thresholdPct,
            long minBreakSec,
            long minSessionSec,
            long nowEpochMsForOngoing
    ) {
        if (points == null || points.isEmpty()) {
            return List.of();
        }
        List<IndicationServiceV3.TimeSeriesPoint> sorted = points.stream()
                .sorted(Comparator.comparingLong(IndicationServiceV3.TimeSeriesPoint::epochMs))
                .toList();

        List<IndicationServiceV3.TimeSeriesPoint> active = new ArrayList<>();
        for (IndicationServiceV3.TimeSeriesPoint p : sorted) {
            if (p.value() > thresholdPct) {
                active.add(p);
            }
        }
        if (active.isEmpty()) {
            return List.of();
        }

        long minBreakMs = minBreakSec * 1000L;
        long minSessionMs = minSessionSec * 1000L;
        List<long[]> rawSpans = new ArrayList<>();
        long sStart = active.get(0).epochMs();
        long sEnd = sStart;
        for (int i = 1; i < active.size(); i++) {
            long t = active.get(i).epochMs();
            if (t - sEnd > minBreakMs) {
                rawSpans.add(new long[]{sStart, sEnd});
                sStart = t;
            }
            sEnd = t;
        }
        rawSpans.add(new long[]{sStart, sEnd});

        List<PlaySession> out = new ArrayList<>();
        for (long[] span : rawSpans) {
            long startMs = span[0];
            long endMs = span[1];
            long durMs = endMs - startMs;
            if (durMs < minSessionMs) {
                continue;
            }
            double sum = 0.0;
            double max = 0.0;
            int count = 0;
            for (IndicationServiceV3.TimeSeriesPoint p : sorted) {
                if (p.epochMs() < startMs) {
                    continue;
                }
                if (p.epochMs() > endMs) {
                    break;
                }
                sum += p.value();
                if (p.value() > max) {
                    max = p.value();
                }
                count++;
            }
            double avg = count > 0 ? sum / count : 0.0;
            if (avg <= thresholdPct) {
                continue;
            }
            boolean ongoing = nowEpochMsForOngoing > 0
                    && (nowEpochMsForOngoing - endMs) <= ONGOING_WINDOW_SEC * 1000L;
            String startLabel = TIME_HM_FMT.format(Instant.ofEpochMilli(startMs).atZone(APP_ZONE));
            String endLabel = ongoing
                    ? "now"
                    : TIME_HM_FMT.format(Instant.ofEpochMilli(endMs).atZone(APP_ZONE));
            out.add(new PlaySession(
                    startMs,
                    endMs,
                    Math.round(durMs / 1000.0),
                    Math.round(avg * 10.0) / 10.0,
                    Math.round(max * 10.0) / 10.0,
                    ongoing,
                    startLabel,
                    endLabel
            ));
        }
        return out;
    }

    public static long computeDeviceOnSeconds(
            List<IndicationServiceV3.TimeSeriesPoint> points,
            long minBreakSec,
            long minSessionSec
    ) {
        if (points == null || points.isEmpty()) {
            return 0L;
        }
        List<IndicationServiceV3.TimeSeriesPoint> sorted = points.stream()
                .sorted(Comparator.comparingLong(IndicationServiceV3.TimeSeriesPoint::epochMs))
                .toList();
        long minBreakMs = minBreakSec * 1000L;
        long minSessionMs = minSessionSec * 1000L;
        long totalMs = 0L;
        long sStart = sorted.get(0).epochMs();
        long sEnd = sStart;
        for (int i = 1; i < sorted.size(); i++) {
            long t = sorted.get(i).epochMs();
            if (t - sEnd > minBreakMs) {
                if (sEnd - sStart >= minSessionMs) {
                    totalMs += (sEnd - sStart);
                }
                sStart = t;
            }
            sEnd = t;
        }
        if (sEnd - sStart >= minSessionMs) {
            totalMs += (sEnd - sStart);
        }
        return Math.round(totalMs / 1000.0);
    }

    private static List<TimelineBlock> buildTimelineBlocks(
            List<IndicationServiceV3.TimeSeriesPoint> points,
            List<PlaySession> gamingSessions,
            long dayStartMs
    ) {
        List<TimelineBlock> blocks = new ArrayList<>();
        if (points != null && !points.isEmpty()) {
            List<IndicationServiceV3.TimeSeriesPoint> sorted = points.stream()
                    .sorted(Comparator.comparingLong(IndicationServiceV3.TimeSeriesPoint::epochMs))
                    .toList();
            long minBreakMs = DEFAULT_MIN_BREAK_SEC * 1000L;
            long minSessionMs = DEFAULT_MIN_SESSION_SEC * 1000L;
            long sStart = sorted.get(0).epochMs();
            long sEnd = sStart;
            for (int i = 1; i < sorted.size(); i++) {
                long t = sorted.get(i).epochMs();
                if (t - sEnd > minBreakMs) {
                    if (sEnd - sStart >= minSessionMs) {
                        blocks.add(toTimelineBlock("ON", sStart, sEnd, dayStartMs));
                    }
                    sStart = t;
                }
                sEnd = t;
            }
            if (sEnd - sStart >= minSessionMs) {
                blocks.add(toTimelineBlock("ON", sStart, sEnd, dayStartMs));
            }
        }
        if (gamingSessions != null) {
            for (PlaySession s : gamingSessions) {
                blocks.add(toTimelineBlock("GAMING", s.startEpochMs(), s.endEpochMs(), dayStartMs));
            }
        }
        return blocks;
    }

    private static TimelineBlock toTimelineBlock(String type, long startMs, long endMs, long dayStartMs) {
        double startH = Math.max(0.0, Math.min(24.0, (startMs - dayStartMs) / 3_600_000.0));
        double durH = Math.max(0.02, Math.min(24.0 - startH, (endMs - startMs) / 3_600_000.0));
        return new TimelineBlock(type, startMs, endMs, Math.round(startH * 1000.0) / 1000.0, Math.round(durH * 1000.0) / 1000.0);
    }

    private static List<IndicationServiceV3.TimeSeriesPoint> slicePoints(
            List<IndicationServiceV3.TimeSeriesPoint> sortedPoints,
            long startMsInclusive,
            long endMsExclusive
    ) {
        if (sortedPoints == null || sortedPoints.isEmpty() || endMsExclusive <= startMsInclusive) {
            return List.of();
        }
        List<IndicationServiceV3.TimeSeriesPoint> out = new ArrayList<>();
        for (IndicationServiceV3.TimeSeriesPoint p : sortedPoints) {
            if (p.epochMs() < startMsInclusive) {
                continue;
            }
            if (p.epochMs() >= endMsExclusive) {
                break;
            }
            out.add(p);
        }
        return out;
    }

    private static ZonedDateTime toAppZoned(LocalDateTime utc) {
        return utc.atZone(ZoneOffset.UTC).withZoneSameInstant(APP_ZONE);
    }

    private PlaytimeConfig loadConfigLocked(String todayIso) {
        PlaytimeConfig cfg = new PlaytimeConfig();
        if (globalSettingRepository != null) {
            try {
                Optional<GlobalSetting> row = globalSettingRepository.findById(CONFIG_KEY);
                if (row.isPresent() && row.get().getValue() != null && !row.get().getValue().isBlank()) {
                    JsonNode node = objectMapper.readTree(row.get().getValue());
                    cfg.dailyLimitMinutes = node.path("dailyLimitMinutes").asInt(DEFAULT_DAILY_LIMIT_MINUTES);
                    cfg.autoShutdownEnabled = node.path("autoShutdownEnabled").asBoolean(true);
                    cfg.bonusDate = node.path("bonusDate").asText("");
                    cfg.bonusMinutesToday = node.path("bonusMinutesToday").asInt(0);
                    cfg.firedDate = node.path("firedDate").asText("");
                    if (node.has("firedDailyMilestones") && node.get("firedDailyMilestones").isArray()) {
                        for (JsonNode item : node.get("firedDailyMilestones")) {
                            cfg.firedDailyMilestones.add(item.asInt());
                        }
                    }
                    if (node.hasNonNull("manualShutdownAtEpochMs")) {
                        cfg.manualShutdownAtEpochMs = node.get("manualShutdownAtEpochMs").asLong();
                    }
                    if (node.has("firedManualMilestones") && node.get("firedManualMilestones").isArray()) {
                        for (JsonNode item : node.get("firedManualMilestones")) {
                            cfg.firedManualMilestones.add(item.asInt());
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to parse {} from global_settings: {}", CONFIG_KEY, e.getMessage());
            }
        }
        boolean dirty = false;
        if (!todayIso.equals(cfg.bonusDate)) {
            cfg.bonusDate = todayIso;
            cfg.bonusMinutesToday = 0;
            dirty = true;
        }
        if (!todayIso.equals(cfg.firedDate)) {
            cfg.firedDate = todayIso;
            cfg.firedDailyMilestones.clear();
            dirty = true;
        }
        if (dirty) {
            saveConfigLocked(cfg);
        }
        return cfg;
    }

    private void saveConfigLocked(PlaytimeConfig cfg) {
        if (globalSettingRepository == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(cfg);
            globalSettingRepository.save(GlobalSetting.builder()
                    .key(CONFIG_KEY)
                    .value(json)
                    .build());
        } catch (Exception e) {
            LOGGER.warn("Failed to save {} to global_settings: {}", CONFIG_KEY, e.getMessage());
        }
    }

    private static PlaytimeConfig copyConfig(PlaytimeConfig src) {
        PlaytimeConfig copy = new PlaytimeConfig();
        copy.dailyLimitMinutes = src.dailyLimitMinutes;
        copy.autoShutdownEnabled = src.autoShutdownEnabled;
        copy.bonusDate = src.bonusDate;
        copy.bonusMinutesToday = src.bonusMinutesToday;
        copy.firedDate = src.firedDate;
        copy.firedDailyMilestones = new LinkedHashSet<>(src.firedDailyMilestones);
        copy.manualShutdownAtEpochMs = src.manualShutdownAtEpochMs;
        copy.firedManualMilestones = new LinkedHashSet<>(src.firedManualMilestones);
        return copy;
    }
}
