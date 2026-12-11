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

## Features (CRP)

Legend: ✅ works · ⚠️ partial · ❌ fails · ⬜ not tested yet

| # | Feature | Command(s) | Result | Notes | Sample frames |
|---|---|---|---|---|---|
| 0 | Connect + notifications | GATT, notify `FDD3`, `FDD1`, `2A19`, `2A37` | ✅ | 2026-12-11 17:37. Ready in 1.8 s, all 4 notifications on | |
| 1 | Read battery | read `0x2A19` | ✅ | 99 %, later 100 %. Band also pushes 2A19 about every 60 s | `GATT read 2A19 63` |
| 1b | CRP battery | `3/6` | ✅ | Reply `64 01 11`: 100 %, then 2 unknown bytes (`01` = charging?) | `RX FD DA 10 09 03 06 64 01 11` |
| 2 | Device info / firmware | read `0x180A`, CRP `3/3` | ✅ | **First real CRP reply: the framing is confirmed on the LC116** | `RX FD DA 10 14 03 03 4D 4F 59 2D 58 48 4C 32 2D 31 2E 30 2E 30` |
| 3 | Sync time | `1/1` | ⚠️ | Sent, no reply (expected for a set). Effect unverified | `TX FD DA 10 0B 01 01 63 C4 1B 6B 08` |
| 4a | Vibrate / find band | `9/2 01` | ❌ | No vibration (user, 2026-12-11), no reply frame | `TX FD DA 10 07 09 02 01` |
| 4b | Buzz ×5, 3 s gaps | `9/2 01` ×5 | ❌ | No vibration | |
| 5 | Live heart rate | `1/9 01` / `1/9 00`, `0x2A37` | ❌ | No value (user confirmed). 52 s, two starts: no `1/9` result, no 2A37, no `3/7` wear push. Possibly on the charger (battery 99 → 100 %): retest on the wrist | `TX FD DA 10 07 01 09 01` |
| 6 | Alarms (set/read/delete) | **unknown** | ❌ | No CRP alarm command known. Needs a Da Halo capture: see docs/SNOOP.md | |
| 7 | Sleep day 0 / 1 / 2 | `2/14 00..02` | ❌ | `2/14 00` unanswered in 10 s (probe) | `TX FD DA 10 07 02 0E 00` |
| 8 | Read-only probe | `3/3`, `3/6`, `2/37`, `2/6`, `2/15 00 00`, `2/14 00` | ⚠️ | Group 3 answers, **every group-2 (history) query is silent**. CRP rings answer these even when empty, so this firmware (XHL2) probably uses different history commands | |
| 9 | Steps push | notify `FDD1` | ⬜ | Format unknown, logged raw | |
| 10 | Alarm actually wakes me | | ⬜ | After the capture: strength/duration/repeats; can it be dismissed on the band? | |

Result of **Run fetch replica / CRP read-only probe** (2026-12-11 17:39):

```
✅ 3/3 firmware        → MOY-XHL2-1.0.0
✅ 3/6 battery         → 64 01 11
❌ 2/37 SpO2 support   → no reply in 10 s
❌ 2/6 HR interval     → no reply in 10 s
❌ 2/15 HR timeline    → no reply in 10 s
❌ 2/14 sleep day 0    → no reply in 10 s
```

## Notes

- So far the LC116 (firmware `MOY-XHL2-1.0.0`) only answers the group-3 queries (`3/3` firmware, `3/6`
  battery). The ring commands for find, HR measure and history do nothing. Both public sources
  for FDDA devices are about rings: PulseLoopAndroid and the closed, unmerged Gadgetbridge PR
  #6366 ("Da Ring" VRing R26, `MOY-R263-2.2.2`). That PR has the same HR/history opcodes and
  no find or alarm command. The LC116's commands have to come from a Da Halo capture.

- A screenless LC116 band speaking the same CRP protocol as the R11/R100 rings fits the vendor's
  SDK being shared across products. The command set still needs confirming on this unit.
