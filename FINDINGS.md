# LC116 findings

Fill in after testing on the real band. Paste sample frames from the log (`TX`/`RX` lines).

Unit: LC116, MAC `D9:D3:A7:41:71:55`, bought on Temu, vendor app Da Halo (MO YOUNG LIMITED).

## Device

From the first Band Probe connect log, 2026-12-11 17:24 (4 attempts, all identical):

| Field | Value |
|---|---|
| Protocol family | **CRP** (service `FDDA`); **no** classic Moyoung `FEEA` |
| Services seen | `1800`: 2A00(R) · `1801`: 2A05(I) · `180D`: 2A37(N), 2A38(R) · `180F`: 2A19(RN) · `180A`: 2A25(R), 2A28(R), 2A29(R) · `FDDA`: FDD1(RN), FDD2(w), FDD3(N), FDD4(R), FDD5(w), FDD6(N) |
| Negotiated MTU / chunk size | 517 / 514 |
| Write type (`FDD2`) | write without response |
| Manufacturer name (`0x2A29`) | `MOYOUNG-V2` |
| Software (`0x2A28`) | `MOY-XHL2-1.0.0` |
| Serial (`0x2A25`) | `E7C96514` |
| CRP firmware (`3/3`) | `MOY-XHL2-1.0.0` (same as 2A28) |
| Model / firmware / hardware revision | not present (no 2A24/2A26/2A27) |

### Why Gadgetbridge hung on "Fetching activity data"

Gadgetbridge treats the LC116 as a classic Moyoung band. The battery worked because it is the
standard `0x2A19` read. Every Moyoung command goes to `FEE2`, which this band doesn't have, so
nothing is ever answered. `FetchDataOperation` waits for 3 sleep and 3 steps answers with no
timeout, so it waits forever.

## Da Halo capture (2026-12-11, 17:54–18:06)

HCI snoop from a Nothing Phone bug report, decoded with `tools/parse_snoop.py`. Times are local.

| What | Frames (TX → RX) | Meaning |
|---|---|---|
| Handshake | `1/41 00` → `00 01`; `1/41 01 08 <8 ASCII digits>` → `01 01` (old key), `1/41 02` (no reply), `1/41 01 08 <other 8 digits>` → `01 00` | Key check. **Band Probe never sent this, which explains the silence.** The key is kept on the phone, not in this repo |
| Set time | `1/1 5B C8 1B 6B 08` | Same format as ours (unit test matches byte for byte) |
| Alarm list | `9/1 03` → `03 00` (no alarms) | |
| Set alarm 07:15 Mon/Wed/Fri | `9/1 00 00 01 02 07 0F 00 00 AA` → `03 01 00 01 02 07 0F 00 00 AA` | op 00 + classic 8-byte body {slot, on, repeat 2, h, m, 0, 0, mask}; mask = Mon 02 + Wed 08 + Fri 20 + bit 7 |
| Change to 07:16 | `9/1 00 00 01 02 07 10 00 00 AA` → list | |
| Heart rate | `1/9 01` → 28 s later `1/9 5C` (92 bpm) | Same command as ours |
| Find | `9/2 01`, 3.5 s later `9/2 00` | Same as ours, plus an explicit off |
| Sync | polls `7/4`, `7/7`, `7/8` (all zeros), `2/15 <day> <page>` HR timeline (has values), `2/13`, `2/18`, `2/19` | No `2/14`. Sleep format still unknown (no night recorded yet) |
| Wear state | `3/7 00` then `3/7 01` pushed | Band put on |

Second capture (same day, 18:46–18:52, Da Halo settings):

| What | Frames (TX → RX) | Meaning |
|---|---|---|
| Vibration strength | `9/0 01` → `01 02`; `9/0 00 03` (no reply); later `9/0 01` → `01 03` | Query / set the vibration level. Was 2, Da Halo set 3 |
| Unknown setting | `1/5 01 A0`, then `1/5 00 A0` | On/off + 160. Maybe a high-heart-rate alert at 160 bpm |
| Unknown setting | `1/4 01 0A 16 3C 32`, then `1/4 00 …`; query `2/4` → `00 0A 14 3C 32` | On/off + 10, 22 (was 20), 60, 50. Maybe a sedentary reminder (10–22 h, every 60 min) |
| SpO2 measure | `1/11 01` → 43 s later `1/11 61` | 97 % |
| Stress measure | `1/14 01` → 31 s later `1/14 2D` | 45 |
| HRV | `1/10` → `FF FF` | no reading |

Not captured: turning an alarm off, deleting an alarm, a one-shot alarm, a night of sleep.

## Features (CRP)

Capture times are Prague time (UTC+1). `parse_snoop.py` prints the computer's local zone: run it with `TZ=Europe/Prague`.

Legend: ✅ works · ⚠️ partial · ❌ fails · ⬜ not tested yet

| # | Feature | Command(s) | Result | Notes | Sample frames |
|---|---|---|---|---|---|
| 0 | Connect + notifications | GATT, notify `FDD3`, `FDD1`, `2A19`, `2A37` | ✅ | Ready in 1.8 s | |
| 0b | Key handshake | `1/41` | ✅ | 18:37: `00 01`, then `01 00`. Everything below works only after it | `RX FD DA 10 08 01 29 01 00` |
| 1 | Read battery | read `0x2A19`, `3/6` | ✅ | `3/6` → `64 01 11` | |
| 2 | Device info / firmware | `0x180A`, `3/3` | ✅ | `MOY-XHL2-1.0.0` | |
| 3 | Sync time | `1/1` | ⚠️ | No reply (same in Da Halo). Effect unverified | |
| 4 | Vibrate / find | `9/2 01` … `9/2 00` | ⬜ | Sent after the handshake (3.5 s and 1.5 s holds). Did it vibrate? Does Hold 15 s buzz throughout? | `TX FD DA 10 07 09 02 01` |
| 5 | Live heart rate | `1/9 01`; `2A37` | ✅ | ~16 s after start, 2A37 streams bpm once a second (`06 44` = 68), then `1/9 <bpm>` ends the measurement ~12 s later. The app re-triggers, so it runs continuously. Stop → `1/9 FF` | `RX FD DA 10 07 01 09 44` |
| 6a | Set weekly alarm | `9/1 00 …` | ⚠️ | Band stores it and returns the list (slot 1 18:41 / 18:42 Mon–Fri, mask `BE`). Did it vibrate at 18:41/18:42? | `TX FD DA 10 0F 09 01 00 01 01 02 12 2A 00 00 BE` |
| 6b | Read alarms | `9/1 03` | ✅ | Returned Da Halo's 07:16 Mon/Wed/Fri alarm | `RX … 09 01 03 01 00 01 02 07 10 00 00 AA` |
| 6c | Alarm off | `9/1 00` with enabled 0 | ✅ | 19:04 (app): `9/1 00 01 00 02 12 2A 00 00 BE` → list shows slot 1 off; same for slot 0 | `RX … 03 02 01 00 02 12 2A …` |
| 6d | Delete / one-shot | | ❌ | Not captured; refused by the app | |
| 6e | Vibration strength | `9/0` | ✅ | Read back 3. Alarm at 19:07 felt better at 3 than at 2 ("weird and soft"). Is anything above 3 possible? Da Halo never sent more than 3 | `RX FD DA 10 08 09 00 01 03` |
| 6f | Vibration range | `9/0 00 01..05` | ✅ | 19:25: 1 accepted (reads back 1). 4 and 5 ignored (read back stays 3). **Range 1–3, 3 is the maximum** | `TX 09 00 00 05` → `RX 09 00 01 03` |
| 7 | Sleep | `7/4`, `7/7`, `7/8` | ✅ | All zeros until the first recorded night. When the sleep ended the band pushed `7/4` by itself. `7/4` = 30 × u32 sleep start times (newest in slot 29). `7/7` = 13 B: `[u32 ? (0)] [u32 start] [u32 end] [u8 ? (0)]`, times in the `1/1` set-time encoding (local time as GMT+8 epoch). Start/end matched the per-minute log to within 2 min. `7/8` (40 B) stayed zeros | `RX 07 07 00 00 00 00 <start> <end> 00` |
| 7p | Sleep summary | `7/5 [slot]` | ✅ | Da Halo sends it with the `7/4` slot (`1D` = 29). Reply 22 B: `[slot] [01] [u32 start] [u32 end] [f32 minutes asleep] [f32 efficiency 0..1] [00 00 00 00]`; efficiency = asleep / (end − start) | `TX 07 05 1D` |
| 7q | Sleep stages | `7/6 [slot]` | ✅ | Reply `[slot]` + `(stage, hour, minute)` triples: each stage starts then and runs to the next; the last (awake) is the end. Stage codes as Gadgetbridge's Moyoung driver: 0 awake, 1 light, 2 deep, 3 REM (confirmed against Da Halo: same minutes asleep, time in bed and REM; Da Halo rounds efficiency down and does not count the awake time before falling asleep as "Awake") | `TX 07 06 1D` → `RX 1D 00 hh mm 01 hh mm …` |
| 7s | Sleep score | — | 🟡 | Da Halo shows a 0–100 "sleep quality score" it says is based on the Pittsburgh Sleep Quality Index; it is computed in the app, not read from the band. Band Probe's version (`SleepScorer`) scores six PSQI-style parts 0–3 and takes 4.2 points per point; fitted to one night (Da Halo: 79 Good, Timing Poor), needs more nights to confirm | — |
| 7r | Seen in Da Halo's sync, not decoded | `2/9`–`2/11`, `2/20 00`, `2/21`–`2/26`, `2/32`, `2/38`–`2/44`, `2/48`, `2/51`, `2/55 00`, `2/56 00`, `5/7`, `5/11`, `7/10`–`7/15`, `10/0`, `10/11` | ⬜ | Captured 12 Dec 09:35, not used | |
| 7b | SpO2 spot | `1/11 01` → `1/11 <percent>` | ✅ | 19:45: 97 % after 45 s (Da Halo: 43 s). No stop command captured; values outside 70–100 count as no reading | `RX FD DA 10 07 01 0B 61` |
| 7c | Stress spot | `1/14 01` → `1/14 <score>` | ✅ | 19:47: 35 after 31 s (Da Halo: 31 s). 0 and > 100 count as no reading | `RX FD DA 10 07 01 0E 2D` |
| 7d | HR log | `2/15 <day> <page>` | ✅ | 19:45 sync: page 1 slot 34 (14:50, band put on) to slot 91 (19:35, last full slot before 19:45), 55 values 65–119 bpm. Day 0 = today … 6 (Da Halo asks 0–6). 146-byte reply = `[day, page]` + 144 five-minute slots; days with no log answer just `[day, page]` (2 bytes, seen for days 1–6) | `RX 02 0F 03 00` |
| 7e | HRV log | `2/16 <day 0..6> <page 0..3>` | ✅ | 4 pages × 72 u16 LE = 288 values, one per 5 min (the band fills a slot every 5 or 30 min, set with `1/7`). Overnight values 30–60, so most likely RMSSD in ms. Read as bytes before 12 Dec (wrong: every value split in two) | `RX 02 10 00 01 27 00 34 00 …` |
| 7f | Per-minute log | `2/19 <day 0..6> <page 0..7>` | ⚠️ | 8 pages × 180 = 1440 minutes. Starts at 14:56 (band put on), ends at capture time. Bytes mostly `0x80`–`0x94` (bit 7 set), a few without. Meaning unknown (activity? worn?). Stored raw | `RX 02 13 00 05 94 93 94 …` |
| 7g | Half-hour log | `2/18 <day 0..6>` | ⚠️ | 48 × u16 LE. 14:30–18:30 filled, total 3509: not steps (~900 at that time). Stored raw | `RX 02 12 00 … 0D 03 AA 02 9E 04 …` |
| 7h | Day summary | `2/13 <day 0..6>` | ⚠️ | 16 bytes = 4 × u32 LE. Guess: steps (388 → 922 → 2029), active time in ms (always a multiple of 10 s: 260 000 → 1 650 000), 0, kcal × 1000 (61 774 → 135 943). Stored raw | `RX 02 0D 00 9A 03 00 00 70 64 08 …` |
| 7i | Feature list? | `2/29` | ⚠️ | 20 bytes `00 01 02 … 0E 0F 11 1F 0D 2D 80`. Stored once | |
| 7j | Sedentary reminder (band) | `1/4 [on, from, to, 3C, 32]`; read `2/4` | ⬜ | Captured 18:47 and 22:25: on/off, 10:00–22:00 (Da Halo moved 20 → 22), every 60 min, 50 steps (guess). The app changes on/off and the hours only | `TX 01 04 01 0A 16 3C 32` |
| 7k | High HR alert (band) | `1/5 [on, bpm]`; read `2/5` | ⬜ | Captured 22:25: on at 160, 161, off. The app allows 100–200 | `TX 01 05 01 A1` |
| 7l | HRV auto interval | `1/7 [n]`; read `2/7` | ⚠️ | `06` until 18:49, then `01`. The 2/16 log went from every 30 min to every 5 min at ~18:45: n × 5 min. Only 1 and 6 allowed | `TX 01 07 01` |
| 7n | User profile | `1/0 [height cm, weight kg, age, sex, step length cm]` | ⬜ | Da Halo sends it on every connect. Changing a profile field in Da Halo sends a new 1/0 at once. Classic Moyoung has the same first 4 bytes. Sex: 0 = male, 1 = female (confirmed against Da Halo's profile screen; Gadgetbridge's comment agrees, its code has them swapped). No query seen, so the app keeps the profile itself. (Values not recorded here: personal) | |
| 7o | Vibration off | `9/0 00 00` | ⬜ | Level 0 = off ("yes" from the user, 22:25:07) | `TX 09 00 00 00` |
| 7m | Not decoded yet | `1/10 01` / `00` (HRV spot: start/stop, band pushes `1/10 FF FF` = no reading, also by itself every ~15–60 min), `1/33 00` (×3, 22:24:54), `1/33 00` may be the goal screen (user's guess) | ⬜ | | |
| 8 | Read-only probe | `3/3`, `3/4`, `3/6`, `2/6`, `2/15 00 01`, `9/1 03`, `7/4` | ⬜ | | |
| 9 | Steps push | notify `FDD1` | ✅ | Every ~1 s while walking: steps, metres, kcal as 3× LE uint24, like classic `FEE1` | `6E 03 00 4C 02 00 30 00 00` = 878 steps, 588 m, 48 kcal |
| 10 | Alarm actually wakes me | | ⚠️ | 18:42 and 19:07 alarms rang. Stops by itself after a few buzzes; no dismiss on the band. Too easy to sleep through on its own | |
| 11 | Phone-driven wake-up | `9/2` loop until FDD1 steps +20 or `3/7 00` | ✅ | 19:19: both runs stopped by walking: 3 s/12 s pattern after 22 s, 5 s/2 s after 28 s. Steps are counted and pushed even while buzzing. The pedometer holds back the first ~8–10 steps, then releases them at once (1064 → 1074, 1097 → 1105). The 19:15 run got no steps in 60 s: cause unknown | `notify FDD1 32 04 00 …` = 1074 |

### Before the capture (2026-12-11 17:37, no handshake)

Only group 3 answered (`3/3` firmware, `3/6` battery). Find, HR and all group-2 queries were
ignored.

Probe result before the handshake (2026-12-11 17:39):

```
✅ 3/3 firmware        → MOY-XHL2-1.0.0
✅ 3/6 battery         → 64 01 11
❌ 2/37 SpO2 support   → no reply in 10 s
❌ 2/6 HR interval     → no reply in 10 s
❌ 2/15 HR timeline    → no reply in 10 s
❌ 2/14 sleep day 0    → no reply in 10 s
```

## Notes

- The LC116 (firmware `MOY-XHL2-1.0.0`) speaks CRP but gates most commands behind the `1/41` key
  handshake. Its alarm command `9/1` isn't in PulseLoopAndroid or Gadgetbridge PR #6366. That PR
  read the `9/1 03` alarm query as a "sport type"; that reading looks wrong.
