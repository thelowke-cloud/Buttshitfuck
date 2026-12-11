# Capturing what Da Halo sends (HCI snoop log)

Use this when a feature isn't in Gadgetbridge or doesn't work on the LC116. Android can log
every Bluetooth packet; we record Da Halo doing the action once, then decode the frames with
`tools/parse_snoop.py` and copy exactly what it sends.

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

Output: one line per reassembled Moyoung frame:

```
# data-out handle: 0x0010, data-in handle: 0x0012 (from traffic heuristic)
15:00:00.000  TX  h=0x0010  0x31 SYNC_TIME              68 A3 10 03 08  [V2]
15:00:00.004  RX  h=0x0012  0x21 QUERY_ALARMS           01 01 02 1E 06 00 00 3E  [V2]
```

`TX` = phone → band (writes to `FEE2`), `RX` = band → phone (notifications on `FEE3`).
`[V1]`/`[V2]` is the header style Da Halo used. Command names come from Gadgetbridge; `?`
means a command Gadgetbridge doesn't know.

The data handles are taken from GATT discovery if it's in the capture. Android usually caches
the GATT database, so it often isn't; the script then picks the handles whose traffic starts
with `FE EA`. If that guesses wrong, pass `--out-handle` / `--in-handle` (see `--all` output).

## 5. Add it to the app

Add the exact bytes as a new command in `band/MoyoungProtocol.kt`, with a comment saying it
came from a Da Halo capture (date, action), plus a unit test with the captured frame. Never
add firmware/OTA, DFU, shutdown, factory-reset or watch-face commands, even if Da Halo sends
them.
