# SmartHouse UI Surfaces & Architecture

SmartHouse presents a unified dark-OLED UI across **5 client surfaces**, backed by **2 web frontends** hosted in `smarthouse-controller` (`static/panel/` and `static/web/`) plus a thin native Android wrapper.

---

## 1. Surface Matrix

| Surface | Entry URL / Client | Codebase | Embed / Flags | Voice Sender |
|---|---|---|---|---|
| **Wall Kiosk** (Pixel 6 Pro, Fully Kiosk Browser) | `https://192.168.0.201/smarthouse/panel/` | `static/panel/` | *(none)* | `Home Panel` |
| **Linux Tray Popover** (`linux/desktop-app/smarthouse.py` + GNOME 50 Wayland extension) | `http://127.0.0.1:<port>/smarthouse/panel/?embed=desktop&sender=Linux` | `static/panel/` | `embed=desktop`, `sender=Linux` | `Linux` |
| **Linux OLED Screensaver** (`linux/desktop-app/screensaver.py`) | `http://192.168.0.201:24867/smarthouse/panel/?embed=screensaver` | `static/panel/` | `embed=screensaver` | *(hidden)* |
| **Desktop Web Browser** | `https://192.168.0.201/smarthouse/web/` (LAN) / `https://home.intelliflowautomation.com/smarthouse/web/` (remote) | `static/web/` | *(none)* | `Web` |
| **Android Mobile App** (`mobile/android-app`) | Auto-switches LAN `https://192.168.0.201` → Remote `https://home.intelliflowautomation.com` (`/smarthouse/web/?embed=android`) inside `WebView` + native drawer | `static/web/` + native Android | `embed=android` | `Android` |

---

## 2. Shared Design Language

All interactive surfaces share the same visual design and core controls:
- **Palette**: `#080b12` OLED background, `#101520` cards, `#171e2d` elevated controls, `#232c40` borders, `#f3f5f8` text, `#38bdf8` AC blue, `#4ade80` DEH/CO₂ green, `#f59e0b` lock amber, `#a855f7` quiet/severe violet.
- **3 Primary Cards** (no permanent bottom charts):
  - **`CLIMATE · AC`** — hero temperature, setpoint, hysteresis range bar with overshoot deltas, balcony-door pause / AC humidity recovery progress bar, `− / AC ON-OFF / +`, `⏻ OFF` (lock indefinitely), cumulative Lock modal (`+10m / +30m / +1h / +6h / Lock Indefinitely`), per-room temperatures.
  - **`HUMIDITY · DEH`** — hero RH% (tap hero for 5s AH mg/m³ reveal), setpoint & hysteresis bar, quiet-hours pill (`QUIET` replaces redundant `IDLE` between 22:00–09:00; shows `RUNNING` + `QUIET` if manually turned on), bucket-full alert banner, `− / DEHUMIDIFIER / + / FAN`, per-room RH%.
  - **`AIR QUALITY · CO₂`** — per-room ppm bars (400–1900 ppm scale) and `Last ventilated (<600 ppm)` age.
- **Click-to-Open Charts & Weather**:
  - Tap **AC** → Temperature chart, **DEH** → Humidity chart, **CO₂** → CO₂ chart (from the legend-less Grafana `smarthouse-panel` dashboard).
  - Tap **`OUT` weather pill** (right-aligned in topbar with SVG weather pictogram) → **Weather Forecast card** (Open-Meteo current + 6-hour strip + 5-day range bars) + **Outdoor Temp (°C) & FLL AH chart**.
- **2-Way Hybrid Voice Intercom (R1 Top Avatar Tabs)**:
  - Topbar mic button with unread red dot + top unread voice banner (`Play` / `Reply` / `✕`).
  - Modal shows colored initial avatar tabs (`A Alex`, `O Oksana`, `D Denys`) with green unread dots, per-recipient filtered waveform threads, and a single bottom `Tap to Record for <Name>` dock.

---

## 3. Intentional Differences by Surface

### `static/panel/` — Wall Kiosk, Linux Tray Popover, Linux Screensaver
- **Layout**: Fixed landscape 2-column split — full-height **AC** (`50%`) on the left, **DEH** (`25%`) + **CO₂** (`25%`) stacked on the right.
- **Wall Kiosk (default)**:
  - Polls Node-RED `/api/panel/brightness` every 1.5s for lux/presence-based UI dimming (`filter: brightness(...)`) and built-in OLED screensaver; taps call `/api/panel/wake`.
  - Runs 5-minute OLED pixel shift.
  - Auto-returns from Charts/Weather to controls after **30 seconds**.
  - Toggling `°C` temporarily reverts back to `°F` after **10 seconds**.
  - Shows Fullscreen (`⛶`) button in topbar.
- **Linux Tray Popover (`?embed=desktop&sender=Linux`)**:
  - Hosted in a `900×455` native Wayland GTK3 + WebKit2 popover positioned directly beneath the GNOME 50 top-bar extension (`smarthouse-tray@alexkzk`).
  - Uses a local `127.0.0.1` loopback HTTP proxy inside `smarthouse.py` (secure context for `getUserMedia` mic recording without cert setup) with `enable-media-stream` + auto-allowed `UserMediaPermissionRequest`.
  - Forces brightness `1.0`, disables dimming/wake/screensaver/pixel-shift, hides Fullscreen button.
- **Linux OLED Screensaver (`?embed=screensaver`)**:
  - Hosted by `screensaver.py` (`smarthouse-screensaver.service`) drifting over pure black `#000` with 80px noticeable-motion wake and 2-stage dismiss during suspend warning.
  - Hides interactive topbar buttons (`°F`, mic, fullscreen) and voice banner; read-only display.

### `static/web/` — Desktop Web Browser & Android Mobile App
- **Desktop Web (default)**:
  - Responsive 3-equal-column grid (`AC | DEH | CO₂`) on wide screens; 2-column on medium; 1-column on narrow screens.
  - Shows logo + clock on left, `Last updated` timestamp, and `Grafana ↗` external link to the full Grafana dashboard.
  - Persistent `°F` / `°C` preference in `localStorage`; no dimming, screensaver, pixel-shift, or 30s chart auto-return.
- **Android Mobile App (`?embed=android`)**:
  - Loaded inside `HomeFragment`'s full-bleed `#080b12` `WebView` (`Theme.MaterialComponents.DayNight.NoActionBar`).
  - **Topbar**: Hides duplicate clock/logo-group, `Last updated`, and `Grafana ↗`. Shows a tappable 34×34 SmartHouse logo on the far left (calls `window.SmartHouseAndroid.openDrawer()`) and right-aligned `[OUT] ● [🎙] [°F]`.
  - **Portrait**: Vertical 1-column stack (`AC → DEH → CO₂`); Weather card stacks above Outdoor chart.
  - **Landscape (`@media (orientation: landscape) and (max-height: 520px)`)**:
    - Switches to the exact wall-panel `50% AC | 25% DEH + 25% CO₂` split (and side-by-side Weather + Outdoor chart).
    - `MainActivity` hides the Android status bar (`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`), mirrors display-cutout horizontal padding symmetrically (`WindowInsetsCompat.CONSUMED`), and keeps `configChanges="orientation|screenSize|screenLayout"` so rotation never reloads the WebView.
  - **Automatic LAN / Remote Switching**: On startup, `HomeFragment` runs a `1.2s` TCP reachability probe to `192.168.0.201:443`. When on home Wi-Fi it loads direct LAN HTTPS; when away it automatically falls back to `https://home.intelliflowautomation.com/smarthouse/web/?embed=android`. `CookieManager` flushes persistent cookies (`CF_Authorization`) on page load and pause, and `shouldOverrideUrlLoading` keeps `*.cloudflareaccess.com` / `*.cloudflare.com` auth redirects inside the WebView.
  - **Back gesture**: `openChart()` pushes a history entry (`#charts` / `popstate`) so Android's Back gesture closes Charts/Weather before exiting.
  - **Native Android features preserved in Drawer**:
    - **All Appliances** (`LegacyAppliancesFragment`) — legacy RecyclerView for non-climate devices (Retrofit polling runs only while this tab is open).
    - **MBS** (`MbsFragment`).
    - **Alerts** (`AlertFragment` + `SmarthouseFirebaseMessagingService` + `AlarmService` + Backend URL setting).
    - **Check for Updates** — manual Firebase App Distribution check (auto-check runs silently only when `isTesterSignedIn()` is already true).

---

## 4. Shared Backend APIs & Infrastructure

### Controller Endpoints (`smarthouse-controller`)
- `GET /smarthouse/panel/state` — unified snapshot (appliances, rooms, outdoor, balcony door, CO₂, weather summary icon, intercom unread summary & recipients).
- `GET /smarthouse/panel/weather` — 15-min cached Open-Meteo forecast (Hollywood, FL `26.0112, -80.1495`, `America/New_York`).
- `GET /smarthouse/panel/voice-messages?limit=50` — recent voice message metadata + per-recipient `unreadCount`.
- `POST /smarthouse/panel/voice-messages` — multipart audio upload (remuxes WebM/Opus → OGG/Opus via `WebmToOggOpusRemuxer`, stores `BYTEA` in PostgreSQL `main.voice_message`, forwards to selected recipient via Telegram Bot).
- `GET /smarthouse/panel/voice-messages/{id}/audio` & `POST .../played` — stream audio / mark played.

### Local HTTPS Ingress (Traefik `:443` on `192.168.0.201`)
Required for WebView/browser `navigator.mediaDevices.getUserMedia` mic recording over LAN:
- Manifest: `k8s/ingress.yaml` (`TLSStore/default` using secret `smarthouse-lan-tls` in `smarthouse` namespace + `IngressRoute/smarthouse-controller-https`), plus `IngressRoute/grafana-https` in `monitoring` namespace.
- Routes on `https://192.168.0.201`:
  - `/smarthouse` (priority 100) → `smarthouse/smarthouse-controller:24867`
  - `/api/panel/` (priority 100) → `smarthouse/nodered:1880`
  - `/` (priority 10) → `monitoring/kube-prometheus-stack-grafana:80`
- Cert files on `192.168.0.201`: `/home/alexkzk/smarthouse-tls/` (`smarthouse-ca.crt` valid until Dec 2036; `smarthouse-lan.crt` with `SAN=IP:192.168.0.201` valid until Mar 2029).
- Both `panel/app.js` and `web/app.js` auto-switch Grafana and Node-RED URLs to `window.location.origin` when loaded over `https:` (avoiding mixed-content blocking) while keeping `http://:24867` / `:30300` / `:31880` working unchanged.
- **Android app** bundles the public `smarthouse-ca.crt` at `app/src/main/res/raw/smarthouse_ca.crt` via `network_security_config.xml` and declares both `RECORD_AUDIO` and `MODIFY_AUDIO_SETTINGS` in `AndroidManifest.xml`.

### Remote Access (Cloudflare Tunnel + Zero Trust Access)
Allows secure access to `/smarthouse/web/` and embedded Grafana charts from anywhere outside the home network with **zero open router ports** and without running a VPN app:
- **Transport**: `cloudflared` pod in k8s (`k8s/cloudflared.yaml`, token stored in `smarthouse-secret` key `CLOUDFLARE_TUNNEL_TOKEN`) maintains an **outbound-only QUIC (TLS 1.3)** persistent tunnel from the home cluster to Cloudflare's Miami edge (`mia08`). The home router needs no port forwarding and the home public IP is never exposed.
- **Traffic Paths**:
  - *At home (LAN)*: Client → Direct LAN HTTPS → Traefik `:443` (`192.168.0.201`) → `smarthouse-controller` / Grafana.
  - *Away from home (Remote)*: Client → HTTPS (TLS 1.3) → Cloudflare Edge (`home.intelliflowautomation.com`) → Cloudflare Zero Trust Access → outbound `cloudflared` QUIC tunnel → `smarthouse-controller` / Grafana.
- **Scoped Routes on `https://home.intelliflowautomation.com`** (root `intelliflowautomation.com` is untouched):
  - Path `^/smarthouse` → `http://smarthouse-controller.smarthouse.svc.cluster.local:24867`
  - Catch-all → `http://kube-prometheus-stack-grafana.monitoring.svc.cluster.local:80`
  - SSH, Node-RED, MQTT, and PostgreSQL are **never** exposed through the tunnel.
- **Authentication (Cloudflare Zero Trust Access — Free plan)**:
  - Team domain: `wandering-king-7876.cloudflareaccess.com`, Self-Hosted application on `home.intelliflowautomation.com`.
  - `Family` Allow policy restricted to allowlisted family email addresses (`aleks.ce267@gmail.com`, `oks2804@gmail.com`).
  - Login method: **One-time PIN** (6-digit email code) — works natively in desktop/mobile browsers and inside Android `WebView` (unlike Google OAuth, which Google blocks inside embedded WebViews).
  - Session duration: **1 month** (persisted via signed `CF_Authorization` JWT cookie). Unauthenticated requests receive `HTTP 302` to Cloudflare Access at the edge before ever reaching the home server.

### Telegram Voice Intercom Secrets (`smarthouse-secret` in namespace `smarthouse`)
- `TELEGRAM_BOT_TOKEN` — single shared bot token.
- `TELEGRAM_RECIPIENTS` — comma-separated `Name:chatId` list (e.g. `Alex:...,Oksana:...,Denys:...`). Adding a new person requires them to tap **Start** on the bot, grabbing their `chat_id` (e.g. via `@userinfobot`), patching `smarthouse-secret`, and restarting `deployment/smarthouse-controller`.

---

## 5. Checklist When Making UI Changes

1. **Keep both frontends in sync**: Apply design changes to both `static/panel/` and `static/web/` (unless explicitly scoped to one surface).
2. **Bump cache-busting query versions**: Increment `style.css?v=...` and `app.js?v=...` in `panel/index.html` and/or `web/index.html` so Fully Kiosk, Android WebView, and desktop browsers pick up changes immediately.
3. **Validate JS**: Run `node --check` on modified `app.js` files before committing.
4. **Reload long-lived embedded clients after redeploy**:
   - Restart local `linux/desktop-app/smarthouse.py` if `static/panel/` changed:
     ```bash
     pkill -f "linux/desktop-app/smarthouse.py"; sleep 0.5; systemd-run --user --collect /usr/bin/python3 /home/alexkzk/IdeaProjects/SmartHouse/linux/desktop-app/smarthouse.py
     ```
   - Reload Fully Kiosk on the wall Pixel 6 Pro (or wait for next reload).
   - Android app pulls `static/web/` live — no APK rebuild needed unless native Android files changed.
