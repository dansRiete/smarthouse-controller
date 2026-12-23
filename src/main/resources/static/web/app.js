(() => {
  'use strict';

  const urlParams = new URLSearchParams(window.location.search);
  const EMBED_MODE = urlParams.get('embed') || '';
  const IS_EMBED_ANDROID = EMBED_MODE === 'android';
  const POLL_ACTIVE_MS = 5000;
  const POLL_HIDDEN_MS = 30000;
  const MAX_BACKOFF_MS = 30000;
  const REQUESTER_ID = (urlParams.get('requesterId') || '').trim()
    || (IS_EMBED_ANDROID ? 'android-app' : 'web-desktop');
  const VOICE_SENDER = IS_EMBED_ANDROID ? 'Android' : 'Web';

  function auditUiAction(action, device = null, details = null) {
    if (!action) return;
    try {
      const payload = { action, requesterId: REQUESTER_ID };
      if (device) payload.device = device;
      if (details && Object.keys(details).length > 0) payload.details = details;
      fetch(`../panel/audit?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
        keepalive: true
      }).catch(() => {});
    } catch (_) {}
  }
  const GRAFANA_PORT = 30300;
  const GRAFANA_FULL_DASHBOARD_SLUG = '/smarthouse-1809-jackson-st/1809-jackson-st-hollywood-fl';
  const GRAFANA_PANEL_PATH = '/d-solo/smarthouse-panel/smarthouse-panel';
  const CHART_RANGES = new Set(['15m', '1h', '3h', '6h', '12h', '24h', '2d', '7d', '30d']);
  const CHART_PANELS = {
    temp: [1],
    ah: [2],
    'temp-ah': [1],
    co2: [3],
    out: [12],
    'out-wind': [12]
  };
  const DEFAULT_REF_TEMP_C = 23.5;
  const DEH_AH_REVEAL_MS = 5000;

  const savedRange = localStorage.getItem('web.chartRange') || '6h';
  const savedOutRange = localStorage.getItem('web.outChartRange') || '24h';

  const state = {
    data: null,
    activeTab: 'controls',
    chartMode: 'temp',
    chartRange: CHART_RANGES.has(savedRange) ? savedRange : '6h',
    outChartRange: CHART_RANGES.has(savedOutRange) ? savedOutRange : '24h',
    showWeatherSidebar: false,
    weatherForecast: null,
    homeWeatherForecast: null,
    weatherLocation: null,
    tripMode: false,
    weatherExpanded: false,
    weatherSelectedDayIdx: 0,
    weatherFetchSeq: 0,
    weatherSearchResults: [],
    weatherSearchTimer: null,
    weatherSearchOpen: false,
    weatherSearchLoading: false,
    weatherSearchSeq: 0,
    weatherRecentLocations: [],
    lightsData: null,
    lightsLitCount: 0,
    lightsPollTimer: null,
    lightsSliderDragging: false,
    lightsSliderTimers: {},
    gadgetsSummary: null,
    gadgetsDetail: null,
    gadgetsPollTimer: null,
    weatherFetchedAt: 0,
    weatherLoading: false,
    useFahrenheit: localStorage.getItem('web.useFahrenheit') !== 'false',
    backoffMs: POLL_ACTIVE_MS,
    pollTimer: null,
    lockTargetCode: null,
    lockPendingUntilMs: null,
    lockDebounceTimer: null,
    pendingAcSettingC: null,
    pendingAcUnlock: false,
    acDebounceTimer: null,
    pendingDehSettingAh: null,
    pendingDehUnlock: false,
    dehDebounceTimer: null,
    showDehAhUntilMs: 0,
    dehAhHideTimer: null,
    intercomOpen: false,
    intercomMessages: [],
    intercomRecipients: [],
    selectedRecipientId: null,
    intercomDismissedId: null,
    playingMsgId: null,
    playingAudio: null,
    isRecording: false,
    mediaRecorder: null,
    mediaStream: null,
    audioCtx: null,
    meterRaf: null,
    recChunks: [],
    recStartedAt: 0,
    recTimerInterval: null,
    outChartData: null,
    outChartKey: null,
    outChartSeq: 0,
    outChartHoverX: null,
    outChartHoverCard: null,
    outChartsStacked: false,
    outChartLoading: false,
    indoorChartData: null,
    indoorChartKey: null,
    indoorChartSeq: 0,
    indoorChartLoading: false,
    indoorChartHoverX: null,
    indoorPollTimer: null,
    homeChartsData: { temp: null, ah: null, co2: null },
    homeChartsKey: null,
    homeChartsSeq: 0,
    homeChartsLoading: false,
    homeChartsPollTimer: null,
    homeChartsHoverX: null,
    homeChartsHoverMetric: null
  };

  const el = {
    clockTime: document.getElementById('clockTime'),
    clockDate: document.getElementById('clockDate'),
    androidMenuBtn: document.getElementById('androidMenuBtn'),
    outdoorBadge: document.getElementById('outdoorBadge'),
    connDot: document.getElementById('connDot'),
    lastUpdated: document.getElementById('lastUpdated'),
    unitToggleBtn: document.getElementById('unitToggleBtn'),
    grafanaLink: document.getElementById('grafanaLink'),
    homeChartsSection: document.getElementById('homeChartsSection'),
    homeChartRangeGroup: document.getElementById('homeChartRangeGroup'),
    homeChartsRefreshBtn: document.getElementById('homeChartsRefreshBtn'),
    homeChartsStack: document.getElementById('homeChartsStack'),

    acCard: document.getElementById('acCard'),
    acStatusPill: document.getElementById('acStatusPill'),
    acModeSwitch: document.getElementById('acModeSwitch'),
    acModeTempBtn: document.getElementById('acModeTempBtn'),
    acModeAhBtn: document.getElementById('acModeAhBtn'),
    acModeLabel: document.getElementById('acModeLabel'),
    acOffBtn: document.getElementById('acOffBtn'),
    acLockBtn: document.getElementById('acLockBtn'),
    acLockLabel: document.getElementById('acLockLabel'),
    acDoorBannerWrap: document.getElementById('acDoorBannerWrap'),
    acDoorBanner: document.getElementById('acDoorBanner'),
    acDoorCancelBtn: document.getElementById('acDoorCancelBtn'),
    acFreshAirBanner: document.getElementById('acFreshAirBanner'),
    acActualValue: document.getElementById('acActualValue'),
    acActualUnit: document.getElementById('acActualUnit'),
    acSetValue: document.getElementById('acSetValue'),
    acHystBar: document.getElementById('acHystBar'),
    acLowDelta: document.getElementById('acLowDelta'),
    acOffAtLabel: document.getElementById('acOffAtLabel'),
    acOnAtLabel: document.getElementById('acOnAtLabel'),
    acHighDelta: document.getElementById('acHighDelta'),
    acHystIndicator: document.getElementById('acHystIndicator'),
    acDownBtn: document.getElementById('acDownBtn'),
    acUpBtn: document.getElementById('acUpBtn'),
    acPowerBtn: document.getElementById('acPowerBtn'),
    roomTempRow: document.getElementById('roomTempRow'),

    dehCard: document.getElementById('dehCard'),
    dehControlBadge: document.getElementById('dehControlBadge'),
    dehStatusPill: document.getElementById('dehStatusPill'),
    dehQuietPill: document.getElementById('dehQuietPill'),
    dehOffBtn: document.getElementById('dehOffBtn'),
    dehLockBtn: document.getElementById('dehLockBtn'),
    dehLockLabel: document.getElementById('dehLockLabel'),
    dehDoorBanner: document.getElementById('dehDoorBanner'),
    dehBucketAlert: document.getElementById('dehBucketAlert'),
    dehHeroRow: document.getElementById('dehHeroRow'),
    dehActualRh: document.getElementById('dehActualRh'),
    dehActualAh: document.getElementById('dehActualAh'),
    dehTargetStrip: document.getElementById('dehTargetStrip'),
    dehSetValue: document.getElementById('dehSetValue'),
    dehSetAh: document.getElementById('dehSetAh'),
    dehHystBar: document.getElementById('dehHystBar'),
    dehLowDelta: document.getElementById('dehLowDelta'),
    dehOffAtLabel: document.getElementById('dehOffAtLabel'),
    dehOnAtLabel: document.getElementById('dehOnAtLabel'),
    dehHighDelta: document.getElementById('dehHighDelta'),
    dehHystIndicator: document.getElementById('dehHystIndicator'),
    dehDownBtn: document.getElementById('dehDownBtn'),
    dehUpBtn: document.getElementById('dehUpBtn'),
    dehPowerBtn: document.getElementById('dehPowerBtn'),
    fanPowerBtn: document.getElementById('fanPowerBtn'),
    roomHumRow: document.getElementById('roomHumRow'),

    co2Card: document.getElementById('co2Card'),
    co2QualityPill: document.getElementById('co2QualityPill'),
    co2List: document.getElementById('co2List'),
    ventilatedSection: document.getElementById('ventilatedSection'),
    ventilatedAge: document.getElementById('ventilatedAge'),

    controlsView: document.getElementById('controlsView'),
    brandHomeBtn: document.getElementById('brandHomeBtn'),
    gadgetsBtn: document.getElementById('gadgetsBtn'),
    gadgetsDot: document.getElementById('gadgetsDot'),
    gadgetsView: document.getElementById('gadgetsView'),
    gadgetsStatusPill: document.getElementById('gadgetsStatusPill'),
    gadgetsLiveTelemetry: document.getElementById('gadgetsLiveTelemetry'),
    gadgetsAutoToggleBtn: document.getElementById('gadgetsAutoToggleBtn'),
    gadgetsBonus15Btn: document.getElementById('gadgetsBonus15Btn'),
    gadgetsCancelCountdownBtn: document.getElementById('gadgetsCancelCountdownBtn'),
    gadgetsPowerOffBtn: document.getElementById('gadgetsPowerOffBtn'),
    gadgetsBody: document.getElementById('gadgetsBody'),
    gadgetShutdownModal: document.getElementById('gadgetShutdownModal'),
    gadgetShutdownCloseBtn: document.getElementById('gadgetShutdownCloseBtn'),
    gadgetShutdownStatusMain: document.getElementById('gadgetShutdownStatusMain'),
    gadgetShutdownAbortBtn: document.getElementById('gadgetShutdownAbortBtn'),
    gadgetShutdownCancelModalBtn: document.getElementById('gadgetShutdownCancelModalBtn'),
    tripBtn: document.getElementById('tripBtn'),
    lightsBtn: document.getElementById('lightsBtn'),
    lightsView: document.getElementById('lightsView'),
    lightsSummaryPill: document.getElementById('lightsSummaryPill'),
    lightsAutoPill: document.getElementById('lightsAutoPill'),
    lightsAllOnBtn: document.getElementById('lightsAllOnBtn'),
    lightsAllOffBtn: document.getElementById('lightsAllOffBtn'),
    lightsUnlockBtn: document.getElementById('lightsUnlockBtn'),
    lightsGrid: document.getElementById('lightsGrid'),
    settingsBtn: document.getElementById('settingsBtn'),
    settingsView: document.getElementById('settingsView'),
    settingsBackBtn: document.getElementById('settingsBackBtn'),
    setAcBandPill: document.getElementById('setAcBandPill'),
    setAcHystOnVal: document.getElementById('setAcHystOnVal'),
    setAcHystOnSub: document.getElementById('setAcHystOnSub'),
    setAcHystOffVal: document.getElementById('setAcHystOffVal'),
    setAcHystOffSub: document.getElementById('setAcHystOffSub'),
    setAcMinOnVal: document.getElementById('setAcMinOnVal'),
    setAcMinOffVal: document.getElementById('setAcMinOffVal'),
    setAcStepSub: document.getElementById('setAcStepSub'),
    setAcStepGroup: document.getElementById('setAcStepGroup'),
    setDehBandPill: document.getElementById('setDehBandPill'),
    setDehHystOnVal: document.getElementById('setDehHystOnVal'),
    setDehHystOnSub: document.getElementById('setDehHystOnSub'),
    setDehHystOffVal: document.getElementById('setDehHystOffVal'),
    setDehHystOffSub: document.getElementById('setDehHystOffSub'),
    setDehMinOnVal: document.getElementById('setDehMinOnVal'),
    setDehMinOffVal: document.getElementById('setDehMinOffVal'),
    setDehStepGroup: document.getElementById('setDehStepGroup'),
    chartsView: document.getElementById('chartsView'),
    weatherCard: document.getElementById('weatherCard'),
    weatherSearchWrap: document.getElementById('weatherSearchWrap'),
    weatherLocBar: document.getElementById('weatherLocBar'),
    weatherSearchInput: document.getElementById('weatherSearchInput'),
    weatherLocTime: document.getElementById('weatherLocTime'),
    weatherSearchClearBtn: document.getElementById('weatherSearchClearBtn'),
    weatherHomeBtn: document.getElementById('weatherHomeBtn'),
    weatherSearchMenu: document.getElementById('weatherSearchMenu'),
    weatherBody: document.getElementById('weatherBody'),
    chartsGrid: document.getElementById('chartsGrid'),
    chartRangeDropdown: document.getElementById('chartRangeDropdown'),
    chartRangeBtn: document.getElementById('chartRangeBtn'),
    chartRangeMenu: document.getElementById('chartRangeMenu'),
    chartsRefreshBtn: document.getElementById('chartsRefreshBtn'),

    lockModal: document.getElementById('lockModal'),
    lockModalTitle: document.getElementById('lockModalTitle'),
    lockCloseXBtn: document.getElementById('lockCloseXBtn'),
    lockStatusBox: document.getElementById('lockStatusBox'),
    lockStatusMain: document.getElementById('lockStatusMain'),
    lockStatusSub: document.getElementById('lockStatusSub'),
    lockUnlockBtn: document.getElementById('lockUnlockBtn'),
    lockDoneBtn: document.getElementById('lockDoneBtn'),
    intercomBtn: document.getElementById('intercomBtn'),
    intercomDot: document.getElementById('intercomDot'),
    voiceBanner: document.getElementById('voiceBanner'),
    voiceBannerPlayIcon: document.getElementById('voiceBannerPlayIcon'),
    voiceBannerTitle: document.getElementById('voiceBannerTitle'),
    voiceBannerSub: document.getElementById('voiceBannerSub'),
    voiceBannerPlayBtn: document.getElementById('voiceBannerPlayBtn'),
    voiceBannerReplyBtn: document.getElementById('voiceBannerReplyBtn'),
    voiceBannerCloseBtn: document.getElementById('voiceBannerCloseBtn'),
    intercomModal: document.getElementById('intercomModal'),
    intercomCloseBtn: document.getElementById('intercomCloseBtn'),
    intercomThread: document.getElementById('intercomThread'),
    intercomRecipients: document.getElementById('intercomRecipients'),
    intercomRecordBtn: document.getElementById('intercomRecordBtn'),
    intercomRecordLabel: document.getElementById('intercomRecordLabel'),
    intercomRecordingBox: document.getElementById('intercomRecordingBox'),
    intercomRecTimer: document.getElementById('intercomRecTimer'),
    intercomRecTarget: document.getElementById('intercomRecTarget'),
    intercomMeter: document.getElementById('intercomMeter'),
    intercomCancelRecBtn: document.getElementById('intercomCancelRecBtn'),
    intercomSendRecBtn: document.getElementById('intercomSendRecBtn'),
    toast: document.getElementById('toast')
  };

  function cToF(c) {
    return c * 9.0 / 5.0 + 32.0;
  }

  function fToC(f) {
    return Math.round(((f - 32.0) * 5.0 / 9.0) * 100) / 100;
  }

  // Saturation absolute humidity (g/m³),
  // matching TempUtils.calculateAbsoluteHumidity / calculateRelativeHumidityV2:
  // ah = 6.112 * exp(17.67 * T / (243.5 + T)) * rh * 2.1674 / (273.15 + T)
  function satAhAtTempC(tempC) {
    const es = 6.112 * Math.exp((17.67 * tempC) / (tempC + 243.5));
    return (216.74 * es) / (273.15 + tempC);
  }

  function ahToRh(ah, tempC) {
    if (ah == null || tempC == null) return null;
    const sat = satAhAtTempC(tempC);
    if (sat <= 0) return null;
    return Math.max(0, Math.min(100, (ah / sat) * 100.0));
  }

  function rhToAh(rh, tempC) {
    const sat = satAhAtTempC(tempC);
    return Math.round(((rh / 100.0) * sat) * 100) / 100;
  }

  function resolveDehRefTempC() {
    const ac = state.data && state.data.appliances && state.data.appliances.AC;
    if (ac && ac.setting != null) return ac.setting;
    if (ac && ac.actual != null) return ac.actual;
    return DEFAULT_REF_TEMP_C;
  }

  function resolveLiveIndoorTempC() {
    const ac = state.data && state.data.appliances && state.data.appliances.AC;
    if (ac && ac.actual != null) return ac.actual;
    return resolveDehRefTempC();
  }

  function formatTemp(celsius, decimals = 1) {
    if (celsius == null) return '--';
    const val = state.useFahrenheit ? cToF(celsius) : celsius;
    return val.toFixed(decimals);
  }

  function tempUnit() {
    return state.useFahrenheit ? '°F' : '°C';
  }

  function formatAhShort(v) {
    if (v == null) return '--';
    return Number(Number(v).toFixed(2)).toString();
  }

  function getAcSettingStep(d = state.data) {
    const v = d && Number(d.acSettingStep);
    return (v === 0.25 || v === 0.5 || v === 1) ? v : 0.5;
  }

  function getDehSettingStep(d = state.data) {
    const v = d && Number(d.dehSettingStep);
    return (v === 0.1 || v === 0.25 || v === 0.5 || v === 1) ? v : 0.25;
  }

  function formatAcSetpoint(celsius) {
    if (celsius == null) return '--';
    if (state.useFahrenheit) {
      const step = getAcSettingStep();
      const dec = step === 0.25 ? 2 : (step === 0.5 ? 1 : 0);
      return Number(cToF(celsius).toFixed(dec)).toString();
    }
    return Number(Number(celsius).toFixed(2)).toString();
  }

  function formatDuration(seconds) {
    if (seconds == null || seconds <= 0) return '';
    const mins = Math.max(1, Math.round(seconds / 60));
    if (mins < 60) return `${mins}m`;
    const h = Math.floor(mins / 60);
    const m = mins % 60;
    return m > 0 ? `${h}h ${m}m` : `${h}h`;
  }

  function parseUtcIso(str) {
    if (!str || typeof str !== 'string') return null;
    const iso = str.endsWith('Z') ? str : `${str}Z`;
    const ms = Date.parse(iso);
    return Number.isNaN(ms) ? null : ms;
  }

  function formatVentilatedAge(lastVentUtcStr, serverTimeUtcStr, roomLabel) {
    const ventMs = parseUtcIso(lastVentUtcStr);
    if (ventMs == null) {
      return { text: '> 14 days ago', fresh: false, old: true, tooltip: 'No <600 ppm reading in last 14 days' };
    }
    const nowMs = parseUtcIso(serverTimeUtcStr) ?? Date.now();
    const diffMinutes = Math.max(0, Math.floor((nowMs - ventMs) / 60000));
    const localTime = new Date(ventMs).toLocaleString([], {
      weekday: 'short', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit'
    });
    const who = roomLabel ? `${roomLabel} · ` : '';

    if (diffMinutes < 1) {
      return { text: 'Now', fresh: true, old: false, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    if (diffMinutes === 1) {
      return { text: '1 minute ago', fresh: true, old: false, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    if (diffMinutes < 60) {
      return { text: `${diffMinutes} minutes ago`, fresh: true, old: false, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    const hours = Math.floor(diffMinutes / 60);
    if (hours === 1) {
      return { text: '1 hour ago', fresh: false, old: false, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    if (hours < 24) {
      return { text: `${hours} hours ago`, fresh: false, old: false, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    const days = Math.floor(hours / 24);
    if (days === 1) {
      return { text: '1 day ago', fresh: false, old: true, tooltip: `Last <600 ppm: ${who}${localTime}` };
    }
    return { text: `${days} days ago`, fresh: false, old: true, tooltip: `Last <600 ppm: ${who}${localTime}` };
  }

  function applianceLabel(code) {
    return code === 'DEH' ? 'DEHUMIDIFIER' : code;
  }

  function showToast(msg) {
    el.toast.textContent = msg;
    el.toast.classList.remove('hidden');
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => el.toast.classList.add('hidden'), 2600);
  }

  function updateClock() {
    const now = new Date();
    el.clockTime.textContent = now.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
    el.clockDate.textContent = now.toLocaleDateString([], { weekday: 'short', month: 'short', day: 'numeric' });
  }

  function setConnStatus(ok) {
    el.connDot.className = 'conn-dot ' + (ok ? 'conn-ok' : 'conn-err');
    if (ok) {
      const now = new Date();
      el.lastUpdated.textContent = `Updated ${now.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' })}`;
    } else {
      el.lastUpdated.textContent = 'Offline — retrying...';
    }
  }

  function basePollInterval() {
    return document.hidden ? POLL_HIDDEN_MS : POLL_ACTIVE_MS;
  }

  async function fetchState() {
    clearTimeout(state.pollTimer);
    try {
      const resp = await fetch('../panel/state', { cache: 'no-store' });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const nextData = await resp.json();
      // Preserve in-flight optimistic stepper values if a background poll returns mid-debounce
      if (state.pendingAcSettingC != null && nextData.appliances && nextData.appliances.AC) {
        const ac = nextData.appliances.AC;
        ac.setting = state.pendingAcSettingC;
        if (state.pendingAcUnlock) {
          ac.locked = false;
          ac.lockedUntilUtc = null;
          ac.lockedRemainingSeconds = null;
        }
        if (ac.state === 'ON' && ac.hysteresisOff != null) {
          ac.target = ac.setting - ac.hysteresisOff;
        } else if (ac.hysteresisOn != null) {
          ac.target = ac.setting + ac.hysteresisOn;
        }
      }
      if (state.pendingDehSettingAh != null && nextData.appliances && nextData.appliances.DEH) {
        const deh = nextData.appliances.DEH;
        deh.setting = state.pendingDehSettingAh;
        if (state.pendingDehUnlock) {
          deh.locked = false;
          deh.lockedUntilUtc = null;
          deh.lockedRemainingSeconds = null;
        }
        if (deh.state === 'ON' && deh.hysteresisOff != null) {
          deh.target = deh.setting - deh.hysteresisOff;
        } else if (deh.hysteresisOn != null) {
          deh.target = deh.setting + deh.hysteresisOn;
        }
      }
      state.data = nextData;
      state.backoffMs = basePollInterval();
      setConnStatus(true);
      render();
    } catch (err) {
      setConnStatus(false);
      state.backoffMs = Math.min(state.backoffMs * 2, MAX_BACKOFF_MS);
    } finally {
      state.pollTimer = setTimeout(fetchState, state.backoffMs);
    }
  }

  async function patchApplianceRaw(code, body) {
    const resp = await fetch(`../appliances/${encodeURIComponent(code)}?requesterId=${REQUESTER_ID}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    return resp;
  }

  async function patchAppliance(code, body) {
    try {
      await patchApplianceRaw(code, body);
      await fetchState();
    } catch (err) {
      showToast(`Failed to update ${applianceLabel(code)}`);
    }
  }

  function isLockedByDoor(code) {
    const door = state.data && state.data.balconyDoor;
    if (!door) return false;
    if (code === 'AC') return Boolean(door.acLockedByDoor);
    if (code === 'DEH') return Boolean(door.dehLockedByDoor);
    return false;
  }

  function isApplianceOffLocked(app, code) {
    return Boolean(app && app.state !== 'ON' && app.locked && !app.lockedUntilUtc && !isLockedByDoor(code));
  }

  async function toggleOffAndLockIndefinitely(code) {
    const app = state.data && state.data.appliances && state.data.appliances[code];
    if (isApplianceOffLocked(app, code)) {
      try {
        await patchApplianceRaw(code, { locked: false, lockedUntil: 'null' });
        await fetchState();
        showToast(`${applianceLabel(code)} resumed`);
      } catch (err) {
        showToast(`Failed to resume ${applianceLabel(code)}`);
      }
      return;
    }
    try {
      await patchApplianceRaw(code, { state: 'OFF' });
      await patchApplianceRaw(code, { locked: true, lockedUntil: 'null' });
      await fetchState();
      showToast(`${applianceLabel(code)} turned off & locked`);
    } catch (err) {
      showToast(`Failed to turn off ${applianceLabel(code)}`);
    }
  }

  function getAcControlMode(d = state.data) {
    return (d && d.acControlMode === 'AH') ? 'AH' : 'TEMP';
  }

  function adjustAcSetting(direction) {
    if (getAcControlMode() === 'AH') return;
    const ac = state.data && state.data.appliances && state.data.appliances.AC;
    if (!ac || ac.setting == null) return;

    const shouldUnlock = state.pendingAcUnlock || isApplianceOffLocked(ac, 'AC');
    const step = getAcSettingStep();
    const dir = direction === '+' ? 1 : -1;
    const baseC = state.pendingAcSettingC != null ? state.pendingAcSettingC : ac.setting;
    let nextC;
    if (state.useFahrenheit) {
      const currentF = Math.round(cToF(baseC) / step) * step;
      const nextF = Math.max(55, Math.min(86, Math.round((currentF + dir * step) * 100) / 100));
      nextC = fToC(nextF);
    } else {
      const currentC = Math.round(baseC / step) * step;
      nextC = Math.max(15, Math.min(30, Math.round((currentC + dir * step) * 100) / 100));
    }

    state.pendingAcSettingC = nextC;
    state.pendingAcUnlock = shouldUnlock;
    ac.setting = nextC;
    if (shouldUnlock) {
      ac.locked = false;
      ac.lockedUntilUtc = null;
      ac.lockedRemainingSeconds = null;
    }
    if (ac.state === 'ON' && ac.hysteresisOff != null) {
      ac.target = nextC - ac.hysteresisOff;
    } else if (ac.hysteresisOn != null) {
      ac.target = nextC + ac.hysteresisOn;
    }
    render();

    clearTimeout(state.acDebounceTimer);
    state.acDebounceTimer = setTimeout(async () => {
      const toSend = state.pendingAcSettingC;
      const unlock = state.pendingAcUnlock;
      state.pendingAcSettingC = null;
      state.pendingAcUnlock = false;
      const body = unlock
        ? { setting: toSend, locked: false, lockedUntil: 'null' }
        : { setting: toSend };
      await patchAppliance('AC', body);
    }, 280);
  }

  function adjustDehSetting(direction) {
    const deh = state.data && state.data.appliances && state.data.appliances.DEH;
    if (!deh || deh.setting == null) return;

    const shouldUnlock = state.pendingDehUnlock || isApplianceOffLocked(deh, 'DEH');
    const step = getDehSettingStep();
    const dir = direction === '+' ? 1 : -1;
    const baseAh = state.pendingDehSettingAh != null ? state.pendingDehSettingAh : deh.setting;
    const nextAh = Math.max(4.0, Math.min(20.0, Math.round((baseAh + dir * step) * 100) / 100));

    state.pendingDehSettingAh = nextAh;
    state.pendingDehUnlock = shouldUnlock;
    state.showDehAhUntilMs = Date.now() + DEH_AH_REVEAL_MS;
    clearTimeout(state.dehAhHideTimer);
    state.dehAhHideTimer = setTimeout(() => {
      state.showDehAhUntilMs = 0;
      render();
    }, DEH_AH_REVEAL_MS);
    deh.setting = nextAh;
    if (shouldUnlock) {
      deh.locked = false;
      deh.lockedUntilUtc = null;
      deh.lockedRemainingSeconds = null;
    }
    if (deh.state === 'ON' && deh.hysteresisOff != null) {
      deh.target = nextAh - deh.hysteresisOff;
    } else if (deh.hysteresisOn != null) {
      deh.target = nextAh + deh.hysteresisOn;
    }
    render();

    clearTimeout(state.dehDebounceTimer);
    state.dehDebounceTimer = setTimeout(async () => {
      const toSend = state.pendingDehSettingAh;
      const unlock = state.pendingDehUnlock;
      state.pendingDehSettingAh = null;
      state.pendingDehUnlock = false;
      const body = unlock
        ? { setting: toSend, locked: false, lockedUntil: 'null' }
        : { setting: toSend };
      await patchAppliance('DEH', body);
    }, 280);
  }

  function isServerQuietHours(serverTimeLocal) {
    if (typeof serverTimeLocal === 'string' && serverTimeLocal.includes('T')) {
      const hourStr = serverTimeLocal.split('T')[1].slice(0, 2);
      const h = parseInt(hourStr, 10);
      if (!Number.isNaN(h)) {
        return h >= 22 || h < 9;
      }
    }
    const h = new Date().getHours();
    return h >= 22 || h < 9;
  }

  function updateHystBar(els, lowVal, setVal, highVal, actualVal, baseCls, isOffLocked, lowDeltaText, highDeltaText, trendDirection) {
    els.bar.classList.toggle('is-off-locked', isOffLocked);
    const span = (highVal != null && lowVal != null) ? (highVal - lowVal) : 0;

    els.lowDelta.classList.add('hidden');
    els.highDelta.classList.add('hidden');

    if (actualVal == null || span <= 0) {
      els.indicator.className = `hyst-indicator ${baseCls} hidden`;
      return;
    }

    const dirCls = trendDirection === 'FLAT'
      ? 'dir-flat'
      : (trendDirection === 'DOWN' ? 'dir-down' : 'dir-up');
    const eps = 0.001;
    if (actualVal <= lowVal + eps) {
      els.indicator.style.left = '';
      els.indicator.className = `hyst-indicator ${baseCls} ${dirCls} at-end-left`;
      if (actualVal < lowVal - eps && lowDeltaText) {
        els.lowDelta.textContent = lowDeltaText;
        els.lowDelta.classList.remove('hidden');
      }
      return;
    }

    if (actualVal >= highVal - eps) {
      els.indicator.style.left = '';
      els.indicator.className = `hyst-indicator ${baseCls} ${dirCls} at-end-right`;
      if (actualVal > highVal + eps && highDeltaText) {
        els.highDelta.textContent = highDeltaText;
        els.highDelta.classList.remove('hidden');
      }
      return;
    }

    const pct = Math.max(0, Math.min(100, ((actualVal - lowVal) / span) * 100));
    els.indicator.style.left = `${pct.toFixed(1)}%`;
    els.indicator.className = `hyst-indicator ${baseCls} ${dirCls}`;
  }

  function render() {
    const d = state.data;
    if (!d) return;

    el.unitToggleBtn.textContent = state.useFahrenheit ? '°C' : '°F';

    if (d.lights && typeof d.lights.litCount === 'number') {
      state.lightsLitCount = d.lights.litCount;
      updateLightsButton();
    }
    if (d.gadgets) {
      state.gadgetsSummary = d.gadgets;
      updateGadgetsButton();
    }

    // Outdoor badge: OUT 80°F (27°C) · 75% (21g) — integer outdoor temps
    if (d.outdoor && d.outdoor.temp != null) {
      const fStr = Math.round(cToF(d.outdoor.temp));
      const cStr = Math.round(d.outdoor.temp);
      let humHtml = '';
      if (d.outdoor.rh != null) {
        humHtml = ` <span class="chip-sep">·</span> <span class="chip-hi">${Math.round(d.outdoor.rh)}%</span>`;
        if (d.outdoor.ah != null) {
          humHtml += ` <span class="chip-dim">(${Math.round(d.outdoor.ah)}g)</span>`;
        }
      } else if (d.outdoor.ah != null) {
        humHtml = ` <span class="chip-sep">·</span> <span class="chip-dim">${Math.round(d.outdoor.ah)}g</span>`;
      }
      const wxIconHtml = d.weather && d.weather.icon
        ? `<span class="chip-wx-icon" aria-hidden="true">${weatherSvg(d.weather.icon, 18)}</span>`
        : '';
      if (IS_EMBED_ANDROID) {
        const primaryTemp = state.useFahrenheit ? `${fStr}°F` : `${cStr}°C`;
        el.outdoorBadge.innerHTML = `${wxIconHtml}<span class="chip-dim">OUT</span> <span class="chip-hi">${primaryTemp}</span>${humHtml}`;
      } else {
        el.outdoorBadge.innerHTML = `${wxIconHtml}<span class="chip-dim">OUT</span> <span class="chip-hi">${fStr}°F</span> <span class="chip-dim">(${cStr}°C)</span>${humHtml}`;
      }
      if (d.weather && d.weather.condition) {
        const rainTxt = d.weather.todayRainProb != null ? ` · Rain ${d.weather.todayRainProb}%` : '';
        el.outdoorBadge.title = `${d.weather.condition}${rainTxt}`;
      }
      el.outdoorBadge.classList.remove('hidden');
    } else {
      el.outdoorBadge.classList.add('hidden');
    }

    const freshAirMatch = isFreshAirMatch(d.outdoor, d.appliances && d.appliances.AC, d.appliances && d.appliances.DEH);
    el.outdoorBadge.classList.toggle('chip-ideal', freshAirMatch);
    if (el.acFreshAirBanner) {
      el.acFreshAirBanner.classList.toggle('hidden', !freshAirMatch);
    }

    const refTempC = resolveDehRefTempC();
    const liveTempC = resolveLiveIndoorTempC();

    const acMode = getAcControlMode(d);
    const isAcAhMode = acMode === 'AH';

    // AC card
    const ac = d.appliances && d.appliances.AC;
    if (ac) {
      const isOn = ac.state === 'ON';
      const isOffLocked = isApplianceOffLocked(ac, 'AC');
      el.acCard.classList.toggle('state-on', isOn);
      el.acCard.classList.toggle('ac-mode-ah', isAcAhMode);
      el.acModeTempBtn?.classList.toggle('active', !isAcAhMode);
      el.acModeAhBtn?.classList.toggle('active', isAcAhMode);
      el.acDownBtn.disabled = isAcAhMode;
      el.acUpBtn.disabled = isAcAhMode;
      if (el.acModeLabel) {
        el.acModeLabel.textContent = isAcAhMode ? 'AH → AC' : 'TEMP → AC';
        el.acModeLabel.classList.toggle('is-ah', isAcAhMode);
        el.acModeLabel.title = isAcAhMode
          ? 'AC controlled by humidity (min 20°C / 68°F)'
          : 'AC controlled by temperature';
      }
      el.acActualValue.textContent = formatTemp(ac.actual, 1);
      el.acActualUnit.textContent = tempUnit();
      el.acSetValue.textContent = ac.setting != null
        ? `${formatAcSetpoint(ac.setting)}${tempUnit()}`
        : '--';
      const acLow = ac.setting != null ? ac.setting - (ac.hysteresisOff ?? 0.5) : null;
      const acHigh = ac.setting != null ? ac.setting + (ac.hysteresisOn ?? 0.5) : null;
      el.acOffAtLabel.textContent = acLow != null ? `${formatTemp(acLow, 1)}°` : '--°';
      el.acOnAtLabel.textContent = acHigh != null ? `${formatTemp(acHigh, 1)}°` : '--°';
      let acLowDeltaText = '';
      let acHighDeltaText = '';
      if (ac.actual != null && acLow != null && ac.actual < acLow) {
        const diff = state.useFahrenheit ? (cToF(acLow) - cToF(ac.actual)) : (acLow - ac.actual);
        if (diff >= 0.05) acLowDeltaText = `-${diff.toFixed(1)}°`;
      } else if (ac.actual != null && acHigh != null && ac.actual > acHigh) {
        const diff = state.useFahrenheit ? (cToF(ac.actual) - cToF(acHigh)) : (ac.actual - acHigh);
        if (diff >= 0.05) acHighDeltaText = `+${diff.toFixed(1)}°`;
      }
      updateHystBar(
        {
          bar: el.acHystBar, indicator: el.acHystIndicator,
          lowDelta: el.acLowDelta, highDelta: el.acHighDelta
        },
        acLow, ac.setting, acHigh, ac.actual,
        'ind-ac', isOffLocked || isAcAhMode, acLowDeltaText, acHighDeltaText,
        ac.trendDirection || 'FLAT'
      );

      if (isOffLocked) {
        el.acStatusPill.className = 'status-pill hidden';
      } else if (isOn) {
        el.acStatusPill.textContent = isAcAhMode ? 'COOLING · AH' : 'COOLING';
        el.acStatusPill.className = 'status-pill status-cooling';
      } else {
        el.acStatusPill.textContent = isAcAhMode ? 'IDLE · AH' : 'IDLE';
        el.acStatusPill.className = 'status-pill status-idle';
      }

      el.acPowerBtn.textContent = isOn ? 'AC ON' : 'AC OFF';
      el.acPowerBtn.className = 'power-btn' + (isOn ? ' is-on-ac' : '');
      el.acOffBtn.classList.toggle('is-off-locked', isOffLocked);
      el.acOffBtn.title = isOffLocked ? 'Resume AC auto control (unlock)' : 'Turn off AC and lock indefinitely';

      renderLockButton(el.acLockBtn, el.acLockLabel, ac, isOffLocked);
    }

    // Separate door banners on AC and DEH cards
    const dehForBanner = d.appliances && d.appliances.DEH;
    renderDoorBanners(d.balconyDoor, liveTempC, dehForBanner ? dehForBanner.actual : null);

    // Room mini chips (AC = temps, DEH = RH%) + CO2 + Last ventilated
    const rooms = d.rooms || [];
    el.roomTempRow.innerHTML = rooms.map(r => `
      <div class="room-mini${r.stale ? ' stale' : ''}">
        <span class="room-mini-name">${escapeHtml(r.label)}</span>
        <span class="room-mini-val">${formatTemp(r.temp, 1)}°</span>
      </div>
    `).join('');

    el.roomHumRow.innerHTML = rooms.map(r => {
      const rhText = r.rh != null ? `${Math.round(r.rh)}%` : '--%';
      const ahTip = r.ah != null ? `AH ${r.ah.toFixed(1)} g/m³` : '';
      return `
        <div class="room-mini${r.stale ? ' stale' : ''}" title="${escapeHtml(ahTip)}">
          <span class="room-mini-name">${escapeHtml(r.label)}</span>
          <span class="room-mini-val">${rhText}</span>
        </div>
      `;
    }).join('');

    renderCo2(rooms);
    renderVentilated(rooms, d.serverTimeUtc);
    updateClimateFrame();
    if (state.activeTab === 'settings') {
      renderSettings();
    }

    // DEH + FAN card (pure % display, AH-backed logic)
    const deh = d.appliances && d.appliances.DEH;
    if (deh) {
      const isOn = deh.state === 'ON';
      el.dehCard.classList.toggle('state-on', isOn);
      el.dehCard.classList.toggle('ac-humidity-mode', isAcAhMode);
      el.dehCard.classList.toggle('alert-active', Boolean(d.dehBucketFullSuspected));
      el.dehBucketAlert.classList.toggle('hidden', !d.dehBucketFullSuspected);
      el.dehControlBadge?.classList.toggle('hidden', !isAcAhMode);
      const isQuiet = isServerQuietHours(d.serverTimeLocal);
      el.dehQuietPill.classList.toggle('hidden', !isQuiet);

      const isOffLocked = isApplianceOffLocked(deh, 'DEH');
      const rhHero = deh.actualRh != null ? Math.round(deh.actualRh) : null;
      const setRh = deh.setting != null ? Math.round(ahToRh(deh.setting, liveTempC)) : null;
      const dehLowAh = deh.setting != null ? deh.setting - (deh.hysteresisOff ?? 0.5) : null;
      const dehHighAh = deh.setting != null ? deh.setting + (deh.hysteresisOn ?? 0.5) : null;
      const lowRh = dehLowAh != null ? Math.round(ahToRh(dehLowAh, liveTempC)) : null;
      const highRh = dehHighAh != null ? Math.round(ahToRh(dehHighAh, liveTempC)) : null;

      el.dehActualRh.textContent = rhHero != null ? `${rhHero}` : '--';
      if (el.dehActualAh) {
        el.dehActualAh.textContent = deh.actual != null ? `AH ${deh.actual.toFixed(1)}g` : '';
      }
      el.dehHeroRow.title = deh.actual != null ? `Absolute humidity: ${deh.actual.toFixed(1)} g/m³` : '';

      const showAh = Date.now() < state.showDehAhUntilMs;
      el.dehSetValue.textContent = setRh != null ? `${setRh}%` : '--%';
      if (el.dehSetAh) {
        el.dehSetAh.textContent = deh.setting != null ? `· ${formatAhShort(deh.setting)}g` : '';
      }
      el.dehOffAtLabel.textContent = lowRh != null
        ? `${lowRh}%${showAh && dehLowAh != null ? `(${formatAhShort(dehLowAh)})` : ''}`
        : '--%';
      el.dehOnAtLabel.textContent = highRh != null
        ? `${highRh}%${showAh && dehHighAh != null ? `(${formatAhShort(dehHighAh)})` : ''}`
        : '--%';

      let dehLowDeltaText = '';
      let dehHighDeltaText = '';
      const actualRhLive = deh.actualRh != null ? deh.actualRh : (deh.actual != null ? ahToRh(deh.actual, liveTempC) : null);
      if (deh.actual != null && dehLowAh != null && deh.actual < dehLowAh && actualRhLive != null && lowRh != null) {
        const diffPct = Math.round(lowRh - actualRhLive);
        if (diffPct >= 1) dehLowDeltaText = `-${diffPct}%`;
      } else if (deh.actual != null && dehHighAh != null && deh.actual > dehHighAh && actualRhLive != null && highRh != null) {
        const diffPct = Math.round(actualRhLive - highRh);
        if (diffPct >= 1) dehHighDeltaText = `+${diffPct}%`;
      }
      updateHystBar(
        {
          bar: el.dehHystBar, indicator: el.dehHystIndicator,
          lowDelta: el.dehLowDelta, highDelta: el.dehHighDelta
        },
        dehLowAh, deh.setting, dehHighAh, deh.actual,
        'ind-deh', isOffLocked, dehLowDeltaText, dehHighDeltaText,
        deh.trendDirection || 'FLAT'
      );

      const setAhStr = deh.setting != null ? deh.setting.toFixed(2) : '--';
      const lowAhStr = dehLowAh != null ? dehLowAh.toFixed(2) : '--';
      const highAhStr = dehHighAh != null ? dehHighAh.toFixed(2) : '--';
      const actualAhStr = deh.actual != null ? deh.actual.toFixed(1) : '--';
      const tip = `AH ${actualAhStr} · SET ${setAhStr} · OFF ${lowAhStr} · ON ${highAhStr} g/m³`;
      el.dehTargetStrip.title = tip;
      el.dehHystBar.title = tip;

      if (isOffLocked || (!isOn && isQuiet)) {
        el.dehStatusPill.className = 'status-pill hidden';
      } else if (isOn) {
        el.dehStatusPill.textContent = 'RUNNING';
        el.dehStatusPill.className = 'status-pill status-good';
      } else if (isAcAhMode) {
        el.dehStatusPill.textContent = 'DEH PAUSED';
        el.dehStatusPill.className = 'status-pill status-idle';
      } else {
        el.dehStatusPill.textContent = 'IDLE';
        el.dehStatusPill.className = 'status-pill status-idle';
      }

      el.dehPowerBtn.textContent = isOn ? 'DEHUMIDIFIER ON' : 'DEHUMIDIFIER OFF';
      el.dehPowerBtn.className = 'power-btn' + (isOn ? ' is-on-deh' : '');
      el.dehOffBtn.classList.toggle('is-off-locked', isOffLocked);
      el.dehOffBtn.title = isOffLocked ? 'Resume Dehumidifier auto control (unlock)' : 'Turn off Dehumidifier and lock indefinitely';

      renderLockButton(el.dehLockBtn, el.dehLockLabel, deh, isOffLocked);
    }

    const fan = d.appliances && d.appliances.FAN;
    if (fan) {
      const isOn = fan.state === 'ON';
      el.fanPowerBtn.textContent = isOn ? 'FAN ON' : 'FAN OFF';
      el.fanPowerBtn.className = 'pill-btn pill-btn-fan' + (isOn ? ' is-on-fan' : '');
      el.fanPowerBtn.classList.remove('hidden');
    } else {
      el.fanPowerBtn.classList.add('hidden');
    }

    if (state.lockTargetCode && !el.lockModal.classList.contains('hidden')) {
      renderLockModalStatus();
    }

    renderIntercomIndicators(d.intercom);
  }

  function setDoorBannerFill(bannerEl, pct) {
    if (pct != null && pct > 0) {
      bannerEl.style.setProperty('--banner-fill', `${Math.max(0, Math.min(100, pct)).toFixed(1)}%`);
    } else {
      bannerEl.style.setProperty('--banner-fill', '0%');
    }
  }

  function renderDoorBanners(door, refTempC, currentAh) {
    // Keep all balcony-door notifications exclusively on the AC tile
    el.dehDoorBanner.className = 'door-banner hidden';
    el.dehDoorBanner.textContent = '';
    el.dehDoorBanner.title = '';
    setDoorBannerFill(el.dehDoorBanner, 0);

    if (!door || !door.mode || door.mode === 'NORMAL') {
      el.acDoorBannerWrap.classList.add('hidden');
      el.acDoorBanner.className = 'door-banner';
      el.acDoorBanner.textContent = '';
      el.acDoorBanner.title = '';
      el.acDoorCancelBtn.classList.add('hidden');
      setDoorBannerFill(el.acDoorBanner, 0);
      return;
    }

    if (door.mode === 'DOOR_OPEN_GRACE') {
      const grace = door.graceSeconds || 60;
      const elapsed = door.openSeconds != null ? door.openSeconds : 0;
      const rem = Math.max(0, grace - elapsed);
      const fillPct = Math.max(0, Math.min(100, (elapsed / grace) * 100));
      const msg = rem > 0 ? `BALCONY OPEN · PAUSING IN ${rem}s` : 'BALCONY OPEN · PAUSING...';
      el.acDoorBannerWrap.classList.remove('hidden');
      el.acDoorBanner.textContent = msg;
      el.acDoorBanner.className = 'door-banner door-banner-grace';
      el.acDoorCancelBtn.classList.add('hidden');
      setDoorBannerFill(el.acDoorBanner, fillPct);
    } else if (door.mode === 'DOOR_OPEN_PAUSED') {
      el.acDoorBannerWrap.classList.remove('hidden');
      el.acDoorBanner.textContent = 'BALCONY OPEN · AC & DEHUMIDIFIER PAUSED';
      el.acDoorBanner.className = 'door-banner door-banner-paused';
      el.acDoorCancelBtn.classList.add('hidden');
      setDoorBannerFill(el.acDoorBanner, 0);
    } else if (door.mode === 'RECOVERING_HUMIDITY') {
      let fillPct = 6;
      let progressPct = null;
      if (door.recoveryStartAh != null && door.recoveryTargetAh != null && currentAh != null) {
        const totalDrop = door.recoveryStartAh - door.recoveryTargetAh;
        if (totalDrop > 0.01) {
          const doneDrop = door.recoveryStartAh - currentAh;
          progressPct = Math.round(Math.max(0, Math.min(100, (doneDrop / totalDrop) * 100)));
          fillPct = Math.max(4, Math.min(100, (doneDrop / totalDrop) * 100));
        }
      }
      const startRh = door.recoveryStartAh != null ? Math.round(ahToRh(door.recoveryStartAh, refTempC)) : null;
      const targetRh = door.recoveryTargetAh != null ? Math.round(ahToRh(door.recoveryTargetAh, refTempC)) : null;
      const startStr = startRh != null ? `${startRh}%` : '';
      const targetStr = targetRh != null ? `${targetRh}%` : '';
      const tipDetail = door.recoveryTargetAh != null
        ? `${progressPct != null ? `${progressPct}% · ` : ''}AH ${currentAh != null ? currentAh.toFixed(1) : '--'} → ${door.recoveryTargetAh.toFixed(1)} g/m³${door.recoveryStartAh != null ? ` (started ${door.recoveryStartAh.toFixed(1)})` : ''}`
        : '';
      el.acDoorBannerWrap.classList.remove('hidden');
      el.acDoorBanner.innerHTML = `
        <span class="door-banner-val door-banner-init">${escapeHtml(startStr)}</span>
        <span class="door-banner-title">AC HUMIDITY RECOVERY</span>
        <span class="door-banner-val door-banner-target">${escapeHtml(targetStr)}</span>
      `;
      el.acDoorBanner.title = tipDetail;
      el.acDoorBanner.className = 'door-banner door-banner-recovery';
      el.acDoorCancelBtn.classList.remove('hidden');
      setDoorBannerFill(el.acDoorBanner, fillPct);
    } else {
      el.acDoorBannerWrap.classList.add('hidden');
      el.acDoorBanner.className = 'door-banner';
      el.acDoorCancelBtn.classList.add('hidden');
      setDoorBannerFill(el.acDoorBanner, 0);
    }
  }

  async function setAcControlMode(mode) {
    if (getAcControlMode() === mode) return;
    if (el.acModeTempBtn) el.acModeTempBtn.disabled = true;
    if (el.acModeAhBtn) el.acModeAhBtn.disabled = true;
    try {
      const resp = await fetch(`../panel/ac/control-mode?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode })
      });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      state.data = await resp.json();
      render();
      showToast(mode === 'AH' ? 'AC controlling humidity (DEH paused)' : 'AC controlling temperature');
    } catch (err) {
      showToast('Failed to switch AC mode');
    } finally {
      if (el.acModeTempBtn) el.acModeTempBtn.disabled = false;
      if (el.acModeAhBtn) el.acModeAhBtn.disabled = false;
    }
  }

  async function cancelAcHumidityRecovery() {
    el.acDoorCancelBtn.disabled = true;
    try {
      const resp = await fetch(`../panel/balcony-door/recovery/cancel?requesterId=${encodeURIComponent(REQUESTER_ID)}`, { method: 'POST' });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      state.data = await resp.json();
      render();
      showToast('AC humidity recovery cancelled');
    } catch (err) {
      showToast('Failed to cancel recovery');
    } finally {
      el.acDoorCancelBtn.disabled = false;
    }
  }

  function isFreshAirMatch(outdoor, ac, deh) {
    if (!outdoor || outdoor.temp == null || outdoor.ah == null) return false;
    if (!ac || ac.setting == null || !deh || deh.setting == null) return false;
    return outdoor.temp >= ac.setting * 0.80
      && outdoor.temp <= ac.setting + 1.0
      && outdoor.ah <= deh.setting * 1.20;
  }

  function renderLockButton(btn, label, appliance, isOffLocked = false) {
    if (appliance.locked && !isOffLocked) {
      const rem = formatDuration(appliance.lockedRemainingSeconds);
      label.textContent = rem ? `Locked ${rem}` : 'Locked';
      btn.classList.add('locked');
    } else {
      label.textContent = 'Unlocked';
      btn.classList.remove('locked');
    }
  }

  const CO2_HSL_STOPS = [
    { ppm: 400,  h: 145, s: 0,  l: 97 }, // White
    { ppm: 800,  h: 145, s: 72, l: 58 }, // Green
    { ppm: 1200, h: 0,   s: 88, l: 64 }, // Red
    { ppm: 1800, h: -82, s: 90, l: 74 }, // Clear Violet
  ];

  function hslToHex(h, s, l) {
    const hh = ((h % 360) + 360) % 360;
    const ss = s / 100;
    const ll = l / 100;
    const c = (1 - Math.abs(2 * ll - 1)) * ss;
    const x = c * (1 - Math.abs(((hh / 60) % 2) - 1));
    const m = ll - c / 2;
    let r = 0, g = 0, b = 0;
    if (hh < 60)      { r = c; g = x; }
    else if (hh < 120){ r = x; g = c; }
    else if (hh < 180){ g = c; b = x; }
    else if (hh < 240){ g = x; b = c; }
    else if (hh < 300){ r = x; b = c; }
    else              { r = c; b = x; }
    return '#' + [r + m, g + m, b + m]
      .map(v => Math.round(v * 255).toString(16).padStart(2, '0'))
      .join('');
  }

  function co2GradualColor(ppm) {
    if (ppm == null || !Number.isFinite(Number(ppm))) return null;
    const v = Number(ppm);
    if (v <= CO2_HSL_STOPS[0].ppm) {
      const s = CO2_HSL_STOPS[0];
      return hslToHex(s.h, s.s, s.l);
    }
    const last = CO2_HSL_STOPS[CO2_HSL_STOPS.length - 1];
    if (v >= last.ppm) return hslToHex(last.h, last.s, last.l);
    for (let i = 0; i < CO2_HSL_STOPS.length - 1; i++) {
      const a = CO2_HSL_STOPS[i];
      const b = CO2_HSL_STOPS[i + 1];
      if (v >= a.ppm && v <= b.ppm) {
        const t = (v - a.ppm) / (b.ppm - a.ppm);
        return hslToHex(
          a.h + (b.h - a.h) * t,
          a.s + (b.s - a.s) * t,
          a.l + (b.l - a.l) * t,
        );
      }
    }
    return hslToHex(last.h, last.s, last.l);
  }

  function co2Level(ppm) {
    if (ppm == null) return { cls: 'co2-good', bar: 'co2-bar-good', pill: 'status-idle', label: '--' };
    if (ppm < 450) return { cls: 'co2-outdoor', bar: 'co2-bar-outdoor', pill: 'status-outdoor', label: 'OUTDOOR' };
    if (ppm < 600) return { cls: 'co2-fresh', bar: 'co2-bar-fresh', pill: 'status-fresh', label: 'BREEZE' };
    if (ppm < 1000) return { cls: 'co2-good', bar: 'co2-bar-good', pill: 'status-good', label: 'GOOD' };
    if (ppm <= 1200) return { cls: 'co2-fair', bar: 'co2-bar-fair', pill: 'status-fair', label: 'MODERATE' };
    if (ppm <= 1600) return { cls: 'co2-poor', bar: 'co2-bar-poor', pill: 'status-poor', label: 'VENTILATE' };
    return { cls: 'co2-severe', bar: 'co2-bar-severe', pill: 'status-severe', label: 'SEVERE' };
  }

  function renderCo2(rooms) {
    const withCo2 = rooms.filter(r => r.co2 != null);
    if (withCo2.length === 0) {
      el.co2Card.classList.remove('state-poor', 'state-severe');
      el.co2QualityPill.textContent = '--';
      el.co2QualityPill.className = 'status-pill status-idle';
      el.co2QualityPill.style.color = '';
      el.co2QualityPill.style.backgroundColor = '';
      el.co2QualityPill.style.borderColor = '';
      el.co2List.innerHTML = '<div class="co2-empty">No recent CO₂ readings</div>';
      return;
    }

    const maxPpm = Math.max(...withCo2.map(r => r.co2));
    const overall = co2Level(maxPpm);
    const overallColor = co2GradualColor(maxPpm);
    el.co2Card.classList.toggle('state-poor', overall.cls === 'co2-poor');
    el.co2Card.classList.toggle('state-severe', overall.cls === 'co2-severe');
    el.co2QualityPill.textContent = overall.label;
    el.co2QualityPill.className = 'status-pill ' + overall.pill;
    if (overallColor) {
      el.co2QualityPill.style.color = overallColor;
      el.co2QualityPill.style.backgroundColor = `${overallColor}22`;
      el.co2QualityPill.style.borderColor = `${overallColor}55`;
    }

    el.co2List.innerHTML = withCo2.map(r => {
      const lvl = co2Level(r.co2);
      const col = co2GradualColor(r.co2);
      const pct = Math.max(4, Math.min(100, ((r.co2 - 400) / 1500) * 100));
      const valStyle = col ? ` style="color:${col}"` : '';
      const barStyle = col ? `width:${pct.toFixed(1)}%;background:${col}` : `width:${pct.toFixed(1)}%`;
      return `
        <div class="co2-row${r.co2Stale ? ' stale' : ''}">
          <div class="co2-row-top">
            <span class="co2-room-name">${escapeHtml(r.label)}</span>
            <span class="co2-value-group">
              <span class="co2-value ${lvl.cls}"${valStyle}>${Math.round(r.co2)}</span>
              <span class="co2-unit">ppm</span>
            </span>
          </div>
          <div class="co2-bar-track">
            <div class="co2-bar-fill ${lvl.bar}" style="${barStyle}"></div>
          </div>
        </div>
      `;
    }).join('');
  }

  function renderVentilated(rooms, serverTimeUtc) {
    const withCo2 = rooms.filter(r => r.co2 != null);
    const overallLvl = withCo2.length > 0
      ? co2Level(Math.max(...withCo2.map(r => r.co2)))
      : null;

    const freshRooms = rooms.filter(r => r.co2 != null && r.co2 < 600);
    let age;
    if (freshRooms.length > 0) {
      const labels = freshRooms.map(r => r.label).join(', ');
      age = { text: 'Now', fresh: true, old: false, tooltip: `Currently <600 ppm (${labels})` };
    } else {
      let bestMs = null;
      let bestUtc = null;
      let bestLabel = null;
      for (const r of rooms) {
        const ms = parseUtcIso(r.lastVentilatedUtc);
        if (ms != null && (bestMs == null || ms > bestMs)) {
          bestMs = ms;
          bestUtc = r.lastVentilatedUtc;
          bestLabel = r.label;
        }
      }
      age = formatVentilatedAge(bestUtc, serverTimeUtc, bestLabel);
    }
    el.ventilatedAge.textContent = age.text;
    el.ventilatedAge.className = 'vent-age' + (overallLvl ? ` ${overallLvl.cls}` : '');
    el.ventilatedSection.title = age.tooltip;
  }

  function renderLockModalStatus() {
    const code = state.lockTargetCode;
    if (!code) return;
    const app = state.data && state.data.appliances && state.data.appliances[code];
    if (!app) return;

    const pendingMs = state.lockPendingUntilMs;
    if (pendingMs != null) {
      const remSec = Math.max(60, Math.round((pendingMs - Date.now()) / 1000));
      const untilLocal = new Date(pendingMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
      el.lockStatusBox.className = 'modal-status is-locked';
      el.lockStatusMain.textContent = `🔒 Locked for ${formatDuration(remSec)}`;
      el.lockStatusSub.textContent = `Until ${untilLocal} · tap durations below to add time`;
      el.lockUnlockBtn.classList.remove('hidden');
      return;
    }

    if (app.locked) {
      el.lockStatusBox.className = 'modal-status is-locked';
      if (app.lockedUntilUtc) {
        const untilMs = parseUtcIso(app.lockedUntilUtc);
        const remSec = app.lockedRemainingSeconds != null
          ? app.lockedRemainingSeconds
          : (untilMs != null ? Math.max(0, Math.round((untilMs - Date.now()) / 1000)) : null);
        const untilLocal = untilMs != null
          ? new Date(untilMs).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })
          : '';
        el.lockStatusMain.textContent = remSec ? `🔒 Locked for ${formatDuration(remSec)}` : '🔒 Locked';
        el.lockStatusSub.textContent = untilLocal
          ? `Until ${untilLocal} · tap durations below to add time`
          : 'Tap durations below to add time';
      } else {
        el.lockStatusMain.textContent = '🔒 Locked indefinitely';
        el.lockStatusSub.textContent = 'Tap a duration below to set a timer, or Unlock Now';
      }
      el.lockUnlockBtn.classList.remove('hidden');
    } else {
      el.lockStatusBox.className = 'modal-status';
      el.lockStatusMain.textContent = 'Unlocked';
      el.lockStatusSub.textContent = 'Tap durations below to add lock time';
      el.lockUnlockBtn.classList.add('hidden');
    }
  }

  function openLockModal(code) {
    const app = state.data && state.data.appliances && state.data.appliances[code];
    if (!app) return;
    state.lockTargetCode = code;
    state.lockPendingUntilMs = null;
    clearTimeout(state.lockDebounceTimer);
    el.lockModalTitle.textContent = `${applianceLabel(code)} Lock`;
    renderLockModalStatus();
    el.lockModal.classList.remove('hidden');
    auditUiAction('lock_modal.open', code);
  }

  async function flushPendingLock(codeOverride) {
    clearTimeout(state.lockDebounceTimer);
    const code = codeOverride || state.lockTargetCode;
    const targetMs = state.lockPendingUntilMs;
    if (!code || targetMs == null) return;
    try {
      await patchApplianceRaw(code, { locked: true, lockedUntil: 'null' });
      await patchApplianceRaw(code, { locked: true, lockedUntil: formatUtcYyyyMmDdHhMm(new Date(targetMs)) });
      if (state.lockPendingUntilMs === targetMs) {
        state.lockPendingUntilMs = null;
        await fetchState();
      }
    } catch (err) {
      if (state.lockPendingUntilMs === targetMs) {
        state.lockPendingUntilMs = null;
      }
      showToast(`Failed to lock ${applianceLabel(code)}`);
    }
  }

  function addCumulativeLockMinutes(deltaMins) {
    const code = state.lockTargetCode;
    if (!code) return;
    const app = state.data && state.data.appliances && state.data.appliances[code];
    const nowMs = Date.now();
    let baseMs = nowMs;
    if (state.lockPendingUntilMs != null && state.lockPendingUntilMs > nowMs) {
      baseMs = state.lockPendingUntilMs;
    } else if (app && app.locked && app.lockedUntilUtc) {
      const existingMs = parseUtcIso(app.lockedUntilUtc);
      if (existingMs != null && existingMs > nowMs) {
        baseMs = existingMs;
      }
    }
    // Round to nearest minute so yyyyMMdd-HHmm serialization matches displayed duration cleanly
    const rawTargetMs = baseMs + deltaMins * 60 * 1000;
    state.lockPendingUntilMs = Math.round(rawTargetMs / 60000) * 60000;
    renderLockModalStatus();

    clearTimeout(state.lockDebounceTimer);
    state.lockDebounceTimer = setTimeout(() => {
      flushPendingLock();
    }, 240);
  }

  function closeLockModal() {
    const code = state.lockTargetCode;
    if (state.lockPendingUntilMs != null) {
      flushPendingLock(code);
    }
    state.lockTargetCode = null;
    el.lockModal.classList.add('hidden');
    if (code) {
      auditUiAction('lock_modal.close', code);
    }
  }

  function formatUtcYyyyMmDdHhMm(date) {
    const pad = n => String(n).padStart(2, '0');
    return `${date.getUTCFullYear()}${pad(date.getUTCMonth() + 1)}${pad(date.getUTCDate())}-${pad(date.getUTCHours())}${pad(date.getUTCMinutes())}`;
  }

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function weatherSvg(icon, size = 18) {
    const s = size;
    switch (icon) {
      case 'sun':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><circle cx="12" cy="12" r="4.5" fill="#fbbf24"/><g stroke="#fbbf24" stroke-width="2" stroke-linecap="round"><line x1="12" y1="2.5" x2="12" y2="5"/><line x1="12" y1="19" x2="12" y2="21.5"/><line x1="2.5" y1="12" x2="5" y2="12"/><line x1="19" y1="12" x2="21.5" y2="12"/><line x1="5.3" y1="5.3" x2="7.1" y2="7.1"/><line x1="16.9" y1="16.9" x2="18.7" y2="18.7"/><line x1="18.7" y1="5.3" x2="16.9" y2="7.1"/><line x1="7.1" y1="16.9" x2="5.3" y2="18.7"/></g></svg>`;
      case 'night':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M19.5 14.5A7.5 7.5 0 0 1 9.5 4.5a7.5 7.5 0 1 0 10 10z" fill="#facc15"/></svg>`;
      case 'partly':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><circle cx="9.2" cy="9.2" r="3.6" fill="#fbbf24"/><g stroke="#fbbf24" stroke-width="1.6" stroke-linecap="round"><line x1="9.2" y1="3" x2="9.2" y2="4.4"/><line x1="3" y1="9.2" x2="4.4" y2="9.2"/><line x1="4.8" y1="4.8" x2="5.8" y2="5.8"/><line x1="13.6" y1="4.8" x2="12.6" y2="5.8"/></g><path d="M8.5 19h9.2a3.3 3.3 0 0 0 .4-6.58A4.8 4.8 0 0 0 8.8 11.4a3.6 3.6 0 0 0-.3 7.6z" fill="#e2e8f0"/></svg>`;
      case 'partly-night':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M12.8 8.8A4.6 4.6 0 0 1 7.6 3.6a4.6 4.6 0 1 0 5.2 5.2z" fill="#facc15"/><path d="M8.5 19h9.2a3.3 3.3 0 0 0 .4-6.58A4.8 4.8 0 0 0 8.8 11.4a3.6 3.6 0 0 0-.3 7.6z" fill="#cbd5e1"/></svg>`;
      case 'fog':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M6.5 14h11a3.2 3.2 0 0 0 .4-6.37A4.8 4.8 0 0 0 8.7 6.8a3.6 3.6 0 0 0-2.2 7.2z" fill="#94a3b8"/><g stroke="#94a3b8" stroke-width="1.8" stroke-linecap="round"><line x1="5" y1="17.5" x2="19" y2="17.5"/><line x1="7" y1="20.5" x2="17" y2="20.5"/></g></svg>`;
      case 'rain':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M6.5 14.5h11a3.2 3.2 0 0 0 .4-6.37A4.8 4.8 0 0 0 8.7 7.3a3.6 3.6 0 0 0-2.2 7.2z" fill="#94a3b8"/><g stroke="#38bdf8" stroke-width="1.9" stroke-linecap="round"><line x1="8.5" y1="17" x2="7.5" y2="20.5"/><line x1="12.5" y1="17" x2="11.5" y2="20.5"/><line x1="16.5" y1="17" x2="15.5" y2="20.5"/></g></svg>`;
      case 'storm':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M6.5 14h11a3.2 3.2 0 0 0 .4-6.37A4.8 4.8 0 0 0 8.7 6.8a3.6 3.6 0 0 0-2.2 7.2z" fill="#64748b"/><path d="M13 13.5l-3 5h2.5l-1 4 4-6h-2.5l1-3z" fill="#fbbf24"/></svg>`;
      case 'snow':
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M6.5 14h11a3.2 3.2 0 0 0 .4-6.37A4.8 4.8 0 0 0 8.7 6.8a3.6 3.6 0 0 0-2.2 7.2z" fill="#cbd5e1"/><g fill="#e0f2fe"><circle cx="8.5" cy="18.5" r="1.3"/><circle cx="12.5" cy="19.5" r="1.3"/><circle cx="16.5" cy="18.5" r="1.3"/></g></svg>`;
      case 'cloud':
      default:
        return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="none"><path d="M6.5 17.5h11a3.6 3.6 0 0 0 .4-7.17A5.3 5.3 0 0 0 7.9 9.5a4 4 0 0 0-1.4 8z" fill="#cbd5e1"/></svg>`;
    }
  }

  function fmtWxTemp(c) {
    if (c == null || Number.isNaN(c)) return '--°';
    const v = state.useFahrenheit ? cToF(c) : c;
    return `${Math.round(v)}°`;
  }

  function loadRecentWeatherLocations() {
    try {
      const raw = localStorage.getItem('smarthouse.weatherRecent');
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr.filter(x => x && x.displayName && Number.isFinite(x.lat) && Number.isFinite(x.lon)).slice(0, 3) : [];
    } catch (_) {
      return [];
    }
  }

  function saveRecentWeatherLocation(loc) {
    if (!loc || !loc.displayName) return;
    const entry = {
      displayName: loc.displayName,
      lat: Number(loc.lat),
      lon: Number(loc.lon),
      timezone: loc.timezone || 'auto'
    };
    const next = [entry, ...state.weatherRecentLocations.filter(x => x.displayName !== entry.displayName)].slice(0, 3);
    state.weatherRecentLocations = next;
    try {
      localStorage.setItem('smarthouse.weatherRecent', JSON.stringify(next));
    } catch (_) {}
  }

  state.weatherRecentLocations = loadRecentWeatherLocations();

  async function fetchWeatherForecast(force = false) {
    const loc = state.weatherLocation;
    if (!loc) {
      const fresh = state.homeWeatherForecast && (Date.now() - state.weatherFetchedAt < 5 * 60 * 1000);
      if (!force && fresh) {
        state.weatherForecast = state.homeWeatherForecast;
        if (state.activeTab === 'charts' && state.showWeatherSidebar) {
          renderWeatherCardContent();
        }
        return state.weatherForecast;
      }
    }
    const seq = ++state.weatherFetchSeq;
    state.weatherLoading = true;
    try {
      let url = '../panel/weather';
      if (loc) {
        const qs = new URLSearchParams({
          lat: String(loc.lat),
          lon: String(loc.lon),
          tz: loc.timezone || 'auto',
          name: loc.displayName
        });
        url = `../panel/weather?${qs.toString()}`;
      }
      const resp = await fetch(url, { cache: 'no-store' });
      if (seq !== state.weatherFetchSeq) return state.weatherForecast;
      if (resp.ok && resp.status !== 204) {
        const data = await resp.json();
        if (seq !== state.weatherFetchSeq) return state.weatherForecast;
        state.weatherForecast = data;
        if (!loc) {
          state.homeWeatherForecast = data;
          state.weatherFetchedAt = Date.now();
        }
      }
    } catch (_) {
      // Keep cached weather on transient error
    } finally {
      if (seq === state.weatherFetchSeq) {
        state.weatherLoading = false;
        if (state.activeTab === 'charts' && state.showWeatherSidebar) {
          renderWeatherCardContent();
        }
      }
    }
    return state.weatherForecast;
  }

  function syncWeatherSearchBar() {
    const loc = state.weatherLocation;
    const isRemote = Boolean(loc);
    const homeName = (state.homeWeatherForecast && state.homeWeatherForecast.locationName) || 'Hollywood, FL';
    if (el.weatherLocBar) {
      el.weatherLocBar.classList.toggle('remote', isRemote);
    }
    if (el.weatherSearchInput) {
      el.weatherSearchInput.placeholder = isRemote
        ? (state.tripMode ? `${loc.displayName} · Search…` : loc.displayName)
        : `${homeName} · Search…`;
    }
    const hasQuery = Boolean(el.weatherSearchInput && el.weatherSearchInput.value.trim().length > 0);
    if (el.weatherSearchClearBtn) {
      el.weatherSearchClearBtn.classList.toggle('hidden', !hasQuery);
    }
    if (el.weatherLocTime) {
      const timeStr = isRemote && !hasQuery && state.weatherForecast && state.weatherForecast.localTime
        ? state.weatherForecast.localTime
        : '';
      el.weatherLocTime.textContent = timeStr;
      el.weatherLocTime.classList.toggle('hidden', !timeStr);
    }
    if (el.weatherHomeBtn) {
      el.weatherHomeBtn.classList.toggle('hidden', !isRemote || hasQuery);
    }
  }

  function renderWeatherSearchMenu() {
    if (!el.weatherSearchMenu) return;
    if (!state.weatherSearchOpen) {
      el.weatherSearchMenu.classList.add('hidden');
      el.weatherSearchMenu.innerHTML = '';
      return;
    }
    const q = el.weatherSearchInput ? el.weatherSearchInput.value.trim() : '';
    const parts = [];
    if (q.length >= 2) {
      if (state.weatherSearchLoading) {
        parts.push('<div class="wx-dd-status">Searching…</div>');
      } else if (state.weatherSearchResults.length === 0) {
        parts.push('<div class="wx-dd-status">No matching places</div>');
      } else {
        parts.push(state.weatherSearchResults.map((r, idx) => {
          const region = [r.admin1, r.country].filter(Boolean).join(', ');
          const badge = r.countryCode ? `<span class="wx-dd-flag">${escapeHtml(r.countryCode)}</span>` : '';
          return `
            <button type="button" class="wx-dd-item" data-wx-pick="${idx}" role="option">
              <span class="wx-dd-main">
                <span class="wx-dd-city">${escapeHtml(r.name)}</span>
                ${region ? `<span class="wx-dd-region">${escapeHtml(region)}</span>` : ''}
              </span>
              ${badge}
            </button>
          `;
        }).join(''));
      }
    }

    const showQuick = Boolean(state.weatherLocation) || state.weatherRecentLocations.length > 0;
    if (showQuick) {
      const homeName = (state.homeWeatherForecast && state.homeWeatherForecast.locationName) || 'Hollywood, FL';
      const chips = [];
      if (state.weatherLocation) {
        chips.push(`<button type="button" class="wx-chip home" data-wx-home="1">🏠 ${escapeHtml(homeName)}</button>`);
      }
      state.weatherRecentLocations.forEach((loc, idx) => {
        if (!state.weatherLocation || state.weatherLocation.displayName !== loc.displayName) {
          chips.push(`<button type="button" class="wx-chip" data-wx-recent="${idx}">${escapeHtml(loc.displayName)}</button>`);
        }
      });
      if (chips.length > 0) {
        parts.push(`
          <div class="wx-dd-recent">
            <div class="wx-dd-recent-hdr">Quick picks</div>
            <div class="wx-dd-chips">${chips.join('')}</div>
          </div>
        `);
      }
    }

    if (parts.length === 0) {
      el.weatherSearchMenu.classList.add('hidden');
      el.weatherSearchMenu.innerHTML = '';
      return;
    }
    el.weatherSearchMenu.innerHTML = parts.join('');
    el.weatherSearchMenu.classList.remove('hidden');
  }

  function closeWeatherSearchMenu() {
    clearTimeout(state.weatherSearchTimer);
    state.weatherSearchOpen = false;
    state.weatherSearchLoading = false;
    renderWeatherSearchMenu();
    syncWeatherSearchBar();
  }

  async function runWeatherLocationSearch(query) {
    const q = (query || '').trim();
    if (q.length < 2) {
      state.weatherSearchResults = [];
      state.weatherSearchLoading = false;
      renderWeatherSearchMenu();
      return;
    }
    const seq = ++state.weatherSearchSeq;
    state.weatherSearchLoading = true;
    renderWeatherSearchMenu();
    try {
      const resp = await fetch(`../panel/weather/search?q=${encodeURIComponent(q)}`, { cache: 'no-store' });
      if (seq !== state.weatherSearchSeq) return;
      if (resp.ok) {
        const data = await resp.json();
        if (seq !== state.weatherSearchSeq) return;
        state.weatherSearchResults = Array.isArray(data) ? data : [];
      } else {
        state.weatherSearchResults = [];
      }
    } catch (_) {
      if (seq === state.weatherSearchSeq) {
        state.weatherSearchResults = [];
      }
    } finally {
      if (seq === state.weatherSearchSeq) {
        state.weatherSearchLoading = false;
        renderWeatherSearchMenu();
      }
    }
  }

  const BOLZANO_TRIP = {
    displayName: 'Bolzano, IT',
    lat: 46.4983,
    lon: 11.3548,
    timezone: 'Europe/Rome',
    startIso: '2026-12-25',
    endIso: '2027-01-04',
    startEpochMs: Date.parse('2026-12-25T00:00:00+01:00'),
    endEpochMs: Date.parse('2027-01-04T23:59:59+01:00'),
    periodLabel: 'DEC 25 – JAN 4',
    bannerLabel: 'BOLZANO, IT · DEC 25 – JAN 4',
    chartBandLabel: 'Trip · Dec 25–Jan 4'
  };

  function isBolzanoTripLocation(loc) {
    if (!loc) return false;
    return Math.abs(Number(loc.lat) - BOLZANO_TRIP.lat) < 0.01
      && Math.abs(Number(loc.lon) - BOLZANO_TRIP.lon) < 0.01;
  }

  function selectWeatherLocation(loc) {
    if (!loc) return;
    const chosen = {
      displayName: loc.displayName || loc.name,
      lat: Number(loc.latitude != null ? loc.latitude : loc.lat),
      lon: Number(loc.longitude != null ? loc.longitude : loc.lon),
      timezone: loc.timezone || 'auto'
    };
    const keepTrip = Boolean(state.tripMode);
    state.tripMode = keepTrip;
    state.weatherLocation = chosen;
    state.weatherForecast = null;
    state.weatherSelectedDayIdx = 0;
    if (keepTrip) {
      state.weatherExpanded = true;
    }
    updateTripButton();
    saveRecentWeatherLocation(chosen);
    if (el.weatherSearchInput) {
      el.weatherSearchInput.value = '';
      el.weatherSearchInput.blur?.();
    }
    state.weatherSearchResults = [];
    closeWeatherSearchMenu();
    renderWeatherCardContent();
    fetchWeatherForecast(true);
    if (state.activeTab === 'charts' && isOutdoorChartMode()) {
      fetchOutdoorChart(true);
    }
    auditUiAction('weather.location', 'WEATHER', {
      name: chosen.displayName,
      lat: Math.round(chosen.lat * 100) / 100,
      lon: Math.round(chosen.lon * 100) / 100
    });
  }

  function resetWeatherToHome(silent = false) {
    const wasRemote = Boolean(state.weatherLocation);
    const wasTrip = Boolean(state.tripMode);
    state.tripMode = false;
    if (wasTrip) {
      state.weatherExpanded = false;
    }
    state.weatherLocation = null;
    state.weatherForecast = state.homeWeatherForecast;
    state.weatherSelectedDayIdx = 0;
    updateTripButton();
    if (el.weatherSearchInput) {
      el.weatherSearchInput.value = '';
    }
    state.weatherSearchResults = [];
    closeWeatherSearchMenu();
    if (!silent) {
      renderWeatherCardContent();
      fetchWeatherForecast(false);
      if (state.activeTab === 'charts' && isOutdoorChartMode()) {
        fetchOutdoorChart(true);
      }
      if (wasRemote) {
        auditUiAction('weather.home', 'WEATHER');
      }
    }
  }

  function windArrowSvg(deg, size = 11) {
    if (deg == null || !Number.isFinite(deg)) return '';
    // Meteorological convention: wind from `deg` blows toward `deg + 180`
    const rot = Math.round(((deg + 180) % 360 + 360) % 360);
    return `<svg class="wx-wind-arrow" width="${size}" height="${size}" viewBox="0 0 16 16" style="transform:rotate(${rot}deg)" aria-hidden="true"><path d="M8 2L12.5 13L8 10.6L3.5 13L8 2Z" fill="currentColor"/></svg>`;
  }

  function wxAhClass(ahGm3) {
    if (ahGm3 == null || !Number.isFinite(ahGm3)) return 'wx-ah-unknown';
    const rounded = Math.round(ahGm3);
    if (rounded < 11) return 'wx-ah-dry';
    if (rounded > 15) return 'wx-ah-muggy';
    return 'wx-ah-mid';
  }

  function fmtWxAh(ahGm3) {
    if (ahGm3 == null || !Number.isFinite(ahGm3)) return '--';
    return `${Math.round(ahGm3)}g`;
  }

  function fmtWxPrecipMm(mm) {
    if (mm == null || !Number.isFinite(mm) || mm < 0.05) return '—';
    return mm >= 10 ? `${Math.round(mm)}mm` : `${mm.toFixed(1)}mm`;
  }

  function isDesktopStackedWeather() {
    if (document.body?.classList?.contains('embed-android')) return false;
    const w = window.innerWidth || 0;
    const h = window.innerHeight || 0;
    return w >= 900 && (h === 0 || h > 520);
  }

  function buildWxMetricsHtml(items, desktopTiles) {
    if (!items.length) return '';
    if (desktopTiles) {
      return `<div class="wx-metrics-grid">${items.map(it => `
        <div class="wx-metric-tile">
          <span class="wx-metric-lbl">${it.label}</span>
          <span class="wx-metric-val${it.valCls ? ` ${it.valCls}` : ''}">${it.valHtml}</span>
        </div>`).join('')}</div>`;
    }
    return `<div class="wx-meta-line">${items.map(it => it.inlineHtml).join('<span class="wx-meta-sep">·</span>')}</div>`;
  }

  function buildWeatherCardHtml(wx) {
    if (!wx || !wx.current) {
      return `<div class="wx-loading">Loading weather forecast…</div>`;
    }
    const c = wx.current;
    const allDaily = wx.daily || [];
    const desktopStacked = isDesktopStackedWeather();
    const collapsedDayCount = desktopStacked ? 7 : 5;
    const canExpand = allDaily.length > collapsedDayCount;
    const expanded = Boolean(state.weatherExpanded && canExpand);
    const selectedIdx = (state.weatherSelectedDayIdx >= 0 && state.weatherSelectedDayIdx < allDaily.length)
      ? state.weatherSelectedDayIdx
      : 0;

    let visibleStart = 0;
    if (!expanded && allDaily.length > collapsedDayCount && selectedIdx >= collapsedDayCount) {
      visibleStart = Math.min(allDaily.length - collapsedDayCount, Math.max(0, selectedIdx - 2));
    }
    let visibleEntries;
    if (expanded) {
      const allEntries = allDaily.map((day, origIdx) => ({ day, origIdx }));
      if (state.tripMode) {
        const tripEntries = allEntries.filter(
          ({ day }) => day.dateIso && day.dateIso >= BOLZANO_TRIP.startIso && day.dateIso <= BOLZANO_TRIP.endIso
        );
        visibleEntries = tripEntries.length > 0 ? tripEntries : allEntries;
      } else {
        visibleEntries = allEntries;
      }
    } else {
      visibleEntries = allDaily
        .slice(visibleStart, visibleStart + collapsedDayCount)
        .map((day, offset) => ({ day, origIdx: visibleStart + offset }));
    }

    const mins = visibleEntries.map(x => x.day.minC).filter(v => v != null);
    const maxs = visibleEntries.map(x => x.day.maxC).filter(v => v != null);
    const globalMin = mins.length ? Math.min(...mins) : 15;
    const globalMax = maxs.length ? Math.max(...maxs) : 30;
    const span = Math.max(1, globalMax - globalMin);

    const icoSize = expanded ? 14 : 18;
    const arrowSize = expanded ? 9 : 11;
    const dailyHtml = visibleEntries.map(({ day, origIdx }) => {
      const dayIdx = origIdx;
      const isSelected = !expanded && dayIdx === selectedIdx;
      const precipVal = day.precipMm;
      const precipStr = fmtWxPrecipMm(precipVal);
      const precipCls = (precipVal != null && precipVal >= 0.1) ? 'wx-rain-hi' : 'wx-rain-lo';
      const leftPct = day.minC != null ? Math.max(0, Math.min(100, ((day.minC - globalMin) / span) * 100)) : 0;
      const rightPct = day.maxC != null ? Math.max(leftPct + 6, Math.min(100, ((day.maxC - globalMin) / span) * 100)) : 100;
      const widthPct = Math.max(8, rightPct - leftPct);
      const ahStr = fmtWxAh(day.ahGm3);
      const ahCls = wxAhClass(day.ahGm3);
      const windVal = day.windMph != null ? Math.round(day.windMph) : '--';
      const windHtml = `${windArrowSvg(day.windDirDeg, arrowSize)}<span>${windVal}</span>`;
      return `
        <div class="wx-day-row${isSelected ? ' is-selected' : ''}" data-wx-day="${dayIdx}" role="button" tabindex="0">
          <span class="wx-day-name">${escapeHtml(day.dayLabel)}</span>
          <span class="wx-day-ico">${weatherSvg(day.icon, icoSize)}</span>
          <span class="wx-day-rain ${precipCls}">${precipStr}</span>
          <span class="wx-day-lo">${fmtWxTemp(day.minC)}</span>
          <div class="wx-range-track">
            <div class="wx-range-fill" style="left:${leftPct.toFixed(1)}%;width:${widthPct.toFixed(1)}%"></div>
          </div>
          <span class="wx-day-hi">${fmtWxTemp(day.maxC)}</span>
          <span class="wx-day-ah ${ahCls}">${ahStr}</span>
          <span class="wx-day-wind">${windHtml}</span>
        </div>
      `;
    }).join('');

    if (expanded) {
      const tripPlaneSvg = '<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M17.8 19.2L16 11l3.5-3.5C21 6 21.5 4 21 3c-1-.5-3 0-4.5 1.5L13 8 4.8 6.2c-.5-.1-.9.1-1.1.5l-.3.5c-.2.5-.1 1 .3 1.3L9 12l-2 3H4l-1 1 3 2 2 3 1-1v-3l3-2 3.5 5.3c.3.4.8.5 1.3.3l.5-.2c.4-.3.6-.7.5-1.2z"/></svg>';
      const tripLocName = (state.weatherLocation && state.weatherLocation.displayName)
        || wx.locationName
        || BOLZANO_TRIP.displayName;
      const tripBannerText = `${tripLocName.toUpperCase()} · ${BOLZANO_TRIP.periodLabel}`;
      const showTripReset = state.tripMode && !isBolzanoTripLocation(state.weatherLocation);
      const tripHdrHtml = state.tripMode
        ? `<div class="wx-trip-hdr">
             <span class="wx-trip-title">${tripPlaneSvg}<span>${escapeHtml(tripBannerText)}</span></span>
             ${showTripReset ? '<span class="wx-trip-meta"><button type="button" class="wx-home-btn" data-wx-trip-reset="1">Bolzano</button></span>' : ''}
           </div>`
        : '';
      const expandFooterHtml = state.tripMode
        ? `<button type="button" class="wx-expand-btn" data-wx-trip-all="1">Show all ${allDaily.length} days ▾</button>`
        : `<button type="button" class="wx-expand-btn" data-wx-toggle="1">▴ Back to today</button>`;
      return `
        ${tripHdrHtml}
        <div class="wx-col-hdr">
          <span>Day</span><span></span><span>mm</span><span>Lo</span><span></span><span>Hi</span><span>AH</span><span>Wind</span>
        </div>
        <div class="wx-daily wx-daily-expanded">${dailyHtml}</div>
        ${expandFooterHtml}
      `;
    }

    const selectedDay = selectedIdx > 0 ? allDaily[selectedIdx] : null;
    const unit = tempUnit();
    let heroHtml;
    let hourlySlots;

    if (selectedDay) {
      const hiStr = fmtWxTemp(selectedDay.maxC);
      const loStr = fmtWxTemp(selectedDay.minC);
      const subParts = [];
      if (selectedDay.rainProb != null) subParts.push(`Rain ${selectedDay.rainProb}%`);
      if (selectedDay.precipMm != null && selectedDay.precipMm >= 0.05) subParts.push(fmtWxPrecipMm(selectedDay.precipMm));
      if (selectedDay.sunrise) subParts.push(`Sunrise ${escapeHtml(selectedDay.sunrise)}`);
      const metricItems = [];
      if (selectedDay.ahGm3 != null) {
        const ahCls = wxAhClass(selectedDay.ahGm3);
        const ahTxt = fmtWxAh(selectedDay.ahGm3);
        metricItems.push({
          label: 'AH',
          valCls: ahCls,
          valHtml: `${ahTxt}/m³`,
          inlineHtml: `<span class="wx-meta-item">AH <strong class="${ahCls}">${ahTxt}</strong></span>`
        });
      }
      if (selectedDay.windMph != null) {
        const wHtml = `${windArrowSvg(selectedDay.windDirDeg, 11)} ${Math.round(selectedDay.windMph)} mph`;
        metricItems.push({
          label: 'Wind',
          valHtml: wHtml,
          inlineHtml: `<span class="wx-meta-item wx-meta-wind">${wHtml}</span>`
        });
      }
      if (selectedDay.uvMax != null) {
        const uv = Math.round(selectedDay.uvMax);
        metricItems.push({
          label: 'UV',
          valHtml: `${uv}`,
          inlineHtml: `<span class="wx-meta-item">UV ${uv}</span>`
        });
      }
      if (selectedDay.sunset) {
        const ss = escapeHtml(selectedDay.sunset);
        metricItems.push({
          label: 'Sunset',
          valHtml: ss,
          inlineHtml: `<span class="wx-meta-item">Sunset ${ss}</span>`
        });
      }
      heroHtml = `
        <div class="wx-hero">
          <div class="wx-day-banner">
            <span class="wx-day-tag">${escapeHtml(selectedDay.fullDayLabel || selectedDay.dayLabel)}</span>
            ${state.tripMode
              ? '<button type="button" class="wx-today-btn" data-wx-trip-back="1">← Trip days</button>'
              : '<button type="button" class="wx-today-btn" data-wx-today="1">← Today</button>'}
          </div>
          <div class="wx-hero-main">
            <span class="wx-hero-ico">${weatherSvg(selectedDay.icon, 36)}</span>
            <span class="wx-hero-temp">${hiStr}<span class="wx-hero-lo-big">/ ${loStr}</span></span>
            <div class="wx-hero-copy">
              <div class="wx-hero-cond">${escapeHtml(selectedDay.condition || '')}</div>
              <div class="wx-hero-sub">${subParts.join(' · ')}</div>
            </div>
          </div>
          ${buildWxMetricsHtml(metricItems, desktopStacked)}
        </div>
      `;
      hourlySlots = (selectedDay.hourly && selectedDay.hourly.length > 0) ? selectedDay.hourly : (wx.hourly || []);
    } else {
      const curTemp = c.tempC != null ? Math.round(state.useFahrenheit ? cToF(c.tempC) : c.tempC) : '--';
      const feelsStr = fmtWxTemp(c.feelsLikeC);
      const hiStr = fmtWxTemp(c.todayHighC);
      const loStr = fmtWxTemp(c.todayLowC);

      const metricItems = [];
      if (c.ahGm3 != null) {
        const ahCls = wxAhClass(c.ahGm3);
        const ahTxt = fmtWxAh(c.ahGm3);
        metricItems.push({
          label: 'AH',
          valCls: ahCls,
          valHtml: `${ahTxt}/m³`,
          inlineHtml: `<span class="wx-meta-item">AH <strong class="${ahCls}">${ahTxt}</strong></span>`
        });
      }
      if (c.windMph != null) {
        const wHtml = `${windArrowSvg(c.windDirDeg, 11)} ${Math.round(c.windMph)} mph`;
        metricItems.push({
          label: 'Wind',
          valHtml: wHtml,
          inlineHtml: `<span class="wx-meta-item wx-meta-wind">${wHtml}</span>`
        });
      }
      if (c.uvMax != null) {
        const uv = Math.round(c.uvMax);
        metricItems.push({
          label: 'UV',
          valHtml: `${uv}`,
          inlineHtml: `<span class="wx-meta-item">UV ${uv}</span>`
        });
      }
      if (c.sunset) {
        const ss = escapeHtml(c.sunset);
        metricItems.push({
          label: 'Sunset',
          valHtml: ss,
          inlineHtml: `<span class="wx-meta-item">Sunset ${ss}</span>`
        });
      }
      heroHtml = `
        <div class="wx-hero">
          <div class="wx-hero-main">
            <span class="wx-hero-ico">${weatherSvg(c.icon, 40)}</span>
            <span class="wx-hero-temp">${curTemp}<span class="wx-hero-unit">${unit}</span></span>
            <div class="wx-hero-copy">
              <div class="wx-hero-cond">${escapeHtml(c.condition || '')}</div>
              <div class="wx-hero-sub">Feels ${feelsStr} · H ${hiStr} L ${loStr}</div>
            </div>
          </div>
          ${buildWxMetricsHtml(metricItems, desktopStacked)}
        </div>
      `;
      hourlySlots = wx.hourly || [];
    }

    const hourlyHtml = hourlySlots.map(h => {
      const rain = h.rainProb != null ? h.rainProb : 0;
      const rainCls = rain >= 30 ? 'wx-rain-hi' : 'wx-rain-lo';
      return `
        <div class="wx-hour-col">
          <span class="wx-hour-lbl">${escapeHtml(h.label)}</span>
          <span class="wx-hour-ico">${weatherSvg(h.icon, 18)}</span>
          <span class="wx-hour-temp">${fmtWxTemp(h.tempC)}</span>
          <span class="wx-hour-rain ${rainCls}">${rain}%</span>
        </div>
      `;
    }).join('');

    const toggleBtn = state.tripMode
      ? `<button type="button" class="wx-expand-btn" data-wx-trip-back="1">← Back to Dec 25 – Jan 4</button>`
      : (canExpand
        ? `<button type="button" class="wx-expand-btn" data-wx-toggle="1">${allDaily.length}-day forecast ▾</button>`
        : '');

    if (desktopStacked) {
      return `
        ${heroHtml}
        <div class="wx-hourly wx-hourly-framed">${hourlyHtml}</div>
        <div class="wx-daily-wrap">
          <div class="wx-col-hdr">
            <span>Day</span><span></span><span>mm</span><span>Lo</span><span></span><span>Hi</span><span>AH</span><span>Wind</span>
          </div>
          <div class="wx-daily">${dailyHtml}</div>
        </div>
        ${toggleBtn}
      `;
    }

    return `
      ${heroHtml}
      <div class="wx-divider"></div>
      <div class="wx-hourly">${hourlyHtml}</div>
      <div class="wx-divider"></div>
      <div class="wx-daily">${dailyHtml}</div>
      ${toggleBtn}
    `;
  }

  function renderWeatherCardContent() {
    const card = el.weatherCard;
    if (card) {
      const canExpand = Boolean(state.weatherForecast && (state.weatherForecast.daily || []).length > 5);
      card.classList.toggle('expanded', Boolean(state.weatherExpanded && canExpand));
      card.classList.toggle('trip-mode', Boolean(state.tripMode));
      const target = el.weatherBody || card;
      target.innerHTML = buildWeatherCardHtml(state.weatherForecast);
      syncWeatherSearchBar();
    }
  }

  function buildGrafanaPanelUrl(panelId, range, cacheBust) {
    function resetToHomeScreen() {
    closeLockModal();
    closeGadgetShutdownModal();
    closeWeatherSearchMenu();
    closeRangeMenu();
    if (state.intercomOpen) closeIntercomModal();
    if (state.activeTab === 'charts') closeCharts(true);
    else if (state.activeTab === 'lights') closeLights(true);
    else if (state.activeTab === 'gadgets') closeGadgets(true);
  }
  window.smarthouseResetHome = resetToHomeScreen;

  const host = window.location.hostname || '192.168.0.201';
    const params = new URLSearchParams({
      orgId: '1',
      panelId: String(panelId),
      from: `now-${range}`,
      to: 'now',
      refresh: '30s',
      theme: 'dark',
      '__feature.dashboardSceneSolo': 'true'
    });
    if (cacheBust) {
      params.set('_t', String(cacheBust));
    }
    if (window.location.protocol === 'https:') {
      return `${window.location.origin}${GRAFANA_PANEL_PATH}?${params.toString()}`;
    }
    return `http://${host}:${GRAFANA_PORT}${GRAFANA_PANEL_PATH}?${params.toString()}`;
  }

  function isOutdoorChartMode(mode = state.chartMode) {
    return mode === 'out' || mode === 'out-wind';
  }

  function activeChartRange() {
    return isOutdoorChartMode() ? state.outChartRange : state.chartRange;
  }

  function closeRangeMenu() {
    if (el.chartRangeMenu) el.chartRangeMenu.classList.add('hidden');
    if (el.chartRangeBtn) el.chartRangeBtn.setAttribute('aria-expanded', 'false');
  }

  function toggleRangeMenu() {
    if (!el.chartRangeMenu || !el.chartRangeBtn) return;
    const willOpen = el.chartRangeMenu.classList.contains('hidden');
    el.chartRangeMenu.classList.toggle('hidden', !willOpen);
    el.chartRangeBtn.setAttribute('aria-expanded', willOpen ? 'true' : 'false');
  }

  function syncChartButtons() {
    const currentRange = activeChartRange();
    const isWeatherPage = isOutdoorChartMode();
    const stackedDesktop = isWeatherPage && isDesktopStackedWeather();
    document.querySelectorAll('[data-chart-mode]').forEach(btn => {
      const m = btn.getAttribute('data-chart-mode');
      btn.classList.toggle('active', stackedDesktop ? m === 'out' : m === state.chartMode);
      const visible = isWeatherPage
        ? (stackedDesktop ? m === 'out' : isOutdoorChartMode(m))
        : (m !== 'out-wind');
      btn.classList.toggle('hidden', !visible);
    });
    if (el.chartRangeBtn) {
      el.chartRangeBtn.textContent = currentRange;
    }
    if (el.chartRangeMenu) {
      const ranges = Array.from(CHART_RANGES);
      el.chartRangeMenu.innerHTML = ranges
        .map(r => `<button type="button" class="range-menu-item${r === currentRange ? ' active' : ''}" role="option" aria-selected="${r === currentRange ? 'true' : 'false'}" data-chart-range="${r}">${r}</button>`)
        .join('');
    }
  }

  function formatChartTick(epochMs, tz, spanMs) {
    try {
      const opts = spanMs <= 36 * 3600000
        ? { hour: 'numeric', minute: '2-digit', hour12: true, timeZone: tz || undefined }
        : { month: 'short', day: 'numeric', timeZone: tz || undefined };
      return new Intl.DateTimeFormat('en-US', opts).format(new Date(epochMs));
    } catch (_) {
      const d = new Date(epochMs);
      return `${d.getMonth() + 1}/${d.getDate()}`;
    }
  }

  function formatChartTooltipTime(epochMs, tz) {
    try {
      return new Intl.DateTimeFormat('en-US', {
        weekday: 'short', month: 'short', day: 'numeric',
        hour: 'numeric', minute: '2-digit', hour12: true,
        timeZone: tz || undefined
      }).format(new Date(epochMs));
    } catch (_) {
      return new Date(epochMs).toLocaleString();
    }
  }

  function buildOutdoorChartCardHtml(cardKind) {
    const isWind = cardKind === 'wind';
    const unitLbl = state.useFahrenheit ? '°F' : '°C';
    const legendHtml = isWind
      ? `<span class="out-leg-item"><i class="out-leg-dot wind"></i><span>Wind (mph)</span></span>
         <span class="out-leg-item"><i class="out-leg-dash"></i><span>Forecast</span></span>`
      : `<span class="out-leg-item"><i class="out-leg-dot temp"></i><span class="out-leg-temp">Temp (${unitLbl})</span></span>
         <span class="out-leg-item"><i class="out-leg-dot ah"></i><span>AH (g/m³)</span></span>
         <span class="out-leg-item"><i class="out-leg-bar"></i><span>Precip (mm/h)</span></span>
         <span class="out-leg-item"><i class="out-leg-dash"></i><span>Forecast</span></span>`;
    return `
      <div class="out-chart-card" data-out-card="${cardKind}">
        <div class="out-chart-hdr">
          <div class="out-chart-title">${isWind ? 'Outdoor · Wind' : 'Outdoor · Temp, AH &amp; Precip'}</div>
          <div class="out-chart-legend">${legendHtml}</div>
        </div>
        <div class="out-chart-stage">
          <canvas class="out-chart-canvas"></canvas>
          <div class="out-chart-tooltip hidden"></div>
          <div class="out-chart-empty">Loading outdoor history &amp; forecast…</div>
        </div>
      </div>
    `;
  }

  function mountOutdoorChartShell() {
    const stacked = isDesktopStackedWeather();
    state.outChartsStacked = stacked;
    el.chartsGrid.classList.toggle('out-stacked', stacked);
    if (stacked) {
      el.chartsGrid.innerHTML = buildOutdoorChartCardHtml('out') + buildOutdoorChartCardHtml('wind');
    } else {
      el.chartsGrid.innerHTML = buildOutdoorChartCardHtml(state.chartMode === 'out-wind' ? 'wind' : 'out');
    }
    const cards = el.chartsGrid.querySelectorAll
      ? Array.from(el.chartsGrid.querySelectorAll('.out-chart-card'))
      : [];
    for (const card of cards) {
      const cardKind = card.getAttribute('data-out-card') || 'out';
      const canvas = card.querySelector?.('.out-chart-canvas');
      if (canvas && typeof canvas.addEventListener === 'function') {
        const onMove = (ev) => {
          const rect = canvas.getBoundingClientRect();
          if (!rect || rect.width <= 0) return;
          const clientX = ev.touches ? ev.touches[0].clientX : ev.clientX;
          state.outChartHoverX = clientX - rect.left;
          state.outChartHoverCard = cardKind;
          drawOutdoorChart();
        };
        const onLeave = () => {
          state.outChartHoverX = null;
          state.outChartHoverCard = null;
          drawOutdoorChart();
        };
        canvas.addEventListener('pointermove', onMove);
        canvas.addEventListener('pointerleave', onLeave);
        canvas.addEventListener('touchstart', onMove, { passive: true });
        canvas.addEventListener('touchmove', onMove, { passive: true });
        canvas.addEventListener('touchend', onLeave);
      }
    }
  }

  async function fetchOutdoorChart(force = false) {
    if (state.activeTab !== 'charts' || !isOutdoorChartMode()) return;
    const range = activeChartRange();
    const forecastDays = (state.weatherExpanded || state.tripMode) ? 16 : 5;
    const loc = state.weatherLocation;
    const qs = new URLSearchParams({ range, forecastDays: String(forecastDays) });
    if (loc && Number.isFinite(loc.lat) && Number.isFinite(loc.lon)) {
      qs.set('lat', String(loc.lat));
      qs.set('lon', String(loc.lon));
      if (loc.timezone) qs.set('tz', loc.timezone);
      if (loc.displayName) qs.set('name', loc.displayName);
    }
    const queryKey = qs.toString();
    if (!force && state.outChartData && state.outChartKey === queryKey) {
      drawOutdoorChart();
      return;
    }
    const seq = ++state.outChartSeq;
    state.outChartLoading = true;
    const emptyEls = el.chartsGrid.querySelectorAll
      ? Array.from(el.chartsGrid.querySelectorAll('.out-chart-empty'))
      : (el.chartsGrid.querySelector?.('.out-chart-empty') ? [el.chartsGrid.querySelector('.out-chart-empty')] : []);
    if (emptyEls.length && (!state.outChartData || force)) {
      emptyEls.forEach(emptyEl => {
        emptyEl.textContent = 'Loading outdoor history & forecast…';
        emptyEl.classList.remove('hidden');
      });
    }
    try {
      const resp = await fetch(`../panel/weather/chart?${queryKey}`, { cache: 'no-store' });
      if (seq !== state.outChartSeq) return;
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      state.outChartData = await resp.json();
      state.outChartKey = queryKey;
      state.outChartLoading = false;
      drawOutdoorChart();
    } catch (_) {
      if (seq !== state.outChartSeq) return;
      state.outChartLoading = false;
      if (!state.outChartData && emptyEls.length) {
        emptyEls.forEach(emptyEl => {
          emptyEl.textContent = 'Unable to load outdoor chart';
          emptyEl.classList.remove('hidden');
        });
      }
    }
  }

  function findNearestPoint(pts, targetT) {
    if (!pts || pts.length === 0) return null;
    let best = pts[0];
    let bestDiff = Math.abs(pts[0].t - targetT);
    for (let i = 1; i < pts.length; i++) {
      const d = Math.abs(pts[i].t - targetT);
      if (d < bestDiff) {
        bestDiff = d;
        best = pts[i];
      }
    }
    return best;
  }

  function drawOutdoorChart() {
    if (state.activeTab !== 'charts' || !isOutdoorChartMode()) return;
    const cards = el.chartsGrid.querySelectorAll
      ? Array.from(el.chartsGrid.querySelectorAll('.out-chart-card'))
      : [];
    if (cards.length > 0) {
      for (const card of cards) {
        const cardKind = card.getAttribute('data-out-card') || (state.chartMode === 'out-wind' ? 'wind' : 'out');
        const isWindMode = cardKind === 'wind';
        const showTooltip = !state.outChartsStacked || state.outChartHoverCard === cardKind;
        drawSingleOutdoorChart(card, isWindMode, showTooltip);
      }
    } else {
      drawSingleOutdoorChart(el.chartsGrid, state.chartMode === 'out-wind', true);
    }
  }

  function drawSingleOutdoorChart(rootEl, isWindMode, showTooltip) {
    const data = state.outChartData;
    const titleEl = rootEl.querySelector?.('.out-chart-title');
    const legTempEl = rootEl.querySelector?.('.out-leg-temp');
    const emptyEl = rootEl.querySelector?.('.out-chart-empty');
    const tooltipEl = rootEl.querySelector?.('.out-chart-tooltip');
    const canvas = rootEl.querySelector?.('.out-chart-canvas');
    const stage = rootEl.querySelector?.('.out-chart-stage');
    const unitLbl = state.useFahrenheit ? '°F' : '°C';
    if (legTempEl) legTempEl.textContent = `Temp (${unitLbl})`;
    if (!data) return;
    if (titleEl) {
      if (state.tripMode) {
        const tripName = data.locationName || (state.weatherLocation && state.weatherLocation.displayName) || BOLZANO_TRIP.displayName;
        titleEl.textContent = isWindMode
          ? `${tripName} · Wind (Dec 25 – Jan 4)`
          : `${tripName} · Trip (Dec 25 – Jan 4)`;
      } else if (isWindMode) {
        titleEl.textContent = `${data.locationName || 'Outdoor'} · Wind (+${data.forecastDays || 5}d)`;
      } else {
        const srcTag = data.pastSource === 'recorded' ? 'Recorded' : 'Historical';
        titleEl.textContent = `${data.locationName || 'Outdoor'} · ${srcTag} + ${data.forecastDays || 5}d`;
      }
    }

    const pastLeft = isWindMode ? (data.pastWind || []) : (data.pastTemp || []);
    const pastRight = isWindMode ? [] : (data.pastAh || []);
    const futureLeft = isWindMode ? (data.futureWind || []) : (data.futureTemp || []);
    const futureRight = isWindMode ? [] : (data.futureAh || []);
    const pastPrecip = isWindMode ? [] : (data.pastPrecip || []);
    const futurePrecip = isWindMode ? [] : (data.futurePrecip || []);
    const hasAny = pastLeft.length || pastRight.length || futureLeft.length || futureRight.length || pastPrecip.length || futurePrecip.length;
    if (emptyEl) {
      if (!hasAny) {
        emptyEl.textContent = 'No weather data available';
        emptyEl.classList.remove('hidden');
      } else {
        emptyEl.classList.add('hidden');
      }
    }
    if (!canvas || !stage || typeof canvas.getContext !== 'function' || !hasAny) return;

    const rect = stage.getBoundingClientRect();
    const w = Math.max(200, Math.floor(rect.width || 460));
    const h = Math.max(180, Math.floor(rect.height || 320));
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
    canvas.style.width = `${w}px`;
    canvas.style.height = `${h}px`;

    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const padL = isWindMode ? 48 : 44;
    const padR = isWindMode ? 16 : 40;
    const padT = 26;
    const padB = 26;
    const plotW = Math.max(60, w - padL - padR);
    const plotH = Math.max(60, h - padT - padB);

    const nowMs = data.nowEpochMs || Date.now();
    const startMs = Math.min(data.startEpochMs || (nowMs - 48 * 3600000), nowMs - 60000);
    const endMs = Math.max(data.endEpochMs || (nowMs + 5 * 86400000), nowMs + 60000);
    const pastMs = Math.max(1, nowMs - startMs);
    const futureMs = Math.max(1, endMs - nowMs);
    const rawNowFrac = pastMs / (pastMs + futureMs);
    const nowFrac = Math.max(0.20, Math.min(0.80, rawNowFrac));
    const nowX = padL + nowFrac * plotW;

    const xForTime = (t) => {
      if (t <= nowMs) return padL + Math.max(0, Math.min(1, (t - startMs) / pastMs)) * (nowFrac * plotW);
      return padL + (nowFrac + Math.max(0, Math.min(1, (t - nowMs) / futureMs)) * (1 - nowFrac)) * plotW;
    };
    const timeForX = (x) => {
      const clampedX = Math.max(padL, Math.min(padL + plotW, x));
      if (clampedX <= nowX) return startMs + ((clampedX - padL) / Math.max(1, nowX - padL)) * pastMs;
      return nowMs + ((clampedX - nowX) / Math.max(1, padL + plotW - nowX)) * futureMs;
    };

    const dispTemp = (c) => (state.useFahrenheit ? cToF(c) : c);
    const mappedPastL = isWindMode ? pastLeft : pastLeft.map(p => ({ t: p.t, v: dispTemp(p.v) }));
    const mappedFutL = isWindMode ? futureLeft : futureLeft.map(p => ({ t: p.t, v: dispTemp(p.v) }));
    const allLeft = [...mappedPastL, ...mappedFutL].map(p => p.v).filter(Number.isFinite);
    const allRight = [...pastRight, ...futureRight].map(p => p.v).filter(Number.isFinite);
    const allPrecip = [...pastPrecip, ...futurePrecip].map(p => p.v).filter(Number.isFinite);
    const pMax = Math.max(2, (allPrecip.length ? Math.max(...allPrecip) : 0) * 1.15);

    let lMin, lMax, rMin, rMax;
    if (isWindMode) {
      lMin = 0;
      const wMax = allLeft.length ? Math.max(...allLeft) : 15;
      lMax = Math.max(12, Math.ceil(wMax * 1.15 / 5) * 5);
      rMin = 0;
      rMax = 1;
    } else {
      lMin = allLeft.length ? Math.min(...allLeft) : (state.useFahrenheit ? 50 : 10);
      lMax = allLeft.length ? Math.max(...allLeft) : (state.useFahrenheit ? 85 : 30);
      if (lMax - lMin < 2) { lMin -= 1; lMax += 1; }
      const lPad = (lMax - lMin) * 0.12;
      lMin -= lPad; lMax += lPad;

      rMin = allRight.length ? Math.min(...allRight) : 6;
      rMax = allRight.length ? Math.max(...allRight) : 20;
      if (rMax - rMin < 2) { rMin = Math.max(0, rMin - 1); rMax += 1; }
      const rPad = (rMax - rMin) * 0.12;
      rMin = Math.max(0, rMin - rPad); rMax += rPad;
    }

    const yForLeft = (val) => padT + plotH - ((val - lMin) / Math.max(0.01, lMax - lMin)) * plotH;
    const yForRight = (val) => padT + plotH - ((val - rMin) / Math.max(0.01, rMax - rMin)) * plotH;

    ctx.fillStyle = 'rgba(56, 189, 248, 0.045)';
    ctx.fillRect(nowX, padT, padL + plotW - nowX, plotH);

    // Highlight Bolzano trip window when tripMode is active
    if (state.tripMode) {
      const bandStart = Math.max(nowMs, BOLZANO_TRIP.startEpochMs);
      const bandEnd = Math.min(endMs, BOLZANO_TRIP.endEpochMs);
      if (bandEnd > bandStart) {
        const bx1 = xForTime(bandStart);
        const bx2 = xForTime(bandEnd);
        const bw = Math.max(2, bx2 - bx1);
        ctx.save();
        ctx.fillStyle = 'rgba(56, 189, 248, 0.11)';
        ctx.fillRect(bx1, padT, bw, plotH);
        ctx.strokeStyle = 'rgba(56, 189, 248, 0.42)';
        ctx.lineWidth = 1;
        ctx.setLineDash([3, 3]);
        ctx.beginPath();
        ctx.moveTo(bx1, padT);
        ctx.lineTo(bx1, padT + plotH);
        if (bandEnd < endMs) {
          ctx.moveTo(bx2, padT);
          ctx.lineTo(bx2, padT + plotH);
        }
        ctx.stroke();
        ctx.setLineDash([]);
        ctx.fillStyle = 'rgba(56, 189, 248, 0.72)';
        ctx.fillRect(bx1, padT, bw, 2);
        if (bw >= 72) {
          ctx.font = '700 9.5px system-ui, -apple-system, sans-serif';
          ctx.fillStyle = 'rgba(125, 211, 252, 0.92)';
          ctx.textAlign = 'center';
          ctx.textBaseline = 'top';
          ctx.fillText(BOLZANO_TRIP.chartBandLabel, bx1 + bw / 2, padT + 5);
        }
        ctx.restore();
      }
    }

    const ticks = 4;
    ctx.font = '600 10px system-ui, -apple-system, sans-serif';
    for (let i = 0; i <= ticks; i++) {
      const f = i / ticks;
      const y = padT + plotH - f * plotH;
      ctx.strokeStyle = 'rgba(148, 163, 184, 0.12)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(padL + plotW, y);
      ctx.stroke();

      const lv = lMin + f * (lMax - lMin);
      ctx.fillStyle = isWindMode ? '#2dd4bf' : '#f59e0b';
      ctx.textAlign = 'right';
      ctx.textBaseline = 'middle';
      ctx.fillText(isWindMode ? `${Math.round(lv)}mph` : `${Math.round(lv)}°`, padL - 6, y);

      if (!isWindMode) {
        const rv = rMin + f * (rMax - rMin);
        ctx.fillStyle = '#38bdf8';
        ctx.textAlign = 'left';
        ctx.fillText(`${rv.toFixed(0)}g`, padL + plotW + 6, y);
      }
    }

    ctx.fillStyle = '#94a3b8';
    ctx.font = '600 10px system-ui, -apple-system, sans-serif';
    ctx.textBaseline = 'top';
    const xLabelY = padT + plotH + 7;
    const pastSpanPx = nowX - padL;
    const pastSteps = pastSpanPx >= 140 ? 2 : 1;
    for (let i = 0; i < pastSteps; i++) {
      const frac = i / pastSteps;
      const t = startMs + frac * pastMs;
      const x = xForTime(t);
      ctx.textAlign = i === 0 ? 'left' : 'center';
      ctx.fillText(formatChartTick(t, data.timezone, pastMs), x, xLabelY);
    }
    const futSpanPx = padL + plotW - nowX;
    const futSteps = futSpanPx >= 260 ? 4 : (futSpanPx >= 160 ? 3 : 2);
    for (let i = 1; i <= futSteps; i++) {
      const frac = i / futSteps;
      const t = nowMs + frac * futureMs;
      const x = xForTime(t);
      ctx.textAlign = i === futSteps ? 'right' : 'center';
      ctx.fillText(formatChartTick(t, data.timezone, futureMs), x, xLabelY);
    }

    const drawSeries = (pts, yFn, color, dashed, bridgeFromPt) => {
      if (!pts || pts.length === 0) return;
      ctx.save();
      ctx.strokeStyle = color;
      ctx.lineWidth = dashed ? 1.9 : 2.1;
      ctx.lineJoin = 'round';
      ctx.lineCap = 'round';
      if (dashed) ctx.setLineDash([5, 3]);
      ctx.beginPath();
      let started = false;
      if (bridgeFromPt && pts.length > 0 && Math.abs(pts[0].t - bridgeFromPt.t) <= 4 * 3600000) {
        ctx.moveTo(xForTime(bridgeFromPt.t), yFn(bridgeFromPt.v));
        started = true;
      }
      for (let i = 0; i < pts.length; i++) {
        const px = xForTime(pts[i].t);
        const py = yFn(pts[i].v);
        if (!started) {
          ctx.moveTo(px, py);
          started = true;
        } else {
          ctx.lineTo(px, py);
        }
      }
      ctx.stroke();
      ctx.restore();
    };

    const drawPrecipBars = (pts, isFuture) => {
      if (!pts || pts.length === 0) return;
      const regionW = isFuture ? (padL + plotW - nowX) : (nowX - padL);
      const barW = Math.max(2, Math.min(8, (regionW / Math.max(12, pts.length)) * 0.78));
      const baseY = padT + plotH;
      const maxBarH = plotH * 0.36;
      ctx.save();
      ctx.fillStyle = isFuture ? 'rgba(96, 165, 250, 0.34)' : 'rgba(59, 130, 246, 0.56)';
      ctx.strokeStyle = isFuture ? 'rgba(96, 165, 250, 0.72)' : 'rgba(96, 165, 250, 0.82)';
      ctx.lineWidth = 0.75;
      for (let i = 0; i < pts.length; i++) {
        const v = pts[i].v;
        if (!(v > 0.01)) continue;
        const px = xForTime(pts[i].t);
        const bh = Math.max(2, Math.min(maxBarH, (v / pMax) * maxBarH));
        ctx.fillRect(px - barW / 2, baseY - bh, barW, bh);
        if (isFuture && bh >= 3) {
          ctx.strokeRect(px - barW / 2, baseY - bh, barW, bh);
        }
      }
      ctx.restore();
    };

    const drawWindArea = (pts, isFuture, bridgeFromPt) => {
      if (!pts || pts.length === 0) return;
      const baseY = padT + plotH;
      ctx.save();
      ctx.fillStyle = isFuture ? 'rgba(45, 212, 191, 0.07)' : 'rgba(45, 212, 191, 0.13)';
      ctx.beginPath();
      let firstX = null;
      let lastX = null;
      if (bridgeFromPt && Math.abs(pts[0].t - bridgeFromPt.t) <= 4 * 3600000) {
        firstX = xForTime(bridgeFromPt.t);
        ctx.moveTo(firstX, baseY);
        ctx.lineTo(firstX, yForLeft(bridgeFromPt.v));
      }
      for (let i = 0; i < pts.length; i++) {
        const px = xForTime(pts[i].t);
        const py = yForLeft(pts[i].v);
        if (firstX == null) {
          firstX = px;
          ctx.moveTo(firstX, baseY);
          ctx.lineTo(px, py);
        } else {
          ctx.lineTo(px, py);
        }
        lastX = px;
      }
      if (lastX != null) {
        ctx.lineTo(lastX, baseY);
        ctx.closePath();
        ctx.fill();
      }
      ctx.restore();
    };

    if (isWindMode) {
      const bridgeWind = mappedPastL.length ? mappedPastL[mappedPastL.length - 1] : null;
      drawWindArea(mappedPastL, false, null);
      drawWindArea(mappedFutL, true, bridgeWind);
      drawSeries(mappedPastL, yForLeft, '#2dd4bf', false, null);
      drawSeries(mappedFutL, yForLeft, '#2dd4bf', true, bridgeWind);
    } else {
      drawPrecipBars(pastPrecip, false);
      drawPrecipBars(futurePrecip, true);
      drawSeries(pastRight, yForRight, '#38bdf8', false, null);
      drawSeries(futureRight, yForRight, '#38bdf8', true, pastRight.length ? pastRight[pastRight.length - 1] : null);
      drawSeries(mappedPastL, yForLeft, '#f59e0b', false, null);
      drawSeries(mappedFutL, yForLeft, '#f59e0b', true, mappedPastL.length ? mappedPastL[mappedPastL.length - 1] : null);
    }

    ctx.save();
    ctx.strokeStyle = 'rgba(226, 232, 240, 0.55)';
    ctx.lineWidth = 1.25;
    ctx.setLineDash([4, 3]);
    ctx.beginPath();
    ctx.moveTo(nowX, padT - 4);
    ctx.lineTo(nowX, padT + plotH);
    ctx.stroke();
    ctx.restore();

    const pillText = data.nowLabel ? `Now · ${data.nowLabel}` : 'Now';
    ctx.font = '700 10px system-ui, -apple-system, sans-serif';
    const pillW = ctx.measureText(pillText).width + 12;
    const pillH = 16;
    const pillX = Math.max(padL, Math.min(padL + plotW - pillW, nowX - pillW / 2));
    const pillY = 4;
    ctx.fillStyle = 'rgba(15, 23, 42, 0.94)';
    ctx.strokeStyle = 'rgba(148, 163, 184, 0.48)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    if (typeof ctx.roundRect === 'function') {
      ctx.roundRect(pillX, pillY, pillW, pillH, 8);
    } else {
      ctx.rect(pillX, pillY, pillW, pillH);
    }
    ctx.fill();
    ctx.stroke();
    ctx.fillStyle = '#f8fafc';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(pillText, pillX + pillW / 2, pillY + pillH / 2 + 0.5);

    ctx.font = '600 9.5px system-ui, -apple-system, sans-serif';
    ctx.fillStyle = 'rgba(148, 163, 184, 0.72)';
    ctx.textBaseline = 'top';
    if (nowX - padL >= 72) {
      ctx.textAlign = 'right';
      const beforeLbl = (!isWindMode && data.pastSource === 'recorded') ? 'Recorded' : 'Historical';
      ctx.fillText(beforeLbl, nowX - 6, padT + 2);
    }
    if (padL + plotW - nowX >= 72) {
      ctx.textAlign = 'left';
      ctx.fillText(`Forecast +${data.forecastDays || 5}d`, nowX + 6, padT + 2);
    }

    if (state.outChartHoverX != null && state.outChartHoverX >= padL && state.outChartHoverX <= padL + plotW) {
      const hoverT = timeForX(state.outChartHoverX);
      const isFuture = hoverT > nowMs;
      const lPt = findNearestPoint(isFuture ? mappedFutL : mappedPastL, hoverT);
      const rPt = isWindMode ? null : findNearestPoint(isFuture ? futureRight : pastRight, hoverT);
      const pPt = isWindMode ? null : findNearestPoint(isFuture ? futurePrecip : pastPrecip, hoverT);
      const refT = lPt ? lPt.t : (rPt ? rPt.t : hoverT);
      const cx = xForTime(refT);

      ctx.save();
      ctx.strokeStyle = 'rgba(248, 250, 252, 0.32)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(cx, padT);
      ctx.lineTo(cx, padT + plotH);
      ctx.stroke();
      if (lPt) {
        ctx.fillStyle = isWindMode ? '#2dd4bf' : '#f59e0b';
        ctx.beginPath();
        ctx.arc(xForTime(lPt.t), yForLeft(lPt.v), 3.5, 0, Math.PI * 2);
        ctx.fill();
      }
      if (rPt) {
        ctx.fillStyle = '#38bdf8';
        ctx.beginPath();
        ctx.arc(xForTime(rPt.t), yForRight(rPt.v), 3.5, 0, Math.PI * 2);
        ctx.fill();
      }
      ctx.restore();

      if (tooltipEl && showTooltip) {
        const tag = isFuture ? 'Forecast' : ((!isWindMode && data.pastSource === 'recorded') ? 'Recorded' : 'Historical');
        const rowsHtml = isWindMode
          ? `<div class="out-tt-row"><i class="out-leg-dot wind"></i><span>Wind</span><strong>${lPt ? `${lPt.v.toFixed(1)} mph` : '--'}</strong></div>`
          : `<div class="out-tt-row"><i class="out-leg-dot temp"></i><span>Temp</span><strong>${lPt ? `${lPt.v.toFixed(1)}${unitLbl}` : '--'}</strong></div>
             <div class="out-tt-row"><i class="out-leg-dot ah"></i><span>AH</span><strong>${rPt ? `${rPt.v.toFixed(1)} g/m³` : '--'}</strong></div>
             <div class="out-tt-row"><i class="out-leg-bar"></i><span>Precip</span><strong>${pPt ? `${pPt.v.toFixed(1)} mm/h` : '0.0 mm/h'}</strong></div>`;
        tooltipEl.innerHTML = `
          <div class="out-tt-hdr"><span>${escapeHtml(formatChartTooltipTime(refT, data.timezone))}</span><span class="out-tt-tag${isFuture ? ' fut' : ''}">${tag}</span></div>
          ${rowsHtml}
        `;
        tooltipEl.classList.remove('hidden');
        const placeLeft = cx > padL + plotW * 0.58;
        tooltipEl.style.left = placeLeft ? `${Math.max(8, cx - 165)}px` : `${Math.min(w - 170, cx + 10)}px`;
        tooltipEl.style.top = `${padT + 8}px`;
      } else if (tooltipEl) {
        tooltipEl.classList.add('hidden');
      }
    } else if (tooltipEl) {
      tooltipEl.classList.add('hidden');
    }
  }

  // ── Native indoor charts (Temp / Humidity / CO₂) from InfluxDB, silently refreshed every 5s ──
  const INDOOR_POLL_MS = 5000;
  const INDOOR_SERIES = [
    { key: 'AVERAGE', label: 'Average', color: '#56A64B', width: 2.4 },
    { key: 'LIVING-ROOM', label: 'Living Room', color: '#F2495C', width: 1.5 },
    { key: 'BEDROOM', label: 'Bedroom', color: '#3274D9', width: 1.5 },
    { key: 'TARGET', label: 'Target', color: '#8E8E8E', width: 1.4, dashed: true, step: true }
  ];
  const INDOOR_TITLES = { temp: 'Indoor Temperature', ah: 'Indoor Absolute Humidity', 'temp-ah': 'Temp & AH Averages', co2: 'Indoor CO₂' };

  function isIndoorChartMode(mode = state.chartMode) {
    return mode === 'temp' || mode === 'ah' || mode === 'temp-ah' || mode === 'co2';
  }

  function indoorSeriesColor(def) {
    return def.color;
  }

  function indoorUnitLabel(metric) {
    if (metric === 'ah') return 'g/m³';
    if (metric === 'co2') return 'ppm';
    return state.useFahrenheit ? '°F' : '°C';
  }

  function currentIndoorKey() {
    return new URLSearchParams({ metric: state.chartMode, range: state.chartRange }).toString();
  }

  function stopIndoorPoll() {
    if (state.indoorPollTimer) {
      clearInterval(state.indoorPollTimer);
      state.indoorPollTimer = null;
    }
  }

  function startIndoorPoll() {
    stopIndoorPoll();
    state.indoorPollTimer = setInterval(() => {
      if (document.hidden || state.activeTab !== 'charts' || !isIndoorChartMode()) return;
      if (state.indoorChartLoading) return;
      fetchIndoorChart(true);
    }, INDOOR_POLL_MS);
  }

  const COMBINED_TEMP_AH_SERIES = [
    { key: 'temp-avg', metric: 'temp', srcKey: 'AVERAGE', label: 'Temp Avg', color: '#3274D9', width: 2.2, dashed: false, step: false, axis: 'left' },
    { key: 'temp-target', metric: 'temp', srcKey: 'TARGET', label: 'Temp Target', color: '#3274D9', width: 1.5, dashed: true, step: true, axis: 'left' },
    { key: 'ah-avg', metric: 'ah', srcKey: 'AVERAGE', label: 'AH Avg', color: '#56A64B', width: 2.2, dashed: false, step: false, axis: 'right' },
    { key: 'ah-target', metric: 'ah', srcKey: 'TARGET', label: 'AH Target', color: '#56A64B', width: 1.5, dashed: true, step: true, axis: 'right' }
  ];

  function mountIndoorChartShell() {
    const metric = state.chartMode;
    const existing = el.chartsGrid.querySelector?.(`.indoor-chart-card[data-metric="${metric}"]`);
    if (existing) {
      drawIndoorChart();
      return;
    }
    const legendHtml = metric === 'temp-ah'
      ? COMBINED_TEMP_AH_SERIES
          .map(s => `<span class="out-leg-item"><i class="in-leg-line${s.dashed ? ' dashed' : ''}" style="border-top-color:${s.color}"></i><span>${s.label}</span></span>`)
          .join('')
      : INDOOR_SERIES
          .filter(s => metric !== 'co2' || s.key !== 'TARGET')
          .map(s => `<span class="out-leg-item"><i class="in-leg-line${s.dashed ? ' dashed' : ''}" style="border-top-color:${indoorSeriesColor(s, metric)}"></i><span>${s.label}</span></span>`)
          .join('');
    const titleText = metric === 'temp-ah'
      ? `${INDOOR_TITLES[metric]} (${state.useFahrenheit ? '°F' : '°C'} / g/m³)`
      : `${INDOOR_TITLES[metric]} (${indoorUnitLabel(metric)})`;
    el.chartsGrid.innerHTML = `
      <div class="out-chart-card indoor-chart-card" data-metric="${metric}">
        <div class="out-chart-hdr">
          <div class="out-chart-title indoor-chart-title">${titleText}</div>
          <div class="out-chart-legend">${legendHtml}</div>
        </div>
        <div class="out-chart-stage indoor-chart-stage">
          <canvas class="out-chart-canvas indoor-chart-canvas"></canvas>
          <div class="out-chart-tooltip indoor-chart-tooltip hidden"></div>
          <div class="out-chart-empty indoor-chart-empty">Loading chart…</div>
        </div>
      </div>
    `;
    const canvas = el.chartsGrid.querySelector?.('.indoor-chart-canvas');
    if (canvas && typeof canvas.addEventListener === 'function') {
      const onMove = (ev) => {
        const rect = canvas.getBoundingClientRect();
        if (!rect || rect.width <= 0) return;
        const clientX = ev.touches ? ev.touches[0].clientX : ev.clientX;
        state.indoorChartHoverX = clientX - rect.left;
        drawIndoorChart();
      };
      const onLeave = () => {
        state.indoorChartHoverX = null;
        drawIndoorChart();
      };
      canvas.addEventListener('pointermove', onMove);
      canvas.addEventListener('pointerleave', onLeave);
      canvas.addEventListener('touchstart', onMove, { passive: true });
      canvas.addEventListener('touchmove', onMove, { passive: true });
      canvas.addEventListener('touchend', onLeave);
    }
    drawIndoorChart();
  }

  async function fetchIndoorChart(force = false) {
    if (state.activeTab !== 'charts' || !isIndoorChartMode()) return;
    const key = currentIndoorKey();
    if (!force && state.indoorChartData && state.indoorChartKey === key) {
      drawIndoorChart();
      return;
    }
    const seq = ++state.indoorChartSeq;
    state.indoorChartLoading = true;
    try {
      if (state.chartMode === 'temp-ah') {
        const range = encodeURIComponent(state.chartRange);
        const [rTemp, rAh] = await Promise.all([
          fetch(`../panel/indoor/chart?metric=temp&range=${range}`, { cache: 'no-store' }),
          fetch(`../panel/indoor/chart?metric=ah&range=${range}`, { cache: 'no-store' })
        ]);
        if (seq !== state.indoorChartSeq) return;
        if (!rTemp.ok || !rAh.ok) throw new Error(`HTTP ${rTemp.status}/${rAh.status}`);
        const [tempData, ahData] = await Promise.all([rTemp.json(), rAh.json()]);
        if (seq !== state.indoorChartSeq) return;
        state.indoorChartData = { metric: 'temp-ah', temp: tempData, ah: ahData };
      } else {
        const resp = await fetch(`../panel/indoor/chart?${key}`, { cache: 'no-store' });
        if (seq !== state.indoorChartSeq) return;
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        const data = await resp.json();
        if (seq !== state.indoorChartSeq) return;
        state.indoorChartData = data;
      }
      state.indoorChartKey = key;
      drawIndoorChart();
    } catch (_) {
      if (seq !== state.indoorChartSeq) return;
      if (state.indoorChartKey !== key) {
        const emptyEl = el.chartsGrid.querySelector?.('.indoor-chart-empty');
        if (emptyEl) {
          emptyEl.textContent = 'Unable to load chart';
          emptyEl.classList.remove('hidden');
        }
      }
    } finally {
      if (seq === state.indoorChartSeq) state.indoorChartLoading = false;
    }
  }

  function drawIndoorChart() {
    if (state.activeTab !== 'charts' || !isIndoorChartMode()) return;
    const metric = state.chartMode;
    const data = state.indoorChartData;
    const ready = Boolean(data && data.metric === metric && state.indoorChartKey === currentIndoorKey());
    if (metric === 'temp-ah') {
      drawCombinedTempAhChartInto(el.chartsGrid, ready ? data : null, state.indoorChartHoverX, true);
      return;
    }
    drawIndoorChartInto(el.chartsGrid, metric, ready ? data : null, state.indoorChartHoverX, true);
  }

  function drawCombinedTempAhChartInto(rootEl, data, hoverX, showTooltip) {
    if (!rootEl) return;
    const titleEl = rootEl.querySelector?.('.indoor-chart-title');
    const emptyEl = rootEl.querySelector?.('.indoor-chart-empty');
    const tooltipEl = rootEl.querySelector?.('.indoor-chart-tooltip');
    const canvas = rootEl.querySelector?.('.indoor-chart-canvas');
    const stage = rootEl.querySelector?.('.indoor-chart-stage');
    const tempUnit = state.useFahrenheit ? '°F' : '°C';
    if (titleEl) titleEl.textContent = `${INDOOR_TITLES['temp-ah']} (${tempUnit} / g/m³)`;
    if (!data || data.metric !== 'temp-ah') return;

    const tempData = data.temp || {};
    const ahData = data.ah || {};
    const convTemp = (v) => (state.useFahrenheit ? cToF(v) : v);

    const series = COMBINED_TEMP_AH_SERIES.map(def => {
      const src = def.metric === 'temp' ? tempData.series : ahData.series;
      const raw = src && Array.isArray(src[def.srcKey]) ? src[def.srcKey] : [];
      const pts = raw.map(p => ({ t: p.t, v: def.metric === 'temp' ? convTemp(p.v) : p.v })).filter(p => Number.isFinite(p.v));
      return { ...def, pts };
    }).filter(s => s.pts.length > 0);

    if (emptyEl) {
      if (series.length === 0) {
        emptyEl.textContent = 'No data for this range';
        emptyEl.classList.remove('hidden');
      } else {
        emptyEl.classList.add('hidden');
      }
    }
    if (!canvas || !stage || typeof canvas.getContext !== 'function' || series.length === 0) return;

    const rect = stage.getBoundingClientRect();
    const w = Math.max(200, Math.floor(rect.width || 460));
    const h = Math.max(140, Math.floor(rect.height || 260));
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
      canvas.style.width = '100%';
      canvas.style.height = '100%';
    }
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const padL = 44;
    const padR = 44;
    const padT = 14;
    const padB = 24;
    const plotW = Math.max(60, w - padL - padR);
    const plotH = Math.max(60, h - padT - padB);

    const endMs = tempData.nowEpochMs || ahData.nowEpochMs || Date.now();
    const startMs = Math.min(tempData.startEpochMs || ahData.startEpochMs || (endMs - 6 * 3600000), endMs - 60000);
    const spanMs = Math.max(1, endMs - startMs);
    const stepMs = Math.max(1000, ((tempData.stepSeconds || ahData.stepSeconds || 60)) * 1000);
    const xForTime = (t) => padL + Math.max(0, Math.min(1, (t - startMs) / spanMs)) * plotW;
    const timeForX = (x) => startMs + ((Math.max(padL, Math.min(padL + plotW, x)) - padL) / plotW) * spanMs;

    const computeBounds = (axis, minSpan) => {
      const vals = series.filter(s => s.axis === axis).flatMap(s => s.pts.map(p => p.v));
      if (vals.length === 0) return { min: 0, max: 1, span: 1 };
      let mn = Math.min(...vals);
      let mx = Math.max(...vals);
      if (mx - mn < minSpan) {
        const mid = (mx + mn) / 2;
        mn = mid - minSpan / 2;
        mx = mid + minSpan / 2;
      }
      const pad = (mx - mn) * 0.1;
      mn -= pad;
      mx += pad;
      return { min: mn, max: mx, span: Math.max(1e-6, mx - mn) };
    };
    const leftB = computeBounds('left', state.useFahrenheit ? 1.5 : 0.8);
    const rightB = computeBounds('right', 0.6);
    const yFor = (axis, v) => {
      const b = axis === 'right' ? rightB : leftB;
      return padT + plotH - ((v - b.min) / b.span) * plotH;
    };

    const ticks = 4;
    ctx.font = '600 10px system-ui, -apple-system, sans-serif';
    const leftDec = leftB.span < 3 ? 1 : 0;
    const rightDec = rightB.span < 3 ? 1 : 0;
    for (let i = 0; i <= ticks; i++) {
      const f = i / ticks;
      const y = padT + plotH - f * plotH;
      ctx.strokeStyle = 'rgba(148, 163, 184, 0.12)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(padL + plotW, y);
      ctx.stroke();

      ctx.textBaseline = 'middle';
      ctx.fillStyle = '#3274D9';
      ctx.textAlign = 'right';
      ctx.fillText(`${(leftB.min + f * leftB.span).toFixed(leftDec)}°`, padL - 6, y);

      ctx.fillStyle = '#56A64B';
      ctx.textAlign = 'left';
      ctx.fillText(`${(rightB.min + f * rightB.span).toFixed(rightDec)}`, padL + plotW + 6, y);
    }

    ctx.fillStyle = '#94a3b8';
    ctx.textBaseline = 'top';
    const xTicks = plotW >= 420 ? 5 : (plotW >= 260 ? 4 : 3);
    for (let i = 0; i <= xTicks; i++) {
      const t = startMs + (i / xTicks) * spanMs;
      ctx.textAlign = i === 0 ? 'left' : (i === xTicks ? 'right' : 'center');
      ctx.fillText(formatChartTick(t, undefined, spanMs), xForTime(t), padT + plotH + 7);
    }

    const gapMs = stepMs * 3.5;
    for (const s of series) {
      ctx.save();
      ctx.strokeStyle = s.color;
      ctx.lineWidth = s.width;
      ctx.lineJoin = 'round';
      ctx.lineCap = 'round';
      if (s.dashed) ctx.setLineDash([5, 4]);
      ctx.beginPath();
      let prev = null;
      for (const p of s.pts) {
        const x = xForTime(p.t);
        const y = yFor(s.axis, p.v);
        if (!prev || p.t - prev.t > gapMs) {
          ctx.moveTo(x, y);
        } else if (s.step) {
          ctx.lineTo(x, yFor(s.axis, prev.v));
          ctx.lineTo(x, y);
        } else {
          ctx.lineTo(x, y);
        }
        prev = p;
      }
      ctx.stroke();
      ctx.restore();
    }

    if (showTooltip && tooltipEl && hoverX != null && hoverX >= padL && hoverX <= padL + plotW) {
      const tTarget = timeForX(hoverX);
      ctx.save();
      ctx.strokeStyle = 'rgba(226, 232, 240, 0.35)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(hoverX, padT);
      ctx.lineTo(hoverX, padT + plotH);
      ctx.stroke();
      ctx.restore();

      const rows = [];
      for (const s of series) {
        let best = null;
        let bestDist = Infinity;
        for (const p of s.pts) {
          const d = Math.abs(p.t - tTarget);
          if (d < bestDist) { bestDist = d; best = p; }
        }
        if (best && bestDist <= gapMs) {
          const unit = s.metric === 'temp' ? tempUnit : ' g/m³';
          rows.push(`<div class="out-tt-row"><span style="color:${s.color}">●</span> ${s.label}: <b>${best.v.toFixed(1)}${unit}</b></div>`);
        }
      }
      if (rows.length > 0) {
        tooltipEl.innerHTML = `<div class="out-tt-time">${formatChartTick(tTarget, undefined, spanMs)}</div>${rows.join('')}`;
        tooltipEl.classList.remove('hidden');
        const tipW = tooltipEl.offsetWidth || 150;
        const left = hoverX + 12 + tipW > w ? Math.max(4, hoverX - tipW - 12) : hoverX + 12;
        tooltipEl.style.left = `${left}px`;
        tooltipEl.style.top = `${padT + 6}px`;
      } else {
        tooltipEl.classList.add('hidden');
      }
    } else if (tooltipEl) {
      tooltipEl.classList.add('hidden');
    }
  }

  function drawIndoorChartInto(rootEl, metric, data, hoverX, showTooltip) {
    if (!rootEl) return;
    const titleEl = rootEl.querySelector?.('.indoor-chart-title');
    const emptyEl = rootEl.querySelector?.('.indoor-chart-empty');
    const tooltipEl = rootEl.querySelector?.('.indoor-chart-tooltip');
    const canvas = rootEl.querySelector?.('.indoor-chart-canvas');
    const stage = rootEl.querySelector?.('.indoor-chart-stage');
    const unitLbl = indoorUnitLabel(metric);
    if (titleEl) titleEl.textContent = `${INDOOR_TITLES[metric]} (${unitLbl})`;
    if (!data || data.metric !== metric) return;

    const isTemp = metric === 'temp';
    const conv = (v) => (isTemp && state.useFahrenheit ? cToF(v) : v);
    const seriesMap = data.series || {};
    const series = INDOOR_SERIES
      .filter(def => Array.isArray(seriesMap[def.key]) && seriesMap[def.key].length > 0)
      .map(def => ({
        ...def,
        color: indoorSeriesColor(def, metric),
        pts: seriesMap[def.key].map(p => ({ t: p.t, v: conv(p.v) })).filter(p => Number.isFinite(p.v))
      }))
      .filter(s => s.pts.length > 0);

    if (emptyEl) {
      if (series.length === 0) {
        emptyEl.textContent = 'No data for this range';
        emptyEl.classList.remove('hidden');
      } else {
        emptyEl.classList.add('hidden');
      }
    }
    if (!canvas || !stage || typeof canvas.getContext !== 'function' || series.length === 0) return;

    const rect = stage.getBoundingClientRect();
    const w = Math.max(200, Math.floor(rect.width || 460));
    const h = Math.max(140, Math.floor(rect.height || 260));
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
      canvas.style.width = '100%';
      canvas.style.height = '100%';
    }
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const padL = 46;
    const padR = 14;
    const padT = 14;
    const padB = 24;
    const plotW = Math.max(60, w - padL - padR);
    const plotH = Math.max(60, h - padT - padB);

    const endMs = data.nowEpochMs || Date.now();
    const startMs = Math.min(data.startEpochMs || (endMs - 6 * 3600000), endMs - 60000);
    const spanMs = Math.max(1, endMs - startMs);
    const stepMs = Math.max(1000, (data.stepSeconds || 60) * 1000);
    const xForTime = (t) => padL + Math.max(0, Math.min(1, (t - startMs) / spanMs)) * plotW;
    const timeForX = (x) => startMs + ((Math.max(padL, Math.min(padL + plotW, x)) - padL) / plotW) * spanMs;

    const allVals = series.flatMap(s => s.pts.map(p => p.v));
    let yMin = Math.min(...allVals);
    let yMax = Math.max(...allVals);
    const minSpan = metric === 'co2' ? 60 : (metric === 'ah' ? 0.6 : (state.useFahrenheit ? 1.5 : 0.8));
    if (yMax - yMin < minSpan) {
      const mid = (yMax + yMin) / 2;
      yMin = mid - minSpan / 2;
      yMax = mid + minSpan / 2;
    }
    const yPad = (yMax - yMin) * 0.1;
    yMin -= yPad;
    yMax += yPad;
    const yFor = (v) => padT + plotH - ((v - yMin) / Math.max(1e-6, yMax - yMin)) * plotH;
    const ySpan = yMax - yMin;
    const decimals = metric === 'co2' ? 0 : (ySpan < 3 ? 1 : 0);

    const ticks = 4;
    ctx.font = '600 10px system-ui, -apple-system, sans-serif';
    for (let i = 0; i <= ticks; i++) {
      const f = i / ticks;
      const y = padT + plotH - f * plotH;
      ctx.strokeStyle = 'rgba(148, 163, 184, 0.12)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(padL, y);
      ctx.lineTo(padL + plotW, y);
      ctx.stroke();
      const v = yMin + f * ySpan;
      ctx.fillStyle = '#94a3b8';
      ctx.textAlign = 'right';
      ctx.textBaseline = 'middle';
      ctx.fillText(`${v.toFixed(decimals)}${isTemp ? '°' : ''}`, padL - 6, y);
    }

    ctx.fillStyle = '#94a3b8';
    ctx.textBaseline = 'top';
    const xTicks = plotW >= 420 ? 5 : (plotW >= 260 ? 4 : 3);
    for (let i = 0; i <= xTicks; i++) {
      const t = startMs + (i / xTicks) * spanMs;
      ctx.textAlign = i === 0 ? 'left' : (i === xTicks ? 'right' : 'center');
      ctx.fillText(formatChartTick(t, undefined, spanMs), xForTime(t), padT + plotH + 7);
    }

    const gapMs = stepMs * 3.5;
    const tracePath = (s) => {
      ctx.beginPath();
      let prev = null;
      for (const p of s.pts) {
        const x = xForTime(p.t);
        const y = yFor(p.v);
        if (!prev || p.t - prev.t > gapMs) {
          ctx.moveTo(x, y);
        } else if (s.step) {
          ctx.lineTo(x, yFor(prev.v));
          ctx.lineTo(x, y);
        } else {
          ctx.lineTo(x, y);
        }
        prev = p;
      }
    };

    const avg = series.find(s => s.key === 'AVERAGE');
    if (avg && avg.pts.length > 1) {
      const grad = ctx.createLinearGradient(0, padT, 0, padT + plotH);
      grad.addColorStop(0, `${avg.color}33`);
      grad.addColorStop(1, `${avg.color}00`);
      ctx.save();
      ctx.beginPath();
      ctx.moveTo(xForTime(avg.pts[0].t), padT + plotH);
      for (const p of avg.pts) ctx.lineTo(xForTime(p.t), yFor(p.v));
      ctx.lineTo(xForTime(avg.pts[avg.pts.length - 1].t), padT + plotH);
      ctx.closePath();
      ctx.fillStyle = grad;
      ctx.fill();
      ctx.restore();
    }

    const drawOrder = ['TARGET', 'LIVING-ROOM', 'BEDROOM', 'AVERAGE'];
    for (const key of drawOrder) {
      const s = series.find(x => x.key === key);
      if (!s) continue;
      ctx.save();
      ctx.strokeStyle = s.color;
      ctx.lineWidth = s.width;
      ctx.lineJoin = 'round';
      ctx.lineCap = 'round';
      ctx.globalAlpha = key === 'AVERAGE' || key === 'TARGET' ? 1 : 0.85;
      if (s.dashed) ctx.setLineDash([5, 4]);
      tracePath(s);
      ctx.stroke();
      ctx.restore();
    }

    if (avg) {
      const last = avg.pts[avg.pts.length - 1];
      ctx.save();
      ctx.fillStyle = avg.color;
      ctx.beginPath();
      ctx.arc(xForTime(last.t), yFor(last.v), 3.2, 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
    }

    if (hoverX != null && hoverX >= padL && hoverX <= padL + plotW) {
      const hoverT = timeForX(hoverX);
      const ref = findNearestPoint((avg || series[0]).pts, hoverT);
      const refT = ref ? ref.t : hoverT;
      const cx = xForTime(refT);
      ctx.save();
      ctx.strokeStyle = 'rgba(248, 250, 252, 0.32)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(cx, padT);
      ctx.lineTo(cx, padT + plotH);
      ctx.stroke();
      const rows = [];
      for (const s of series) {
        const p = findNearestPoint(s.pts, refT);
        if (!p || Math.abs(p.t - refT) > gapMs) continue;
        ctx.fillStyle = s.color;
        ctx.beginPath();
        ctx.arc(xForTime(p.t), yFor(p.v), 3.2, 0, Math.PI * 2);
        ctx.fill();
        const valStr = metric === 'co2' ? `${Math.round(p.v)} ppm` : `${p.v.toFixed(1)}${isTemp ? unitLbl : ' g/m³'}`;
        rows.push(`<div class="out-tt-row"><i class="in-leg-line${s.dashed ? ' dashed' : ''}" style="border-top-color:${s.color}"></i><span>${s.label}</span><strong>${valStr}</strong></div>`);
      }
      ctx.restore();
      if (tooltipEl && showTooltip) {
        tooltipEl.innerHTML = `
          <div class="out-tt-hdr"><span>${escapeHtml(formatChartTooltipTime(refT))}</span></div>
          ${rows.join('')}
        `;
        tooltipEl.classList.remove('hidden');
        const placeLeft = cx > padL + plotW * 0.58;
        tooltipEl.style.left = placeLeft ? `${Math.max(8, cx - 175)}px` : `${Math.min(w - 175, cx + 10)}px`;
        tooltipEl.style.top = `${padT + 6}px`;
      } else if (tooltipEl) {
        tooltipEl.classList.add('hidden');
      }
    } else if (tooltipEl) {
      tooltipEl.classList.add('hidden');
    }
  }

  // ── Desktop Home Stacked Indoor Charts (Option B: Temp, Humidity, CO₂) ──
  const HOME_CHART_METRICS = ['temp', 'ah', 'co2'];

  function isDesktopHomeChartsEnabled() {
    return Boolean(el.homeChartsSection && el.homeChartsStack && isDesktopStackedWeather());
  }

  function stopHomeChartsPoll() {
    if (state.homeChartsPollTimer) {
      clearInterval(state.homeChartsPollTimer);
      state.homeChartsPollTimer = null;
    }
  }

  function startHomeChartsPoll() {
    stopHomeChartsPoll();
    state.homeChartsPollTimer = setInterval(() => {
      if (document.hidden || state.activeTab !== 'controls' || !isDesktopHomeChartsEnabled()) return;
      if (state.homeChartsLoading) return;
      fetchHomeCharts(true);
    }, INDOOR_POLL_MS);
  }

  function syncHomeChartRangeButtons() {
    if (!el.homeChartRangeGroup) return;
    const current = state.chartRange;
    el.homeChartRangeGroup.innerHTML = Array.from(CHART_RANGES)
      .map(r => `<button type="button" class="seg-btn${r === current ? ' active' : ''}" data-home-range="${r}">${r}</button>`)
      .join('');
  }

  function mountHomeChartsShell() {
    if (!el.homeChartsStack) return;
    if (el.homeChartsStack.querySelector?.('.home-chart-card')) {
      drawHomeCharts();
      return;
    }
    el.homeChartsStack.innerHTML = HOME_CHART_METRICS.map(metric => `
      <div class="out-chart-card indoor-chart-card home-chart-card" data-home-metric="${metric}">
        <div class="out-chart-hdr">
          <div class="out-chart-title indoor-chart-title">${INDOOR_TITLES[metric]} (${indoorUnitLabel(metric)})</div>
          <button type="button" class="home-chart-expand" data-home-expand="${metric}" title="Expand full-screen chart" aria-label="Expand ${INDOOR_TITLES[metric]}">⤢</button>
        </div>
        <div class="out-chart-stage indoor-chart-stage">
          <canvas class="out-chart-canvas indoor-chart-canvas"></canvas>
          <div class="out-chart-tooltip indoor-chart-tooltip hidden"></div>
          <div class="out-chart-empty indoor-chart-empty">Loading chart…</div>
        </div>
      </div>
    `).join('');
    const cards = el.homeChartsStack.querySelectorAll
      ? Array.from(el.homeChartsStack.querySelectorAll('.home-chart-card'))
      : [];
    for (const card of cards) {
      const metric = card.getAttribute('data-home-metric');
      const canvas = card.querySelector?.('.indoor-chart-canvas');
      if (canvas && typeof canvas.addEventListener === 'function') {
        const onMove = (ev) => {
          const rect = canvas.getBoundingClientRect();
          if (!rect || rect.width <= 0) return;
          const clientX = ev.touches ? ev.touches[0].clientX : ev.clientX;
          state.homeChartsHoverX = clientX - rect.left;
          state.homeChartsHoverMetric = metric;
          drawHomeCharts();
        };
        const onLeave = () => {
          state.homeChartsHoverX = null;
          state.homeChartsHoverMetric = null;
          drawHomeCharts();
        };
        canvas.addEventListener('pointermove', onMove);
        canvas.addEventListener('pointerleave', onLeave);
        canvas.addEventListener('touchstart', onMove, { passive: true });
        canvas.addEventListener('touchmove', onMove, { passive: true });
        canvas.addEventListener('touchend', onLeave);
      }
    }
    drawHomeCharts();
  }

  function drawHomeCharts() {
    if (state.activeTab !== 'controls' || !isDesktopHomeChartsEnabled()) return;
    const cards = el.homeChartsStack.querySelectorAll
      ? Array.from(el.homeChartsStack.querySelectorAll('.home-chart-card'))
      : [];
    for (const card of cards) {
      const metric = card.getAttribute('data-home-metric');
      const data = state.homeChartsData[metric];
      const showTooltip = state.homeChartsHoverMetric === metric;
      drawIndoorChartInto(card, metric, data, state.homeChartsHoverX, showTooltip);
    }
  }

  async function fetchHomeCharts(force = false) {
    if (state.activeTab !== 'controls' || !isDesktopHomeChartsEnabled()) return;
    const range = state.chartRange;
    if (!force && state.homeChartsKey === range && HOME_CHART_METRICS.every(m => state.homeChartsData[m])) {
      drawHomeCharts();
      return;
    }
    const seq = ++state.homeChartsSeq;
    state.homeChartsLoading = true;
    try {
      const results = await Promise.all(HOME_CHART_METRICS.map(async (metric) => {
        const qs = new URLSearchParams({ metric, range }).toString();
        const resp = await fetch(`../panel/indoor/chart?${qs}`, { cache: 'no-store' });
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        return [metric, await resp.json()];
      }));
      if (seq !== state.homeChartsSeq) return;
      for (const [metric, data] of results) {
        state.homeChartsData[metric] = data;
      }
      state.homeChartsKey = range;
      drawHomeCharts();
    } catch (_) {
      if (seq !== state.homeChartsSeq) return;
      if (state.homeChartsKey !== range && el.homeChartsStack?.querySelectorAll) {
        el.homeChartsStack.querySelectorAll('.indoor-chart-empty').forEach(emptyEl => {
          emptyEl.textContent = 'Unable to load chart';
          emptyEl.classList.remove('hidden');
        });
      }
    } finally {
      if (seq === state.homeChartsSeq) state.homeChartsLoading = false;
    }
  }

  function syncHomeChartsVisibility(forceReload = false) {
    if (!el.homeChartsSection) return;
    const show = state.activeTab === 'controls' && isDesktopHomeChartsEnabled();
    el.homeChartsSection.classList.toggle('hidden', !show);
    if (show) {
      syncHomeChartRangeButtons();
      mountHomeChartsShell();
      fetchHomeCharts(forceReload);
      startHomeChartsPoll();
    } else {
      stopHomeChartsPoll();
      state.homeChartsHoverX = null;
      state.homeChartsHoverMetric = null;
    }
  }

  function renderCharts(forceReload = false) {
    closeRangeMenu();
    syncChartButtons();
    if (state.activeTab !== 'charts' || !isIndoorChartMode()) {
      stopIndoorPoll();
      state.indoorChartHoverX = null;
    }
    if (state.activeTab !== 'charts') {
      el.chartsView.classList.remove('out-split');
      el.weatherCard.classList.add('hidden');
      el.chartsGrid.innerHTML = '';
      el.chartsGrid.classList.remove('single', 'out-stacked');
      state.outChartHoverX = null;
      state.outChartHoverCard = null;
      state.outChartsStacked = false;
      return;
    }
    const isOut = isOutdoorChartMode();
    state.showWeatherSidebar = isOut;
    const showWeather = isOut;
    const panelIds = CHART_PANELS[state.chartMode] || [1];
    el.chartsView.classList.toggle('out-split', showWeather);
    el.weatherCard.classList.toggle('hidden', !showWeather);
    el.chartsGrid.classList.toggle('single', isOut || panelIds.length === 1);
    if (isOut) {
      state.outChartHoverX = null;
      state.outChartHoverCard = null;
      mountOutdoorChartShell();
      const bodyEl = el.weatherBody || el.weatherCard;
      if (forceReload || !bodyEl.innerHTML) {
        renderWeatherCardContent();
      }
      fetchWeatherForecast(forceReload);
      fetchOutdoorChart(forceReload);
    } else if (isIndoorChartMode()) {
      el.chartsGrid.classList.remove('out-stacked');
      state.outChartsStacked = false;
      mountIndoorChartShell();
      fetchIndoorChart(true);
      startIndoorPoll();
      state.weatherExpanded = false;
      closeWeatherSearchMenu();
    } else {
      const range = activeChartRange();
      const bust = forceReload ? Date.now() : 0;
      const framesHtml = panelIds.map(pid => `
        <div class="chart-frame-wrap">
          <iframe class="chart-frame" src="${escapeHtml(buildGrafanaPanelUrl(pid, range, bust))}" loading="eager" referrerpolicy="no-referrer"></iframe>
        </div>
      `).join('');
      el.chartsGrid.innerHTML = framesHtml;
      state.weatherExpanded = false;
      closeWeatherSearchMenu();
    }
  }

  function updateTripButton() {
    if (!el.tripBtn) return;
    el.tripBtn.classList.toggle('trip-active', state.activeTab === 'charts' && state.tripMode);
  }

  function openTripWeather() {
    const wasOverlay = state.activeTab === 'charts' || state.activeTab === 'lights' || state.activeTab === 'gadgets' || state.activeTab === 'settings';
    if (state.activeTab === 'lights') {
      closeLights(true, true);
    } else if (state.activeTab === 'gadgets') {
      closeGadgets(true, true);
    } else if (state.activeTab === 'settings') {
      closeSettings(true, true);
    }
    state.tripMode = true;
    state.weatherLocation = {
      displayName: BOLZANO_TRIP.displayName,
      lat: BOLZANO_TRIP.lat,
      lon: BOLZANO_TRIP.lon,
      timezone: BOLZANO_TRIP.timezone
    };
    state.weatherForecast = null;
    state.weatherExpanded = true;
    state.weatherSelectedDayIdx = 0;
    state.chartMode = 'out';
    state.showWeatherSidebar = true;
    state.activeTab = 'charts';
    el.controlsView.classList.add('hidden');
    syncHomeChartsVisibility();
    el.chartsView.classList.remove('hidden');
    if (el.brandHomeBtn) el.brandHomeBtn.classList.add('home-clickable');
    if (el.androidMenuBtn) el.androidMenuBtn.classList.add('home-clickable');
    updateLightsButton();
    updateTripButton();
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
    renderCharts(true);
    auditUiAction('weather.trip', 'WEATHER', {
      name: BOLZANO_TRIP.displayName,
      start: BOLZANO_TRIP.startIso,
      end: BOLZANO_TRIP.endIso
    });
    if (!wasOverlay) {
      try {
        history.pushState({ smarthouseView: 'overlay' }, '');
      } catch (_) {}
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
  }

  function openChart(mode) {
    const wasOverlay = state.activeTab === 'charts' || state.activeTab === 'lights' || state.activeTab === 'gadgets' || state.activeTab === 'settings';
    const wasTrip = state.tripMode;
    if (state.activeTab === 'lights') {
      closeLights(true, true);
    } else if (state.activeTab === 'gadgets') {
      closeGadgets(true, true);
    } else if (state.activeTab === 'settings') {
      closeSettings(true, true);
    }
    if (wasTrip) {
      resetWeatherToHome(true);
      state.weatherExpanded = false;
    }
    if (CHART_PANELS[mode]) {
      state.chartMode = mode;
    }
    if (mode === 'out') {
      state.showWeatherSidebar = true;
    } else if (state.activeTab !== 'charts') {
      state.showWeatherSidebar = false;
    }
    state.activeTab = 'charts';
    el.controlsView.classList.add('hidden');
    syncHomeChartsVisibility();
    el.chartsView.classList.remove('hidden');
    if (el.brandHomeBtn) el.brandHomeBtn.classList.add('home-clickable');
    if (el.androidMenuBtn) el.androidMenuBtn.classList.add('home-clickable');
    updateLightsButton();
    updateTripButton();
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
    renderCharts(wasTrip);
    auditUiAction('charts.open', 'CHARTS', {
      mode: state.chartMode,
      range: state.chartMode === 'out' ? state.outChartRange : state.chartRange
    });
    if (!wasOverlay) {
      try {
        history.pushState({ smarthouseView: 'overlay' }, '');
      } catch (_) {}
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
  }

  function closeCharts(fromPopState = false, keepHidden = false) {
    if (state.activeTab !== 'charts' && !keepHidden) return;
    closeRangeMenu();
    stopIndoorPoll();
    resetWeatherToHome(true);
    state.weatherExpanded = false;
    state.showWeatherSidebar = false;
    el.chartsView.classList.add('hidden');
    el.chartsView.classList.remove('out-split');
    el.weatherCard.classList.add('hidden');
    if (el.weatherBody) el.weatherBody.innerHTML = '';
    el.chartsGrid.innerHTML = '';
    if (!keepHidden) {
      state.activeTab = 'controls';
      el.controlsView.classList.remove('hidden');
      syncHomeChartsVisibility();
      if (el.brandHomeBtn) el.brandHomeBtn.classList.remove('home-clickable');
      if (el.androidMenuBtn) el.androidMenuBtn.classList.remove('home-clickable');
      if (!fromPopState && history.state && (history.state.smarthouseView === 'charts' || history.state.smarthouseView === 'overlay')) {
        try {
          history.back();
        } catch (_) {}
      }
    }
    updateLightsButton();
    updateTripButton();
    updateGadgetsButton();
    updateClimateFrame();
  }

  function lightIconSvg(kind) {
    if (kind === 'strip') {
      return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><rect x="3" y="9" width="18" height="6" rx="3"/><circle cx="7.5" cy="12" r="1" fill="currentColor"/><circle cx="12" cy="12" r="1" fill="currentColor"/><circle cx="16.5" cy="12" r="1" fill="currentColor"/></svg>';
    }
    return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 18h6"/><path d="M10 22h4"/><path d="M12 2a7 7 0 0 0-4 12.7V17h8v-2.3A7 7 0 0 0 12 2z"/></svg>';
  }

  function updateLightsButton() {
    if (!el.lightsBtn) return;
    const isOpen = state.activeTab === 'lights';
    const lit = state.lightsLitCount > 0;
    el.lightsBtn.classList.toggle('lamp-active', isOpen);
    el.lightsBtn.classList.toggle('lamp-lit', !isOpen && lit);
  }

  function sliderTrackBackground(pct, isOn) {
    const p = Math.max(0, Math.min(100, Number(pct) || 0));
    const fill = isOn ? '#fbbf24' : '#475569';
    return `linear-gradient(90deg, ${fill} 0%, ${fill} ${p}%, var(--surface-elev) ${p}%, var(--surface-elev) 100%)`;
  }

  function renderLights() {
    const data = state.lightsData;
    if (!data || !Array.isArray(data.lights)) {
      el.lightsGrid.innerHTML = '<div class="lights-loading">Loading lights…</div>';
      return;
    }
    state.lightsLitCount = typeof data.litCount === 'number'
      ? data.litCount
      : data.lights.filter(l => l.on).length;
    updateLightsButton();

    el.lightsSummaryPill.textContent = `${state.lightsLitCount} / ${data.totalCount || data.lights.length} ON`;
    el.lightsSummaryPill.classList.toggle('none-lit', state.lightsLitCount === 0);

    if (data.outdoorLux != null || data.isDark != null) {
      const modeTxt = data.isNight ? 'Night' : (data.isDark ? 'Dark' : 'Day');
      const luxTxt = data.outdoorLux != null ? ` (${Math.round(data.outdoorLux)} lux)` : '';
      el.lightsAutoPill.textContent = `AUTO · ${modeTxt}${luxTxt}`;
      el.lightsAutoPill.classList.remove('hidden');
    } else {
      el.lightsAutoPill.classList.add('hidden');
    }

    el.lightsGrid.innerHTML = data.lights.map(l => {
      const isOn = Boolean(l.on);
      const pct = l.brightnessPct != null ? l.brightnessPct : 100;
      const lockHtml = l.locked ? ' <span class="lamp-lock-tag">LOCKED</span>' : '';
      const bottomHtml = l.dimmable
        ? `
          <div class="lamp-slider-wrap">
            <input class="lamp-slider" type="range" min="1" max="100" value="${pct}" data-light-slider="${escapeHtml(l.code)}" style="background:${sliderTrackBackground(pct, isOn)}" aria-label="${escapeHtml(l.name)} brightness">
          </div>
          <span class="lamp-pct" data-light-pct="${escapeHtml(l.code)}">${isOn ? `${pct}%` : 'Off'}</span>
        `
        : `
          <div class="lamp-switch-row">
            <span class="lamp-switch-state">${isOn ? 'On' : 'Off'}</span>
            <span>Switch</span>
          </div>
        `;
      return `
        <div class="lamp-card${isOn ? ' is-on' : ''}" data-light-card="${escapeHtml(l.code)}">
          <div class="lamp-top">
            <div class="lamp-id">
              <div class="lamp-icon-wrap">${lightIconSvg(l.kind)}</div>
              <div class="lamp-copy">
                <div class="lamp-name">${escapeHtml(l.name)}</div>
                <div class="lamp-room">${escapeHtml(l.room)}${lockHtml}</div>
              </div>
            </div>
            <div class="lamp-toggle" aria-hidden="true"></div>
          </div>
          <div class="lamp-bottom">${bottomHtml}</div>
        </div>
      `;
    }).join('');
  }

  async function fetchLights() {
    if (state.lightsSliderDragging) return;
    try {
      const resp = await fetch('../panel/lights', { cache: 'no-store' });
      if (resp.ok) {
        state.lightsData = await resp.json();
        if (state.activeTab === 'lights' && !state.lightsSliderDragging) {
          renderLights();
        } else if (state.lightsData && typeof state.lightsData.litCount === 'number') {
          state.lightsLitCount = state.lightsData.litCount;
          updateLightsButton();
        }
      }
    } catch (_) {}
  }

  async function sendLightCommand(body) {
    try {
      const resp = await fetch(`../panel/lights?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      });
      if (resp.ok) {
        state.lightsData = await resp.json();
        if (state.activeTab === 'lights' && !state.lightsSliderDragging) {
          renderLights();
        } else if (state.lightsData && typeof state.lightsData.litCount === 'number') {
          state.lightsLitCount = state.lightsData.litCount;
          updateLightsButton();
        }
      }
    } catch (_) {}
  }

  function openLights() {
    const wasOverlay = state.activeTab === 'charts' || state.activeTab === 'lights' || state.activeTab === 'gadgets' || state.activeTab === 'settings';
    if (state.activeTab === 'charts') {
      closeCharts(true, true);
    } else if (state.activeTab === 'gadgets') {
      closeGadgets(true, true);
    } else if (state.activeTab === 'settings') {
      closeSettings(true, true);
    }
    state.activeTab = 'lights';
    el.controlsView.classList.add('hidden');
    syncHomeChartsVisibility();
    el.lightsView.classList.remove('hidden');
    if (el.brandHomeBtn) el.brandHomeBtn.classList.add('home-clickable');
    if (el.androidMenuBtn) el.androidMenuBtn.classList.add('home-clickable');
    updateLightsButton();
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
    if (state.lightsData) {
      renderLights();
    }
    fetchLights();
    clearInterval(state.lightsPollTimer);
    state.lightsPollTimer = setInterval(fetchLights, 3000);
    auditUiAction('lights.open', 'LIGHTS', { litCount: state.lightsLitCount });
    if (!wasOverlay) {
      try {
        history.pushState({ smarthouseView: 'overlay' }, '');
      } catch (_) {}
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
  }

  function closeLights(fromPopState = false, keepHidden = false) {
    clearInterval(state.lightsPollTimer);
    state.lightsPollTimer = null;
    state.lightsSliderDragging = false;
    el.lightsView.classList.add('hidden');
    if (!keepHidden) {
      state.activeTab = 'controls';
      el.controlsView.classList.remove('hidden');
      syncHomeChartsVisibility();
      if (el.brandHomeBtn) el.brandHomeBtn.classList.remove('home-clickable');
      if (el.androidMenuBtn) el.androidMenuBtn.classList.remove('home-clickable');
      if (!fromPopState && history.state && (history.state.smarthouseView === 'lights' || history.state.smarthouseView === 'overlay')) {
        try {
          history.back();
        } catch (_) {}
      }
    }
    updateLightsButton();
    updateGadgetsButton();
    updateClimateFrame();
  }

  function formatGadgetDuration(sec) {
    const total = Math.max(0, Math.round(Number(sec) || 0));
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m`;
    return `${m}m`;
  }

  function updateGadgetsButton() {
    if (!el.gadgetsBtn) return;
    const isOpen = state.activeTab === 'gadgets';
    const g = state.gadgetsSummary;
    el.gadgetsBtn.classList.remove(
      'pc-idle', 'pc-gaming-ok', 'pc-gaming-warn', 'pc-gaming-over',
      'pc-offline-warn', 'pc-offline-over', 'pc-view-open'
    );
    if (el.gadgetsDot) {
      el.gadgetsDot.className = 'pc-status-dot hidden';
    }

    if (isOpen) {
      el.gadgetsBtn.classList.add('pc-view-open');
    } else if (g) {
      const tier = g.budgetTier || 'OK';
      if (g.status === 'ACTIVE') {
        if (tier === 'OVER') el.gadgetsBtn.classList.add('pc-gaming-over');
        else if (tier === 'WARN') el.gadgetsBtn.classList.add('pc-gaming-warn');
        else el.gadgetsBtn.classList.add('pc-gaming-ok');
      } else if (g.status === 'IDLE') {
        el.gadgetsBtn.classList.add('pc-idle');
      } else if (tier === 'OVER') {
        el.gadgetsBtn.classList.add('pc-offline-over');
      } else if (tier === 'WARN') {
        el.gadgetsBtn.classList.add('pc-offline-warn');
      }
    }

    if (el.gadgetsDot && g && g.anyOnline) {
      const tier = g.budgetTier || 'OK';
      if (g.status === 'ACTIVE') {
        const dotCls = tier === 'OVER' ? 'dot-over' : (tier === 'WARN' ? 'dot-warn' : 'dot-ok');
        el.gadgetsDot.className = `pc-status-dot ${dotCls} dot-pulse`;
      } else {
        el.gadgetsDot.className = 'pc-status-dot dot-idle';
      }
    }

    if (g) {
      const played = formatGadgetDuration(g.todayActiveSeconds);
      const statusTxt = g.status === 'ACTIVE'
        ? `Playing${g.gpuLoadPct != null ? ` · GPU ${Math.round(g.gpuLoadPct)}%` : ''}`
        : (g.status === 'IDLE' ? 'PC On · Idle' : 'Offline');
      el.gadgetsBtn.title = `Denys Gadgets: ${played} today (${statusTxt})`;
    }
  }

  function renderGadgets() {
    if (!el.gadgetsBody) return;
    const d = state.gadgetsDetail;
    if (!d || !d.summary) {
      el.gadgetsBody.innerHTML = '<div class="lights-loading">Loading gadget playtime…</div>';
      return;
    }
    const s = d.summary;
    state.gadgetsSummary = s;
    updateGadgetsButton();

    if (el.gadgetsStatusPill) {
      if (s.status === 'ACTIVE') {
        el.gadgetsStatusPill.textContent = s.budgetTier === 'OVER' ? 'PLAYING · OVER LIMIT' : 'PLAYING NOW';
        el.gadgetsStatusPill.className = 'status-pill ' + (s.budgetTier === 'OVER' ? 'status-bad' : 'status-good');
      } else if (s.status === 'IDLE') {
        el.gadgetsStatusPill.textContent = 'PC ON · IDLE';
        el.gadgetsStatusPill.className = 'status-pill status-cooling';
      } else {
        el.gadgetsStatusPill.textContent = 'OFFLINE';
        el.gadgetsStatusPill.className = 'status-pill status-idle';
      }
    }

    if (el.gadgetsLiveTelemetry) {
      const parts = [];
      if (s.gpuLoadPct != null) parts.push(`GPU ${Math.round(s.gpuLoadPct)}%`);
      if (s.gpuTempC != null) parts.push(`${Math.round(s.gpuTempC)}°C`);
      if (d.manualCountdownRemainingSec != null && d.manualCountdownRemainingSec > 0) {
        parts.push(`Shutdown in ${formatGadgetDuration(d.manualCountdownRemainingSec)}`);
      }
      el.gadgetsLiveTelemetry.textContent = parts.join(' · ');
    }

    if (el.gadgetsAutoToggleBtn) {
      el.gadgetsAutoToggleBtn.textContent = `Auto-Off: ${d.autoShutdownEnabled ? 'ON' : 'OFF'}`;
      el.gadgetsAutoToggleBtn.classList.toggle('auto-on', Boolean(d.autoShutdownEnabled));
    }
    if (el.gadgetsCancelCountdownBtn) {
      const hasCountdown = d.manualCountdownRemainingSec != null && d.manualCountdownRemainingSec > 0;
      el.gadgetsCancelCountdownBtn.classList.toggle('hidden', !hasCountdown);
      if (hasCountdown) {
        el.gadgetsCancelCountdownBtn.textContent = `Cancel (${formatGadgetDuration(d.manualCountdownRemainingSec)})`;
      }
    }
    if (el.gadgetsPowerOffBtn) {
      el.gadgetsPowerOffBtn.disabled = !s.anyOnline;
    }

    const pc = (d.devices && d.devices[0]) || { todaySessions: [], todayTimeline: [] };
    const effSec = Math.max(60, s.effectiveLimitSeconds || 7200);
    const pct = Math.min(100, (s.todayActiveSeconds / effSec) * 100);
    const barColor = s.budgetTier === 'OVER' ? '#ef4444' : (s.budgetTier === 'WARN' ? '#f59e0b' : '#4ade80');
    const overSec = Math.max(0, s.todayActiveSeconds - effSec);
    const remLabel = overSec > 0
      ? `+${formatGadgetDuration(overSec)} over ${formatGadgetDuration(effSec)} limit`
      : `${formatGadgetDuration(s.remainingSeconds)} left of ${formatGadgetDuration(effSec)}`;
    const bonusTag = d.bonusMinutesToday > 0 ? ` (+${d.bonusMinutesToday}m bonus)` : '';

    const sessions = Array.isArray(pc.todaySessions) ? [...pc.todaySessions].reverse() : [];
    const latestSess = sessions.length > 0 ? sessions[0] : null;
    const curEyebrow = latestSess ? (latestSess.ongoing ? 'ACTIVE SESSION' : 'LATEST SESSION') : 'SESSION';
    const curSpan = latestSess ? `${latestSess.startLabel} – ${latestSess.endLabel}` : 'No sessions today';
    const curDur = latestSess ? formatGadgetDuration(latestSess.durationSeconds) : '0m';
    const curLoad = latestSess ? `avg ${Math.round(latestSess.avgLoadPct)}% · max ${Math.round(latestSess.maxLoadPct)}%` : 'PC idle / off';

    const tlHtml = (pc.todayTimeline || []).map(b => {
      const left = Math.max(0, Math.min(100, (b.startHourFrac / 24) * 100));
      const width = Math.max(0.8, Math.min(100 - left, (b.durationHourFrac / 24) * 100));
      const cls = b.type === 'GAMING' ? 'gadget-tl-gaming' : 'gadget-tl-on';
      return `<div class="gadget-tl-block ${cls}" style="left:${left.toFixed(2)}%;width:${width.toFixed(2)}%"></div>`;
    }).join('');

    const sessRowsHtml = sessions.length === 0
      ? '<div class="gadget-sub" style="text-align:center;padding:8px 0">No gaming sessions detected today</div>'
      : sessions.map(sess => `
        <div class="gadget-session-row">
          <div class="gadget-session-left">
            <span class="gadget-session-dot${sess.ongoing ? ' is-live' : ''}"></span>
            <span>${escapeHtml(sess.startLabel)} – ${escapeHtml(sess.endLabel)}</span>
          </div>
          <div class="gadget-session-left">
            <span class="gadget-sub">avg ${Math.round(sess.avgLoadPct)}% / max ${Math.round(sess.maxLoadPct)}%</span>
            <strong>${formatGadgetDuration(sess.durationSeconds)}</strong>
          </div>
        </div>
      `).join('');

    const history = Array.isArray(d.history) ? d.history : [];
    const maxHistSec = Math.max(effSec * 1.25, ...history.map(h => h.gamingSeconds || 0), 3600);
    const limitLinePct = Math.min(100, (effSec / maxHistSec) * 100);
    const weekHtml = history.map(h => {
      const wPct = Math.min(100, ((h.gamingSeconds || 0) / maxHistSec) * 100);
      const c = h.gamingSeconds >= effSec ? '#ef4444'
        : (h.gamingSeconds >= effSec * 0.75 ? '#f59e0b' : (h.today ? '#4ade80' : '#38bdf8'));
      return `
        <div class="gadget-week-row">
          <span class="gadget-week-day${h.today ? ' is-today' : ''}">${escapeHtml(h.dayLabel)}</span>
          <div class="gadget-week-bar-wrap">
            <div class="gadget-week-bar" style="width:${wPct.toFixed(1)}%;background:${c}"></div>
            <div class="gadget-week-limit-line" style="left:${limitLinePct.toFixed(1)}%"></div>
          </div>
          <span class="gadget-week-val">${formatGadgetDuration(h.gamingSeconds)}</span>
        </div>
      `;
    }).join('');

    el.gadgetsBody.innerHTML = `
      <div class="gadgets-kpi-grid">
        <div class="gadget-card">
          <div class="gadget-card-top">
            <span>TODAY · GAMING</span>
            <span>${pc.todaySessionCount || 0} session${pc.todaySessionCount === 1 ? '' : 's'}</span>
          </div>
          <div class="gadget-hero-row">
            <span class="gadget-hero-val">${formatGadgetDuration(s.todayActiveSeconds)}</span>
            <span class="gadget-sub">PC on ${formatGadgetDuration(s.todayPcOnSeconds)}</span>
          </div>
          <div class="gadget-progress-track">
            <div class="gadget-progress-fill" style="width:${pct.toFixed(1)}%;background:${barColor}"></div>
          </div>
          <div class="gadget-limit-row">
            <span>${escapeHtml(remLabel)}${escapeHtml(bonusTag)}</span>
            <span class="gadget-limit-stepper">
              <button class="gadget-mini-btn" data-gadget-limit="-15" type="button" title="Decrease daily limit by 15m">−</button>
              <span>${formatGadgetDuration(d.dailyLimitMinutes * 60)}</span>
              <button class="gadget-mini-btn" data-gadget-limit="15" type="button" title="Increase daily limit by 15m">+</button>
            </span>
          </div>
        </div>

        <div class="gadget-card">
          <div class="gadget-card-top">
            <span>${curEyebrow}</span>
            <span>${escapeHtml(curSpan)}</span>
          </div>
          <div class="gadget-hero-row">
            <span class="gadget-hero-val">${curDur}</span>
            <span class="gadget-sub">${escapeHtml(curLoad)}</span>
          </div>
          <div class="gadget-limit-row">
            <span>Device: ${escapeHtml(pc.name || 'Gaming PC')}</span>
            <span>${s.anyOnline ? 'Online' : 'Offline'}</span>
          </div>
        </div>

        <div class="gadget-card">
          <div class="gadget-card-top">
            <span>LAST 7 DAYS</span>
            <span>${d.weekSessionCount || 0} sessions</span>
          </div>
          <div class="gadget-hero-row">
            <span class="gadget-hero-val">${formatGadgetDuration(d.weekTotalSeconds)}</span>
            <span class="gadget-sub">avg ${formatGadgetDuration(d.weekDailyAvgSeconds)}/d</span>
          </div>
          <div class="gadget-limit-row">
            <span>Peak day</span>
            <span>${escapeHtml(d.peakDayLabel || '--')} · ${formatGadgetDuration(d.peakDaySeconds)}</span>
          </div>
        </div>
      </div>

      <div class="gadgets-lower-grid">
        <div class="gadget-card">
          <div class="gadget-card-top">
            <span>TODAY TIMELINE (00:00 – 24:00)</span>
            <span>i9-12900k</span>
          </div>
          <div class="gadget-timeline-track">
            <div class="gadget-timeline-grid"><span></span><span></span><span></span><span></span></div>
            ${tlHtml}
          </div>
          <div class="gadget-tl-axis"><span>00:00</span><span>06:00</span><span>12:00</span><span>18:00</span><span>24:00</span></div>
          <div class="gadget-sessions-list">${sessRowsHtml}</div>
          <div class="gadget-nudge-row">
            <span class="gadget-sub">Quick banner:</span>
            <div class="gadget-limit-stepper">
              <button class="gadget-mini-btn" data-gadget-banner="15 minutes left" type="button">15m left</button>
              <button class="gadget-mini-btn" data-gadget-banner="5 minutes left" type="button">5m left</button>
              <button class="gadget-mini-btn" data-gadget-banner="Time for a break!" type="button">Break</button>
              <button class="gadget-mini-btn" data-gadget-banner="Dinner is ready!" type="button">Dinner</button>
            </div>
          </div>
        </div>

        <div class="gadget-card">
          <div class="gadget-card-top">
            <span>7-DAY HISTORY</span>
            <span>dashed = limit</span>
          </div>
          <div class="gadget-week-list">${weekHtml}</div>
        </div>
      </div>
    `;
  }

  async function fetchGadgets() {
    try {
      const resp = await fetch('../panel/gadgets?days=7', { cache: 'no-store' });
      if (resp.ok) {
        state.gadgetsDetail = await resp.json();
        if (state.activeTab === 'gadgets') {
          renderGadgets();
        } else if (state.gadgetsDetail && state.gadgetsDetail.summary) {
          state.gadgetsSummary = state.gadgetsDetail.summary;
          updateGadgetsButton();
        }
      }
    } catch (_) {}
  }

  async function updateGadgetsConfig(payload) {
    try {
      const resp = await fetch(`../panel/gadgets/config?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      if (resp.ok) {
        state.gadgetsDetail = await resp.json();
        renderGadgets();
      }
    } catch (_) {}
  }

  async function sendGadgetShutdown(mode) {
    try {
      const resp = await fetch(`../panel/gadgets/i9-12900k/shutdown?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode })
      });
      if (resp.ok) {
        const res = await resp.json();
        if (res.detail) {
          state.gadgetsDetail = res.detail;
          renderGadgets();
        }
        showToast(res.message || 'Command sent');
      }
    } catch (e) {
      showToast('Failed to send PC command');
    }
  }

  async function sendGadgetBannerMessage(message) {
    try {
      const resp = await fetch(`../panel/gadgets/i9-12900k/banner?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ message })
      });
      if (resp.ok) {
        const res = await resp.json();
        showToast(res.message || 'Banner sent');
      }
    } catch (_) {
      showToast('Failed to send banner');
    }
  }

  function openGadgetShutdownModal() {
    if (!el.gadgetShutdownModal) return;
    const d = state.gadgetsDetail;
    const hasCountdown = d && d.manualCountdownRemainingSec != null && d.manualCountdownRemainingSec > 0;
    if (el.gadgetShutdownStatusMain) {
      el.gadgetShutdownStatusMain.textContent = hasCountdown
        ? `Countdown active: shutting down in ${formatGadgetDuration(d.manualCountdownRemainingSec)}`
        : 'Choose warning countdown or immediate shutdown';
    }
    if (el.gadgetShutdownAbortBtn) {
      el.gadgetShutdownAbortBtn.classList.toggle('hidden', !hasCountdown);
    }
    el.gadgetShutdownModal.classList.remove('hidden');
  }

  function closeGadgetShutdownModal() {
    if (el.gadgetShutdownModal) {
      el.gadgetShutdownModal.classList.add('hidden');
    }
  }

  function openGadgets() {
    const wasOverlay = state.activeTab === 'charts' || state.activeTab === 'lights' || state.activeTab === 'gadgets' || state.activeTab === 'settings';
    if (state.activeTab === 'charts') {
      closeCharts(true, true);
    } else if (state.activeTab === 'lights') {
      closeLights(true, true);
    } else if (state.activeTab === 'settings') {
      closeSettings(true, true);
    }
    state.activeTab = 'gadgets';
    el.controlsView.classList.add('hidden');
    syncHomeChartsVisibility();
    if (el.gadgetsView) el.gadgetsView.classList.remove('hidden');
    if (el.brandHomeBtn) el.brandHomeBtn.classList.add('home-clickable');
    if (el.androidMenuBtn) el.androidMenuBtn.classList.add('home-clickable');
    updateLightsButton();
    updateTripButton();
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
    if (state.gadgetsDetail) {
      renderGadgets();
    }
    fetchGadgets();
    clearInterval(state.gadgetsPollTimer);
    state.gadgetsPollTimer = setInterval(fetchGadgets, 5000);
    auditUiAction('gadgets.open', 'GADGETS');
    if (!wasOverlay) {
      try {
        history.pushState({ smarthouseView: 'overlay' }, '');
      } catch (_) {}
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
  }

  function closeGadgets(fromPopState = false, keepHidden = false) {
    clearInterval(state.gadgetsPollTimer);
    state.gadgetsPollTimer = null;
    closeGadgetShutdownModal();
    if (el.gadgetsView) el.gadgetsView.classList.add('hidden');
    if (!keepHidden) {
      state.activeTab = 'controls';
      el.controlsView.classList.remove('hidden');
      syncHomeChartsVisibility();
      if (el.brandHomeBtn) el.brandHomeBtn.classList.remove('home-clickable');
      if (el.androidMenuBtn) el.androidMenuBtn.classList.remove('home-clickable');
      if (!fromPopState && history.state && history.state.smarthouseView === 'overlay') {
        try {
          history.back();
        } catch (_) {}
      }
    }
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
  }

  const settingsPending = { AC: {}, DEH: {} };
  const settingsTimers = { AC: null, DEH: null };

  function updateSettingsButton() {
    if (!el.settingsBtn) return;
    el.settingsBtn.classList.toggle('settings-active', state.activeTab === 'settings');
  }

  function getEffectiveClimateSetting(code, field) {
    if (Object.prototype.hasOwnProperty.call(settingsPending[code], field)) {
      return settingsPending[code][field];
    }
    const app = state.data && state.data.appliances && state.data.appliances[code];
    return app ? app[field] : null;
  }

  function isClimateSettingDirty(code, field) {
    return Object.prototype.hasOwnProperty.call(settingsPending[code], field);
  }

  function formatCycleMinutes(val) {
    const num = Number(val);
    if (!Number.isFinite(num) || num <= 0) return 'Off';
    return `${Math.round(num)}m`;
  }

  function renderSettings() {
    const appliances = state.data && state.data.appliances;
    const ac = appliances && appliances.AC;
    const deh = appliances && appliances.DEH;

    if (ac) {
      const setC = ac.setting != null ? Number(ac.setting) : null;
      const hystOnC = Math.max(0, Number(getEffectiveClimateSetting('AC', 'hysteresisOn')) || 0);
      const hystOffC = Math.max(0, Number(getEffectiveClimateSetting('AC', 'hysteresisOff')) || 0);
      const minOn = getEffectiveClimateSetting('AC', 'minimumOnCycleMinutes');
      const minOff = getEffectiveClimateSetting('AC', 'minimumOffCycleMinutes');

      if (state.useFahrenheit) {
        const hystOnF = (hystOnC * 9) / 5;
        const hystOffF = (hystOffC * 9) / 5;
        if (el.setAcHystOnVal) {
          el.setAcHystOnVal.textContent = `+${hystOnF.toFixed(1)}°F`;
          el.setAcHystOnVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'hysteresisOn'));
        }
        if (el.setAcHystOffVal) {
          el.setAcHystOffVal.textContent = `−${hystOffF.toFixed(1)}°F`;
          el.setAcHystOffVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'hysteresisOff'));
        }
        if (setC != null) {
          const setF = cToF(setC);
          const onF = cToF(setC + hystOnC);
          const offF = cToF(setC - hystOffC);
          if (el.setAcBandPill) el.setAcBandPill.textContent = `SET ${setF.toFixed(1)}°F · OFF ${offF.toFixed(1)}° / ON ${onF.toFixed(1)}°`;
          if (el.setAcHystOnSub) el.setAcHystOnSub.textContent = `Turns ON at ${onF.toFixed(1)}°F`;
          if (el.setAcHystOffSub) el.setAcHystOffSub.textContent = `Turns OFF at ${offF.toFixed(1)}°F`;
        }
      } else {
        if (el.setAcHystOnVal) {
          el.setAcHystOnVal.textContent = `+${hystOnC.toFixed(1)}°C`;
          el.setAcHystOnVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'hysteresisOn'));
        }
        if (el.setAcHystOffVal) {
          el.setAcHystOffVal.textContent = `−${hystOffC.toFixed(1)}°C`;
          el.setAcHystOffVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'hysteresisOff'));
        }
        if (setC != null) {
          const onC = setC + hystOnC;
          const offC = setC - hystOffC;
          if (el.setAcBandPill) el.setAcBandPill.textContent = `SET ${setC.toFixed(1)}°C · OFF ${offC.toFixed(1)}° / ON ${onC.toFixed(1)}°`;
          if (el.setAcHystOnSub) el.setAcHystOnSub.textContent = `Turns ON at ${onC.toFixed(1)}°C`;
          if (el.setAcHystOffSub) el.setAcHystOffSub.textContent = `Turns OFF at ${offC.toFixed(1)}°C`;
        }
      }

      if (el.setAcMinOnVal) {
        const txt = formatCycleMinutes(minOn);
        el.setAcMinOnVal.textContent = txt;
        el.setAcMinOnVal.classList.toggle('is-off', txt === 'Off');
        el.setAcMinOnVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'minimumOnCycleMinutes'));
      }
      if (el.setAcMinOffVal) {
        const txt = formatCycleMinutes(minOff);
        el.setAcMinOffVal.textContent = txt;
        el.setAcMinOffVal.classList.toggle('is-off', txt === 'Off');
        el.setAcMinOffVal.classList.toggle('is-dirty', isClimateSettingDirty('AC', 'minimumOffCycleMinutes'));
      }
    }

    if (deh) {
      const setAh = deh.setting != null ? Number(deh.setting) : null;
      const hystOnAh = Math.max(0, Number(getEffectiveClimateSetting('DEH', 'hysteresisOn')) || 0);
      const hystOffAh = Math.max(0, Number(getEffectiveClimateSetting('DEH', 'hysteresisOff')) || 0);
      const minOn = getEffectiveClimateSetting('DEH', 'minimumOnCycleMinutes');
      const minOff = getEffectiveClimateSetting('DEH', 'minimumOffCycleMinutes');

      if (el.setDehHystOnVal) {
        el.setDehHystOnVal.textContent = `+${hystOnAh.toFixed(1)}`;
        el.setDehHystOnVal.classList.toggle('is-dirty', isClimateSettingDirty('DEH', 'hysteresisOn'));
      }
      if (el.setDehHystOffVal) {
        el.setDehHystOffVal.textContent = `−${hystOffAh.toFixed(1)}`;
        el.setDehHystOffVal.classList.toggle('is-dirty', isClimateSettingDirty('DEH', 'hysteresisOff'));
      }
      if (setAh != null) {
        const onAh = setAh + hystOnAh;
        const offAh = setAh - hystOffAh;
        if (el.setDehBandPill) el.setDehBandPill.textContent = `SET ${setAh.toFixed(1)} g/m³ · OFF ${offAh.toFixed(1)} / ON ${onAh.toFixed(1)}`;
        if (el.setDehHystOnSub) el.setDehHystOnSub.textContent = `Turns ON at ${onAh.toFixed(1)} g/m³`;
        if (el.setDehHystOffSub) el.setDehHystOffSub.textContent = `Turns OFF at ${offAh.toFixed(1)} g/m³`;
      }
      if (el.setDehMinOnVal) {
        const txt = formatCycleMinutes(minOn);
        el.setDehMinOnVal.textContent = txt;
        el.setDehMinOnVal.classList.toggle('is-off', txt === 'Off');
        el.setDehMinOnVal.classList.toggle('is-dirty', isClimateSettingDirty('DEH', 'minimumOnCycleMinutes'));
      }
      if (el.setDehMinOffVal) {
        const txt = formatCycleMinutes(minOff);
        el.setDehMinOffVal.textContent = txt;
        el.setDehMinOffVal.classList.toggle('is-off', txt === 'Off');
        el.setDehMinOffVal.classList.toggle('is-dirty', isClimateSettingDirty('DEH', 'minimumOffCycleMinutes'));
      }
    }

    const acStep = getAcSettingStep();
    const dehStep = getDehSettingStep();
    if (el.setAcStepSub) {
      el.setAcStepSub.textContent = `+/− increment in ${tempUnit()}`;
    }
    if (el.setAcStepGroup) {
      el.setAcStepGroup.querySelectorAll('[data-step-val]').forEach(btn => {
        const v = Number(btn.getAttribute('data-step-val'));
        btn.classList.toggle('active', Math.abs(v - acStep) < 1e-6);
      });
    }
    if (el.setDehStepGroup) {
      el.setDehStepGroup.querySelectorAll('[data-step-val]').forEach(btn => {
        const v = Number(btn.getAttribute('data-step-val'));
        btn.classList.toggle('active', Math.abs(v - dehStep) < 1e-6);
      });
    }
  }

  async function saveClimateStep(code, stepVal) {
    const field = code === 'AC' ? 'acSettingStep' : 'dehSettingStep';
    if (state.data) {
      state.data[field] = stepVal;
    }
    render();
    try {
      const resp = await fetch(`../panel/climate-steps?requesterId=${encodeURIComponent(REQUESTER_ID)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ [field]: stepVal })
      });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const saved = await resp.json();
      if (state.data && saved) {
        state.data.acSettingStep = saved.acSettingStep;
        state.data.dehSettingStep = saved.dehSettingStep;
      }
      render();
      showToast(`${code} step set to ${stepVal}${code === 'AC' ? tempUnit() : ' g/m³'}`);
    } catch (_) {
      await fetchState();
      showToast(`Failed to update ${code} step`);
    }
  }

  function adjustClimateSetting(code, field, dir) {
    if (!settingsPending[code]) return;
    const isHyst = field === 'hysteresisOn' || field === 'hysteresisOff';
    let nextVal;
    if (isHyst) {
      const cur = Math.max(0, Number(getEffectiveClimateSetting(code, field)) || 0);
      if (code === 'AC' && state.useFahrenheit) {
        const curF = (cur * 9) / 5;
        const nextF = Math.max(0, Math.min(5.4, Math.round((curF + dir * 0.2) * 10) / 10));
        nextVal = Math.round(((nextF * 5) / 9) * 100) / 100;
      } else {
        nextVal = Math.max(0, Math.min(3.0, Math.round((cur + dir * 0.1) * 10) / 10));
      }
    } else {
      const cur = Math.max(0, Math.round(Number(getEffectiveClimateSetting(code, field)) || 0));
      const nextMin = Math.max(0, Math.min(120, cur + dir));
      nextVal = nextMin === 0 ? null : nextMin;
    }

    settingsPending[code][field] = nextVal;
    renderSettings();

    clearTimeout(settingsTimers[code]);
    settingsTimers[code] = setTimeout(async () => {
      const payload = { ...settingsPending[code] };
      if (Object.keys(payload).length === 0) return;
      try {
        await patchApplianceRaw(code, payload);
        for (const [k, v] of Object.entries(payload)) {
          if (settingsPending[code][k] === v) {
            delete settingsPending[code][k];
          }
        }
        await fetchState();
        showToast(`${code} settings saved`);
      } catch (_) {
        for (const [k, v] of Object.entries(payload)) {
          if (settingsPending[code][k] === v) {
            delete settingsPending[code][k];
          }
        }
        renderSettings();
        showToast(`Failed to update ${code} settings`);
      }
    }, 400);
  }

  function openSettings() {
    const wasOverlay = state.activeTab === 'charts' || state.activeTab === 'lights' || state.activeTab === 'gadgets' || state.activeTab === 'settings';
    if (state.activeTab === 'charts') {
      closeCharts(true, true);
    } else if (state.activeTab === 'lights') {
      closeLights(true, true);
    } else if (state.activeTab === 'gadgets') {
      closeGadgets(true, true);
    }
    state.activeTab = 'settings';
    el.controlsView.classList.add('hidden');
    syncHomeChartsVisibility();
    if (el.settingsView) el.settingsView.classList.remove('hidden');
    if (el.brandHomeBtn) el.brandHomeBtn.classList.add('home-clickable');
    if (el.androidMenuBtn) el.androidMenuBtn.classList.add('home-clickable');
    updateLightsButton();
    updateTripButton();
    updateGadgetsButton();
    updateSettingsButton();
    updateClimateFrame();
    renderSettings();
    auditUiAction('settings.open', 'SETTINGS');
    if (!wasOverlay) {
      try {
        history.pushState({ smarthouseView: 'overlay' }, '');
      } catch (_) {}
    }
    window.scrollTo({ top: 0, behavior: 'instant' });
  }

  function closeSettings(fromPopState = false, keepHidden = false) {
    if (el.settingsView) el.settingsView.classList.add('hidden');
    if (!keepHidden) {
      state.activeTab = 'controls';
      el.controlsView.classList.remove('hidden');
      syncHomeChartsVisibility();
      if (el.brandHomeBtn) el.brandHomeBtn.classList.remove('home-clickable');
      if (el.androidMenuBtn) el.androidMenuBtn.classList.remove('home-clickable');
      if (!fromPopState && history.state && history.state.smarthouseView === 'overlay') {
        try {
          history.back();
        } catch (_) {}
      }
    }
    updateSettingsButton();
    updateClimateFrame();
  }

  function updateClimateFrame() {
    if (!document.body) return;
    const isNonMain = state.activeTab !== 'controls';
    const appliances = state.data && state.data.appliances;
    const acOn = isNonMain && Boolean(appliances && appliances.AC && appliances.AC.state === 'ON');
    const dehOn = isNonMain && Boolean(appliances && appliances.DEH && appliances.DEH.state === 'ON');
    document.body.classList.toggle('climate-frame-ac', acOn && !dehOn);
    document.body.classList.toggle('climate-frame-deh', dehOn && !acOn);
    document.body.classList.toggle('climate-frame-both', acOn && dehOn);
  }

  // Event Listeners
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) {
      fetchState();
      if (state.activeTab === 'charts' && isIndoorChartMode()) {
        fetchIndoorChart(true);
      } else if (state.activeTab === 'controls' && isDesktopHomeChartsEnabled()) {
        fetchHomeCharts(true);
      }
    }
  });

  window.addEventListener('popstate', () => {
    if (state.activeTab === 'charts') {
      closeCharts(true);
    } else if (state.activeTab === 'lights') {
      closeLights(true);
    } else if (state.activeTab === 'gadgets') {
      closeGadgets(true);
    } else if (state.activeTab === 'settings') {
      closeSettings(true);
    }
  });

  document.addEventListener('keydown', e => {
    if (e.key === 'Escape') {
      if (state.weatherSearchOpen) {
        closeWeatherSearchMenu();
        el.weatherSearchInput?.blur?.();
        return;
      }
      if (!el.lockModal.classList.contains('hidden')) {
        closeLockModal();
      } else if (el.gadgetShutdownModal && !el.gadgetShutdownModal.classList.contains('hidden')) {
        closeGadgetShutdownModal();
      } else if (state.intercomOpen) {
        closeIntercomModal();
      } else if (state.activeTab === 'charts') {
        closeCharts();
      } else if (state.activeTab === 'gadgets') {
        closeGadgets();
      } else if (state.activeTab === 'settings') {
        closeSettings();
      }
    }
  });

  function bindTileChartClick(cardEl, mode) {
    cardEl.addEventListener('click', e => {
      if (e.target.closest('button, a, input, select')) return;
      openChart(mode);
    });
  }

  bindTileChartClick(el.acCard, 'temp');
  bindTileChartClick(el.dehCard, 'ah');
  bindTileChartClick(el.co2Card, 'co2');
  el.outdoorBadge.addEventListener('click', () => openChart('out'));
  if (el.acFreshAirBanner) {
    el.acFreshAirBanner.addEventListener('click', (e) => {
      e.stopPropagation();
      openChart('out');
    });
  }
  if (el.brandHomeBtn) {
    el.brandHomeBtn.addEventListener('click', () => {
      if (state.activeTab === 'charts') {
        closeCharts();
        auditUiAction('nav.home', 'NAV', { from: 'charts' });
      } else if (state.activeTab === 'lights') {
        closeLights();
        auditUiAction('nav.home', 'NAV', { from: 'lights' });
      } else if (state.activeTab === 'gadgets') {
        closeGadgets();
        auditUiAction('nav.home', 'NAV', { from: 'gadgets' });
      } else if (state.activeTab === 'settings') {
        closeSettings();
        auditUiAction('nav.home', 'NAV', { from: 'settings' });
      }
    });
  }
  if (el.settingsBtn) {
    el.settingsBtn.addEventListener('click', () => {
      if (state.activeTab === 'settings') {
        closeSettings();
        auditUiAction('nav.home', 'NAV', { from: 'settings' });
      } else {
        openSettings();
      }
    });
  }
  if (el.settingsBackBtn) {
    el.settingsBackBtn.addEventListener('click', () => {
      closeSettings();
      auditUiAction('nav.home', 'NAV', { from: 'settings' });
    });
  }
  if (el.settingsView) {
    el.settingsView.addEventListener('click', (e) => {
      const stepBtn = e.target.closest?.('[data-step-app][data-step-val]');
      if (stepBtn) {
        const code = stepBtn.getAttribute('data-step-app');
        const stepVal = Number(stepBtn.getAttribute('data-step-val'));
        if ((code === 'AC' || code === 'DEH') && Number.isFinite(stepVal) && stepVal > 0) {
          saveClimateStep(code, stepVal);
        }
        return;
      }
      const btn = e.target.closest?.('[data-setting-app][data-setting-field][data-setting-dir]');
      if (!btn) return;
      const code = btn.getAttribute('data-setting-app');
      const field = btn.getAttribute('data-setting-field');
      const dir = Number(btn.getAttribute('data-setting-dir'));
      if (code && field && (dir === 1 || dir === -1)) {
        adjustClimateSetting(code, field, dir);
      }
    });
  }
  if (el.gadgetsBtn) {
    el.gadgetsBtn.addEventListener('click', () => {
      if (state.activeTab === 'gadgets') {
        closeGadgets();
        auditUiAction('nav.home', 'NAV', { from: 'gadgets' });
      } else {
        openGadgets();
      }
    });
  }
  el.gadgetsAutoToggleBtn?.addEventListener('click', () => {
    const cur = state.gadgetsDetail ? Boolean(state.gadgetsDetail.autoShutdownEnabled) : true;
    updateGadgetsConfig({ autoShutdownEnabled: !cur });
  });
  el.gadgetsBonus15Btn?.addEventListener('click', () => {
    updateGadgetsConfig({ addBonusMinutes: 15 });
    showToast('Added +15m bonus time for today');
  });
  el.gadgetsCancelCountdownBtn?.addEventListener('click', () => sendGadgetShutdown('cancel'));
  el.gadgetsPowerOffBtn?.addEventListener('click', openGadgetShutdownModal);
  el.gadgetShutdownCloseBtn?.addEventListener('click', closeGadgetShutdownModal);
  el.gadgetShutdownCancelModalBtn?.addEventListener('click', closeGadgetShutdownModal);
  el.gadgetShutdownAbortBtn?.addEventListener('click', () => {
    closeGadgetShutdownModal();
    sendGadgetShutdown('cancel');
  });
  el.gadgetShutdownModal?.addEventListener('click', (e) => {
    if (e.target === el.gadgetShutdownModal) {
      closeGadgetShutdownModal();
      return;
    }
    const btn = e.target.closest('[data-pc-shutdown]');
    if (btn) {
      const mode = btn.getAttribute('data-pc-shutdown');
      closeGadgetShutdownModal();
      sendGadgetShutdown(mode);
    }
  });
  el.gadgetsBody?.addEventListener('click', (e) => {
    const limitBtn = e.target.closest('[data-gadget-limit]');
    if (limitBtn) {
      const delta = Number(limitBtn.getAttribute('data-gadget-limit')) || 0;
      const base = (state.gadgetsDetail && state.gadgetsDetail.dailyLimitMinutes) || 120;
      updateGadgetsConfig({ dailyLimitMinutes: Math.max(15, Math.min(720, base + delta)) });
      return;
    }
    const bannerBtn = e.target.closest('[data-gadget-banner]');
    if (bannerBtn) {
      sendGadgetBannerMessage(bannerBtn.getAttribute('data-gadget-banner'));
    }
  });
  if (el.tripBtn) {
    el.tripBtn.addEventListener('click', () => {
      if (state.activeTab === 'charts' && state.tripMode) {
        closeCharts();
        auditUiAction('nav.home', 'NAV', { from: 'trip' });
      } else {
        openTripWeather();
      }
    });
  }
  if (el.lightsBtn) {
    let lightsHoldTimer = null;
    let lightsLongPressFired = false;

    const cancelLightsHold = () => {
      if (lightsHoldTimer) {
        clearTimeout(lightsHoldTimer);
        lightsHoldTimer = null;
      }
      el.lightsBtn.classList.remove('lamp-holding');
    };

    el.lightsBtn.addEventListener('pointerdown', (e) => {
      if (e.button != null && e.button !== 0) return;
      lightsLongPressFired = false;
      cancelLightsHold();
      el.lightsBtn.classList.add('lamp-holding');
      lightsHoldTimer = setTimeout(() => {
        lightsHoldTimer = null;
        lightsLongPressFired = true;
        el.lightsBtn.classList.remove('lamp-holding');
        if (navigator.vibrate) {
          try { navigator.vibrate(25); } catch (_) {}
        }
        const nextAll = state.lightsLitCount > 0 ? 'OFF' : 'ON';
        state.lightsLitCount = nextAll === 'ON'
          ? ((state.lightsData && state.lightsData.totalCount) || 4)
          : 0;
        updateLightsButton();
        sendLightCommand({ action: 'all', state: nextAll, trigger: 'long-press' });
      }, 500);
    });

    el.lightsBtn.addEventListener('pointerup', cancelLightsHold);
    el.lightsBtn.addEventListener('pointerleave', cancelLightsHold);
    el.lightsBtn.addEventListener('pointercancel', cancelLightsHold);
    el.lightsBtn.addEventListener('contextmenu', (e) => e.preventDefault());

    el.lightsBtn.addEventListener('click', () => {
      if (lightsLongPressFired) {
        lightsLongPressFired = false;
        return;
      }
      if (state.activeTab === 'lights') {
        closeLights();
        auditUiAction('nav.home', 'NAV', { from: 'lights' });
      } else {
        openLights();
      }
    });
  }
  if (el.lightsAllOnBtn) {
    el.lightsAllOnBtn.addEventListener('click', () => sendLightCommand({ action: 'all', state: 'ON', trigger: 'toolbar' }));
  }
  if (el.lightsAllOffBtn) {
    el.lightsAllOffBtn.addEventListener('click', () => sendLightCommand({ action: 'all', state: 'OFF', trigger: 'toolbar' }));
  }
  if (el.lightsUnlockBtn) {
    el.lightsUnlockBtn.addEventListener('click', () => sendLightCommand({ action: 'unlock', trigger: 'toolbar' }));
  }
  if (el.lightsGrid) {
    el.lightsGrid.addEventListener('click', (e) => {
      if (e.target.closest('input[type="range"]')) return;
      const card = e.target.closest('[data-light-card]');
      if (!card) return;
      const code = card.getAttribute('data-light-card');
      const light = state.lightsData && state.lightsData.lights
        ? state.lightsData.lights.find(x => x.code === code)
        : null;
      const nextState = (light && light.on) ? 'OFF' : 'ON';
      if (light) {
        light.on = nextState === 'ON';
        light.state = nextState;
        light.locked = true;
        state.lightsData.litCount = state.lightsData.lights.filter(x => x.on).length;
        renderLights();
      }
      sendLightCommand({ action: 'set', code, state: nextState, trigger: 'tile' });
    });
    el.lightsGrid.addEventListener('pointerdown', (e) => {
      if (e.target.closest('input[type="range"]')) {
        state.lightsSliderDragging = true;
      }
    });
    el.lightsGrid.addEventListener('input', (e) => {
      const slider = e.target.closest('[data-light-slider]');
      if (!slider) return;
      const code = slider.getAttribute('data-light-slider');
      const pct = Number(slider.value);
      slider.style.background = sliderTrackBackground(pct, true);
      const pctEl = el.lightsGrid.querySelector(`[data-light-pct="${code}"]`);
      if (pctEl) pctEl.textContent = `${pct}%`;
      const card = slider.closest('.lamp-card');
      if (card) card.classList.add('is-on');
      clearTimeout(state.lightsSliderTimers[code]);
      state.lightsSliderTimers[code] = setTimeout(() => {
        sendLightCommand({ action: 'set', code, state: 'ON', brightnessPct: pct, trigger: 'slider' });
      }, 180);
    });
    el.lightsGrid.addEventListener('change', (e) => {
      const slider = e.target.closest('[data-light-slider]');
      if (!slider) return;
      const code = slider.getAttribute('data-light-slider');
      const pct = Number(slider.value);
      clearTimeout(state.lightsSliderTimers[code]);
      state.lightsSliderDragging = false;
      sendLightCommand({ action: 'set', code, state: 'ON', brightnessPct: pct, trigger: 'slider' });
    });
    document.addEventListener('pointerup', () => {
      state.lightsSliderDragging = false;
    });
  }
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if (state.activeTab === 'charts') closeCharts();
      else if (state.activeTab === 'lights') closeLights();
    }
  });

  document.querySelectorAll('[data-chart-mode]').forEach(btn => {
    btn.addEventListener('click', () => {
      const mode = btn.getAttribute('data-chart-mode');
      if (CHART_PANELS[mode]) {
        state.chartMode = mode;
        renderCharts();
        auditUiAction('charts.mode', 'CHARTS', { mode });
      }
    });
  });

  el.chartRangeBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    toggleRangeMenu();
  });

  el.chartRangeMenu.addEventListener('click', (e) => {
    const item = e.target.closest('[data-chart-range]');
    if (!item) return;
    e.stopPropagation();
    const r = item.getAttribute('data-chart-range');
    if (CHART_RANGES.has(r)) {
      if (isOutdoorChartMode()) {
        state.outChartRange = r;
        localStorage.setItem('web.outChartRange', r);
      } else {
        state.chartRange = r;
        localStorage.setItem('web.chartRange', r);
      }
      auditUiAction('charts.range', 'CHARTS', { mode: state.chartMode, range: r });
    }
    closeRangeMenu();
    renderCharts();
  });

  document.addEventListener('click', (e) => {
    if (el.chartRangeDropdown && !el.chartRangeDropdown.contains(e.target)) {
      closeRangeMenu();
    }
    if (el.weatherSearchWrap && !el.weatherSearchWrap.contains(e.target)) {
      closeWeatherSearchMenu();
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      closeRangeMenu();
    }
  });

  el.chartsRefreshBtn.addEventListener('click', () => {
    closeRangeMenu();
    renderCharts(true);
    auditUiAction('charts.refresh', 'CHARTS', { mode: state.chartMode });
  });

  el.weatherCard.addEventListener('click', (e) => {
    if (e.target.closest('[data-wx-trip-reset]')) {
      selectWeatherLocation(BOLZANO_TRIP);
      return;
    }
    if (e.target.closest('[data-wx-trip-home]')) {
      state.weatherExpanded = false;
      resetWeatherToHome(false);
      return;
    }
    if (e.target.closest('[data-wx-trip-all]')) {
      state.tripMode = false;
      state.weatherExpanded = true;
      updateTripButton();
      renderWeatherCardContent();
      if (state.activeTab === 'charts' && isOutdoorChartMode()) {
        drawOutdoorChart();
      }
      auditUiAction('weather.expand', 'WEATHER');
      return;
    }
    if (e.target.closest('[data-wx-trip-back]')) {
      state.weatherExpanded = true;
      state.weatherSelectedDayIdx = 0;
      renderWeatherCardContent();
      auditUiAction('weather.trip.back', 'WEATHER');
      return;
    }
    if (e.target.closest('[data-wx-toggle]')) {
      state.weatherExpanded = !state.weatherExpanded;
      renderWeatherCardContent();
      if (state.activeTab === 'charts' && isOutdoorChartMode()) {
        fetchOutdoorChart(true);
      }
      auditUiAction(state.weatherExpanded ? 'weather.expand' : 'weather.collapse', 'WEATHER');
      return;
    }
    if (e.target.closest('[data-wx-today]')) {
      const wasExpanded = state.weatherExpanded;
      state.weatherSelectedDayIdx = 0;
      state.weatherExpanded = false;
      renderWeatherCardContent();
      if (wasExpanded && state.activeTab === 'charts' && isOutdoorChartMode()) {
        fetchOutdoorChart(true);
      }
      auditUiAction('weather.day', 'WEATHER', { dayIdx: 0 });
      return;
    }
    const dayEl = e.target.closest('[data-wx-day]');
    if (dayEl) {
      const idx = Number(dayEl.getAttribute('data-wx-day'));
      if (Number.isInteger(idx) && idx >= 0) {
        const wasExpanded = state.weatherExpanded;
        state.weatherSelectedDayIdx = idx;
        state.weatherExpanded = false;
        renderWeatherCardContent();
        if (wasExpanded && !state.tripMode && state.activeTab === 'charts' && isOutdoorChartMode()) {
          fetchOutdoorChart(true);
        }
        const picked = state.weatherForecast && state.weatherForecast.daily && state.weatherForecast.daily[idx];
        auditUiAction('weather.day', 'WEATHER', { dayIdx: idx, date: picked ? picked.dateIso : null });
      }
    }
  });

  if (el.weatherSearchInput) {
    el.weatherSearchInput.addEventListener('focus', () => {
      state.weatherSearchOpen = true;
      syncWeatherSearchBar();
      renderWeatherSearchMenu();
    });
    el.weatherSearchInput.addEventListener('input', () => {
      state.weatherSearchOpen = true;
      syncWeatherSearchBar();
      clearTimeout(state.weatherSearchTimer);
      const q = el.weatherSearchInput.value.trim();
      if (q.length < 2) {
        state.weatherSearchResults = [];
        state.weatherSearchLoading = false;
        renderWeatherSearchMenu();
        return;
      }
      state.weatherSearchLoading = true;
      renderWeatherSearchMenu();
      state.weatherSearchTimer = setTimeout(() => runWeatherLocationSearch(q), 250);
    });
    el.weatherSearchInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        if (state.weatherSearchResults.length > 0) {
          selectWeatherLocation(state.weatherSearchResults[0]);
        } else {
          const q = el.weatherSearchInput.value.trim();
          if (q.length >= 2) runWeatherLocationSearch(q);
        }
      }
    });
  }

  if (el.weatherSearchClearBtn) {
    el.weatherSearchClearBtn.addEventListener('click', () => {
      if (el.weatherSearchInput) {
        el.weatherSearchInput.value = '';
        el.weatherSearchInput.focus?.();
      }
      state.weatherSearchResults = [];
      state.weatherSearchLoading = false;
      syncWeatherSearchBar();
      renderWeatherSearchMenu();
    });
  }

  if (el.weatherHomeBtn) {
    el.weatherHomeBtn.addEventListener('click', () => resetWeatherToHome(false));
  }

  if (el.weatherSearchMenu) {
    el.weatherSearchMenu.addEventListener('click', (e) => {
      const pickBtn = e.target.closest('[data-wx-pick]');
      if (pickBtn) {
        const idx = Number(pickBtn.getAttribute('data-wx-pick'));
        if (state.weatherSearchResults[idx]) {
          selectWeatherLocation(state.weatherSearchResults[idx]);
        }
        return;
      }
      const recentBtn = e.target.closest('[data-wx-recent]');
      if (recentBtn) {
        const idx = Number(recentBtn.getAttribute('data-wx-recent'));
        if (state.weatherRecentLocations[idx]) {
          selectWeatherLocation(state.weatherRecentLocations[idx]);
        }
        return;
      }
      if (e.target.closest('[data-wx-home]')) {
        resetWeatherToHome(false);
      }
    });
  }

  el.unitToggleBtn.addEventListener('click', () => {
    state.useFahrenheit = !state.useFahrenheit;
    localStorage.setItem('web.useFahrenheit', String(state.useFahrenheit));
    render();
    if (state.activeTab === 'charts' && state.showWeatherSidebar) {
      renderWeatherCardContent();
      if (isOutdoorChartMode()) drawOutdoorChart();
    }
    if (state.activeTab === 'charts' && isIndoorChartMode()) drawIndoorChart();
    if (state.activeTab === 'controls' && isDesktopHomeChartsEnabled()) drawHomeCharts();
    auditUiAction('unit.toggle', 'UNIT', { unit: state.useFahrenheit ? 'F' : 'C' });
  });

  if (el.homeChartRangeGroup) {
    el.homeChartRangeGroup.addEventListener('click', (e) => {
      const btn = e.target.closest?.('[data-home-range]');
      if (!btn) return;
      const r = btn.getAttribute('data-home-range');
      if (!CHART_RANGES.has(r) || r === state.chartRange) return;
      state.chartRange = r;
      localStorage.setItem('web.chartRange', r);
      syncHomeChartRangeButtons();
      fetchHomeCharts(true);
      auditUiAction('charts.range', 'CHARTS', { mode: 'home-stack', range: r });
    });
  }

  if (el.homeChartsRefreshBtn) {
    el.homeChartsRefreshBtn.addEventListener('click', () => {
      fetchHomeCharts(true);
      auditUiAction('charts.refresh', 'CHARTS', { mode: 'home-stack', range: state.chartRange });
    });
  }

  if (el.homeChartsStack) {
    el.homeChartsStack.addEventListener('click', (e) => {
      const btn = e.target.closest?.('[data-home-expand]');
      if (!btn) return;
      const metric = btn.getAttribute('data-home-expand');
      if (isIndoorChartMode(metric)) openCharts(metric);
    });
  }

  window.addEventListener('resize', () => {
    if (state.activeTab === 'charts' && isOutdoorChartMode()) {
      const wantStacked = isDesktopStackedWeather();
      if (state.outChartsStacked !== wantStacked) {
        if (wantStacked && state.chartMode === 'out-wind') state.chartMode = 'out';
        syncChartButtons();
        mountOutdoorChartShell();
        renderWeatherCardContent();
      }
      drawOutdoorChart();
    } else if (state.activeTab === 'charts' && isIndoorChartMode()) {
      drawIndoorChart();
    } else if (state.activeTab === 'controls') {
      syncHomeChartsVisibility();
      drawHomeCharts();
    }
  });

  el.acDownBtn.addEventListener('click', () => adjustAcSetting('-'));
  el.acUpBtn.addEventListener('click', () => adjustAcSetting('+'));
  el.acModeTempBtn?.addEventListener('click', (e) => {
    e.stopPropagation();
    setAcControlMode('TEMP');
  });
  el.acModeAhBtn?.addEventListener('click', (e) => {
    e.stopPropagation();
    setAcControlMode('AH');
  });
  el.acDoorCancelBtn.addEventListener('click', cancelAcHumidityRecovery);
  el.acPowerBtn.addEventListener('click', () => {
    const ac = state.data?.appliances?.AC;
    if (!ac) return;
    patchAppliance('AC', { state: ac.state === 'ON' ? 'OFF' : 'ON' });
  });
  el.acOffBtn.addEventListener('click', () => toggleOffAndLockIndefinitely('AC'));
  el.acLockBtn.addEventListener('click', () => openLockModal('AC'));

  el.dehDownBtn.addEventListener('click', () => adjustDehSetting('-'));
  el.dehUpBtn.addEventListener('click', () => adjustDehSetting('+'));
  el.dehPowerBtn.addEventListener('click', () => {
    const deh = state.data?.appliances?.DEH;
    if (!deh) return;
    patchAppliance('DEH', { state: deh.state === 'ON' ? 'OFF' : 'ON' });
  });
  el.dehOffBtn.addEventListener('click', () => toggleOffAndLockIndefinitely('DEH'));
  el.dehLockBtn.addEventListener('click', () => openLockModal('DEH'));

  el.fanPowerBtn.addEventListener('click', () => {
    const fan = state.data?.appliances?.FAN;
    if (!fan) return;
    patchAppliance('FAN', { state: fan.state === 'ON' ? 'OFF' : 'ON' });
  });

  el.lockDoneBtn.addEventListener('click', closeLockModal);
  el.lockCloseXBtn.addEventListener('click', closeLockModal);
  el.lockModal.addEventListener('click', e => {
    if (e.target === el.lockModal) closeLockModal();
  });

  el.lockUnlockBtn.addEventListener('click', async () => {
    const code = state.lockTargetCode;
    clearTimeout(state.lockDebounceTimer);
    state.lockPendingUntilMs = null;
    if (!code) return;
    await patchAppliance(code, { locked: false, lockedUntil: 'null' });
    showToast(`${applianceLabel(code)} unlocked`);
    closeLockModal();
  });

  document.querySelectorAll('[data-lock-mins]').forEach(btn => {
    btn.addEventListener('click', async () => {
      const code = state.lockTargetCode;
      const val = btn.getAttribute('data-lock-mins');
      if (!code) return;
      if (val === 'forever') {
        clearTimeout(state.lockDebounceTimer);
        state.lockPendingUntilMs = null;
        await patchAppliance(code, { locked: true, lockedUntil: 'null' });
        showToast(`${applianceLabel(code)} locked indefinitely`);
      } else {
        const mins = parseInt(val, 10);
        addCumulativeLockMinutes(mins);
      }
    });
  });

  // ── Intercom / Voice Messages ─────────────────────────────────────────────

  const MAX_RECORD_SECONDS = 60;
  const WAVE_BAR_COUNT = 22;
  const METER_BAR_COUNT = 28;
  const VOICE_API_BASE = '../panel/voice-messages';

  function formatVoiceDuration(sec) {
    if (sec == null || !Number.isFinite(sec) || sec < 0) return '0:00';
    const total = Math.round(sec);
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}:${String(s).padStart(2, '0')}`;
  }

  function formatVoiceTimestamp(utcIso) {
    const ms = parseUtcIso(utcIso);
    if (ms == null) return '';
    return new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  }

  function formatVoiceAge(utcIso) {
    const ms = parseUtcIso(utcIso);
    if (ms == null) return '';
    const diffSec = Math.max(0, Math.round((Date.now() - ms) / 1000));
    if (diffSec < 45) return 'Just now';
    if (diffSec < 3600) return `${Math.floor(diffSec / 60)}m ago`;
    if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h ago`;
    return `${Math.floor(diffSec / 86400)}d ago`;
  }

  function syncIntercomRecipients(recipients) {
    if (Array.isArray(recipients)) {
      state.intercomRecipients = recipients;
      if (!state.selectedRecipientId || !recipients.some(r => r.id === state.selectedRecipientId)) {
        state.selectedRecipientId = recipients.length > 0 ? recipients[0].id : null;
      }
    }
    renderIntercomRecipientPicker();
  }

  function selectedRecipientObj() {
    if (!state.intercomRecipients.length) return null;
    return state.intercomRecipients.find(r => r.id === state.selectedRecipientId) || state.intercomRecipients[0];
  }

  function recipientUnreadCount(recip) {
    if (!recip) return 0;
    const key = (recip.name || '').toLowerCase();
    const localUnread = (state.intercomMessages || []).filter(
      m => m.direction === 'FROM_TELEGRAM' && !m.played && (m.sender || '').toLowerCase() === key
    ).length;
    const serverUnread = typeof recip.unreadCount === 'number' ? recip.unreadCount : 0;
    return Math.max(localUnread, serverUnread);
  }

  function renderIntercomRecipientPicker() {
    if (!el.intercomRecipients) return;
    const list = state.intercomRecipients;
    if (list.length === 0) {
      el.intercomRecipients.classList.add('hidden');
      el.intercomRecipients.innerHTML = '';
    } else {
      el.intercomRecipients.classList.remove('hidden');
      el.intercomRecipients.innerHTML = list.map((r, idx) => {
        const active = r.id === state.selectedRecipientId;
        const initial = ((r.name || '?').trim().charAt(0) || '?').toUpperCase();
        const unread = recipientUnreadCount(r);
        return `
          <button type="button" role="tab" aria-selected="${active ? 'true' : 'false'}" class="intercom-recip-btn ${active ? 'active' : ''}" data-recip-id="${escapeHtml(r.id)}">
            <span class="intercom-recip-avatar avatar-c${idx % 5}">${escapeHtml(initial)}</span>
            <span class="intercom-recip-name">${escapeHtml(r.name)}</span>
            ${unread > 0 ? `<span class="intercom-recip-unread" aria-label="${unread} unread"></span>` : ''}
          </button>
        `;
      }).join('');
      el.intercomRecipients.querySelectorAll('[data-recip-id]').forEach(btn => {
        btn.addEventListener('click', () => {
          if (state.isRecording) return;
          const nextId = btn.getAttribute('data-recip-id');
          if (nextId === state.selectedRecipientId) return;
          state.selectedRecipientId = nextId;
          renderIntercomRecipientPicker();
          renderIntercomThread();
        });
      });
    }
    const target = selectedRecipientObj();
    if (el.intercomRecordLabel) {
      el.intercomRecordLabel.textContent = target
        ? `Tap to Record for ${target.name}`
        : 'Tap to Record Voice Message';
    }
    if (el.intercomRecTarget) {
      el.intercomRecTarget.textContent = target ? `To ${target.name} (Telegram)` : 'Saves locally';
    }
  }

  function renderIntercomIndicators(intercom) {
    if (!el.intercomBtn) return;
    if (intercom && Array.isArray(intercom.recipients)) {
      syncIntercomRecipients(intercom.recipients);
    }
    const unread = intercom && intercom.unreadCount ? intercom.unreadCount : 0;
    const latest = intercom ? intercom.latestUnread : null;

    el.intercomBtn.classList.toggle('has-unread', unread > 0);
    if (el.intercomDot) {
      el.intercomDot.classList.toggle('hidden', unread <= 0);
    }

    if (latest && latest.id !== state.intercomDismissedId && !state.intercomOpen) {
      const dur = formatVoiceDuration(latest.durationSeconds);
      const age = formatVoiceAge(latest.createdAtUtc);
      const isPlaying = state.playingMsgId === latest.id;
      el.voiceBannerTitle.textContent = `Voice Message from ${latest.sender || 'Telegram'}`;
      el.voiceBannerSub.textContent = `${dur}${age ? `  ·  ${age}` : ''}  ·  ${isPlaying ? 'Playing…' : 'Tap Play to listen'}`;
      el.voiceBannerPlayIcon.textContent = isPlaying ? '⏸' : '▶';
      el.voiceBannerPlayBtn.textContent = isPlaying ? '⏸ Pause' : '▶ Play';
      el.voiceBanner.dataset.msgId = String(latest.id);
      el.voiceBanner.dataset.sender = latest.sender || '';
      el.voiceBanner.classList.remove('hidden');
    } else {
      el.voiceBanner.classList.add('hidden');
    }

    if (state.intercomOpen && unread > 0 && latest && !state.intercomMessages.some(m => m.id === latest.id)) {
      fetchIntercomMessages();
    }
  }

  function stopVoicePlayback() {
    if (state.playingAudio) {
      try {
        state.playingAudio.pause();
        state.playingAudio.src = '';
      } catch (_) {}
      state.playingAudio = null;
    }
    state.playingMsgId = null;
    updatePlaybackUi(0);
  }

  function updatePlaybackUi(progressFrac) {
    const playingId = state.playingMsgId;
    el.intercomThread?.querySelectorAll('.vm-bubble').forEach(bubble => {
      const id = Number(bubble.dataset.msgId);
      const active = playingId != null && id === playingId;
      bubble.classList.toggle('is-playing', active);
      const btn = bubble.querySelector('.vm-play-btn');
      if (btn) btn.textContent = active ? '⏸' : '▶';
      const bars = bubble.querySelectorAll('.vm-wave-bar');
      const filledCount = active ? Math.round(progressFrac * bars.length) : 0;
      bars.forEach((bar, idx) => bar.classList.toggle('filled', idx < filledCount));
    });
    if (state.data && state.data.intercom) {
      renderIntercomIndicators(state.data.intercom);
    }
  }

  async function markVoicePlayed(id) {
    try {
      await fetch(`${VOICE_API_BASE}/${id}/played?requesterId=${encodeURIComponent(REQUESTER_ID)}`, { method: 'POST' });
    } catch (_) {}
  }

  function playVoiceMessage(id, markAfterPlay = true) {
    if (state.playingMsgId === id) {
      stopVoicePlayback();
      return;
    }
    stopVoicePlayback();
    const audio = new Audio(`${VOICE_API_BASE}/${id}/audio?_t=${Date.now()}`);
    state.playingAudio = audio;
    state.playingMsgId = id;
    updatePlaybackUi(0);

    audio.addEventListener('timeupdate', () => {
      const dur = audio.duration && Number.isFinite(audio.duration) ? audio.duration : 1;
      updatePlaybackUi(Math.max(0, Math.min(1, audio.currentTime / dur)));
    });
    audio.addEventListener('ended', () => {
      stopVoicePlayback();
      if (markAfterPlay) {
        markVoicePlayed(id).then(() => {
          fetchState();
          if (state.intercomOpen) fetchIntercomMessages();
        });
      }
    });
    audio.addEventListener('error', () => {
      stopVoicePlayback();
      showToast('Could not play voice message');
    });

    if (markAfterPlay) {
      const localMsg = (state.intercomMessages || []).find(m => m.id === id);
      if (localMsg && !localMsg.played) {
        localMsg.played = true;
        renderIntercomRecipientPicker();
      }
      markVoicePlayed(id).then(() => fetchState());
    }
    audio.play().catch(() => {
      stopVoicePlayback();
      showToast('Tap Play again to allow audio playback');
    });
  }

  function buildWaveformBars(seed) {
    let html = '';
    for (let i = 0; i < WAVE_BAR_COUNT; i++) {
      const h = 6 + Math.round(16 * Math.abs(Math.sin(i * 0.72 + (seed % 7) * 1.1)));
      html += `<span class="vm-wave-bar" style="height:${h}px"></span>`;
    }
    return html;
  }

  function filterMessagesForRecipient(msgs, target) {
    if (!target || !msgs || msgs.length === 0) return msgs || [];
    const targetName = (target.name || '').toLowerCase();
    const soleRecipient = state.intercomRecipients.length === 1;
    return msgs.filter(m => {
      if (m.direction === 'FROM_PANEL') {
        const rec = (m.recipient || '').toLowerCase();
        return rec === targetName || (soleRecipient && (rec === '' || rec === 'home'));
      }
      const snd = (m.sender || '').toLowerCase();
      return snd === targetName;
    });
  }

  function renderIntercomThread() {
    if (!el.intercomThread) return;
    const target = selectedRecipientObj();
    const msgs = filterMessagesForRecipient(state.intercomMessages, target);
    if (!msgs || msgs.length === 0) {
      const who = target ? ` with ${escapeHtml(target.name)}` : '';
      el.intercomThread.innerHTML = `<div class="intercom-empty">No voice messages${who} yet — tap below to record one</div>`;
      return;
    }
    const ordered = [...msgs].reverse();
    el.intercomThread.innerHTML = ordered.map(m => {
      const outbound = m.direction === 'FROM_PANEL';
      const title = outbound
        ? `${escapeHtml(m.sender || 'Home Panel')}${m.recipient ? ` → ${escapeHtml(m.recipient)}` : ''}`
        : `${escapeHtml(m.sender || 'Telegram')}`;
      const unreadCls = !outbound && !m.played ? 'is-unread' : '';
      const activeCls = state.playingMsgId === m.id ? 'is-playing' : '';
      return `
        <div class="vm-bubble ${outbound ? 'outbound' : 'inbound'} ${unreadCls} ${activeCls}" data-msg-id="${m.id}">
          <div class="vm-meta">
            <span class="vm-sender">${title}</span>
            <span class="vm-time">${escapeHtml(formatVoiceTimestamp(m.createdAtUtc))}</span>
          </div>
          <div class="vm-player-row">
            <button class="vm-play-btn" type="button" data-play-id="${m.id}" aria-label="Play">${state.playingMsgId === m.id ? '⏸' : '▶'}</button>
            <div class="vm-wave">${buildWaveformBars(m.id || 1)}</div>
            <span class="vm-dur">${formatVoiceDuration(m.durationSeconds)}</span>
          </div>
        </div>
      `;
    }).join('');

    el.intercomThread.querySelectorAll('[data-play-id]').forEach(btn => {
      btn.addEventListener('click', () => {
        const id = Number(btn.getAttribute('data-play-id'));
        playVoiceMessage(id, true);
      });
    });
    el.intercomThread.scrollTop = el.intercomThread.scrollHeight;
  }

  async function fetchIntercomMessages() {
    try {
      const resp = await fetch(`${VOICE_API_BASE}?limit=50`, { cache: 'no-store' });
      if (!resp.ok) return;
      const body = await resp.json();
      state.intercomMessages = body.messages || [];
      syncIntercomRecipients(body.recipients || []);
      renderIntercomThread();
    } catch (_) {
      // ignore transient network error
    }
  }

  function openIntercomModal(preselectSenderName = null) {
    state.intercomOpen = true;
    el.voiceBanner.classList.add('hidden');
    el.intercomModal.classList.remove('hidden');
    if (preselectSenderName && state.intercomRecipients.length > 0) {
      const match = state.intercomRecipients.find(
        r => r.name.toLowerCase() === preselectSenderName.toLowerCase()
      );
      if (match) {
        state.selectedRecipientId = match.id;
      }
    } else if (state.intercomRecipients.length > 1) {
      const current = selectedRecipientObj();
      if (!current || recipientUnreadCount(current) === 0) {
        const latestSender = state.data?.intercom?.latestUnread?.sender;
        const unreadMatch = (latestSender && state.intercomRecipients.find(
          r => r.name.toLowerCase() === latestSender.toLowerCase()
        )) || state.intercomRecipients.find(r => recipientUnreadCount(r) > 0);
        if (unreadMatch) {
          state.selectedRecipientId = unreadMatch.id;
        }
      }
    }
    renderIntercomRecipientPicker();
    fetchIntercomMessages();
    auditUiAction('intercom.open', 'INTERCOM', preselectSenderName ? { sender: preselectSenderName } : null);
  }

  function closeIntercomModal() {
    const wasOpen = state.intercomOpen;
    if (state.isRecording) {
      cancelRecording();
    }
    state.intercomOpen = false;
    el.intercomModal.classList.add('hidden');
    if (state.data && state.data.intercom) {
      renderIntercomIndicators(state.data.intercom);
    }
    if (wasOpen) {
      auditUiAction('intercom.close', 'INTERCOM');
    }
  }

  function initMeterBars() {
    if (!el.intercomMeter) return;
    if (el.intercomMeter.children.length === METER_BAR_COUNT) return;
    let html = '';
    for (let i = 0; i < METER_BAR_COUNT; i++) {
      html += `<span class="intercom-meter-bar"></span>`;
    }
    el.intercomMeter.innerHTML = html;
  }

  function cleanupRecorderMedia() {
    if (state.recTimerInterval) {
      clearInterval(state.recTimerInterval);
      state.recTimerInterval = null;
    }
    if (state.meterRaf) {
      cancelAnimationFrame(state.meterRaf);
      state.meterRaf = null;
    }
    if (state.audioCtx) {
      try { state.audioCtx.close(); } catch (_) {}
      state.audioCtx = null;
    }
    if (state.mediaStream) {
      state.mediaStream.getTracks().forEach(t => { try { t.stop(); } catch (_) {} });
      state.mediaStream = null;
    }
    state.mediaRecorder = null;
    state.isRecording = false;
    el.intercomRecordingBox.classList.add('hidden');
    el.intercomRecordBtn.classList.remove('hidden');
  }

  async function startRecording() {
    if (state.isRecording) return;
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      showToast('Mic requires HTTPS (open https://192.168.0.201/smarthouse/web/)');
      return;
    }
    stopVoicePlayback();
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      state.mediaStream = stream;
      state.recChunks = [];

      const candidates = [
        'audio/ogg;codecs=opus',
        'audio/webm;codecs=opus',
        'audio/webm',
        'audio/mp4'
      ];
      const mimeType = (typeof MediaRecorder !== 'undefined' && MediaRecorder.isTypeSupported)
        ? (candidates.find(c => MediaRecorder.isTypeSupported(c)) || '')
        : '';

      const recorder = mimeType ? new MediaRecorder(stream, { mimeType }) : new MediaRecorder(stream);
      state.mediaRecorder = recorder;
      state.isRecording = true;
      state.recStartedAt = Date.now();

      recorder.ondataavailable = e => {
        if (e.data && e.data.size > 0) {
          state.recChunks.push(e.data);
        }
      };

      initMeterBars();
      el.intercomRecordBtn.classList.add('hidden');
      el.intercomRecordingBox.classList.remove('hidden');
      el.intercomRecTimer.textContent = `Recording… 0:00 / 1:00`;

      try {
        const AudioCtx = window.AudioContext || window.webkitAudioContext;
        if (AudioCtx) {
          const ctx = new AudioCtx();
          state.audioCtx = ctx;
          const src = ctx.createMediaStreamSource(stream);
          const analyser = ctx.createAnalyser();
          analyser.fftSize = 64;
          src.connect(analyser);
          const dataArr = new Uint8Array(analyser.frequencyBinCount);
          const bars = el.intercomMeter.querySelectorAll('.intercom-meter-bar');
          const drawMeter = () => {
            if (!state.isRecording) return;
            analyser.getByteFrequencyData(dataArr);
            bars.forEach((bar, i) => {
              const v = dataArr[i % dataArr.length] || 0;
              const h = 5 + Math.round((v / 255) * 23);
              bar.style.height = `${h}px`;
            });
            state.meterRaf = requestAnimationFrame(drawMeter);
          };
          drawMeter();
        }
      } catch (_) {}

      state.recTimerInterval = setInterval(() => {
        const elapsed = Math.floor((Date.now() - state.recStartedAt) / 1000);
        el.intercomRecTimer.textContent = `Recording… ${formatVoiceDuration(elapsed)} / 1:00`;
        if (elapsed >= MAX_RECORD_SECONDS) {
          sendRecording();
        }
      }, 250);

      recorder.start(250);
      const target = selectedRecipientObj();
      auditUiAction('intercom.record_start', 'INTERCOM', target ? { recipientId: target.id } : null);
    } catch (err) {
      cleanupRecorderMedia();
      showToast(`Mic error: ${err && err.message ? err.message : 'permission denied'}`);
    }
  }

  function cancelRecording() {
    const wasRecording = state.isRecording;
    const rec = state.mediaRecorder;
    if (rec && rec.state !== 'inactive') {
      rec.onstop = null;
      try { rec.stop(); } catch (_) {}
    }
    state.recChunks = [];
    cleanupRecorderMedia();
    if (wasRecording) {
      auditUiAction('intercom.record_cancel', 'INTERCOM');
    }
  }

  function sendRecording() {
    const rec = state.mediaRecorder;
    if (!rec || !state.isRecording) return;
    const durationSec = Math.max(1, Math.round((Date.now() - state.recStartedAt) / 1000));
    const mime = rec.mimeType || 'audio/webm';
    const recipient = selectedRecipientObj();

    rec.onstop = async () => {
      const chunks = state.recChunks;
      state.recChunks = [];
      cleanupRecorderMedia();
      if (!chunks.length) return;
      const blob = new Blob(chunks, { type: mime });
      const fd = new FormData();
      const ext = mime.includes('ogg') ? 'ogg' : (mime.includes('mp4') ? 'm4a' : 'webm');
      fd.append('audio', blob, `voice.${ext}`);
      fd.append('durationSeconds', String(durationSec));
      fd.append('sender', VOICE_SENDER);
      fd.append('requesterId', REQUESTER_ID);
      if (recipient) {
        fd.append('recipientId', recipient.id);
      }
      try {
        showToast(recipient ? `Sending to ${recipient.name}…` : 'Saving voice message…');
        const resp = await fetch(`${VOICE_API_BASE}?requesterId=${encodeURIComponent(REQUESTER_ID)}`, { method: 'POST', body: fd });
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        showToast(recipient ? `Sent to ${recipient.name}` : 'Voice message saved');
        await fetchIntercomMessages();
        fetchState();
      } catch (e) {
        showToast(`Failed to send: ${e.message}`);
      }
    };

    try {
      rec.stop();
    } catch (_) {
      cleanupRecorderMedia();
    }
  }

  el.intercomBtn?.addEventListener('click', () => openIntercomModal());
  el.intercomCloseBtn?.addEventListener('click', closeIntercomModal);
  el.intercomModal?.addEventListener('click', e => {
    if (e.target === el.intercomModal) closeIntercomModal();
  });
  el.intercomRecordBtn?.addEventListener('click', startRecording);
  el.intercomCancelRecBtn?.addEventListener('click', cancelRecording);
  el.intercomSendRecBtn?.addEventListener('click', sendRecording);

  const playBannerHandler = () => {
    const id = Number(el.voiceBanner.dataset.msgId);
    if (id) playVoiceMessage(id, true);
  };
  el.voiceBannerPlayIcon?.addEventListener('click', playBannerHandler);
  el.voiceBannerPlayBtn?.addEventListener('click', playBannerHandler);
  el.voiceBannerReplyBtn?.addEventListener('click', () => {
    const id = Number(el.voiceBanner.dataset.msgId);
    const sender = el.voiceBanner.dataset.sender || null;
    if (id) markVoicePlayed(id).then(fetchState);
    openIntercomModal(sender);
  });
  el.voiceBannerCloseBtn?.addEventListener('click', () => {
    const id = Number(el.voiceBanner.dataset.msgId);
    if (id) {
      state.intercomDismissedId = id;
      stopVoicePlayback();
      markVoicePlayed(id).then(fetchState);
      auditUiAction('intercom.dismiss', 'INTERCOM', { messageId: id });
    }
    el.voiceBanner.classList.add('hidden');
  });

  // Init
  if (IS_EMBED_ANDROID) {
    document.body.classList.add('embed-android');
    if (el.androidMenuBtn) {
      el.androidMenuBtn.classList.remove('hidden');
      el.androidMenuBtn.addEventListener('click', () => {
        if (state.activeTab === 'charts') {
          closeCharts();
          auditUiAction('nav.home', 'NAV', { from: 'charts' });
          return;
        }
        if (state.activeTab === 'lights') {
          closeLights();
          auditUiAction('nav.home', 'NAV', { from: 'lights' });
          return;
        }
        if (state.activeTab === 'gadgets') {
          closeGadgets();
          auditUiAction('nav.home', 'NAV', { from: 'gadgets' });
          return;
        }
        if (state.activeTab === 'settings') {
          closeSettings();
          auditUiAction('nav.home', 'NAV', { from: 'settings' });
          return;
        }
        if (window.SmartHouseAndroid && typeof window.SmartHouseAndroid.openDrawer === 'function') {
          auditUiAction('android.drawer', 'NAV');
          window.SmartHouseAndroid.openDrawer();
        }
      });
    }
  }
  function resetToHomeScreen() {
    closeLockModal();
    closeGadgetShutdownModal();
    closeWeatherSearchMenu();
    closeRangeMenu();
    if (state.intercomOpen) closeIntercomModal();
    if (state.activeTab === 'charts') closeCharts(true);
    else if (state.activeTab === 'lights') closeLights(true);
    else if (state.activeTab === 'gadgets') closeGadgets(true);
    else if (state.activeTab === 'settings') closeSettings(true);
  }
  window.smarthouseResetHome = resetToHomeScreen;

  const host = window.location.hostname || '192.168.0.201';
  el.grafanaLink.href = window.location.protocol === 'https:'
    ? `${window.location.origin}/d${GRAFANA_FULL_DASHBOARD_SLUG}`
    : `http://${host}:${GRAFANA_PORT}/d${GRAFANA_FULL_DASHBOARD_SLUG}`;
  el.grafanaLink.addEventListener('click', () => auditUiAction('grafana.open', 'CHARTS'));
  updateClock();
  setInterval(updateClock, 15000);
  fetchState();
  syncHomeChartsVisibility();
})();
