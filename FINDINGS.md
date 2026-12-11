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
| Manufacturer name (`0x2A29`) | |
| Software (`0x2A28`) | |
| Serial (`0x2A25`) | |
| CRP firmware (`3/3`) | `MOY-…` |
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
| 0 | Connect + notifications | GATT, notify `FDD3`, `FDD1`, `2A19`, `2A37` | ⬜ | Previous build stopped at "FEEA not found" | |
| 1 | Read battery | read `0x2A19` | ⬜ | Gadgetbridge already read 99 % | |
| 2 | Device info / firmware | read `0x180A`, CRP `3/3` | ⬜ | | |
| 3 | Sync time | `1/1` | ⬜ | Any reply? Verify via sleep times | |
| 4a | Vibrate / find band | `9/2 01` | ⬜ | How many buzzes, how long? | |
| 4b | Buzz ×5, 3 s gaps | `9/2 01` ×5 | ⬜ | Did all 5 arrive? | |
| 5 | Live heart rate | `1/9 01` / `1/9 00`, `0x2A37` | ⬜ | Time to first value; which source? Any `3/7` wear-state push? | |
| 6 | Alarms (set/read/delete) | **unknown** | ❌ | No CRP alarm command known. Needs a Da Halo capture: see docs/SNOOP.md | |
| 7 | Sleep day 0 / 1 / 2 | `2/14 00..02` | ⬜ | Stage codes seen? Dates right (20:00 turnover)? | |
| 8 | Read-only probe | `3/3`, `3/6`, `2/37`, `2/6`, `2/15 00 00`, `2/14 00` | ⬜ | Is all-day HR off (interval 0)? | |
| 9 | Steps push | notify `FDD1` | ⬜ | Format unknown, logged raw | |
| 10 | Alarm actually wakes me | | ⬜ | After the capture: strength/duration/repeats; can it be dismissed on the band? | |

Result of **Run fetch replica / CRP read-only probe**:

```
(paste here)
```

## Notes

- A screenless LC116 band speaking the same CRP protocol as the R11/R100 rings fits the vendor's
  SDK being shared across products. The command set still needs confirming on this unit.
