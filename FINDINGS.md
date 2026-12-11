# LC116 findings

Fill in after testing on the real band. Paste sample frames from the log (`TX`/`RX` lines).

Unit: LC116, MAC `D9:D3:A7:41:71:55`, bought on Temu, vendor app Da Halo (MO YOUNG LIMITED).

## Device

| Field | Value |
|---|---|
| Manufacturer name (`0x2A29`) | |
| Detected protocol | V1 / V2 / unknown |
| Model (`0x2A24`) | |
| Firmware (`0x2A26`) | `MOY-…` |
| Software (`0x2A28`) | |
| Hardware (`0x2A27`) | |
| Negotiated MTU / chunk size | |
| Data-out `FEE2` write type | with response / without |
| Services seen (from log `INFO service …` lines) | |

## Features

Legend: ✅ works · ⚠️ partial · ❌ fails · ⬜ not tested yet

| # | Feature | Command(s) | Result | Notes | Sample frames |
|---|---|---|---|---|---|
| 0 | Connect + notifications | GATT | ⬜ | | |
| 1 | Read battery | read `0x2A19` | ⬜ | Gadgetbridge already read 99 % | |
| 2 | Device info / firmware | read `0x180A` | ⬜ | | |
| 3 | Sync time | `0x31` | ⬜ | Does the band answer? Verify via sleep/alarm times | |
| 4a | Vibrate / find band | `0x61` | ⬜ | How many buzzes, how long? | |
| 4b | Buzz ×5, 3 s gaps | `0x61` ×5 | ⬜ | Did all 5 arrive, or are repeats ignored while buzzing? | |
| 5 | Live heart rate | `0x6D 00` / `0x6D FF`, `0x2A37` | ⬜ | Time to first value; which source (0x6D or std profile)? | |
| 6a | Set alarm, legacy | `0x11` | ⬜ | Did it vibrate at the time? | |
| 6b | Set alarm, advanced | `0xB9 05 00` | ⬜ | Did it vibrate at the time? | |
| 6c | One-shot alarm | `0x11`/`0xB9`, no weekdays | ⬜ | | |
| 6d | Delete alarm slot | `0xB9 05 02` | ⬜ | | |
| 6e | Number of alarm slots | | ⬜ | GB default 3, some models 8 | |
| 7 | Read alarms | `0x21` → `0x21` or `0xB9 15` | ⬜ | Which response format? | |
| 8a | Sleep today | `0x32` | ⬜ | | |
| 8b | Sleep yesterday | `0x33 03` | ⬜ | | |
| 8c | Sleep day before | `0x33 04` | ⬜ | | |
| 8d | Sleep stages decoded | | ⬜ | Which stage codes appear (0 awake, 1 light, 2 deep, 3 REM)? Does it end with awake? | |
| 9 | GB fetch replica | `0x33 01..04`, `0x32`, `FEE1`, `0x37`, `0x35` | ⬜ | Which request is never answered (explains GB hang)? | |
| 10 | Steps today | read/notify `FEE1` | ⬜ | | |
| 11 | Alarm actually wakes me | | ⬜ | Vibration strength/duration/repeats; can it be dismissed on the band? | |

## Gadgetbridge "Fetching activity data" hang

Gadgetbridge's `FetchDataOperation` sends all requests at once and only finishes after it has
received 3 sleep answers (`0x32`, `0x33 03`, `0x33 04`) and 3 steps answers (`0x33 01`,
`0x33 02`, `FEE1` read). It has no timeout, so one missing answer means it hangs forever.

Result of **Run fetch replica**:

```
(paste here)
```

## Notes

-
