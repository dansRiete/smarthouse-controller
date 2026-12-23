import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const STATIC_ROOT = path.resolve(__dirname, '../../main/resources/static');

const PANEL_HTML_PATH = path.join(STATIC_ROOT, 'panel/index.html');
const PANEL_JS_PATH = path.join(STATIC_ROOT, 'panel/app.js');
const WEB_HTML_PATH = path.join(STATIC_ROOT, 'web/index.html');
const WEB_JS_PATH = path.join(STATIC_ROOT, 'web/app.js');

function readText(p) {
  return fs.readFileSync(p, 'utf8');
}

function extractHtmlIds(html) {
  const ids = new Set();
  for (const m of html.matchAll(/\bid="([^"]+)"/g)) {
    ids.add(m[1]);
  }
  return ids;
}

function extractQueriedIds(js) {
  const ids = new Set();
  for (const m of js.matchAll(/document\.getElementById\(\s*['"]([^'"]+)['"]\s*\)/g)) {
    ids.add(m[1]);
  }
  return ids;
}

// Minimal DOM harness sufficient to execute panel/app.js and web/app.js in vm
class FakeClassList {
  constructor(initial = '') {
    this._set = new Set(String(initial).split(/\s+/).filter(Boolean));
  }
  add(...names) { names.forEach(n => this._set.add(n)); }
  remove(...names) { names.forEach(n => this._set.delete(n)); }
  contains(name) { return this._set.has(name); }
  toggle(name, force) {
    if (force === undefined) {
      if (this._set.has(name)) { this._set.delete(name); return false; }
      this._set.add(name); return true;
    }
    if (force) { this._set.add(name); return true; }
    this._set.delete(name); return false;
  }
  toString() { return Array.from(this._set).join(' '); }
}

class FakeElement {
  constructor(tag = 'div', id = '', className = '', attrs = {}) {
    this.tagName = tag.toUpperCase();
    this.id = id;
    this.classList = new FakeClassList(className);
    this._attrs = { ...attrs };
    this.dataset = {};
    this.style = {
      setProperty(k, v) { this[k] = String(v); },
      removeProperty(k) { delete this[k]; }
    };
    this._listeners = {};
    this._innerHTML = '';
    this.textContent = '';
    this.title = '';
    this.href = '';
    this.value = '';
    this.disabled = false;
    this.children = [];
    this.parentNode = null;
  }
  get className() { return this.classList.toString(); }
  set className(v) { this.classList = new FakeClassList(v); }
  get innerHTML() { return this._innerHTML; }
  set innerHTML(v) { this._innerHTML = String(v); }
  getAttribute(k) { return k in this._attrs ? this._attrs[k] : null; }
  setAttribute(k, v) { this._attrs[k] = String(v); }
  removeAttribute(k) { delete this._attrs[k]; }
  addEventListener(type, fn) {
    (this._listeners[type] ||= []).push(fn);
  }
  dispatch(type, eventInit = {}) {
    const evt = {
      type,
      target: eventInit.target || this,
      button: eventInit.button ?? 0,
      key: eventInit.key,
      defaultPrevented: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() {},
      ...eventInit
    };
    if (!evt.target.closest) {
      evt.target.closest = () => null;
    }
    for (const fn of (this._listeners[type] || [])) {
      fn(evt);
    }
    return evt;
  }
  contains(node) { return node === this; }
  closest(sel) {
    if (sel.startsWith('[') && sel.endsWith(']')) {
      const attr = sel.slice(1, -1);
      return this.getAttribute(attr) != null ? this : null;
    }
    return null;
  }
  querySelector() { return null; }
  querySelectorAll() { return []; }
  focus() {}
  blur() {}
  scrollTo() {}
}

function buildSampleState(litCount = 2) {
  return {
    serverTimeUtc: '2026-12-18T05:00:00',
    serverTimeLocal: '2026-12-18T00:00:00',
    appliances: {
      AC: {
        code: 'AC', state: 'OFF', actual: 23.0, setting: 23.3,
        hysteresisOn: 0.3, hysteresisOff: 0.3, target: 23.3,
        locked: false, referenceSensors: ['LIVING-ROOM']
      },
      DEH: {
        code: 'DEH', state: 'OFF', actual: 11.2, actualRh: 51.0, setting: 11.5,
        hysteresisOn: 0.5, hysteresisOff: 0.5, target: 11.5,
        locked: false, referenceSensors: ['LIVING-ROOM']
      },
      FAN: { code: 'FAN', state: 'OFF', locked: false }
    },
    rooms: [
      { locationId: 'LIVING-ROOM', label: 'Living Room', temp: 23.0, rh: 51, ah: 11.2, co2: 620, stale: false, co2Stale: false },
      { locationId: 'BEDROOM', label: 'Bedroom', temp: 22.8, rh: 50, ah: 10.9, co2: 710, stale: false, co2Stale: false }
    ],
    outdoor: { locationId: 'OUTDOOR', temp: 22.0, rh: 85, ah: 16.5 },
    weather: { icon: 'partly', condition: 'Partly Cloudy', todayRainProb: 20 },
    balconyDoor: { open: false, mode: 'NORMAL', graceSeconds: 60 },
    intercom: { unreadCount: 0, latestUnread: null, recipients: [] },
    lights: { litCount, totalCount: 4, anyLocked: false },
    gadgets: {
      status: 'ACTIVE',
      budgetTier: 'WARN',
      anyOnline: true,
      todayActiveSeconds: 6660,
      todayPcOnSeconds: 6720,
      dailyLimitSeconds: 7200,
      effectiveLimitSeconds: 7200,
      remainingSeconds: 540,
      autoShutdownEnabled: true,
      manualCountdownRemainingSec: null,
      gpuLoadPct: 71,
      gpuTempC: 68,
      onlineDeviceCount: 1,
      totalDeviceCount: 1
    }
  };
}

function buildSampleGadgetDetail(summaryOverride = null) {
  const summary = summaryOverride || buildSampleState().gadgets;
  return {
    summary,
    dailyLimitMinutes: 120,
    bonusMinutesToday: 0,
    autoShutdownEnabled: true,
    manualShutdownAtEpochMs: null,
    manualCountdownRemainingSec: null,
    weekTotalSeconds: 55527,
    weekDailyAvgSeconds: 7932,
    weekSessionCount: 16,
    peakDayLabel: 'Sat 19',
    peakDaySeconds: 13770,
    devices: [
      {
        id: 'i9-12900k',
        name: 'Gaming PC',
        kind: 'PC',
        status: summary.status,
        online: summary.anyOnline,
        supportsShutdown: true,
        supportsBanner: true,
        todayActiveSeconds: summary.todayActiveSeconds,
        todayOnSeconds: summary.todayPcOnSeconds,
        todaySessionCount: 2,
        gpuLoadPct: summary.gpuLoadPct,
        gpuTempC: summary.gpuTempC,
        todaySessions: [
          { startEpochMs: 1, endEpochMs: 2, durationSeconds: 2288, avgLoadPct: 47.7, maxLoadPct: 82.0, ongoing: false, startLabel: '14:18', endLabel: '14:56' },
          { startEpochMs: 3, endEpochMs: 4, durationSeconds: 4372, avgLoadPct: 55.1, maxLoadPct: 100.0, ongoing: true, startLabel: '16:02', endLabel: 'now' }
        ],
        todayTimeline: [
          { type: 'ON', startEpochMs: 1, endEpochMs: 2, startHourFrac: 14.3, durationHourFrac: 0.63 },
          { type: 'GAMING', startEpochMs: 3, endEpochMs: 4, startHourFrac: 16.03, durationHourFrac: 1.22 }
        ]
      }
    ],
    history: [
      { date: '2026-12-20', dayLabel: 'Sun 20', today: false, gamingSeconds: 10373, pcOnSeconds: 10560, sessionCount: 1 },
      { date: '2026-12-21', dayLabel: 'Today', today: true, gamingSeconds: summary.todayActiveSeconds, pcOnSeconds: summary.todayPcOnSeconds, sessionCount: 2 }
    ]
  };
}

function buildSampleLights(litCount = 2) {
  const on = (i) => i < litCount;
  return {
    lights: [
      { code: 'LED_UNDER_TV', name: 'Under TV LED', room: 'Living Room', dimmable: true, kind: 'strip', state: on(0) ? 'ON' : 'OFF', on: on(0), brightness: 160, brightnessPct: 63, locked: false },
      { code: 'TER_LIGHTS', name: 'Terrace Lights', room: 'Terrace', dimmable: false, kind: 'bulb', state: on(1) ? 'ON' : 'OFF', on: on(1), brightness: null, brightnessPct: null, locked: false },
      { code: 'LIVING_ROOM_GARLAND', name: 'Garland 1', room: 'Living Room', dimmable: false, kind: 'bulb', state: on(2) ? 'ON' : 'OFF', on: on(2), brightness: null, brightnessPct: null, locked: false },
      { code: 'LIVING_ROOM_GARLAND_2', name: 'Garland 2', room: 'Living Room', dimmable: false, kind: 'bulb', state: on(3) ? 'ON' : 'OFF', on: on(3), brightness: null, brightnessPct: null, locked: false }
    ],
    litCount,
    totalCount: 4,
    anyLocked: false,
    outdoorLux: 0,
    isDark: true,
    isNight: true
  };
}

function buildSampleWeather() {
  const daily = [];
  for (let i = 0; i < 16; i++) {
    const day = 18 + i;
    const dateIso = new Date(Date.UTC(2026, 11, 18 + i)).toISOString().slice(0, 10);
    daily.push({
      dateIso,
      dayLabel: i === 0 ? 'Today' : `Day ${day}`,
      fullDayLabel: i === 0 ? 'Friday, Dec 18' : `Weekday, Dec ${day}`,
      weatherCode: 2,
      condition: i === 2 ? 'Showers' : 'Partly Cloudy',
      icon: i === 2 ? 'rain' : 'partly',
      minC: 18 + (i % 4),
      maxC: 25 + (i % 3),
      rainProb: (i * 15) % 80,
      precipMm: i === 2 ? 5.4 : (i % 3 === 0 ? 0.0 : 1.2),
      ahGm3: 10 + (i % 8),
      windMph: 8 + (i % 10),
      windDirDeg: (i * 30) % 360,
      uvMax: 4 + (i % 4),
      sunrise: '7:02 AM',
      sunset: '5:35 PM',
      hourly: [
        { label: '6a', tempC: 19.0, rainProb: 10, icon: 'cloud' },
        { label: '9a', tempC: 22.0, rainProb: 35, icon: 'partly' },
        { label: '12p', tempC: 25.0, rainProb: 55, icon: 'rain' }
      ]
    });
  }
  return {
    current: {
      tempC: 22.0, feelsLikeC: 22.5, rh: 82, ahGm3: 16.0,
      weatherCode: 2, condition: 'Partly Cloudy', icon: 'partly', isDay: true,
      windMph: 11, windDir: 'SE', windDirDeg: 135, uvMax: 4,
      todayHighC: 26.0, todayLowC: 20.0, todayRainProb: 20, sunset: '5:32 PM'
    },
    hourly: [
      { label: 'Now', tempC: 22.0, rainProb: 15, icon: 'partly' },
      { label: '3a', tempC: 21.0, rainProb: 20, icon: 'cloud' }
    ],
    daily
  };
}

function bootFrontend({ htmlPath, jsPath, litCount = 2, stateOverride = null, search = '', innerWidth, innerHeight }) {
  const html = readText(htmlPath);
  const js = readText(jsPath);
  const htmlIds = extractHtmlIds(html);
  const elementsById = new Map();
  for (const id of htmlIds) {
    elementsById.set(id, new FakeElement('div', id));
  }
  // Initialize hidden classes from HTML accurately for key views
  for (const m of html.matchAll(/<[^>]*\bid="([^"]+)"[^>]*\bclass="([^"]+)"/g)) {
    const el = elementsById.get(m[1]);
    if (el) el.classList = new FakeClassList(m[2]);
  }

  // Build chart mode buttons from data-chart-mode in HTML
  const chartModeBtns = ['temp', 'ah', 'co2', 'out', 'out-wind'].map(
    m => new FakeElement('button', '', m === 'out-wind' ? 'seg-btn hidden' : 'seg-btn', { 'data-chart-mode': m })
  );
  const lockDurBtns = [10, 30, 60, 360].map(
    m => new FakeElement('button', '', 'modal-btn', { 'data-lock-mins': String(m) })
  );

  const docListeners = {};
  const winListeners = {};
  const storage = new Map();
  const fetchCalls = [];
  let currentLightsLit = litCount;
  let currentAcControlMode = 'TEMP';
  const scheduledTimeouts = [];
  const scheduledIntervals = [];
  let nextTimerId = 1;

  const documentObj = {
    hidden: false,
    body: new FakeElement('body'),
    documentElement: new FakeElement('html'),
    getElementById(id) { return elementsById.get(id) || null; },
    querySelectorAll(sel) {
      if (sel === '[data-chart-mode]') return chartModeBtns;
      if (sel === '[data-lock-mins]') return lockDurBtns;
      return [];
    },
    querySelector() { return null; },
    addEventListener(type, fn) { (docListeners[type] ||= []).push(fn); },
    createElement(tag) { return new FakeElement(tag); },
    fullscreenElement: null
  };

  const windowObj = {
    innerWidth,
    innerHeight,
    location: { protocol: 'https:', hostname: '192.168.0.201', origin: 'https://192.168.0.201', search },
    history: { state: null, pushState(st) { this.state = st; }, back() {} },
    addEventListener(type, fn) { (winListeners[type] ||= []).push(fn); },
    scrollTo() {},
    requestAnimationFrame(fn) { fn(); }
  };

  const fakeFetch = async (url, opts = {}) => {
    const method = (opts.method || 'GET').toUpperCase();
    const parsedBody = opts.body && typeof opts.body === 'string' ? JSON.parse(opts.body) : null;
    fetchCalls.push({ url, method, body: parsedBody });
    const pathOnly = url.split('?')[0];
    if (pathOnly.endsWith('state')) {
      const base = buildSampleState(currentLightsLit);
      return { ok: true, json: async () => (stateOverride ? stateOverride(base) : base) };
    }
    if (pathOnly.endsWith('indoor/chart')) {
      const qs = new URLSearchParams(url.split('?')[1] || '');
      const metric = qs.get('metric') || 'temp';
      const nowMs = Date.parse('2026-12-19T23:00:00Z');
      const series = {
        AVERAGE: [{ t: nowMs - 60000, v: metric === 'co2' ? 665 : (metric === 'ah' ? 11.1 : 23.0) }],
        'LIVING-ROOM': [{ t: nowMs - 60000, v: metric === 'co2' ? 620 : (metric === 'ah' ? 11.2 : 23.1) }],
        BEDROOM: [{ t: nowMs - 60000, v: metric === 'co2' ? 710 : (metric === 'ah' ? 10.9 : 22.9) }]
      };
      if (metric !== 'co2') {
        series.TARGET = [{ t: nowMs - 60000, v: metric === 'ah' ? 11.5 : 23.3 }];
      }
      return {
        ok: true,
        json: async () => ({
          metric,
          unit: metric === 'co2' ? 'ppm' : (metric === 'ah' ? 'g/m³' : '°C'),
          nowEpochMs: nowMs,
          startEpochMs: nowMs - 6 * 3600000,
          stepSeconds: 60,
          series
        })
      };
    }
    if (pathOnly.endsWith('ac/control-mode')) {
      if (parsedBody && parsedBody.mode) {
        currentAcControlMode = parsedBody.mode === 'AH' ? 'AH' : 'TEMP';
      }
      const base = buildSampleState(currentLightsLit);
      const next = stateOverride ? stateOverride(base) : base;
      next.acControlMode = currentAcControlMode;
      if (currentAcControlMode === 'AH' && next.appliances && next.appliances.DEH) {
        next.appliances.DEH.state = 'OFF';
      }
      return { ok: true, json: async () => next };
    }
    if (pathOnly.endsWith('weather/chart')) {
      const isRemote = url.includes('lat=');
      const is16 = url.includes('forecastDays=16');
      const isInnsbruck = url.includes('lat=47.2692');
      const nowMs = Date.parse('2026-12-19T23:00:00Z');
      return {
        ok: true,
        json: async () => ({
          locationName: isInnsbruck ? 'Innsbruck, AT' : (isRemote ? 'Bolzano, IT' : 'Hollywood, FL'),
          timezone: isInnsbruck ? 'Europe/Vienna' : (isRemote ? 'Europe/Rome' : 'America/New_York'),
          nowEpochMs: nowMs,
          nowLabel: isRemote ? '3:25 PM' : '6:00 PM',
          startEpochMs: nowMs - 48 * 3600000,
          endEpochMs: nowMs + (is16 ? 16 : 5) * 86400000,
          pastSource: isRemote ? 'historical' : 'recorded',
          forecastDays: is16 ? 16 : 5,
          pastTemp: [{ t: nowMs - 3600000, v: isRemote ? 2.5 : 21.0 }],
          pastAh: [{ t: nowMs - 3600000, v: isRemote ? 4.8 : 11.2 }],
          futureTemp: [{ t: nowMs + 3600000, v: isRemote ? 4.0 : 23.0 }],
          futureAh: [{ t: nowMs + 3600000, v: isRemote ? 5.2 : 12.1 }],
          pastWind: [{ t: nowMs - 3600000, v: 9.5 }],
          pastPrecip: [{ t: nowMs - 3600000, v: 0.4 }],
          futureWind: [{ t: nowMs + 3600000, v: 14.2 }],
          futurePrecip: [{ t: nowMs + 3600000, v: 2.6 }]
        })
      };
    }
    if (pathOnly.endsWith('weather/search')) {
      if (url.toLowerCase().includes('inns')) {
        return {
          ok: true,
          json: async () => ([
            {
              name: 'Innsbruck',
              admin1: 'Tyrol',
              country: 'Austria',
              countryCode: 'AT',
              latitude: 47.2692,
              longitude: 11.4041,
              timezone: 'Europe/Vienna',
              displayName: 'Innsbruck, AT'
            }
          ])
        };
      }
      return {
        ok: true,
        json: async () => ([
          {
            name: 'Bolzano',
            admin1: 'Trentino-South Tyrol',
            country: 'Italy',
            countryCode: 'IT',
            latitude: 46.4983,
            longitude: 11.3548,
            timezone: 'Europe/Rome',
            displayName: 'Bolzano, IT'
          }
        ])
      };
    }
    if (pathOnly.endsWith('weather')) {
      const wx = buildSampleWeather();
      if (url.includes('lat=47.2692')) {
        wx.locationName = 'Innsbruck, AT';
        wx.localTime = '3:25 PM';
        wx.current.condition = 'Alpine Snow';
        wx.current.tempC = -1.2;
      } else if (url.includes('lat=')) {
        wx.locationName = 'Bolzano, IT';
        wx.localTime = '3:25 PM';
        wx.current.condition = 'Light Snow';
        wx.current.tempC = 2.8;
      } else {
        wx.locationName = 'Hollywood, FL';
        wx.localTime = '9:25 AM';
      }
      return { ok: true, json: async () => wx };
    }
    if (pathOnly.endsWith('lights')) {
      if (method === 'POST' && parsedBody && parsedBody.action === 'all') {
        currentLightsLit = parsedBody.state === 'ON' ? 4 : 0;
      }
      return { ok: true, json: async () => buildSampleLights(currentLightsLit) };
    }
    if (pathOnly.endsWith('gadgets')) {
      const st = stateOverride ? stateOverride(buildSampleState(currentLightsLit)) : buildSampleState(currentLightsLit);
      return { ok: true, json: async () => buildSampleGadgetDetail(st.gadgets) };
    }
    if (pathOnly.endsWith('gadgets/config')) {
      const detail = buildSampleGadgetDetail();
      if (parsedBody && typeof parsedBody.autoShutdownEnabled === 'boolean') {
        detail.autoShutdownEnabled = parsedBody.autoShutdownEnabled;
      }
      if (parsedBody && typeof parsedBody.addBonusMinutes === 'number') {
        detail.bonusMinutesToday += parsedBody.addBonusMinutes;
      }
      return { ok: true, json: async () => detail };
    }
    if (pathOnly.includes('/gadgets/') && pathOnly.endsWith('/shutdown')) {
      const detail = buildSampleGadgetDetail();
      if (parsedBody && parsedBody.mode === '15m') {
        detail.manualCountdownRemainingSec = 900;
      }
      return { ok: true, json: async () => ({ ok: true, message: `Sent ${parsedBody?.mode || 'now'}`, detail }) };
    }
    if (pathOnly.includes('/gadgets/') && pathOnly.endsWith('/banner')) {
      return { ok: true, json: async () => ({ ok: true, message: 'Banner sent', detail: buildSampleGadgetDetail() }) };
    }
    if (pathOnly.endsWith('audit')) {
      return { ok: true, status: 204, json: async () => ({}) };
    }
    if (pathOnly.includes('voice-messages')) {
      return { ok: true, json: async () => ({ messages: [], recipients: [] }) };
    }
    if (pathOnly.includes('/api/panel/brightness')) {
      return { ok: true, json: async () => ({ uiBrightness: 0.8, activeUiBrightness: 0.8, screensaver: false }) };
    }
    return { ok: true, json: async () => ({}) };
  };

  const context = {
    window: windowObj,
    document: documentObj,
    navigator: { vibrate: () => true, mediaDevices: null },
    localStorage: {
      getItem: (k) => storage.has(k) ? storage.get(k) : null,
      setItem: (k, v) => storage.set(k, String(v))
    },
    history: windowObj.history,
    URLSearchParams,
    fetch: fakeFetch,
    console,
    Date,
    Math,
    Number,
    String,
    Boolean,
    Array,
    Object,
    Set,
    Map,
    JSON,
    Promise,
    encodeURIComponent,
    setTimeout(fn, ms) {
      const id = nextTimerId++;
      scheduledTimeouts.push({ id, fn, ms, cleared: false });
      return id;
    },
    clearTimeout(id) {
      const t = scheduledTimeouts.find(x => x.id === id);
      if (t) t.cleared = true;
    },
    setInterval(fn, ms) {
      const id = nextTimerId++;
      scheduledIntervals.push({ id, fn, ms, cleared: false });
      return id;
    },
    clearInterval(id) {
      const t = scheduledIntervals.find(x => x.id === id);
      if (t) t.cleared = true;
    },
    requestAnimationFrame(fn) { fn(); }
  };

  vm.createContext(context);
  vm.runInContext(js, context, { filename: jsPath });

  return {
    elementsById,
    chartModeBtns,
    fetchCalls,
    scheduledTimeouts,
    scheduledIntervals,
    windowObj,
    documentObj: context.document,
    flushMicrotasks: async () => {
      for (let i = 0; i < 6; i++) await Promise.resolve();
    },
    runIntervalsByDelay: (delayMs) => {
      for (const t of scheduledIntervals) {
        if (!t.cleared && t.ms === delayMs) {
          t.fn();
        }
      }
    },
    runTimersByDelay: (delayMs) => {
      for (const t of scheduledTimeouts) {
        if (!t.cleared && t.ms === delayMs) {
          t.cleared = true;
          t.fn();
        }
      }
    }
  };
}

test('HTML and JS DOM IDs stay in sync for both panel and web', () => {
  for (const [name, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const html = readText(htmlPath);
    const cssPath = path.join(path.dirname(htmlPath), 'style.css');
    const css = readText(cssPath);
    const js = readText(jsPath);
    const htmlIds = extractHtmlIds(html);
    const queriedIds = extractQueriedIds(js);
    const missing = [...queriedIds].filter(id => !htmlIds.has(id));
    assert.deepEqual(missing, [], `${name}: app.js references missing HTML IDs: ${missing.join(', ')}`);
    assert.match(html, /href="style\.css\?v=\d+"/, `${name}: style.css should have cache-busting ?v=`);
    assert.match(html, /src="app\.js\?v=\d+"/, `${name}: app.js should have cache-busting ?v=`);
    assert.match(html, /OUTSIDE MATCHES TARGET · OPEN WINDOWS/, `${name}: fresh-air banner should use uppercase with middle dot`);
    assert.ok(!html.includes('Outside matches target — open windows'), `${name}: fresh-air banner must not use em-dash`);
    assert.ok(!/\.wx-day-row\s*\{[^}]*margin:\s*0\s+-/s.test(css), `${name}: .wx-day-row must not use negative horizontal margin`);
    assert.match(css, /\.wx-daily-expanded\s*\{[^}]*overflow-x:\s*hidden/s, `${name}: .wx-daily-expanded should hide horizontal overflow`);
    assert.match(css, /\.weather-card\.expanded:not\(\.trip-mode\)\s+\.wx-search-wrap\s*\{[^}]*display:\s*none/s, `${name}: non-trip expanded 16-day weather should hide search bar while trip mode keeps it visible`);
    assert.ok(!htmlIds.has('chartsBackBtn'), `${name}: chartsBackBtn should stay removed`);
    assert.ok(!htmlIds.has('lightsBadge'), `${name}: lightsBadge should stay removed`);
  }
});

for (const [name, htmlPath, jsPath, expectedLightsUrl] of [
  ['panel', PANEL_HTML_PATH, PANEL_JS_PATH, 'lights'],
  ['web', WEB_HTML_PATH, WEB_JS_PATH, '../panel/lights']
]) {
  test(`${name}: C/F button shows target unit and flips cleanly`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const unitBtn = app.elementsById.get('unitToggleBtn');
    const outdoorBadge = app.elementsById.get('outdoorBadge');
    assert.match(outdoorBadge.innerHTML, /\(17g\)/, 'OUT badge should display AH in g matching weather widget');
    assert.ok(!outdoorBadge.innerHTML.includes('mg/m'), 'OUT badge must not display mg/m³');
    assert.equal(unitBtn.textContent, '°C', 'When showing Fahrenheit, toggle button should display °C');

    unitBtn.dispatch('click');
    assert.equal(unitBtn.textContent, '°F', 'After clicking °C, toggle button should display °F');

    unitBtn.dispatch('click');
    assert.equal(unitBtn.textContent, '°C', 'After clicking °F, toggle button should switch back to °C');
  });

  test(`${name}: short tap on lamp opens Light Control with 4 lamps and top-left logo returns home`, async () => {
    const app = bootFrontend({ htmlPath, jsPath, litCount: 2 });
    await app.flushMicrotasks();

    const lightsBtn = app.elementsById.get('lightsBtn');
    const lightsView = app.elementsById.get('lightsView');
    const controlsView = app.elementsById.get('controlsView');
    const lightsGrid = app.elementsById.get('lightsGrid');
    const brandHomeBtn = app.elementsById.get('brandHomeBtn');

    assert.equal(lightsBtn.classList.contains('lamp-lit'), true, 'Lamp button should highlight when lights are on');

    lightsBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(lightsView.classList.contains('hidden'), false, 'Light Control panel should open');
    assert.equal(controlsView.classList.contains('hidden'), true, 'Controls view should hide');
    assert.ok(app.fetchCalls.some(c => c.url === expectedLightsUrl && c.method === 'GET'), `Should fetch ${expectedLightsUrl}`);
    assert.match(lightsGrid.innerHTML, /Under TV LED/);
    assert.match(lightsGrid.innerHTML, /Terrace Lights/);
    assert.match(lightsGrid.innerHTML, /Garland 1/);
    assert.match(lightsGrid.innerHTML, /Garland 2/);

    brandHomeBtn.dispatch('click');
    assert.equal(lightsView.classList.contains('hidden'), true, 'Top-left logo should close Light Control');
    assert.equal(controlsView.classList.contains('hidden'), false, 'Top-left logo should return to Controls');
  });

  test(`${name}: 500ms long press on lamp toggles All Off when lit and All On when off without opening panel`, async () => {
    const app = bootFrontend({ htmlPath, jsPath, litCount: 2 });
    await app.flushMicrotasks();

    const lightsBtn = app.elementsById.get('lightsBtn');
    const lightsView = app.elementsById.get('lightsView');

    // Long press while 2 lights are ON -> All OFF
    lightsBtn.dispatch('pointerdown', { button: 0 });
    assert.equal(lightsBtn.classList.contains('lamp-holding'), true);
    app.runTimersByDelay(500);
    lightsBtn.dispatch('pointerup');
    lightsBtn.dispatch('click'); // trailing click must be suppressed
    await app.flushMicrotasks();

    assert.equal(lightsView.classList.contains('hidden'), true, 'Long press must NOT open Lights panel');
    const offCall = app.fetchCalls.find(c => c.url.split('?')[0] === expectedLightsUrl && c.method === 'POST' && c.body?.action === 'all' && c.body?.state === 'OFF');
    assert.ok(offCall, 'Long press when lit must POST action=all state=OFF');
    assert.equal(offCall.body.trigger, 'long-press', 'Long press must tag trigger=long-press');
    assert.match(offCall.url, /requesterId=/, 'Lights POST must carry requesterId');

    // Long press while 0 lights are ON -> All ON
    lightsBtn.dispatch('pointerdown', { button: 0 });
    app.runTimersByDelay(500);
    lightsBtn.dispatch('pointerup');
    lightsBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(lightsView.classList.contains('hidden'), true, 'Second long press must NOT open Lights panel');
    const onCall = app.fetchCalls.find(c => c.url.split('?')[0] === expectedLightsUrl && c.method === 'POST' && c.body?.action === 'all' && c.body?.state === 'ON');
    assert.ok(onCall, 'Long press when all off must POST action=all state=ON');
  });

  test(`${name}: weather card expands to 16 days, stays pinned across chart switches, and dropdown has 1h-30d`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const outdoorBadge = app.elementsById.get('outdoorBadge');
    const chartsView = app.elementsById.get('chartsView');
    const weatherCard = app.elementsById.get('weatherCard');
    const weatherBody = app.elementsById.get('weatherBody');
    const chartRangeMenu = app.elementsById.get('chartRangeMenu');

    outdoorBadge.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(chartsView.classList.contains('out-split'), true);
    assert.equal(weatherCard.classList.contains('hidden'), false);
    assert.match(weatherBody.innerHTML, /16-day forecast/);
    assert.match(weatherBody.innerHTML, /wx-wind-arrow/);
    assert.match(weatherBody.innerHTML, /wx-day-ah/);

    // Weather page shows ONLY Out (Temp + AH + Precip) and Wind tabs (Temp, Humidity, CO2 hidden)
    for (const btn of app.chartModeBtns) {
      const m = btn.getAttribute('data-chart-mode');
      const expectedHidden = m !== 'out' && m !== 'out-wind';
      assert.equal(btn.classList.contains('hidden'), expectedHidden, `${name}: only Out and Wind tabs should be visible on weather page (got ${m})`);
    }
    assert.ok(app.fetchCalls.some(c => c.url.includes('weather/chart?') && c.url.includes('forecastDays=5')), 'Initial weather page should fetch 5-day outdoor chart');
    assert.match(app.elementsById.get('chartsGrid').innerHTML, /Precip \(mm\/h\)/, 'Main Out chart should include Precip (mm/h) legend');

    // Switch to Wind tab -> renders Wind-only legend (no Precip) without extra network fetch
    const chartCallsBeforeWind = app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length;
    const windBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'out-wind');
    windBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(chartsView.classList.contains('out-split'), true, 'Weather sidebar must remain open on Wind tab');
    assert.match(app.elementsById.get('chartsGrid').innerHTML, /Wind \(mph\)/);
    assert.doesNotMatch(app.elementsById.get('chartsGrid').innerHTML, /Precip \(mm\/h\)/, 'Wind tab should show wind only without Precip');
    assert.equal(
      app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length,
      chartCallsBeforeWind,
      'Switching between Out and Wind should reuse cached chart data'
    );

    // Verify all 9 range options (15m–30d) are in dropdown
    for (const r of ['15m', '1h', '3h', '6h', '12h', '24h', '2d', '7d', '30d']) {
      assert.match(chartRangeMenu.innerHTML, new RegExp(`data-chart-range="${r}"`), `Missing range ${r}`);
    }

    // Expand weather to 16 days -> hides hero/hourly, switches outdoor chart to 16d
    const toggleTarget = new FakeElement('button', '', 'wx-expand-btn', { 'data-wx-toggle': '1' });
    weatherCard.dispatch('click', { target: toggleTarget });
    await app.flushMicrotasks();
    assert.equal(weatherCard.classList.contains('expanded'), true);
    assert.ok(!weatherBody.innerHTML.includes('wx-hero'), 'Expanded view must hide hero');
    assert.ok(!weatherBody.innerHTML.includes('EXTENDED OUTLOOK'), 'Expanded view must not show EXTENDED OUTLOOK');
    assert.equal((weatherBody.innerHTML.match(/class="wx-day-row"/g) || []).length, 16, 'Expanded view must show all 16 days');
    assert.ok(app.fetchCalls.some(c => c.url.includes('weather/chart?') && c.url.includes('forecastDays=16')), 'Expanded 16-day view should fetch 16-day outdoor chart');
  });

  test(`${name}: weather location search autocompletes, loads remote city, and resets to Home`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    app.elementsById.get('outdoorBadge').dispatch('click');
    await app.flushMicrotasks();

    const searchInput = app.elementsById.get('weatherSearchInput');
    const searchMenu = app.elementsById.get('weatherSearchMenu');
    const locBar = app.elementsById.get('weatherLocBar');
    const locTime = app.elementsById.get('weatherLocTime');
    const homeBtn = app.elementsById.get('weatherHomeBtn');
    const weatherBody = app.elementsById.get('weatherBody');

    searchInput.value = 'Bolz';
    searchInput.dispatch('input');
    app.runTimersByDelay(250);
    await app.flushMicrotasks();

    assert.equal(searchMenu.classList.contains('hidden'), false, 'Autocomplete dropdown should open');
    assert.match(searchMenu.innerHTML, /Bolzano/);
    assert.match(searchMenu.innerHTML, /Trentino-South Tyrol, Italy/);

    const pickTarget = new FakeElement('button', '', 'wx-dd-item', { 'data-wx-pick': '0' });
    searchMenu.dispatch('click', { target: pickTarget });
    await app.flushMicrotasks();

    assert.equal(locBar.classList.contains('remote'), true, 'Location bar should highlight for remote city');
    assert.equal(homeBtn.classList.contains('hidden'), false, 'Home reset button should be visible');
    assert.equal(locTime.textContent, '3:25 PM', 'Remote city local time should render');
    assert.match(weatherBody.innerHTML, /Light Snow/);
    assert.ok(app.fetchCalls.some(c => c.url.includes('weather?lat=46.4983')), 'Should fetch remote coordinates');
    assert.ok(app.fetchCalls.some(c => c.url.includes('weather/chart?') && c.url.includes('lat=46.4983')), 'Should fetch remote historical+forecast outdoor chart');
    assert.ok(app.fetchCalls.some(c => c.url.includes('audit') && c.body?.action === 'weather.location'), 'Should audit city selection');

    const chartCallsBeforeHome = app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length;
    homeBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(locBar.classList.contains('remote'), false, 'Home reset should clear remote styling');
    assert.equal(homeBtn.classList.contains('hidden'), true, 'Home reset should hide Home button');
    const latestChartCall = app.fetchCalls.filter(c => c.url.includes('weather/chart?')).slice(chartCallsBeforeHome)[0];
    assert.ok(latestChartCall && !latestChartCall.url.includes('lat='), 'Home reset should re-fetch Home outdoor chart without lat/lon');
    assert.match(weatherBody.innerHTML, /Partly Cloudy/);
    assert.ok(app.fetchCalls.some(c => c.url.includes('audit') && c.body?.action === 'weather.home'), 'Should audit Home reset');
  });

  test(`${name}: shows unhighlighted Unlocked button when AC or DEH is indefinitely turned OFF, keeps amber Locked for timed lock`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.appliances.AC.state = 'OFF';
        s.appliances.AC.locked = true;
        s.appliances.AC.lockedUntilUtc = null;
        s.appliances.AC.lockedRemainingSeconds = null;
        s.appliances.DEH.state = 'OFF';
        s.appliances.DEH.locked = true;
        s.appliances.DEH.lockedUntilUtc = '2026-12-18T05:30:00';
        s.appliances.DEH.lockedRemainingSeconds = 1800;
        return s;
      }
    });
    await app.flushMicrotasks();

    assert.equal(app.elementsById.get('acOffBtn').classList.contains('is-off-locked'), true);
    assert.equal(app.elementsById.get('acLockBtn').classList.contains('hidden'), false, 'Lock button should remain visible');
    assert.equal(app.elementsById.get('acLockBtn').classList.contains('locked'), false, 'Indefinitely OFF AC should not highlight lock button');
    assert.equal(app.elementsById.get('acLockLabel').textContent, 'Unlocked', 'Indefinitely OFF AC should display Unlocked');
    assert.equal(app.elementsById.get('dehOffBtn').classList.contains('is-off-locked'), false);
    assert.equal(app.elementsById.get('dehLockBtn').classList.contains('hidden'), false, 'Timed-locked DEH should remain visible');
    assert.equal(app.elementsById.get('dehLockBtn').classList.contains('locked'), true, 'Timed-locked DEH should keep amber highlight');
    assert.match(app.elementsById.get('dehLockLabel').textContent, /^Locked /);
  });

  test(`${name}: fresh-air banner, DEH AH sub-labels, FAN header pill, and clickable weather days with daily mm / hourly %`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        // AC set 24.44C -> [19.552, 25.44]; DEH set 11.5 -> <= 13.8
        s.outdoor = { locationId: 'OUTDOOR', temp: 20.5, rh: 60, ah: 10.2 };
        s.appliances.FAN.state = 'ON';
        return s;
      }
    });
    await app.flushMicrotasks();

    // Fresh-air match -> banner visible + OUT pill glowing
    const freshBanner = app.elementsById.get('acFreshAirBanner');
    const outdoorBadge = app.elementsById.get('outdoorBadge');
    assert.equal(freshBanner.classList.contains('hidden'), false, 'Fresh-air banner should appear when temp & AH match');
    assert.equal(outdoorBadge.classList.contains('chip-ideal'), true, 'OUT badge should glow emerald on fresh-air match');

    // Design 2 DEH AH sub-labels
    assert.equal(app.elementsById.get('dehActualAh').textContent, 'AH 11.2g');
    assert.equal(app.elementsById.get('dehSetAh').textContent, '· 11.5g');

    // Layout 2 FAN header pill
    const fanBtn = app.elementsById.get('fanPowerBtn');
    assert.equal(fanBtn.textContent, 'FAN ON');
    assert.equal(fanBtn.classList.contains('pill-btn-fan'), true);
    assert.equal(fanBtn.classList.contains('is-on-fan'), true);

    // Click fresh-air banner -> opens Weather with daily mm & hourly %
    freshBanner.dispatch('click');
    await app.flushMicrotasks();
    const weatherCard = app.elementsById.get('weatherCard');
    const weatherBody = app.elementsById.get('weatherBody');
    assert.equal(weatherCard.classList.contains('hidden'), false);
    assert.match(weatherBody.innerHTML, /5\.4mm/, 'Daily list should show precipitation amount in mm');
    assert.match(weatherBody.innerHTML, /15%/, 'Hourly strip should keep rain probability %');
    assert.match(weatherBody.innerHTML, /wx-ah-dry">10g</, 'AH < 11 should use green wx-ah-dry');
    assert.match(weatherBody.innerHTML, /wx-ah-mid">11g</, 'AH 11..15 should use amber wx-ah-mid');
    assert.match(weatherBody.innerHTML, /wx-ah-muggy">16g</, 'AH > 15 should use red wx-ah-muggy');

    // Click Day 20 (idx 2) -> switches top hero to Day 20 detail + ← Today button
    const day2Target = new FakeElement('div', '', 'wx-day-row', { 'data-wx-day': '2' });
    weatherCard.dispatch('click', { target: day2Target });
    assert.match(weatherBody.innerHTML, /Weekday, Dec 20/);
    assert.match(weatherBody.innerHTML, /← Today/);
    assert.match(weatherBody.innerHTML, /Showers/);
    assert.match(weatherBody.innerHTML, /55%/, 'Selected day hourly strip should show %');

    // Click ← Today -> returns to live Today view
    const todayTarget = new FakeElement('button', '', 'wx-today-btn', { 'data-wx-today': '1' });
    weatherCard.dispatch('click', { target: todayTarget });
    assert.ok(!weatherBody.innerHTML.includes('← Today'), 'Clicking ← Today should return to live current weather');
    assert.match(weatherBody.innerHTML, /Feels /);

    // Out-of-range AH (> 12.0g) hides fresh-air banner
    const appHumid = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.outdoor = { locationId: 'OUTDOOR', temp: 22.0, rh: 85, ah: 16.5 };
        return s;
      }
    });
    await appHumid.flushMicrotasks();
    assert.equal(appHumid.elementsById.get('acFreshAirBanner').classList.contains('hidden'), true, 'High outdoor AH must hide fresh-air banner');
    assert.equal(appHumid.elementsById.get('outdoorBadge').classList.contains('chip-ideal'), false);
  });
}

test('panel: no 30-second auto-return timer on charts and no 10-second Celsius auto-revert timer', async () => {
  const app = bootFrontend({ htmlPath: PANEL_HTML_PATH, jsPath: PANEL_JS_PATH });
  await app.flushMicrotasks();

  app.elementsById.get('unitToggleBtn').dispatch('click');
  const has10sRevert = app.scheduledTimeouts.some(t => !t.cleared && t.ms === 10000);
  assert.equal(has10sRevert, false, 'Panel should not auto-revert from °C back to °F');
  assert.equal(app.elementsById.get('unitToggleBtn').textContent, '°F');

  app.elementsById.get('outdoorBadge').dispatch('click');
  await app.flushMicrotasks();

  const has30sTimer = app.scheduledTimeouts.some(t => !t.cleared && t.ms === 30000);
  assert.equal(has30sTimer, false, 'Kiosk should not auto-return after 30s; only screensaver returns home');
});

for (const [label, htmlPath, jsPath, search, expectedRequester, expectedAuditPath] of [
  ['kiosk wall-panel', PANEL_HTML_PATH, PANEL_JS_PATH, '', 'wall-panel', 'audit'],
  ['linux desktop embed', PANEL_HTML_PATH, PANEL_JS_PATH, '?embed=desktop&sender=Linux', 'linux-desktop', 'audit'],
  ['web browser', WEB_HTML_PATH, WEB_JS_PATH, '', 'web-desktop', '../panel/audit'],
  ['android webview embed', WEB_HTML_PATH, WEB_JS_PATH, '?embed=android', 'android-app', '../panel/audit']
]) {
  test(`audit (${label}): tags requesterId=${expectedRequester} and logs UI actions without logging initial poll`, async () => {
    const app = bootFrontend({ htmlPath, jsPath, search });
    await app.flushMicrotasks();

    const auditCalls = () => app.fetchCalls.filter(c => c.url.split('?')[0] === expectedAuditPath && c.method === 'POST');
    assert.equal(auditCalls().length, 0, 'Initial background state poll must not emit UI audit events');

    app.elementsById.get('unitToggleBtn').dispatch('click');
    app.elementsById.get('outdoorBadge').dispatch('click');
    await app.flushMicrotasks();
    const co2Btn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'co2');
    co2Btn.dispatch('click');
    app.elementsById.get('lightsBtn').dispatch('click');
    await app.flushMicrotasks();
    app.elementsById.get('brandHomeBtn').dispatch('click');

    const actions = auditCalls().map(c => c.body?.action);
    assert.deepEqual(actions, ['unit.toggle', 'charts.open', 'charts.mode', 'lights.open', 'nav.home']);
    for (const c of auditCalls()) {
      assert.equal(c.body.requesterId, expectedRequester);
      assert.ok(c.url.includes(`requesterId=${expectedRequester}`), `Expected requesterId=${expectedRequester} in ${c.url}`);
    }
  });
}

for (const [name, htmlPath, jsPath] of [
  ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
  ['web', WEB_HTML_PATH, WEB_JS_PATH]
]) {
  test(`${name}: hysteresis chevron respects measured backend trendDirection over ON/OFF state`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.appliances.AC.state = 'OFF';
        s.appliances.AC.trendDirection = 'DOWN';
        s.appliances.DEH.state = 'ON';
        s.appliances.DEH.trendDirection = 'UP';
        return s;
      }
    });
    await app.flushMicrotasks();

    const acInd = app.elementsById.get('acHystIndicator');
    const dehInd = app.elementsById.get('dehHystIndicator');
    assert.ok(acInd.className.includes('dir-down'), `${name}: AC OFF with trendDirection=DOWN should show dir-down`);
    assert.ok(dehInd.className.includes('dir-up'), `${name}: DEH ON with trendDirection=UP should show dir-up`);

    // FLAT trend renders stable vertical line (dir-flat) instead of chevron
    const flatApp = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.appliances.AC.trendDirection = 'FLAT';
        s.appliances.DEH.trendDirection = 'FLAT';
        return s;
      }
    });
    await flatApp.flushMicrotasks();
    assert.ok(flatApp.elementsById.get('acHystIndicator').className.includes('dir-flat'), `${name}: AC FLAT should render dir-flat`);
    assert.ok(flatApp.elementsById.get('dehHystIndicator').className.includes('dir-flat'), `${name}: DEH FLAT should render dir-flat`);
  });

  test(`${name}: Bolzano trip button opens Dec 25 – Jan 4 filtered weather, preserves 16-day chart, and toggles cleanly`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const tripBtn = app.elementsById.get('tripBtn');
    const chartsView = app.elementsById.get('chartsView');
    const controlsView = app.elementsById.get('controlsView');
    const weatherCard = app.elementsById.get('weatherCard');
    const weatherBody = app.elementsById.get('weatherBody');

    assert.ok(tripBtn, `${name}: #tripBtn must exist`);
    assert.equal(tripBtn.classList.contains('trip-active'), false);

    // Click #tripBtn -> opens Bolzano trip view
    tripBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(tripBtn.classList.contains('trip-active'), true, `${name}: #tripBtn should be active in trip mode`);
    assert.equal(chartsView.classList.contains('hidden'), false);
    assert.equal(controlsView.classList.contains('hidden'), true);
    assert.equal(weatherCard.classList.contains('expanded'), true);
    assert.equal(weatherCard.classList.contains('trip-mode'), true, `${name}: #weatherCard should have trip-mode class so search bar stays visible`);

    const wxFetch = app.fetchCalls.find(c => c.url.includes('weather?') && c.url.includes('lat=46.4983'));
    assert.ok(wxFetch, `${name}: should fetch Bolzano weather forecast`);
    const chartFetch = app.fetchCalls.find(c => c.url.includes('weather/chart?') && c.url.includes('forecastDays=16') && c.url.includes('lat=46.4983'));
    assert.ok(chartFetch, `${name}: should fetch 16-day Bolzano weather chart`);

    assert.match(weatherBody.innerHTML, /BOLZANO, IT · DEC 25 – JAN 4/);
    // Should exclude Dec 18..Dec 24 (origIdx 0..6) and include Dec 25..Jan 2 (origIdx 7..15)
    assert.doesNotMatch(weatherBody.innerHTML, /data-wx-day="0"/);
    assert.doesNotMatch(weatherBody.innerHTML, /data-wx-day="6"/);
    assert.match(weatherBody.innerHTML, /data-wx-day="7"/);
    assert.match(weatherBody.innerHTML, /data-wx-day="15"/);
    assert.match(weatherBody.innerHTML, /data-wx-trip-all="1"/);

    // Tapping a trip day (origIdx 7 = Dec 25) opens hourly detail with ← Trip days button
    const prevChartFetches = app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length;
    weatherCard.dispatch('click', {
      target: { closest: (sel) => sel === '[data-wx-day]' ? { getAttribute: () => '7' } : null }
    });
    await app.flushMicrotasks();
    assert.equal(weatherCard.classList.contains('expanded'), false);
    assert.match(weatherBody.innerHTML, /← Trip days/);
    assert.match(weatherBody.innerHTML, /data-wx-trip-back="1"/);
    assert.equal(
      app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length,
      prevChartFetches,
      `${name}: inspecting a trip day should keep the 16-day chart without refetching 5-day chart`
    );

    // Clicking ← Trip days returns to Dec 25 – Jan 4 list
    weatherCard.dispatch('click', {
      target: { closest: (sel) => sel === '[data-wx-trip-back]' ? {} : null }
    });
    await app.flushMicrotasks();
    assert.equal(weatherCard.classList.contains('expanded'), true);
    assert.match(weatherBody.innerHTML, /BOLZANO, IT · DEC 25 – JAN 4/);

    // Clicking #tripBtn again closes trip view back to controls
    tripBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(tripBtn.classList.contains('trip-active'), false);
    assert.equal(chartsView.classList.contains('hidden'), true);
    assert.equal(controlsView.classList.contains('hidden'), false);

    // Re-open trip view and invoke window.smarthouseResetHome() (called when desktop popover hides)
    tripBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(tripBtn.classList.contains('trip-active'), true);
    assert.equal(typeof app.windowObj.smarthouseResetHome, 'function');
    app.windowObj.smarthouseResetHome();
    assert.equal(tripBtn.classList.contains('trip-active'), false);
    assert.equal(chartsView.classList.contains('hidden'), true);
    assert.equal(controlsView.classList.contains('hidden'), false);
  });

  test(`${name}: searching another location on the trip page keeps Dec 25 – Jan 4 highlight, 16-day chart, and Bolzano reset`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const tripBtn = app.elementsById.get('tripBtn');
    const weatherCard = app.elementsById.get('weatherCard');
    const weatherBody = app.elementsById.get('weatherBody');
    const searchInput = app.elementsById.get('weatherSearchInput');
    const searchMenu = app.elementsById.get('weatherSearchMenu');
    const homeBtn = app.elementsById.get('weatherHomeBtn');

    // Open Trip view -> Bolzano, IT
    tripBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(weatherCard.classList.contains('trip-mode'), true);
    assert.match(searchInput.placeholder, /Bolzano, IT · Search…/);
    assert.doesNotMatch(weatherBody.innerHTML, /data-wx-trip-reset="1"/, `${name}: Bolzano reset button should not show when already on Bolzano`);

    // Search for Innsbruck while in Trip mode
    searchInput.value = 'Inns';
    searchInput.dispatch('input');
    app.runTimersByDelay(250);
    await app.flushMicrotasks();

    assert.equal(searchMenu.classList.contains('hidden'), false);
    assert.match(searchMenu.innerHTML, /Innsbruck/);

    const pickTarget = new FakeElement('button', '', 'wx-dd-item', { 'data-wx-pick': '0' });
    searchMenu.dispatch('click', { target: pickTarget });
    await app.flushMicrotasks();

    // Still in trip mode with Dec 25 – Jan 4 filtered days, 16-day chart, and updated banner
    assert.equal(tripBtn.classList.contains('trip-active'), true, `${name}: trip button stays active after searching another city`);
    assert.equal(weatherCard.classList.contains('trip-mode'), true, `${name}: trip-mode class stays active`);
    assert.equal(weatherCard.classList.contains('expanded'), true, `${name}: expanded trip days list stays active`);
    assert.match(searchInput.placeholder, /Innsbruck, AT · Search…/);
    assert.match(weatherBody.innerHTML, /INNSBRUCK, AT · DEC 25 – JAN 4/);
    assert.match(weatherBody.innerHTML, /data-wx-trip-reset="1"/, `${name}: Bolzano reset button should appear for other cities`);
    assert.doesNotMatch(weatherBody.innerHTML, /data-wx-day="0"/, `${name}: should keep Dec 25 – Jan 4 day filter`);
    assert.match(weatherBody.innerHTML, /data-wx-day="7"/);
    assert.match(weatherBody.innerHTML, /data-wx-day="15"/);
    assert.ok(
      app.fetchCalls.some(c => c.url.includes('weather?lat=47.2692')),
      `${name}: should fetch Innsbruck weather forecast`
    );
    assert.ok(
      app.fetchCalls.some(c => c.url.includes('weather/chart?') && c.url.includes('forecastDays=16') && c.url.includes('lat=47.2692')),
      `${name}: should fetch 16-day chart for Innsbruck to keep highlighted trip period`
    );

    // Click Bolzano reset button -> returns to Bolzano while staying in trip mode
    weatherCard.dispatch('click', {
      target: { closest: (sel) => sel === '[data-wx-trip-reset]' ? {} : null }
    });
    await app.flushMicrotasks();
    assert.equal(tripBtn.classList.contains('trip-active'), true);
    assert.match(weatherBody.innerHTML, /BOLZANO, IT · DEC 25 – JAN 4/);
    assert.doesNotMatch(weatherBody.innerHTML, /data-wx-trip-reset="1"/);

    // Click Home button in search bar -> exits trip mode back to home weather
    homeBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(tripBtn.classList.contains('trip-active'), false, `${name}: Home button exits trip mode`);
    assert.equal(weatherCard.classList.contains('trip-mode'), false);
    assert.equal(weatherCard.classList.contains('expanded'), false);
  });

  test(`${name}: indoor charts (temp/ah/co2) render native canvas with zero iframes, 5s silent polling, and clean stop`, async () => {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const chartsGrid = app.elementsById.get('chartsGrid');
    const indoorFetches = () => app.fetchCalls.filter(c => c.url.includes('indoor/chart?'));
    const active5sIntervals = () => app.scheduledIntervals.filter(t => !t.cleared && t.ms === 5000);

    // Open charts -> Temp chart opens natively on canvas (no iframe)
    app.elementsById.get('acCard').dispatch('click');
    await app.flushMicrotasks();

    assert.match(chartsGrid.innerHTML, /<canvas class="out-chart-canvas indoor-chart-canvas"/, `${name}: temp should render canvas`);
    assert.doesNotMatch(chartsGrid.innerHTML, /<iframe/i, `${name}: indoor temp must not render Grafana iframe`);
    assert.match(chartsGrid.innerHTML, /Indoor Temperature \(°F\)/);
    assert.match(chartsGrid.innerHTML, /border-top-color:#56A64B">.*Average/);
    assert.match(chartsGrid.innerHTML, /border-top-color:#F2495C">.*Living Room/);
    assert.match(chartsGrid.innerHTML, /border-top-color:#3274D9">.*Bedroom/);
    assert.match(chartsGrid.innerHTML, /border-top-color:#8E8E8E">.*Target/);
    assert.equal(indoorFetches().length, 1);
    assert.ok(indoorFetches()[0].url.includes('metric=temp'), `${name}: should fetch metric=temp`);
    assert.equal(active5sIntervals().length, 1, `${name}: should start 5s indoor poll interval`);

    // 5-second poll silently fetches again without creating any iframe
    app.runIntervalsByDelay(5000);
    await app.flushMicrotasks();
    assert.equal(indoorFetches().length, 2, `${name}: 5s poll should refetch indoor/chart`);
    assert.doesNotMatch(chartsGrid.innerHTML, /<iframe/i);

    // Manual refresh button fetches cleanly without iframe
    app.elementsById.get('chartsRefreshBtn').dispatch('click');
    await app.flushMicrotasks();
    assert.equal(indoorFetches().length, 3, `${name}: refresh button should refetch indoor/chart`);
    assert.doesNotMatch(chartsGrid.innerHTML, /<iframe/i);

    // Toggling °F / °C flips unit cleanly without extra network fetch or iframe
    const fetchesBeforeUnit = indoorFetches().length;
    app.elementsById.get('unitToggleBtn').dispatch('click');
    assert.equal(indoorFetches().length, fetchesBeforeUnit, `${name}: unit toggle redraws in place without refetching`);
    app.elementsById.get('unitToggleBtn').dispatch('click');

    // Switch to Humidity (ah) and CO2 (co2)
    const ahBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'ah');
    ahBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.match(chartsGrid.innerHTML, /Indoor Absolute Humidity \(g\/m³\)/);
    assert.doesNotMatch(chartsGrid.innerHTML, /<iframe/i);
    assert.ok(indoorFetches().at(-1).url.includes('metric=ah'));

    const co2Btn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'co2');
    co2Btn.dispatch('click');
    await app.flushMicrotasks();
    assert.match(chartsGrid.innerHTML, /Indoor CO₂ \(ppm\)/);
    assert.doesNotMatch(chartsGrid.innerHTML, /<iframe/i);
    assert.ok(indoorFetches().at(-1).url.includes('metric=co2'));

    // Switching range refetches with new range
    const rangeMenu = app.elementsById.get('chartRangeMenu');
    rangeMenu.dispatch('click', {
      target: { closest: (sel) => sel === '[data-chart-range]' ? { getAttribute: () => '24h' } : null }
    });
    await app.flushMicrotasks();
    assert.ok(indoorFetches().at(-1).url.includes('range=24h'), `${name}: range switch should query range=24h`);

    // Switching to Out chart stops the 5s indoor poll interval
    const outBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'out');
    outBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(active5sIntervals().length, 0, `${name}: switching to Out chart must stop 5s indoor poll`);

    // Returning to Temp restarts 5s poll, and closing charts stops it again
    const tempBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'temp');
    tempBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(active5sIntervals().length, 1);

    app.elementsById.get('brandHomeBtn').dispatch('click');
    await app.flushMicrotasks();
    assert.equal(active5sIntervals().length, 0, `${name}: leaving charts must stop 5s indoor poll`);
  });
}

test('web desktop (>=900px): stacks Out and Wind charts, shows 7-day forecast + metric tiles, and caps vertical stretching', async () => {
  const app = bootFrontend({
    htmlPath: WEB_HTML_PATH,
    jsPath: WEB_JS_PATH,
    innerWidth: 1440,
    innerHeight: 1100
  });
  await app.flushMicrotasks();

  const outdoorBadge = app.elementsById.get('outdoorBadge');
  const chartsGrid = app.elementsById.get('chartsGrid');
  const weatherBody = app.elementsById.get('weatherBody');

  outdoorBadge.dispatch('click');
  await app.flushMicrotasks();

  // Stacked Out + Wind cards rendered from a single weather/chart fetch
  assert.equal(chartsGrid.classList.contains('out-stacked'), true);
  assert.match(chartsGrid.innerHTML, /data-out-card="out"/);
  assert.match(chartsGrid.innerHTML, /data-out-card="wind"/);
  assert.match(chartsGrid.innerHTML, /Precip \(mm\/h\)/);
  assert.match(chartsGrid.innerHTML, /Wind \(mph\)/);
  assert.equal(
    app.fetchCalls.filter(c => c.url.includes('weather/chart?')).length,
    1,
    'Stacked desktop weather should fetch outdoor chart data once for both cards'
  );

  // Wind tab button is hidden when Wind is stacked below Out on desktop
  const windBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'out-wind');
  const outBtn = app.chartModeBtns.find(b => b.getAttribute('data-chart-mode') === 'out');
  assert.equal(outBtn.classList.contains('hidden'), false);
  assert.equal(windBtn.classList.contains('hidden'), true);

  // Left weather card shows 4-up metric tiles, framed hourly strip, column headers, and 7 daily rows
  assert.match(weatherBody.innerHTML, /wx-metrics-grid/);
  assert.match(weatherBody.innerHTML, /wx-hourly-framed/);
  assert.match(weatherBody.innerHTML, /wx-col-hdr/);
  assert.equal((weatherBody.innerHTML.match(/class="wx-day-row/g) || []).length, 7);

  // CSS rules prevent tall-monitor vertical void stretching
  const css = readText(path.join(STATIC_ROOT, 'web/style.css'));
  assert.match(css, /\.charts-view\.out-split\s*\{[^}]*align-items:\s*start/s);
  assert.match(css, /\.wx-body\s*\{[^}]*justify-content:\s*flex-start/s);
  assert.match(css, /\.charts-grid\.out-stacked\s+\.out-chart-card\[data-out-card="out"\]/);
  assert.match(css, /\.charts-grid\.out-stacked\s+\.out-chart-card\[data-out-card="wind"\]/);
});

test('web desktop home (>=900px): renders 3 stacked indoor charts (temp, ah, co2) with 15m-30d ranges and 5s polling', async () => {
  const app = bootFrontend({
    htmlPath: WEB_HTML_PATH,
    jsPath: WEB_JS_PATH,
    innerWidth: 1440,
    innerHeight: 1100
  });
  await app.flushMicrotasks();

  const homeSection = app.elementsById.get('homeChartsSection');
  const homeStack = app.elementsById.get('homeChartsStack');
  const homeRangeGroup = app.elementsById.get('homeChartRangeGroup');
  const indoorFetches = () => app.fetchCalls.filter(c => c.url.includes('indoor/chart?'));

  assert.equal(homeSection.classList.contains('hidden'), false);
  assert.match(homeStack.innerHTML, /data-home-metric="temp"/);
  assert.match(homeStack.innerHTML, /data-home-metric="ah"/);
  assert.match(homeStack.innerHTML, /data-home-metric="co2"/);
  for (const r of ['15m', '1h', '3h', '6h', '12h', '24h', '2d', '7d', '30d']) {
    assert.match(homeRangeGroup.innerHTML, new RegExp(`data-home-range="${r}"`), `Missing home range ${r}`);
  }
  assert.equal(indoorFetches().length, 3, 'Initial desktop home should fetch temp, ah, and co2');

  // Switch range to 15m -> refetches all 3 metrics with range=15m
  homeRangeGroup.dispatch('click', {
    target: { closest: (sel) => sel === '[data-home-range]' ? { getAttribute: () => '15m' } : null }
  });
  await app.flushMicrotasks();
  assert.equal(indoorFetches().length, 6);
  assert.ok(indoorFetches().slice(-3).every(c => c.url.includes('range=15m')));

  // Switch range to 30d -> refetches all 3 metrics with range=30d
  homeRangeGroup.dispatch('click', {
    target: { closest: (sel) => sel === '[data-home-range]' ? { getAttribute: () => '30d' } : null }
  });
  await app.flushMicrotasks();
  assert.equal(indoorFetches().length, 9);
  assert.ok(indoorFetches().slice(-3).every(c => c.url.includes('range=30d')));

  // Opening weather overlay hides home charts and stops its 5s poll
  app.elementsById.get('outdoorBadge').dispatch('click');
  await app.flushMicrotasks();
  assert.equal(homeSection.classList.contains('hidden'), true);

  // Returning home restores home charts
  app.elementsById.get('brandHomeBtn').dispatch('click');
  await app.flushMicrotasks();
  assert.equal(homeSection.classList.contains('hidden'), false);

  // Mobile viewport keeps home charts hidden and does not fetch indoor charts on load
  const mobileApp = bootFrontend({
    htmlPath: WEB_HTML_PATH,
    jsPath: WEB_JS_PATH,
    innerWidth: 412,
    innerHeight: 915
  });
  await mobileApp.flushMicrotasks();
  assert.equal(mobileApp.elementsById.get('homeChartsSection').classList.contains('hidden'), true);
  assert.equal(mobileApp.fetchCalls.filter(c => c.url.includes('indoor/chart?')).length, 0);
});

test('SH-005 web portrait mobile: full-width OUT bar below topbar and full-width weather card', () => {
  const css = readText(path.join(STATIC_ROOT, 'web/style.css'));
  assert.match(css, /@media\s*\(max-width:\s*600px\)\s*and\s*\(orientation:\s*portrait\)/);
  assert.match(css, /body\.embed-android\s+\.topbar-right\s*\{[^}]*flex-wrap:\s*wrap/s);
  assert.match(css, /#outdoorBadge,\s*body\.embed-android\s+#outdoorBadge\s*\{[^}]*flex:\s*1\s+0\s+100%[^}]*width:\s*100%/s);
  assert.match(css, /#outdoorBadge::after,\s*body\.embed-android\s+#outdoorBadge::after\s*\{[^}]*content:\s*'Forecast ›'/s);
  assert.match(css, /\.charts-view\.out-split\s+\.weather-card\s*\{[^}]*align-self:\s*stretch[^}]*width:\s*100%/s);
  assert.match(css, /grid-template-columns:\s*48px\s+18px\s+34px\s+25px\s+1fr\s+25px\s+28px\s+32px/);
});

test('SH-004 panel non-main views: glowing AC / DEH perimeter status frame toggles cleanly across views and states', async () => {
  const css = readText(path.join(STATIC_ROOT, 'panel/style.css'));
  assert.match(css, /\.panel-root\s*\{[^}]*position:\s*relative/s);
  assert.match(css, /#panelRoot::before,\s*#panelRoot::after\s*\{[^}]*pointer-events:\s*none[^}]*z-index:\s*42/s);
  assert.match(css, /#panelRoot::before\s*\{[^}]*border:\s*1px\s+solid\s+rgba\(56,\s*189,\s*248,\s*0\.45\)[^}]*box-shadow:\s*inset\s+0\s+0\s+60px\s+var\(--blue-glow\)/s);
  assert.match(css, /#panelRoot::after\s*\{[^}]*border:\s*1px\s+solid\s+rgba\(34,\s*197,\s*94,\s*0\.45\)[^}]*box-shadow:\s*inset\s+0\s+0\s+60px\s+var\(--green-glow\)/s);
  assert.match(css, /#panelRoot\.climate-frame-both::before\s*\{[^}]*mask-image:\s*linear-gradient\(90deg,\s*#000\s+0%,\s*#000\s+32%,\s*transparent\s+68%/s);
  assert.match(css, /#panelRoot\.climate-frame-both::after\s*\{[^}]*mask-image:\s*linear-gradient\(90deg,\s*transparent\s+0%,\s*transparent\s+32%,\s*#000\s+68%/s);

  // 1. Both AC and DEH ON -> hidden on main view, climate-frame-both on charts, trip, and lights
  const bothApp = bootFrontend({
    htmlPath: PANEL_HTML_PATH,
    jsPath: PANEL_JS_PATH,
    stateOverride: (s) => {
      s.appliances.AC.state = 'ON';
      s.appliances.DEH.state = 'ON';
      return s;
    }
  });
  await bothApp.flushMicrotasks();
  const root = bothApp.elementsById.get('panelRoot');
  assert.equal(root.classList.contains('climate-frame-ac'), false, 'Frame must be hidden on main view');
  assert.equal(root.classList.contains('climate-frame-deh'), false);
  assert.equal(root.classList.contains('climate-frame-both'), false);

  bothApp.elementsById.get('outdoorBadge').dispatch('click');
  await bothApp.flushMicrotasks();
  assert.equal(root.classList.contains('climate-frame-both'), true, 'Charts view with AC+DEH ON should show dual frame');

  bothApp.elementsById.get('lightsBtn').dispatch('click');
  await bothApp.flushMicrotasks();
  assert.equal(root.classList.contains('climate-frame-both'), true, 'Lights view with AC+DEH ON should show dual frame');

  bothApp.elementsById.get('tripBtn').dispatch('click');
  await bothApp.flushMicrotasks();
  assert.equal(root.classList.contains('climate-frame-both'), true, 'Trip weather view with AC+DEH ON should show dual frame');

  bothApp.elementsById.get('brandHomeBtn').dispatch('click');
  await bothApp.flushMicrotasks();
  assert.equal(root.classList.contains('climate-frame-both'), false, 'Returning home must clear perimeter frame');

  // 2. AC-only ON -> climate-frame-ac on non-main view
  const acOnlyApp = bootFrontend({
    htmlPath: PANEL_HTML_PATH,
    jsPath: PANEL_JS_PATH,
    stateOverride: (s) => {
      s.appliances.AC.state = 'ON';
      s.appliances.DEH.state = 'OFF';
      return s;
    }
  });
  await acOnlyApp.flushMicrotasks();
  acOnlyApp.elementsById.get('lightsBtn').dispatch('click');
  await acOnlyApp.flushMicrotasks();
  const acRoot = acOnlyApp.elementsById.get('panelRoot');
  assert.equal(acRoot.classList.contains('climate-frame-ac'), true);
  assert.equal(acRoot.classList.contains('climate-frame-deh'), false);
  assert.equal(acRoot.classList.contains('climate-frame-both'), false);

  // 3. DEH-only ON -> climate-frame-deh on non-main view
  const dehOnlyApp = bootFrontend({
    htmlPath: PANEL_HTML_PATH,
    jsPath: PANEL_JS_PATH,
    stateOverride: (s) => {
      s.appliances.AC.state = 'OFF';
      s.appliances.DEH.state = 'ON';
      return s;
    }
  });
  await dehOnlyApp.flushMicrotasks();
  dehOnlyApp.elementsById.get('outdoorBadge').dispatch('click');
  await dehOnlyApp.flushMicrotasks();
  const dehRoot = dehOnlyApp.elementsById.get('panelRoot');
  assert.equal(dehRoot.classList.contains('climate-frame-ac'), false);
  assert.equal(dehRoot.classList.contains('climate-frame-deh'), true);
  assert.equal(dehRoot.classList.contains('climate-frame-both'), false);
});

test('SH-002 panel screensaver: renders AC hysteresis chevron bar synced with main AC card and unit toggle', async () => {
  const app = bootFrontend({
    htmlPath: PANEL_HTML_PATH,
    jsPath: PANEL_JS_PATH,
    stateOverride: (s) => {
      s.appliances.AC.state = 'ON';
      s.appliances.AC.setting = 24.0;
      s.appliances.AC.hysteresisOff = 0.5;
      s.appliances.AC.hysteresisOn = 0.5;
      s.appliances.AC.actual = 23.8;
      s.appliances.AC.trendDirection = 'DOWN';
      return s;
    }
  });
  await app.flushMicrotasks();

  const ssHystBar = app.elementsById.get('ssHystBar');
  const ssInd = app.elementsById.get('ssHystIndicator');
  const acInd = app.elementsById.get('acHystIndicator');
  assert.ok(ssHystBar, '#ssHystBar must exist in panel screensaver');
  assert.equal(app.elementsById.get('ssOffAtLabel').textContent, app.elementsById.get('acOffAtLabel').textContent);
  assert.equal(app.elementsById.get('ssOnAtLabel').textContent, app.elementsById.get('acOnAtLabel').textContent);
  assert.equal(ssInd.className, acInd.className);
  assert.ok(ssInd.className.includes('dir-down'), 'Screensaver chevron should reflect DOWN trend');

  // Switching to °C updates screensaver temperature and hysteresis labels identically
  app.elementsById.get('unitToggleBtn').dispatch('click');
  assert.equal(app.elementsById.get('ssTemp').textContent, '23.8');
  assert.equal(app.elementsById.get('ssOffAtLabel').textContent, '23.5°');
  assert.equal(app.elementsById.get('ssOnAtLabel').textContent, '24.5°');
});

test('SH-004 web & android embed: card-matched perimeter glow frame toggles cleanly on non-main views', async () => {
  const css = readText(path.join(STATIC_ROOT, 'web/style.css'));
  assert.match(css, /body::before,\s*body::after\s*\{[^}]*position:\s*fixed[^}]*pointer-events:\s*none[^}]*z-index:\s*42/s);
  assert.match(css, /body::before\s*\{[^}]*border:\s*1px\s+solid\s+rgba\(56,\s*189,\s*248,\s*0\.45\)[^}]*box-shadow:\s*inset\s+0\s+0\s+60px\s+var\(--blue-glow\)/s);
  assert.match(css, /body::after\s*\{[^}]*border:\s*1px\s+solid\s+rgba\(34,\s*197,\s*94,\s*0\.45\)[^}]*box-shadow:\s*inset\s+0\s+0\s+60px\s+var\(--green-glow\)/s);

  const app = bootFrontend({
    htmlPath: WEB_HTML_PATH,
    jsPath: WEB_JS_PATH,
    search: '?embed=android',
    stateOverride: (s) => {
      s.appliances.AC.state = 'ON';
      s.appliances.DEH.state = 'ON';
      return s;
    }
  });
  await app.flushMicrotasks();
  const body = app.documentObj.body;
  assert.equal(body.classList.contains('climate-frame-both'), false, 'Frame must stay hidden on main view');

  app.elementsById.get('outdoorBadge').dispatch('click');
  await app.flushMicrotasks();
  assert.equal(body.classList.contains('climate-frame-both'), true, 'Charts/weather view should show dual frame');

  app.elementsById.get('lightsBtn').dispatch('click');
  await app.flushMicrotasks();
  assert.equal(body.classList.contains('climate-frame-both'), true, 'Lights view should show dual frame');

  app.elementsById.get('brandHomeBtn').dispatch('click');
  await app.flushMicrotasks();
  assert.equal(body.classList.contains('climate-frame-both'), false, 'Returning home must clear frame');
});

test('Denys gadget playtime: topbar PC icon reflects status colors/dot and opens Gadget Time view with countdown shutdown across panel and web', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const gadgetsBtn = app.elementsById.get('gadgetsBtn');
    const gadgetsDot = app.elementsById.get('gadgetsDot');
    const gadgetsView = app.elementsById.get('gadgetsView');
    const controlsView = app.elementsById.get('controlsView');

    assert.ok(gadgetsBtn, `${label}: #gadgetsBtn must exist`);
    assert.equal(gadgetsBtn.classList.contains('pc-gaming-warn'), true, `${label}: ACTIVE + WARN should tint icon amber`);
    assert.equal(gadgetsDot.classList.contains('dot-warn'), true, `${label}: live corner dot should be amber`);
    assert.equal(gadgetsDot.classList.contains('dot-pulse'), true, `${label}: active session dot must pulse`);
    assert.match(gadgetsBtn.title, /1h 51m today/, `${label}: tooltip shows formatted playtime`);

    // Clicking computer icon opens Gadget Time view
    gadgetsBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(gadgetsView.classList.contains('hidden'), false, `${label}: #gadgetsView becomes visible`);
    assert.equal(controlsView.classList.contains('hidden'), true, `${label}: #controlsView hides`);
    assert.equal(gadgetsBtn.classList.contains('pc-view-open'), true, `${label}: icon shows active open state`);
    assert.match(app.elementsById.get('gadgetsBody').innerHTML, /1h 51m/, `${label}: renders today's hero duration`);
    assert.match(app.elementsById.get('gadgetsBody').innerHTML, /15h 25m/, `${label}: renders 7-day rolling total`);

    // Opening Turn Off PC modal and triggering 15m warning countdown
    const powerOffBtn = app.elementsById.get('gadgetsPowerOffBtn');
    const shutdownModal = app.elementsById.get('gadgetShutdownModal');
    powerOffBtn.dispatch('click');
    assert.equal(shutdownModal.classList.contains('hidden'), false, `${label}: shutdown modal opens`);

    const btn15m = new FakeElement('button', '', 'modal-btn', { 'data-pc-shutdown': '15m' });
    shutdownModal.dispatch('click', { target: btn15m });
    await app.flushMicrotasks();
    assert.equal(shutdownModal.classList.contains('hidden'), true, `${label}: modal closes after selection`);
    const shutdownPost = app.fetchCalls.find(c => c.method === 'POST' && c.url.includes('gadgets/i9-12900k/shutdown'));
    assert.ok(shutdownPost, `${label}: POSTs to gadgets/i9-12900k/shutdown`);
    assert.deepEqual(shutdownPost.body, { mode: '15m' });

    // Clicking computer icon again returns Home
    gadgetsBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(gadgetsView.classList.contains('hidden'), true, `${label}: #gadgetsView closes`);
    assert.equal(controlsView.classList.contains('hidden'), false, `${label}: #controlsView restores`);
  }

  // Offline PC state hides live dot and disables Turn Off PC button
  const offApp = bootFrontend({
    htmlPath: PANEL_HTML_PATH,
    jsPath: PANEL_JS_PATH,
    stateOverride: (s) => {
      s.gadgets.status = 'OFFLINE';
      s.gadgets.budgetTier = 'OK';
      s.gadgets.anyOnline = false;
      s.gadgets.todayActiveSeconds = 0;
      return s;
    }
  });
  await offApp.flushMicrotasks();
  assert.equal(offApp.elementsById.get('gadgetsDot').classList.contains('hidden'), true);
  offApp.elementsById.get('gadgetsBtn').dispatch('click');
  await offApp.flushMicrotasks();
  assert.equal(offApp.elementsById.get('gadgetsPowerOffBtn').disabled, true);
});

test('AC control mode switcher: toggles TEMP vs AH, updates widget labels, greys out AC steppers, and pauses DEH across panel and web', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.serverTimeLocal = '2026-12-19T14:00:00';
        return s;
      }
    });
    await app.flushMicrotasks();

    const acCard = app.elementsById.get('acCard');
    const acModeTempBtn = app.elementsById.get('acModeTempBtn');
    const acModeAhBtn = app.elementsById.get('acModeAhBtn');
    const acModeLabel = app.elementsById.get('acModeLabel');
    const acDownBtn = app.elementsById.get('acDownBtn');
    const acUpBtn = app.elementsById.get('acUpBtn');
    const dehControlBadge = app.elementsById.get('dehControlBadge');
    const dehStatusPill = app.elementsById.get('dehStatusPill');

    // Default TEMP mode
    assert.equal(acCard.classList.contains('ac-mode-ah'), false, `${label}: default is TEMP mode`);
    assert.equal(acModeTempBtn.classList.contains('active'), true, `${label}: TEMP button active`);
    assert.equal(acModeAhBtn.classList.contains('active'), false, `${label}: AH button inactive`);
    assert.equal(acModeLabel.textContent, 'TEMP → AC', `${label}: label indicates temp controls AC`);
    assert.equal(acDownBtn.disabled, false, `${label}: AC minus enabled in TEMP mode`);
    assert.equal(acUpBtn.disabled, false, `${label}: AC plus enabled in TEMP mode`);
    assert.equal(dehControlBadge.classList.contains('hidden'), true, `${label}: DEH AC badge hidden in TEMP mode`);

    // Switch to AH mode
    acModeAhBtn.dispatch('click');
    await app.flushMicrotasks();

    const modePost = app.fetchCalls.find(c => c.method === 'POST' && c.url.includes('ac/control-mode'));
    assert.ok(modePost, `${label}: POSTs to ac/control-mode`);
    assert.deepEqual(modePost.body, { mode: 'AH' });

    assert.equal(acCard.classList.contains('ac-mode-ah'), true, `${label}: AC card enters AH mode`);
    assert.equal(acModeTempBtn.classList.contains('active'), false, `${label}: TEMP button inactive`);
    assert.equal(acModeAhBtn.classList.contains('active'), true, `${label}: AH button active`);
    assert.equal(acModeLabel.textContent, 'AH → AC', `${label}: label indicates AH controls AC`);
    assert.equal(acDownBtn.disabled, true, `${label}: AC minus greyed out/disabled in AH mode`);
    assert.equal(acUpBtn.disabled, true, `${label}: AC plus greyed out/disabled in AH mode`);
    assert.equal(dehControlBadge.classList.contains('hidden'), false, `${label}: DEH card shows AH → AC badge`);
    assert.equal(dehStatusPill.textContent, 'DEH PAUSED', `${label}: DEH status shows paused`);

    if (label === 'panel') {
      const ssModeTag = app.elementsById.get('ssModeTag');
      assert.equal(ssModeTag.classList.contains('hidden'), false, 'panel: screensaver shows AH tag in AH mode');
    }

    // Switch back to TEMP mode
    acModeTempBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(acCard.classList.contains('ac-mode-ah'), false, `${label}: returns to TEMP mode`);
    assert.equal(acDownBtn.disabled, false, `${label}: AC steppers re-enabled in TEMP mode`);
    assert.equal(dehControlBadge.classList.contains('hidden'), true, `${label}: DEH badge hidden again`);
  }
});

test('Settings view opens via gear button, renders AC/DEH hysteresis & cycle timers, and saves changes via PATCH', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.appliances.AC.setting = 25.0;
        s.appliances.AC.hysteresisOn = 0.5;
        s.appliances.AC.hysteresisOff = 0.5;
        s.appliances.AC.minimumOnCycleMinutes = null;
        s.appliances.AC.minimumOffCycleMinutes = null;
        s.appliances.DEH.setting = 9.9;
        s.appliances.DEH.hysteresisOn = 0.5;
        s.appliances.DEH.hysteresisOff = 0.5;
        s.appliances.DEH.minimumOnCycleMinutes = 30;
        s.appliances.DEH.minimumOffCycleMinutes = 10;
        return s;
      }
    });
    await app.flushMicrotasks();

    const settingsBtn = app.elementsById.get('settingsBtn');
    const settingsView = app.elementsById.get('settingsView');
    const settingsBackBtn = app.elementsById.get('settingsBackBtn');
    const controlsView = app.elementsById.get('controlsView');

    assert.ok(settingsBtn, `${label}: settings gear button exists`);
    assert.ok(settingsView, `${label}: settings view exists`);
    assert.equal(settingsView.classList.contains('hidden'), true, `${label}: settings hidden initially`);

    // Open Settings
    settingsBtn.dispatch('click');
    await app.flushMicrotasks();

    assert.equal(settingsView.classList.contains('hidden'), false, `${label}: settings visible after click`);
    assert.equal(controlsView.classList.contains('hidden'), true, `${label}: controls hidden while settings open`);
    assert.equal(settingsBtn.classList.contains('settings-active'), true, `${label}: gear button active`);

    // Default °F display for AC and g/m³ for DEH
    assert.equal(app.elementsById.get('setAcHystOnVal').textContent, '+0.9°F', `${label}: AC hyst up in °F`);
    assert.equal(app.elementsById.get('setAcHystOffVal').textContent, '−0.9°F', `${label}: AC hyst down in °F`);
    assert.equal(app.elementsById.get('setAcMinOnVal').textContent, 'Off', `${label}: AC min ON Off`);
    assert.equal(app.elementsById.get('setAcMinOffVal').textContent, 'Off', `${label}: AC min OFF Off`);
    assert.equal(app.elementsById.get('setDehHystOnVal').textContent, '+0.5', `${label}: DEH hyst up`);
    assert.equal(app.elementsById.get('setDehHystOffVal').textContent, '−0.5', `${label}: DEH hyst down`);
    assert.equal(app.elementsById.get('setDehMinOnVal').textContent, '30m', `${label}: DEH min ON 30m`);
    assert.equal(app.elementsById.get('setDehMinOffVal').textContent, '10m', `${label}: DEH min OFF 10m`);

    // Toggle to °C and confirm live unit update
    app.elementsById.get('unitToggleBtn').dispatch('click');
    await app.flushMicrotasks();
    assert.equal(app.elementsById.get('setAcHystOnVal').textContent, '+0.5°C', `${label}: AC hyst up in °C`);
    assert.equal(app.elementsById.get('setAcHystOnSub').textContent, 'Turns ON at 25.5°C', `${label}: AC ON threshold in °C`);

    // Click AC minimum ON +1 and DEH hysteresisOn +0.1
    const acMinOnInc = {
      closest: (sel) => (sel.includes('data-setting-app') ? {
        getAttribute: (name) => ({
          'data-setting-app': 'AC',
          'data-setting-field': 'minimumOnCycleMinutes',
          'data-setting-dir': '1'
        }[name] || null)
      } : null)
    };
    settingsView.dispatch('click', { target: acMinOnInc });
    assert.equal(app.elementsById.get('setAcMinOnVal').textContent, '1m', `${label}: AC min ON increments immediately`);

    const dehHystInc = {
      closest: (sel) => (sel.includes('data-setting-app') ? {
        getAttribute: (name) => ({
          'data-setting-app': 'DEH',
          'data-setting-field': 'hysteresisOn',
          'data-setting-dir': '1'
        }[name] || null)
      } : null)
    };
    settingsView.dispatch('click', { target: dehHystInc });
    assert.equal(app.elementsById.get('setDehHystOnVal').textContent, '+0.6', `${label}: DEH hyst up increments immediately`);

    // Fire debounced timers (400ms)
    for (const t of app.scheduledTimeouts) {
      if (!t.cleared && t.ms === 400) {
        t.fn();
      }
    }
    await app.flushMicrotasks();

    const acPatch = app.fetchCalls.find(c => c.method === 'PATCH' && c.url.includes('/appliances/AC'));
    assert.ok(acPatch, `${label}: debounced PATCH sent for AC`);
    assert.deepEqual(acPatch.body, { minimumOnCycleMinutes: 1 }, `${label}: AC PATCH payload`);

    const dehPatch = app.fetchCalls.find(c => c.method === 'PATCH' && c.url.includes('/appliances/DEH'));
    assert.ok(dehPatch, `${label}: debounced PATCH sent for DEH`);
    assert.deepEqual(dehPatch.body, { hysteresisOn: 0.6 }, `${label}: DEH PATCH payload`);

    // Close via Back button
    settingsBackBtn.dispatch('click');
    await app.flushMicrotasks();
    assert.equal(settingsView.classList.contains('hidden'), true, `${label}: settings hidden after Back`);
    assert.equal(controlsView.classList.contains('hidden'), false, `${label}: controls restored after Back`);
    assert.equal(settingsBtn.classList.contains('settings-active'), false, `${label}: gear button inactive`);
  }
});

test('DEH SET %, OFF %, and ON % all use live indoor temp so asymmetric hysteresis displays proportionally', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.appliances.AC.setting = 25.0;
        s.appliances.AC.actual = 23.8;
        s.appliances.DEH.setting = 9.9;
        s.appliances.DEH.actual = 8.9;
        s.appliances.DEH.actualRh = 41.0;
        s.appliances.DEH.hysteresisOn = 0.5;
        s.appliances.DEH.hysteresisOff = 1.0;
        return s;
      }
    });
    await app.flushMicrotasks();

    const setPct = parseInt(app.elementsById.get('dehSetValue').textContent, 10);
    const offPct = parseInt(app.elementsById.get('dehOffAtLabel').textContent, 10);
    const onPct = parseInt(app.elementsById.get('dehOnAtLabel').textContent, 10);

    assert.equal(offPct, 41, `${label}: OFF threshold at live temp`);
    assert.equal(setPct, 46, `${label}: SET threshold uses live temp (not AC setting)`);
    assert.equal(onPct, 48, `${label}: ON threshold at live temp`);
    assert.ok(setPct - offPct > onPct - setPct, `${label}: wider OFF hysteresis (1.0g) has larger % gap than ON hysteresis (0.5g)`);
  }
});

test('DEH +/- strictly steps AH by configured dehSettingStep and AC +/- respects acSettingStep', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    const app = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.acSettingStep = 0.25;
        s.dehSettingStep = 0.5;
        s.appliances.AC.setting = 25.0; // 77.0°F
        s.appliances.DEH.setting = 9.9;
        return s;
      }
    });
    await app.flushMicrotasks();

    // Tap DEH + once -> strictly +0.5 g/m³ (9.9 -> 10.4) regardless of temp/RH
    app.elementsById.get('dehUpBtn').dispatch('click');
    assert.equal(app.elementsById.get('dehSetAh').textContent, '· 10.4g', `${label}: DEH + steps strictly by 0.5g`);

    // Tap AC - once in °F mode -> 77.0°F - 0.25°F = 76.75°F
    app.elementsById.get('acDownBtn').dispatch('click');
    assert.equal(app.elementsById.get('acSetValue').textContent, '76.75°F', `${label}: AC - steps by 0.25°F`);

    // Fire 280ms debounce timers
    for (const t of app.scheduledTimeouts) {
      if (!t.cleared && t.ms === 280) {
        t.fn();
      }
    }
    await app.flushMicrotasks();

    const dehPatch = app.fetchCalls.find(c => c.method === 'PATCH' && c.url.includes('/appliances/DEH'));
    assert.ok(dehPatch, `${label}: DEH PATCH sent`);
    assert.equal(dehPatch.body.setting, 10.4, `${label}: DEH PATCH sends exact AH 10.4`);

    const acPatch = app.fetchCalls.find(c => c.method === 'PATCH' && c.url.includes('/appliances/AC'));
    assert.ok(acPatch, `${label}: AC PATCH sent`);
    assert.equal(acPatch.body.setting, 24.86, `${label}: AC PATCH sends 76.75°F in °C (24.86)`);

    // Change DEH step in Settings to 0.1 and verify POST /panel/climate-steps
    app.elementsById.get('settingsBtn').dispatch('click');
    await app.flushMicrotasks();
    const stepTarget = {
      closest: (sel) => (sel.includes('data-step-app') ? {
        getAttribute: (name) => ({ 'data-step-app': 'DEH', 'data-step-val': '0.1' }[name] || null)
      } : null)
    };
    app.elementsById.get('settingsView').dispatch('click', { target: stepTarget });
    await app.flushMicrotasks();
    const stepPost = app.fetchCalls.find(c => c.method === 'POST' && c.url.includes('climate-steps'));
    assert.ok(stepPost, `${label}: POSTs climate-steps`);
    assert.deepEqual(stepPost.body, { dehSettingStep: 0.1 }, `${label}: saves dehSettingStep 0.1`);
  }
});

test('panel and web: CO2 uses gradual continuous colors (400 White -> 800 Green -> 1200 Red -> 1800 Violet) and SEVERE > 1600', async () => {
  for (const [label, htmlPath, jsPath] of [
    ['panel', PANEL_HTML_PATH, PANEL_JS_PATH],
    ['web', WEB_HTML_PATH, WEB_JS_PATH]
  ]) {
    // 1550 ppm is still VENTILATE (<= 1600), not SEVERE
    const appPoor = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.rooms = [
          { locationId: 'LIVING-ROOM', label: 'Living Room', temp: 23.0, rh: 50, ah: 10.5, co2: 800, stale: false, co2Stale: false },
          { locationId: 'BEDROOM', label: 'Bedroom', temp: 23.0, rh: 50, ah: 10.5, co2: 1550, stale: false, co2Stale: false }
        ];
        return s;
      }
    });
    await appPoor.flushMicrotasks();
    assert.equal(appPoor.elementsById.get('co2QualityPill').textContent, 'VENTILATE', `${label}: 1550 ppm should be VENTILATE`);
    assert.equal(appPoor.elementsById.get('co2Card').classList.contains('state-poor'), true);
    assert.equal(appPoor.elementsById.get('co2Card').classList.contains('state-severe'), false);
    assert.match(appPoor.elementsById.get('co2List').innerHTML, /style="color:#47e187"/, `${label}: 800 ppm should render exact green anchor`);

    // 1650 ppm triggers SEVERE (> 1600), and 1200/1800 render exact Red/Violet anchors
    const appSevere = bootFrontend({
      htmlPath,
      jsPath,
      stateOverride: (s) => {
        s.rooms = [
          { locationId: 'LIVING-ROOM', label: 'Living Room', temp: 23.0, rh: 50, ah: 10.5, co2: 1200, stale: false, co2Stale: false },
          { locationId: 'BEDROOM', label: 'Bedroom', temp: 23.0, rh: 50, ah: 10.5, co2: 1800, stale: false, co2Stale: false }
        ];
        return s;
      }
    });
    await appSevere.flushMicrotasks();
    assert.equal(appSevere.elementsById.get('co2QualityPill').textContent, 'SEVERE', `${label}: 1800 ppm should be SEVERE`);
    assert.equal(appSevere.elementsById.get('co2Card').classList.contains('state-severe'), true);
    assert.equal(appSevere.elementsById.get('co2QualityPill').style.color, '#cd81f8', `${label}: 1800 ppm pill should use violet anchor`);
    const listHtml = appSevere.elementsById.get('co2List').innerHTML;
    assert.match(listHtml, /style="color:#f45252"/, `${label}: 1200 ppm should render exact red anchor`);
    assert.match(listHtml, /style="color:#cd81f8"/, `${label}: 1800 ppm should render exact violet anchor`);
  }
});
