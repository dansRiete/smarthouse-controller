(() => {
  'use strict';

  const POLL_ACTIVE_MS = 5000;
  const POLL_HIDDEN_MS = 30000;
  const MAX_BACKOFF_MS = 30000;
  const REQUESTER_ID = 'web-desktop';
  const GRAFANA_PORT = 30300;
  const GRAFANA_DASHBOARD_SLUG = '/smarthouse-1809-jackson-st/1809-jackson-st-hollywood-fl';
  const VALID_RANGES = new Set(['1h', '3h', '6h', '12h', '24h', '2d']);
  const DEFAULT_REF_TEMP_C = 23.5;

  const savedRange = localStorage.getItem('web.chartRange') || '6h';

  const state = {
    data: null,
    chartMode: localStorage.getItem('web.chartMode') || 'all',
    chartRange: VALID_RANGES.has(savedRange) ? savedRange : '2d',
    useFahrenheit: localStorage.getItem('web.useFahrenheit') !== 'false',
    backoffMs: POLL_ACTIVE_MS,
    pollTimer: null,
    lockTargetCode: null,
    pendingAcSettingC: null,
    acDebounceTimer: null,
    pendingDehSettingAh: null,
    dehDebounceTimer: null
  };

  const el = {
    clockTime: document.getElementById('clockTime'),
    clockDate: document.getElementById('clockDate'),
    outdoorBadge: document.getElementById('outdoorBadge'),
    doorChip: document.getElementById('doorChip'),
    connDot: document.getElementById('connDot'),
    lastUpdated: document.getElementById('lastUpdated'),
    unitToggleBtn: document.getElementById('unitToggleBtn'),
    grafanaLink: document.getElementById('grafanaLink'),

    acCard: document.getElementById('acCard'),
    acStatusPill: document.getElementById('acStatusPill'),
    acLockBtn: document.getElementById('acLockBtn'),
    acLockLabel: document.getElementById('acLockLabel'),
    acDoorBanner: document.getElementById('acDoorBanner'),
    acActualValue: document.getElementById('acActualValue'),
    acActualUnit: document.getElementById('acActualUnit'),
    acSetValue: document.getElementById('acSetValue'),
    acTargetDir: document.getElementById('acTargetDir'),
    acTargetValue: document.getElementById('acTargetValue'),
    acDownBtn: document.getElementById('acDownBtn'),
    acUpBtn: document.getElementById('acUpBtn'),
    acPowerBtn: document.getElementById('acPowerBtn'),
    roomTempRow: document.getElementById('roomTempRow'),

    dehCard: document.getElementById('dehCard'),
    dehStatusPill: document.getElementById('dehStatusPill'),
    dehPowerPill: document.getElementById('dehPowerPill'),
    dehQuietPill: document.getElementById('dehQuietPill'),
    dehLockBtn: document.getElementById('dehLockBtn'),
    dehLockLabel: document.getElementById('dehLockLabel'),
    dehDoorBanner: document.getElementById('dehDoorBanner'),
    dehBucketAlert: document.getElementById('dehBucketAlert'),
    dehHeroRow: document.getElementById('dehHeroRow'),
    dehActualRh: document.getElementById('dehActualRh'),
    dehTargetStrip: document.getElementById('dehTargetStrip'),
    dehSetValue: document.getElementById('dehSetValue'),
    dehTargetDir: document.getElementById('dehTargetDir'),
    dehTargetValue: document.getElementById('dehTargetValue'),
    dehDownBtn: document.getElementById('dehDownBtn'),
    dehUpBtn: document.getElementById('dehUpBtn'),
    dehPowerBtn: document.getElementById('dehPowerBtn'),
    fanPowerBtn: document.getElementById('fanPowerBtn'),
    roomHumRow: document.getElementById('roomHumRow'),

    co2QualityPill: document.getElementById('co2QualityPill'),
    co2List: document.getElementById('co2List'),
    ventilatedList: document.getElementById('ventilatedList'),

    chartsGrid: document.getElementById('chartsGrid'),
    chartsRefreshBtn: document.getElementById('chartsRefreshBtn'),

    lockModal: document.getElementById('lockModal'),
    lockModalTitle: document.getElementById('lockModalTitle'),
    lockUnlockBtn: document.getElementById('lockUnlockBtn'),
    lockCancelBtn: document.getElementById('lockCancelBtn'),
    toast: document.getElementById('toast')
  };

  function cToF(c) {
    return c * 9.0 / 5.0 + 32.0;
  }

  function fToC(f) {
    return Math.round(((f - 32.0) * 5.0 / 9.0) * 100) / 100;
  }

  // Saturation absolute humidity (g/m³, labeled mg/m³ in SmartHouse),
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

  function formatDuration(seconds) {
    if (seconds == null || seconds <= 0) return '';
    const mins = Math.ceil(seconds / 60);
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

  function formatVentilatedAge(lastVentUtcStr, serverTimeUtcStr, currentCo2) {
    if (currentCo2 != null && currentCo2 < 600) {
      return { text: 'Less than 1 hour', fresh: true, old: false, tooltip: 'Currently at BREEZE (< 600 ppm)' };
    }
    const ventMs = parseUtcIso(lastVentUtcStr);
    if (ventMs == null) {
      return { text: '> 14 days ago', fresh: false, old: true, tooltip: 'No BREEZE (< 600 ppm) reading in last 14 days' };
    }
    const nowMs = parseUtcIso(serverTimeUtcStr) ?? Date.now();
    const diffMinutes = Math.max(0, Math.floor((nowMs - ventMs) / 60000));
    const localTime = new Date(ventMs).toLocaleString([], {
      weekday: 'short', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit'
    });

    if (diffMinutes < 60) {
      return { text: 'Less than 1 hour', fresh: true, old: false, tooltip: `Last BREEZE: ${localTime}` };
    }
    const hours = Math.floor(diffMinutes / 60);
    if (hours === 1) {
      return { text: '1 hour ago', fresh: false, old: false, tooltip: `Last BREEZE: ${localTime}` };
    }
    if (hours < 24) {
      return { text: `${hours} hours ago`, fresh: false, old: false, tooltip: `Last BREEZE: ${localTime}` };
    }
    const days = Math.floor(hours / 24);
    if (days === 1) {
      return { text: '1 day ago', fresh: false, old: true, tooltip: `Last BREEZE: ${localTime}` };
    }
    return { text: `${days} days ago`, fresh: false, old: true, tooltip: `Last BREEZE: ${localTime}` };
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
        if (ac.state === 'ON' && ac.hysteresisOff != null) {
          ac.target = ac.setting - ac.hysteresisOff;
        } else if (ac.hysteresisOn != null) {
          ac.target = ac.setting + ac.hysteresisOn;
        }
      }
      if (state.pendingDehSettingAh != null && nextData.appliances && nextData.appliances.DEH) {
        const deh = nextData.appliances.DEH;
        deh.setting = state.pendingDehSettingAh;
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

  async function patchAppliance(code, body) {
    try {
      const resp = await fetch(`../appliances/${encodeURIComponent(code)}?requesterId=${REQUESTER_ID}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      await fetchState();
    } catch (err) {
      showToast(`Failed to update ${code}`);
    }
  }

  function adjustAcSetting(direction) {
    const ac = state.data && state.data.appliances && state.data.appliances.AC;
    if (!ac || ac.setting == null) return;

    if (state.useFahrenheit) {
      const baseC = state.pendingAcSettingC != null ? state.pendingAcSettingC : ac.setting;
      const currentF = Math.round(cToF(baseC));
      const nextF = currentF + (direction === '+' ? 1 : -1);
      const nextC = fToC(nextF);
      state.pendingAcSettingC = nextC;
      ac.setting = nextC;
      if (ac.state === 'ON' && ac.hysteresisOff != null) {
        ac.target = nextC - ac.hysteresisOff;
      } else if (ac.hysteresisOn != null) {
        ac.target = nextC + ac.hysteresisOn;
      }
      render();

      clearTimeout(state.acDebounceTimer);
      state.acDebounceTimer = setTimeout(async () => {
        const toSend = state.pendingAcSettingC;
        state.pendingAcSettingC = null;
        await patchAppliance('AC', { setting: toSend });
      }, 280);
    } else {
      patchAppliance('AC', { setting: direction });
    }
  }

  function adjustDehSetting(direction) {
    const deh = state.data && state.data.appliances && state.data.appliances.DEH;
    if (!deh || deh.setting == null) return;

    const refTempC = resolveDehRefTempC();
    const baseAh = state.pendingDehSettingAh != null ? state.pendingDehSettingAh : deh.setting;
    const currentRh = Math.round(ahToRh(baseAh, refTempC));
    const nextRh = Math.max(25, Math.min(80, currentRh + (direction === '+' ? 1 : -1)));
    const nextAh = rhToAh(nextRh, refTempC);

    state.pendingDehSettingAh = nextAh;
    deh.setting = nextAh;
    if (deh.state === 'ON' && deh.hysteresisOff != null) {
      deh.target = nextAh - deh.hysteresisOff;
    } else if (deh.hysteresisOn != null) {
      deh.target = nextAh + deh.hysteresisOn;
    }
    render();

    clearTimeout(state.dehDebounceTimer);
    state.dehDebounceTimer = setTimeout(async () => {
      const toSend = state.pendingDehSettingAh;
      state.pendingDehSettingAh = null;
      await patchAppliance('DEH', { setting: toSend });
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

  function render() {
    const d = state.data;
    if (!d) return;

    el.unitToggleBtn.textContent = tempUnit();

    // Outdoor badge: OUT 26°C · 72% (18mg/m³) — integer outdoor temp
    if (d.outdoor && d.outdoor.temp != null) {
      const cStr = Math.round(d.outdoor.temp);
      let humPart = '';
      if (d.outdoor.rh != null) {
        humPart = ` · ${Math.round(d.outdoor.rh)}%`;
        if (d.outdoor.ah != null) {
          humPart += ` (${Math.round(d.outdoor.ah)}mg/m³)`;
        }
      } else if (d.outdoor.ah != null) {
        humPart = ` · ${Math.round(d.outdoor.ah)}mg/m³`;
      }
      el.outdoorBadge.textContent = `OUT ${cStr}°C${humPart}`;
      el.outdoorBadge.classList.remove('hidden');
    } else {
      el.outdoorBadge.classList.add('hidden');
    }

    renderDoorChip(d.balconyDoor);

    const refTempC = resolveDehRefTempC();
    const liveTempC = resolveLiveIndoorTempC();

    // AC card
    const ac = d.appliances && d.appliances.AC;
    if (ac) {
      const isOn = ac.state === 'ON';
      el.acCard.classList.toggle('state-on', isOn);
      el.acActualValue.textContent = formatTemp(ac.actual, 1);
      el.acActualUnit.textContent = tempUnit();
      el.acSetValue.textContent = ac.setting != null
        ? `${formatTemp(ac.setting, state.useFahrenheit ? 0 : 2)}${tempUnit()}`
        : '--';
      el.acTargetDir.textContent = isOn ? 'OFF AT' : 'ON AT';
      el.acTargetValue.textContent = ac.target != null ? `${formatTemp(ac.target, 1)}${tempUnit()}` : '--';

      el.acStatusPill.textContent = isOn ? 'COOLING' : 'IDLE';
      el.acStatusPill.className = 'status-pill ' + (isOn ? 'status-cooling' : 'status-idle');

      el.acPowerBtn.textContent = isOn ? 'AC ON' : 'AC OFF';
      el.acPowerBtn.className = 'power-btn' + (isOn ? ' is-on-ac' : '');

      renderLockButton(el.acLockBtn, el.acLockLabel, ac);
    }

    // Separate door banners on AC and DEH cards
    renderDoorBanners(d.balconyDoor, liveTempC);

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
      const ahTip = r.ah != null ? `AH ${r.ah.toFixed(1)} mg/m³` : '';
      return `
        <div class="room-mini${r.stale ? ' stale' : ''}" title="${escapeHtml(ahTip)}">
          <span class="room-mini-name">${escapeHtml(r.label)}</span>
          <span class="room-mini-val">${rhText}</span>
        </div>
      `;
    }).join('');

    renderCo2(rooms);
    renderVentilated(rooms, d.serverTimeUtc);

    // DEH + FAN card (pure % display, AH-backed logic)
    const deh = d.appliances && d.appliances.DEH;
    if (deh) {
      const isOn = deh.state === 'ON';
      el.dehCard.classList.toggle('state-on', isOn);
      el.dehCard.classList.toggle('alert-active', Boolean(d.dehBucketFullSuspected));
      el.dehBucketAlert.classList.toggle('hidden', !d.dehBucketFullSuspected);
      el.dehQuietPill.classList.toggle('hidden', !isServerQuietHours(d.serverTimeLocal));

      const rhHero = deh.actualRh != null ? Math.round(deh.actualRh) : null;
      const setRh = deh.setting != null ? Math.round(ahToRh(deh.setting, refTempC)) : null;
      const targetRh = deh.target != null ? Math.round(ahToRh(deh.target, liveTempC)) : null;

      el.dehActualRh.textContent = rhHero != null ? `${rhHero}` : '--';
      el.dehHeroRow.title = deh.actual != null ? `Absolute humidity: ${deh.actual.toFixed(1)} mg/m³` : '';

      el.dehSetValue.textContent = setRh != null ? `${setRh}%` : '--%';
      el.dehTargetDir.textContent = isOn ? 'OFF AT' : 'ON AT';
      el.dehTargetValue.textContent = targetRh != null ? `${targetRh}%` : '--%';

      const setAhStr = deh.setting != null ? deh.setting.toFixed(2) : '--';
      const targetAhStr = deh.target != null ? deh.target.toFixed(2) : '--';
      const actualAhStr = deh.actual != null ? deh.actual.toFixed(1) : '--';
      el.dehTargetStrip.title = `AH ${actualAhStr} · SET ${setAhStr} · ${isOn ? 'OFF AT' : 'ON AT'} ${targetAhStr} mg/m³`;

      if (d.dehPowerWatts != null) {
        el.dehPowerPill.textContent = `${Math.round(d.dehPowerWatts)}W`;
        el.dehPowerPill.classList.remove('hidden');
      } else {
        el.dehPowerPill.classList.add('hidden');
      }

      el.dehStatusPill.textContent = isOn ? 'RUNNING' : 'OFF';
      el.dehStatusPill.className = 'status-pill ' + (isOn ? 'status-good' : 'status-idle');

      el.dehPowerBtn.textContent = isOn ? 'DEH ON' : 'DEH OFF';
      el.dehPowerBtn.className = 'power-btn' + (isOn ? ' is-on-deh' : '');

      renderLockButton(el.dehLockBtn, el.dehLockLabel, deh);
    }

    const fan = d.appliances && d.appliances.FAN;
    if (fan) {
      const isOn = fan.state === 'ON';
      el.fanPowerBtn.textContent = isOn ? 'FAN ON' : 'FAN OFF';
      el.fanPowerBtn.className = 'power-btn power-btn-fan' + (isOn ? ' is-on-fan' : '');
      el.fanPowerBtn.classList.remove('hidden');
    } else {
      el.fanPowerBtn.classList.add('hidden');
    }
  }

  function renderDoorChip(door) {
    if (!door || door.open == null) {
      el.doorChip.classList.add('hidden');
      return;
    }
    el.doorChip.classList.remove('hidden');
    if (door.open) {
      el.doorChip.textContent = 'BALCONY OPEN';
      el.doorChip.className = 'chip chip-door-open';
    } else {
      el.doorChip.textContent = 'BALCONY CLOSED';
      el.doorChip.className = 'chip chip-door-closed';
    }
  }

  function renderDoorBanners(door, liveTempC) {
    if (!door || !door.mode || door.mode === 'NORMAL') {
      el.acDoorBanner.className = 'door-banner hidden';
      el.acDoorBanner.textContent = '';
      el.acDoorBanner.title = '';
      el.dehDoorBanner.className = 'door-banner hidden';
      el.dehDoorBanner.textContent = '';
      el.dehDoorBanner.title = '';
      return;
    }

    if (door.mode === 'DOOR_OPEN_GRACE') {
      const grace = door.graceSeconds || 60;
      const elapsed = door.openSeconds != null ? door.openSeconds : 0;
      const rem = Math.max(0, grace - elapsed);
      const msg = rem > 0 ? `BALCONY OPEN · PAUSING IN ${rem}s` : 'BALCONY OPEN · PAUSING...';
      el.acDoorBanner.textContent = msg;
      el.acDoorBanner.className = 'door-banner door-banner-grace';
      el.dehDoorBanner.textContent = msg;
      el.dehDoorBanner.className = 'door-banner door-banner-grace';
    } else if (door.mode === 'DOOR_OPEN_PAUSED') {
      el.acDoorBanner.textContent = 'BALCONY OPEN · AC PAUSED';
      el.acDoorBanner.className = 'door-banner door-banner-paused';
      el.dehDoorBanner.textContent = 'BALCONY OPEN · DEH PAUSED';
      el.dehDoorBanner.className = 'door-banner door-banner-paused';
    } else if (door.mode === 'RECOVERING_HUMIDITY') {
      const targetRh = door.recoveryTargetAh != null ? Math.round(ahToRh(door.recoveryTargetAh, liveTempC)) : null;
      const targetStr = targetRh != null ? ` → ${targetRh}%` : '';
      el.acDoorBanner.textContent = `AC HUMIDITY RECOVERY${targetStr}`;
      el.acDoorBanner.title = door.recoveryTargetAh != null ? `Target AH: ${door.recoveryTargetAh.toFixed(1)} mg/m³` : '';
      el.acDoorBanner.className = 'door-banner door-banner-recovery';

      el.dehDoorBanner.textContent = 'DEH PAUSED · AC RECOVERING';
      el.dehDoorBanner.title = door.recoveryTargetAh != null ? `Unlocks at ${door.recoveryTargetAh.toFixed(1)} mg/m³` : '';
      el.dehDoorBanner.className = 'door-banner door-banner-recovery';
    } else {
      el.acDoorBanner.className = 'door-banner hidden';
      el.dehDoorBanner.className = 'door-banner hidden';
    }
  }

  function renderLockButton(btn, label, appliance) {
    if (appliance.locked) {
      const rem = formatDuration(appliance.lockedRemainingSeconds);
      label.textContent = rem ? `Locked ${rem}` : 'Locked';
      btn.classList.add('locked');
    } else {
      label.textContent = 'Unlocked';
      btn.classList.remove('locked');
    }
  }

  function co2Level(ppm) {
    if (ppm == null) return { cls: 'co2-good', bar: 'co2-bar-good', pill: 'status-idle', label: '--' };
    if (ppm < 450) return { cls: 'co2-outdoor', bar: 'co2-bar-outdoor', pill: 'status-outdoor', label: 'OUTDOOR' };
    if (ppm < 600) return { cls: 'co2-fresh', bar: 'co2-bar-fresh', pill: 'status-fresh', label: 'BREEZE' };
    if (ppm < 1000) return { cls: 'co2-good', bar: 'co2-bar-good', pill: 'status-good', label: 'GOOD' };
    if (ppm <= 1200) return { cls: 'co2-fair', bar: 'co2-bar-fair', pill: 'status-fair', label: 'MODERATE' };
    if (ppm <= 1400) return { cls: 'co2-poor', bar: 'co2-bar-poor', pill: 'status-poor', label: 'VENTILATE' };
    return { cls: 'co2-severe', bar: 'co2-bar-severe', pill: 'status-severe', label: 'SEVERE' };
  }

  function renderCo2(rooms) {
    const withCo2 = rooms.filter(r => r.co2 != null);
    if (withCo2.length === 0) {
      el.co2QualityPill.textContent = '--';
      el.co2QualityPill.className = 'status-pill status-idle';
      el.co2List.innerHTML = '<div class="co2-empty">No recent CO₂ readings</div>';
      return;
    }

    const maxPpm = Math.max(...withCo2.map(r => r.co2));
    const overall = co2Level(maxPpm);
    el.co2QualityPill.textContent = overall.label;
    el.co2QualityPill.className = 'status-pill ' + overall.pill;

    el.co2List.innerHTML = withCo2.map(r => {
      const lvl = co2Level(r.co2);
      const pct = Math.max(4, Math.min(100, ((r.co2 - 400) / 1500) * 100));
      return `
        <div class="co2-row${r.co2Stale ? ' stale' : ''}">
          <div class="co2-row-top">
            <span class="co2-room-name">${escapeHtml(r.label)}</span>
            <span class="co2-value-group">
              <span class="co2-value ${lvl.cls}">${Math.round(r.co2)}</span>
              <span class="co2-unit">ppm</span>
            </span>
          </div>
          <div class="co2-bar-track">
            <div class="co2-bar-fill ${lvl.bar}" style="width:${pct.toFixed(1)}%"></div>
          </div>
        </div>
      `;
    }).join('');
  }

  function renderVentilated(rooms, serverTimeUtc) {
    el.ventilatedList.innerHTML = rooms.map(r => {
      const age = formatVentilatedAge(r.lastVentilatedUtc, serverTimeUtc, r.co2);
      const cls = age.fresh ? 'vent-fresh' : (age.old ? 'vent-old' : '');
      return `
        <div class="vent-row" title="${escapeHtml(age.tooltip)}">
          <span class="vent-room">${escapeHtml(r.label)}</span>
          <span class="vent-age ${cls}">${escapeHtml(age.text)}</span>
        </div>
      `;
    }).join('');
  }

  function openLockModal(code) {
    const app = state.data && state.data.appliances && state.data.appliances[code];
    if (!app) return;
    state.lockTargetCode = code;
    el.lockModalTitle.textContent = `${code} Lock`;
    el.lockUnlockBtn.classList.toggle('hidden', !app.locked);
    el.lockModal.classList.remove('hidden');
  }

  function closeLockModal() {
    state.lockTargetCode = null;
    el.lockModal.classList.add('hidden');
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

  function buildGrafanaPanelUrl(panelId, range, cacheBust) {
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
    return `http://${host}:${GRAFANA_PORT}/d-solo${GRAFANA_DASHBOARD_SLUG}?${params.toString()}`;
  }

  function syncChartButtons() {
    document.querySelectorAll('[data-chart-mode]').forEach(btn => {
      btn.classList.toggle('active', btn.getAttribute('data-chart-mode') === state.chartMode);
    });
    document.querySelectorAll('[data-chart-range]').forEach(btn => {
      btn.classList.toggle('active', btn.getAttribute('data-chart-range') === state.chartRange);
    });
  }

  function renderCharts(forceReload = false) {
    syncChartButtons();
    const panelIds = state.chartMode === 'all' ? [1, 2, 3] : [Number(state.chartMode)];
    el.chartsGrid.classList.toggle('single', panelIds.length === 1);
    const bust = forceReload ? Date.now() : 0;
    el.chartsGrid.innerHTML = panelIds.map(pid => `
      <div class="chart-frame-wrap">
        <iframe class="chart-frame" src="${escapeHtml(buildGrafanaPanelUrl(pid, state.chartRange, bust))}" loading="lazy" referrerpolicy="no-referrer"></iframe>
      </div>
    `).join('');
  }

  // Event Listeners
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) {
      fetchState();
    }
  });

  document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && !el.lockModal.classList.contains('hidden')) {
      closeLockModal();
    }
  });

  document.querySelectorAll('[data-chart-mode]').forEach(btn => {
    btn.addEventListener('click', () => {
      state.chartMode = btn.getAttribute('data-chart-mode');
      localStorage.setItem('web.chartMode', state.chartMode);
      renderCharts();
    });
  });

  document.querySelectorAll('[data-chart-range]').forEach(btn => {
    btn.addEventListener('click', () => {
      state.chartRange = btn.getAttribute('data-chart-range');
      localStorage.setItem('web.chartRange', state.chartRange);
      renderCharts();
    });
  });

  el.chartsRefreshBtn.addEventListener('click', () => renderCharts(true));

  el.unitToggleBtn.addEventListener('click', () => {
    state.useFahrenheit = !state.useFahrenheit;
    localStorage.setItem('web.useFahrenheit', String(state.useFahrenheit));
    render();
  });

  el.acDownBtn.addEventListener('click', () => adjustAcSetting('-'));
  el.acUpBtn.addEventListener('click', () => adjustAcSetting('+'));
  el.acPowerBtn.addEventListener('click', () => {
    const ac = state.data?.appliances?.AC;
    if (!ac) return;
    patchAppliance('AC', { state: ac.state === 'ON' ? 'OFF' : 'ON' });
  });
  el.acLockBtn.addEventListener('click', () => openLockModal('AC'));

  el.dehDownBtn.addEventListener('click', () => adjustDehSetting('-'));
  el.dehUpBtn.addEventListener('click', () => adjustDehSetting('+'));
  el.dehPowerBtn.addEventListener('click', () => {
    const deh = state.data?.appliances?.DEH;
    if (!deh) return;
    patchAppliance('DEH', { state: deh.state === 'ON' ? 'OFF' : 'ON' });
  });
  el.dehLockBtn.addEventListener('click', () => openLockModal('DEH'));

  el.fanPowerBtn.addEventListener('click', () => {
    const fan = state.data?.appliances?.FAN;
    if (!fan) return;
    patchAppliance('FAN', { state: fan.state === 'ON' ? 'OFF' : 'ON' });
  });

  el.lockCancelBtn.addEventListener('click', closeLockModal);
  el.lockModal.addEventListener('click', e => {
    if (e.target === el.lockModal) closeLockModal();
  });

  el.lockUnlockBtn.addEventListener('click', async () => {
    const code = state.lockTargetCode;
    closeLockModal();
    if (!code) return;
    await patchAppliance(code, { locked: false, lockedUntil: 'null' });
    showToast(`${code} unlocked`);
  });

  document.querySelectorAll('[data-lock-mins]').forEach(btn => {
    btn.addEventListener('click', async () => {
      const code = state.lockTargetCode;
      const val = btn.getAttribute('data-lock-mins');
      closeLockModal();
      if (!code) return;
      if (val === 'forever') {
        await patchAppliance(code, { locked: true, lockedUntil: 'null' });
        showToast(`${code} locked`);
      } else {
        const mins = parseInt(val, 10);
        const until = new Date(Date.now() + mins * 60 * 1000);
        await patchAppliance(code, { locked: true, lockedUntil: 'null' });
        await patchAppliance(code, { locked: true, lockedUntil: formatUtcYyyyMmDdHhMm(until) });
        showToast(`${code} locked for ${mins}m`);
      }
    });
  });

  // Init
  const host = window.location.hostname || '192.168.0.201';
  el.grafanaLink.href = `http://${host}:${GRAFANA_PORT}/d${GRAFANA_DASHBOARD_SLUG}`;
  updateClock();
  setInterval(updateClock, 15000);
  renderCharts();
  fetchState();
})();
