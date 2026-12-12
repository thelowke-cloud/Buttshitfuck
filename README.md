# Band Probe

A small personal Android lab tool that talks **directly over Bluetooth LE** to the
**LC116** screenless fitness band (Shenzhen Lookcare; vendor app *Da Halo*, a rebrand of
*Da Fit*). The goal is to find out which features can be controlled without the vendor app,
then move the working parts into **Budík**.

**The LC116 speaks CRP, not classic Moyoung.** The first connect (2026-12-11) showed GATT
service `0xFDDA` (`FDD1`–`FDD6`) and no `0xFEEA`. That is Moyoung's newer "CRP"/crrepa SDK (the
*Da Rings* family), which Gadgetbridge doesn't support. The app handles both families and
picks one from the discovered services:

| | classic Moyoung | CRP (LC116) |
|---|---|---|
| service | `FEEA` | `FDDA` |
| write / notify | `FEE2` / `FEE3` (+ `FEE1` steps) | `FDD2` / `FDD3` (+ `FDD1` steps; `FDD5`/`FDD6` OTA, never touched) |
| frame | `FE EA <10 or 20+hi> <len> <cmd> payload` | `FD DA <10+hi> <len> <group> <cmd> payload` |
| source | Gadgetbridge Moyoung driver | PulseLoopAndroid's CRP driver (see below) |

Function over looks. Every button either shows a result or a clear error, and the raw frames
are always in the log panel.

> Contains logic ported from [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)'s
> Moyoung driver (AGPL-3.0). For private, personal use: keep this repository private.
>
> CRP framing, commands and sleep dating are ported from
> [PulseLoopAndroid](https://github.com/foureight84/PulseLoopAndroid) (CC BY 4.0) by foureight84,
> `ring/CRPProtocol.kt` and `ring/CRPDecoder.kt`, which in turn come from the vendor's Da Rings
> app and were checked against real CRP rings (Colmi R11 / R100), not the LC116.

## Build

Requirements: JDK 17+ and the Android SDK (platform 36). Point Gradle at the SDK with
`local.properties` (`sdk.dir=/path/to/Android/Sdk`) or `ANDROID_HOME`.

```sh
./gradlew assembleDebug          # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # protocol encode/decode unit tests
```

Stack: Kotlin 2.2, AGP 8.13, Gradle 8.14, Jetpack Compose (Material 3), minSdk 26,
compile/target SDK 36. No analytics. The INTERNET permission is used only for the stream link to one private address on the home network (refused for anything else).

## Install

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or copy `app-debug.apk` to the phone and open it (allow "install unknown apps" for the file
manager you use).

## The app (tabs)

The app is now a small personal health app around the band, plus the original test screens:

| Tab | What it does |
|---|---|
| **Today** | Connection + battery + wrist state, steps ring with goal, distance and kcal, last 7 days of steps, today's heart-rate log from the band (5-minute slots, tap to read a value), vibration strength, find band, next alarm, goals and notification settings, data export |
| **Sleep** | Day / Week / Month. Nights run 20:00–12:00 and are named after the morning. Time asleep, fell asleep / woke up, time in bed, awake time, efficiency, lowest and average heart rate, from the band's own logs (per-minute log `2/19` read as movement, HR `2/15`, HRV `2/16`). Charts: activity minute by minute, heart rate, HRV; week/month bars and bed/wake times. When the band has its own record of the night (`7/4` list, then `7/5` summary and `7/6` stages, read like Da Halo does), times, minutes asleep, efficiency and the awake/REM/light/deep stages come from it; otherwise they are estimated from the movement log. With band stages there is also a sleep quality score (0–100) modelled on Da Halo's PSQI-based one: six parts (duration, efficiency, falling asleep, awake at night, deep sleep, timing) each cost 0–3 points × 4.2. It matched Da Halo on the one night compared so far |
| **Live heart rate** (switch in Today, Heart rate card) | Keeps the band measuring (`1/9 01`, restarted whenever the band ends a measurement), so the heart rate updates every second. Pauses 22:00–08:00 so the band can track sleep, when off the wrist, charging, at 20 % battery or less, and during another measurement. Drains the band battery faster; effect on the band's own 5-minute log not checked yet |
| **Buzz for notifications** (Today) | With Notification access, the band buzzes when a chosen app posts a message: Off or 1–3 short buzzes per app (Instagram, WhatsApp, Messenger, Telegram, SMS… or any installed app). Phone calls: long buzzes until answered, declined or missed (max 45 s). Options: only messages (default), quiet 22:00–08:00 (default), follow Do Not Disturb (default); at most once per app every 20 s, only while connected. Uses the same `9/2` vibrate as Find band; the band never gets any text, and the app reads only a notification's app, channel, category and flags |
| **Screen time nudges** (Today) | With Usage access: after 10–90 min in one go in chosen apps (switching between them or a break under 2 min doesn't reset it) the band buzzes, then every 5 min, stronger each time. Phone in bed: screen on 5+ min after a chosen time (22:30–00:30) until 05:00 is nudged every 10 min. A timer (30 min–2 h) for things the phone can't see, like a PC game: buzzes when time's up, then three stronger reminders 10 min apart. Also a Quick Settings tile ("Timer"): tap for a length, or +15 min / Stop while it runs; lit while running, subtitle shows the end time. Only the app in front is read |
| **Stream PC link** (Today) | Links to the stream widget on the PC over the home network only (`docs/stream-link.md`): the widget can buzz the band (match found, agent select, BRB over) and switch live heart rate on for each match, even at night; Band Probe sends live heart rate and each night's sleep. Only a private IP typed in the app is ever contacted, with a pairing token, no redirects. The widget (or the app's own switch) can keep live heart rate on for the whole stream, sent every second. `tools/mock_widget.py` stands in for the widget and serves a heart-rate overlay (`tools/heart_overlay.html`) for a Streamlabs Browser Source |
| **Measure** | Spot measurements: heart rate (`1/9`), SpO2 (`1/11 01`) and stress (`1/14 01`), exactly as Da Halo sends them, with a progress bar, a trend line and a history you can delete from |
| **Alarms** | The band's alarms (`9/1`): toggle on/off, edit time and days, add one; plus the phone-driven escalating wake-up (walk 20 steps to stop) |
| **Smart alarm** (Alarms) | Latest wake time, days and a window (exact, 15, 30 or 45 min). An exact alarm-clock alarm wakes the phone at the window's start; it then reads today's page of the minute log (`2/19`) every 2 min and starts the escalating wake-up as soon as 2 of the last 5 minutes show movement ≥ 2, else at the time. On the first recorded night that signal was about twice as common in light sleep (15 %) as in deep or REM (6–7 %). Dismissed by 20 steps, taking the band off, or Stop in the notification. If the band isn't connected at the time, the phone rings (alarm sound) |
| **Power nap** (Alarms) | Pick 10–90 min. The phone reads today's minute log (`2/19`) every minute; the first 5 worn minutes in a row with movement below 2 count as falling asleep, and the escalating wake-up starts that many minutes later. If that never happens, it ends 20 min after the planned time |
| **Widgets** (home screen) | *Today*: steps against the goal with a bar, heart rate, distance, calories, band battery. *Last night*: time asleep, sleep score, fell asleep → woke up, efficiency, deep/REM/light. Tapping opens that tab. Drawn from what the app already has, at most every 30 s and after each sync |
| **Lab** | The original Band Probe test screen with every button and the BLE log |

On start the app reconnects to the band used last time (and does the key handshake). While
connected it does a quick sync every 5 minutes (Settings: 5/10/15/30), which reads only the
newest page of today's logs, since the band fills them in 5-minute steps. A full sync sets the band clock and reads battery, steps
(`FDD1`), the HR log for the last 7 days (`2/15 <day 0..6> <page 0..1>`, as Da Halo does),
vibration level and alarms. If the band drops, the app retries with back-off unless you
pressed Disconnect.

History stays on the phone in the app's private folder (`files/health/`): `measurements.csv`,
`steps.csv`, and one `hr/<date>.csv` per day. **Export my data** shares it as text.

Notifications (local, Android 13+ asks for permission): step goal reached, band battery ≤ 20 %,
band taken off, band disconnected, high heart rate (optional), and a move reminder that buzzes
the band if you took fewer than 50 steps in 30–90 minutes (09–21 h, optional). These work with the app closed too: see below.

### Background service

The Bluetooth link lives in `BandHub` (one per app process), not in a screen. When **Stay
connected when the app is closed** is on (default), a foreground service (`BandService`, type
`connectedDevice`) keeps the process alive and shows a permanent, silent notification with the
band's state (battery, steps, heart rate) and **Find band** / **Disconnect** buttons. It starts
when the band connects, when you open the app, and after a reboot (**Start after the phone
restarts**). If Android kills it, it restarts and reconnects.

**Disconnect** (notification or Lab) frees the band, e.g. for Da Halo, and nothing reconnects
until you tap **Connect**. Out of range, the service retries with back-off up to every 5 minutes.
**Don't let Android pause the app** asks for the battery-optimization exemption so the 15-minute
sync and the move reminder keep their timing in Doze.

## Use

1. **Force-stop Da Halo first** (Settings → Apps → Da Halo → Force stop). Only one app can
   hold the band's connection. Also make sure Gadgetbridge isn't connected to it.
2. Open Band Probe and grant the Bluetooth permissions (Android 12+: *Nearby devices*;
   Android 8–11: location, which old Android needs for BLE scans).
3. **Scan**. Devices named `LC116` are marked ★ and sorted first. Tap one to connect. Or type
   the MAC in the "connect directly" field (pre-filled with the unit's `D9:D3:A7:41:71:55`).
4. On connect the app discovers services, requests MTU 512, picks the protocol family
   (`FEEA` → classic, `FDDA` → CRP), enables notifications on the data-in characteristic
   (`FEE3` / `FDD3`), steps (`FEE1` / `FDD1`), battery and heart rate, and reads Device
   Information. For classic bands it detects V1/V2 from the manufacturer name (`MOYOUNG` → V1,
   `MOYOUNG-V2` → V2). The connection card shows the family, MTU, write-chunk size and
   firmware strings.

### Buttons on a CRP band (LC116)

The LC116 ignores almost everything until it gets the **key handshake** Da Halo opens with
(`1/41`, seen in a capture). Type the 8-digit key from your own capture into the "CRP key"
field. It's stored on the phone only and sent automatically after each connect.

| Button | What it sends | What you should see |
|---|---|---|
| **Run handshake** | `1/41 00`, then `1/41 01 08 <key>` | `01 00` = the answer Da Halo got before everything worked |
| **Read battery** | GATT read of `0x2A19` | `NN%` |
| **Read device info** | `0x180A` reads (the LC116 only has serial `2A25`, software `2A28`, manufacturer `2A29`) plus CRP `3/3` firmware query | strings, CRP firmware (e.g. `MOY-…`), MTU |
| **Sync time** | `1/1` + LE "GMT+8" epoch + `08` | "sent …" |
| **Vibrate** / **Hold 15 s** / **Buzz ×5** | `9/2 01`, wait (3.5 s like Da Halo, or 15 s), `9/2 00`. Stop still sends the off | the band buzzes |
| **Live heart rate** | `1/9 01` start, `1/9 00` stop; result `1/9 <bpm>` (40–200 valid); band pushes `3/7 00` if not worn | bpm |
| **Set alarm** | `9/1 00 <slot, on, 02, h, m, 00, 00, mask\|0x80>` (as captured). Weekly only; the band answers with its alarm list | ✅ band confirms / ⚠️ differs |
| **Read alarms** | `9/1 03` | decoded list |
| **Delete slot** | nothing (not captured) | error: set the slot OFF instead |
| **Sync sleep** | `7/4`, `7/7`, `7/8`, the queries Da Halo's sync uses | raw bytes; the format is unknown until a night is recorded |
| **Run fetch replica** | read-only queries Da Halo uses: `3/3`, `3/4`, `3/6`, `2/6`, `2/15 00 01`, `9/1 03`, `7/4` | ✅/❌ per query with raw bytes |

### Buttons on a classic Moyoung band

| Button | What it sends | What you should see |
|---|---|---|
| **Read battery** | GATT read of Battery Level `0x2A19` | `NN%` (values > 100 mean charging; the app subtracts 100) |
| **Read device info** | GATT reads of `0x180A` (manufacturer, model, firmware, software, hardware, serial) | the strings, plus detected protocol, MTU, chunk size |
| **Sync time** | `0x31` + 4-byte "GMT+8" timestamp + `08`, using Europe/Prague wall-clock time | "sent …"; the band doesn't necessarily answer set commands |
| **Vibrate** | `0x61` (find band), empty payload | the band buzzes a few times on its own |
| **Buzz ×5 (3 s gaps)** | `0x61` five times, 3 s apart. **Stop** cancels | count the buzzes: tells us whether rapid repeats work (for "buzz until dismissed") |
| **Live heart rate** Start/Stop | `0x6D 00` start, `0x6D FF` stop; re-triggers after each result like Gadgetbridge. Also listens to the standard HR profile `0x2A37` | bpm as it arrives (first value can take ~30 s). After 45 s without a value it says so and retries |
| **Set alarm** | slot, time, weekday chips, on/off. Protocol: `0x11` (legacy), `0xB9 05 00` (newer), or both (Gadgetbridge's default). No weekdays = one-shot at the next occurrence. Reads the alarms back afterwards to verify | the bytes sent, then ✅ read-back matches / ⚠️ differs / ⚠️ read-back failed |
| **Delete slot** | `0xB9 05 02 slot` (Gadgetbridge uses it for unused slots) | "sent" |
| **Read alarms** | `0x21`; accepts a `0x21` list or a `0xB9 15 04 …` list | decoded alarms with raw bytes |
| **Sync sleep** | `0x32` (today), `0x33 03` (yesterday), `0x33 04` (day before), one at a time, 30 s timeout each | per-request result, sessions with start/end, time asleep, per-stage totals, raw bytes; "Last night" timeline (awake / REM / light / deep) |
| **Run fetch replica** | every request Gadgetbridge's activity fetch sends (`0x33 03/04`, `0x32`, `0x33 01/02`, read `FEE1`, `0x37`, `0x35 00`), one at a time, 10 s timeout each | ✅/❌ per request. Gadgetbridge waits for 3 sleep + 3 steps answers with no timeout, so any ❌ among the first six explains its endless "Fetching activity data" |

### Debug overrides (connection card)

* **auto / V1 / V2**: force the frame header style (`FE EA 10 len` vs `FE EA 20+hi len`).
  Use it if the auto-detected version gets no answers.
* **Force 20-byte write chunks**: write frames in 20-byte pieces even if a larger MTU was
  negotiated.

### Log panel

At the bottom, always visible (tap the header to collapse). One line per event:

```
timestamp | dir | cmd | hex
16:02:11.384 | TX   | 0x31 SYNC_TIME           | FE EA 20 0A 31 6B 1B AE 03 08   (SYNC_TIME 2026-12-11T16:02:11, V2)
16:02:11.512 | RX~  | fragment                 | FE EA 20 06 6D 48
16:02:11.513 | RX   | 0x6D MEASURE_HR          | FE EA 20 06 6D 48
```

`TX`/`RX` are whole frames, `TX~`/`RX~` single GATT chunks/notifications, `GATT` reads and
notifications of standard characteristics, `INFO`/`WARN`/`ERR` connection events, timeouts
and decode problems. Unanswered requests show a `WARN TIMEOUT` line, and frames the band
sends unprompted show as `unsolicited frame`.

**Copy** puts it on the clipboard (last 200 kB), **Share** sends it as a text file,
**Save** writes the full log to a file you pick, **Clear** empties it.

## Code layout

```
app/src/main/java/com/bandprobe/
  band/                      <- no UI dependencies; copy this package into Budík
    MoyoungProtocol.kt       pure encode/decode: frames, chunks, reassembly, commands, alarms, battery, HR, steps
    CrpProtocol.kt           pure CRP (FDDA) framing, safe-command allowlist, HR/wear/firmware/sleep decoders
    MoyoungSleep.kt          pure sleep decoding: triples -> entries -> sessions/stage blocks
    MoyoungClient.kt         Android BLE: scan, connect, discovery, MTU, notifications,
                             serial GATT ops + serial command queue with timeouts/retries, Flows
    BleLog.kt                TX/RX/event log as StateFlow
  ui/                        Compose screen + ViewModel (probe-only)
app/src/test/java/com/bandprobe/band/   JVM unit tests with byte fixtures
docs/SNOOP.md                how to capture what Da Halo sends
tools/parse_snoop.py         decode Moyoung frames from a btsnoop / bug report
FINDINGS.md                  results table to fill in after testing on the band
```

`band/` only uses `android.bluetooth` in `MoyoungClient`; the protocol and sleep files are
plain Kotlin + `java.time` and are covered by unit tests.

## Safety

Classic commands are only ones that appear in Gadgetbridge's Moyoung driver. CRP commands were
first ported from PulseLoopAndroid; every one the app now sends to the LC116 was seen in a Da
Halo capture (2026-12-11), except the read-only `3/6` battery query. `CrpProtocol.encodeFrame` only encodes (group, cmd) pairs on an explicit
allowlist (`CrpCmd.ALLOWED`: set time, HR measure, find, firmware/battery queries, and
read-only history queries). Factory reset `3/0`, shutdown `3/1`, restart `3/14`, Gomore
group 7 and everything else are refused before anything is written, and the OTA
characteristics `FDD5`/`FDD6` are never written. There is **no** firmware/OTA, DFU, shutdown
(`0x51`), factory-reset or watch-face command anywhere in the app, and no free-form "send raw
bytes" box. If a feature is missing, capture what Da Halo sends
first (see [docs/SNOOP.md](docs/SNOOP.md)) and add exactly that.
