# Capturing what Da Halo sends (HCI snoop log)

Use this when a feature isn't in Gadgetbridge or doesn't work on the LC116. Android can log
every Bluetooth packet; we record Da Halo doing the action once, then decode the frames with
`tools/parse_snoop.py` and copy exactly what it sends.

**Done 2026-12-11** (alarm set, HR, find, sync; see FINDINGS.md). Still wanted: turning an alarm off,
deleting one, a one-shot alarm, and a sync after a night of wearing the band (sleep format).

**Original priority for the LC116: alarms.** The LC116 uses the CRP protocol (service `FDDA`), and no
public source has the CRP alarm command. One capture of Da Halo setting an alarm is all we
need. Best capture, in this order, noting the clock time of each step:

1. set alarm slot 1 to **07:15, Mon+Wed+Fri, on**, save
2. change it to **07:16**, save
3. turn it **off**, save
4. delete it (if Da Halo can)

Different minutes and days make each field easy to spot in the bytes.

**Also needed (2026-12-11 test):** the LC116 ignores the ring history commands (`2/14` sleep,
`2/6`, `2/15`, `2/37`) and gave no heart-rate value for `1/9`. So, in the same capture or a
second one, with the band **on the wrist and off the charger**:

5. pull down to sync in Da Halo (sleep/steps history)
6. start a heart-rate measurement in Da Halo and wait for the value
7. "find band", if Da Halo has it

## 1. Enable the snoop log

1. **Settings → About phone → tap "Build number" 7 times** to unlock Developer options.
2. **Settings → System → Developer options → "Enable Bluetooth HCI snoop log"**.
   On newer Android it's a list: choose **Enabled** (not "Filtered", which strips payloads).
3. **Toggle Bluetooth off and on**. Logging only starts after Bluetooth restarts.

## 2. Record the action

1. Force-stop Band Probe and Gadgetbridge so only Da Halo talks to the band.
2. Open Da Halo, wait until it shows the band as connected.
3. Do **one** action, and note the time, for example:
   - set one alarm (note slot, time, days), then turn it off again
   - start a heart-rate measurement
   - pull to sync (for sleep/steps)
4. Keep it short: one action per capture makes the frames easy to match.

## 3. Get the log off the phone

Easiest: **create a bug report**.

- Developer options → **Take bug report** → *Interactive* → wait for the notification → share
  the `.zip` to your computer.
- Or with adb: `adb bugreport bugreport.zip`

If Developer options has no "bug report" entry (some brands hide or rename it):

- Search Settings for **"bug report"**. In Developer options it's often just called **Bug
  report**, near the top, and it then asks *Interactive* / *Full*.
- **Samsung:** dial `*#9900#` (SysDump) → *Run dumpstate/logcat* → *Copy to sdcard*. The files
  land in the `log` folder of internal storage; send the whole folder or the `btsnoop_hci.log`
  inside it.
- **Xiaomi / Redmi / POCO:** dial `*#*#284#*#*`. A zip appears after a minute or two under
  `MIUI/debug_log` in internal storage.
- **With a computer:** enable USB debugging and run `adb bugreport bugreport.zip`.

The log is inside the zip (usually `FS/data/misc/bluetooth/logs/btsnoop_hci.log`).
`parse_snoop.py` finds it automatically, so you can pass the zip directly.

On some phones you can also pull it directly (rooted, or older Android):

```sh
adb pull /sdcard/btsnoop_hci.log
adb pull /data/misc/bluetooth/logs/btsnoop_hci.log
```

Afterwards, **turn the snoop log off** again (it keeps growing and contains everything you do
over Bluetooth).

## 4. Decode

```sh
python3 tools/parse_snoop.py bugreport.zip
python3 tools/parse_snoop.py btsnoop_hci.log
python3 tools/parse_snoop.py btsnoop_hci.log --all     # also raw ATT ops on every handle
```

Output: one line per reassembled frame. For the LC116 (CRP) it looks like:

```
# data-out handle: 0x0020, data-in handle: 0x0023 (from traffic heuristic)
15:00:00.000  TX  h=0x0020  9/2   FIND_DEVICE            01  [CRP]
15:00:00.003  RX  h=0x0023  3/3   Q_FIRMWARE             4D 4F 59 2D 52 31 4B 33 ...  [CRP]
```

and for a classic Moyoung band:

```
15:00:00.000  TX  h=0x0010  0x31 SYNC_TIME              68 A3 10 03 08  [V2]
```

`TX` = phone → band (writes to `FDD2` / `FEE2`), `RX` = band → phone (notifications on
`FDD3` / `FEE3`). CRP lines show `group/cmd`; names come from PulseLoopAndroid (CRP) or
Gadgetbridge (classic), and `?` means nobody knows the command yet: the alarm command will
show up as one of those.

The data handles are taken from GATT discovery if it's in the capture. Android usually caches
the GATT database, so it often isn't; the script then picks the handles whose traffic starts
with `FD DA` / `FE EA`. If that guesses wrong, pass `--out-handle` / `--in-handle` (see `--all`
output).

## 5. Add it to the app

Add the exact bytes as a new command in `band/CrpProtocol.kt` (LC116) or
`band/MoyoungProtocol.kt` (classic), with a comment saying it came from a Da Halo capture
(date, action), plus a unit test with the captured frame. For CRP, also add the (group, cmd)
to `CrpCmd.ALLOWED`, or it is refused. Never
add firmware/OTA, DFU, shutdown, factory-reset or watch-face commands, even if Da Halo sends
them.
