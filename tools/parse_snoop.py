#!/usr/bin/env python3
"""
Print the Moyoung frames in an Android Bluetooth HCI snoop log.

Reads a btsnoop file (or an Android bug report .zip that contains one), finds the ATT
writes and notifications on the Moyoung data characteristics (0xFEE2 out, 0xFEE3 in),
reassembles them into frames and prints:

    time  dir  handle  cmd  name  payload

so we can see exactly what Da Halo sends to the band.

Usage:
    python3 tools/parse_snoop.py btsnoop_hci.log
    python3 tools/parse_snoop.py bugreport-....zip
    python3 tools/parse_snoop.py btsnoop_hci.log --all          # also print raw ATT ops
    python3 tools/parse_snoop.py btsnoop_hci.log --out-handle 0x0010 --in-handle 0x0012

Handles are found from GATT discovery in the capture if it is there (Android caches the
GATT database, so it often is not); otherwise from the traffic itself: the handle whose
writes start with FE EA is data-out, the one whose notifications start with FE EA is data-in.

Standard library only. Python 3.8+.
"""
import argparse
import datetime
import io
import struct
import sys
import zipfile
from collections import defaultdict

# Command names, from Gadgetbridge MoyoungConstants.java (for display only).
CMD_NAMES = {
    0x11: "SET_ALARM", 0x12: "SET_USER_INFO", 0x14: "SET_DOMINANT_HAND", 0x15: "SET_DISPLAY_FUNCTION",
    0x16: "SET_GOAL_STEP", 0x17: "SET_TIME_SYSTEM", 0x18: "SET_QUICK_VIEW", 0x19: "SET_WATCH_FACE",
    0x1A: "SET_METRIC_SYSTEM", 0x1B: "SET_LANGUAGE", 0x1C: "SET_OTHER_MESSAGE", 0x1D: "SET_SEDENTARY",
    0x1E: "SET_DEVICE_VERSION", 0x1F: "SET_HR_INTERVAL",
    0x21: "QUERY_ALARMS", 0x24: "QUERY_DOMINANT_HAND", 0x25: "QUERY_DISPLAY_FUNCTION", 0x26: "QUERY_GOAL_STEP",
    0x27: "QUERY_TIME_SYSTEM", 0x28: "QUERY_QUICK_VIEW", 0x29: "QUERY_WATCH_FACE", 0x2A: "QUERY_METRIC_SYSTEM",
    0x2B: "QUERY_LANGUAGE", 0x2C: "QUERY_OTHER_MESSAGE", 0x2D: "QUERY_SEDENTARY", 0x2E: "QUERY_DEVICE_VERSION",
    0x2F: "QUERY_HR_INTERVAL",
    0x31: "SYNC_TIME", 0x32: "SYNC_SLEEP_TODAY", 0x33: "SYNC_PAST_SLEEP_STEP", 0x34: "LAST_DYNAMIC_RATE",
    0x35: "PAST_HR_1", 0x36: "PAST_HR_2", 0x37: "MOVEMENT_HR", 0x38: "SET_WATCH_FACE_LAYOUT",
    0x39: "QUERY_WATCH_FACE_LAYOUT", 0x3A: "QUERY_SLEEP_ACTION",
    0x41: "SEND_MESSAGE", 0x42: "WEATHER_FUTURE", 0x43: "WEATHER_TODAY", 0x44: "MUSIC_INFO", 0x45: "WEATHER_LOCATION",
    0x51: "SHUTDOWN(!)", 0x52: "GSENSOR_CALIBRATION", 0x53: "RETURN_MAIN_SCREEN", 0x54: "SET_STEP_LENGTH",
    0x59: "QUERY_STEPS_CATEGORY",
    0x61: "FIND_BAND", 0x62: "FIND_PHONE", 0x63: "HS_DFU(!)", 0x64: "WEATHER_REQUEST", 0x66: "CAMERA",
    0x67: "PHONE_OPERATION", 0x68: "TRAINING_START_STOP", 0x69: "MEASURE_BP", 0x6B: "MEASURE_SPO2",
    0x6D: "MEASURE_HR", 0x6F: "ECG",
    0x71: "SET_DND_TIME", 0x72: "SET_QUICK_VIEW_TIME", 0x73: "SET_REMINDERS_TO_MOVE", 0x75: "SET_PERIOD",
    0x78: "SET_BREATHING_LIGHT", 0x7B: "MUSIC_STATE",
    0x81: "QUERY_DND_TIME", 0x82: "QUERY_QUICK_VIEW_TIME", 0x83: "QUERY_REMINDERS_TO_MOVE",
    0x84: "QUERY_SUPPORT_WATCH_FACE", 0x85: "QUERY_PERIOD", 0x88: "QUERY_BREATHING_LIGHT",
    0x94: "SET_POWER_SAVING", 0xA4: "QUERY_POWER_SAVING", 0xB2: "WORKOUT_V2", 0xB5: "SUNRISE_SUNSET",
    0xB9: "ADVANCED", 0xBB: "ADVANCED_CMD",
}

UUID_NAMES = {0xFEE1: "steps", 0xFEE2: "data-out", 0xFEE3: "data-in", 0x2A19: "battery", 0x2A37: "heart-rate"}

ATT_OPS = {
    0x0A: "READ_REQ", 0x0B: "READ_RSP", 0x12: "WRITE_REQ", 0x13: "WRITE_RSP", 0x52: "WRITE_CMD",
    0x1B: "NOTIFY", 0x1D: "INDICATE", 0x1E: "CONFIRM", 0x02: "MTU_REQ", 0x03: "MTU_RSP",
}

BTSNOOP_EPOCH_DELTA_US = 0x00DCDDB30F2F8000  # microseconds from year 0 to 1970


def hexs(b):
    return " ".join("%02X" % x for x in b)


# ------------------------------------------------------------------------------------------
# btsnoop reading
# ------------------------------------------------------------------------------------------

def open_capture(path):
    """Return the btsnoop bytes from a .log file or from inside a bug report .zip."""
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            names = [n for n in z.namelist() if "btsnoop" in n.lower() and not n.endswith("/")]
            if not names:
                sys.exit("no btsnoop file found inside %s" % path)
            names.sort(key=lambda n: z.getinfo(n).file_size, reverse=True)
            print("# using %s from the zip (largest of: %s)" % (names[0], ", ".join(names)), file=sys.stderr)
            return z.read(names[0])
    with open(path, "rb") as f:
        return f.read()


def read_records(data):
    """Yield (timestamp datetime, received: bool, hci_type, payload) for each record."""
    if data[:8] != b"btsnoop\x00":
        sys.exit("not a btsnoop file (bad magic). Android 'filtered' logs or .cfa files are not supported.")
    _version, datalink = struct.unpack(">II", data[8:16])
    if datalink not in (1001, 1002):
        sys.exit("unsupported btsnoop datalink type %d" % datalink)
    off = 16
    while off + 24 <= len(data):
        _orig, incl, flags, _drops, ts = struct.unpack(">IIIIq", data[off:off + 24])
        off += 24
        rec = data[off:off + incl]
        off += incl
        if len(rec) < incl:
            break
        try:
            when = datetime.datetime(1970, 1, 1) + datetime.timedelta(microseconds=ts - BTSNOOP_EPOCH_DELTA_US)
        except OverflowError:
            when = None
        received = bool(flags & 1)
        if datalink == 1002:  # H4: first byte is the packet type
            if not rec:
                continue
            hci_type, payload = rec[0], rec[1:]
        else:  # 1001: flags bit 1 says command/event (1) or data (0)
            hci_type = 0x02 if not (flags & 2) else (0x04 if received else 0x01)
            payload = rec
        yield when, received, hci_type, payload


def att_packets(records):
    """Reassemble ACL fragments into L2CAP frames and yield ATT PDUs: (time, received, conn, pdu)."""
    pending = {}  # (conn handle, direction) -> [time, expected len, bytearray]
    for when, received, hci_type, p in records:
        if hci_type != 0x02 or len(p) < 4:
            continue
        hf, acl_len = struct.unpack("<HH", p[:4])
        conn, pb = hf & 0x0FFF, (hf >> 12) & 0x3
        body = p[4:4 + acl_len]
        key = (conn, received)
        if pb in (0b00, 0b10):  # first fragment
            if len(body) < 4:
                continue
            l2_len = struct.unpack("<H", body[:2])[0]
            pending[key] = [when, l2_len, bytearray(body)]
        elif pb == 0b01 and key in pending:  # continuation
            pending[key][2] += body
        else:
            continue
        t, l2_len, buf = pending[key]
        if len(buf) >= l2_len + 4:
            del pending[key]
            cid = struct.unpack("<H", buf[2:4])[0]
            if cid == 0x0004:  # ATT
                yield t, received, conn, bytes(buf[4:4 + l2_len])


# ------------------------------------------------------------------------------------------
# Moyoung frame reassembly (same rules as FrameAssembler in the app)
# ------------------------------------------------------------------------------------------

def frame_length(b):
    if len(b) < 4 or b[0] != 0xFE or b[1] != 0xEA:
        return -1
    if b[2] == 16:
        hi = 0
    elif b[2] < 32:
        return -1
    else:
        hi = b[2] - 32
    n = (hi << 8) | b[3]
    return n if n >= 5 else -1


class Assembler:
    def __init__(self):
        self.buf = bytearray()
        self.expected = -1

    def push(self, data):
        """Return a list of ('frame', bytes) / ('drop', reason, bytes)."""
        out = []
        data = bytes(data)
        while data:
            if not self.buf:
                n = frame_length(data)
                if n < 0:
                    out.append(("drop", "no FE EA header", data))
                    return out
                self.expected = n
            elif frame_length(data) > 0:
                out.append(("drop", "new header before frame completed", bytes(self.buf)))
                self.buf = bytearray()
                continue
            take = min(self.expected - len(self.buf), len(data))
            self.buf += data[:take]
            data = data[take:]
            if len(self.buf) == self.expected:
                out.append(("frame", bytes(self.buf)))
                self.buf = bytearray()
        return out


def describe_frame(fr):
    cmd = fr[4]
    payload = fr[5:]
    style = "V1" if fr[2] == 16 else "V2"
    return "0x%02X %-22s %s  [%s]" % (cmd, CMD_NAMES.get(cmd, "?"), hexs(payload) or "(empty)", style)


# ------------------------------------------------------------------------------------------
# main
# ------------------------------------------------------------------------------------------

def parse_handle(s):
    return int(s, 0) if s else None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("capture", help="btsnoop_hci.log or bug report .zip")
    ap.add_argument("--out-handle", help="ATT handle of data-out (FEE2), e.g. 0x0010")
    ap.add_argument("--in-handle", help="ATT handle of data-in (FEE3), e.g. 0x0012")
    ap.add_argument("--all", action="store_true", help="also print every ATT write/notify/read on any handle")
    args = ap.parse_args()

    pdus = list(att_packets(read_records(open_capture(args.capture))))
    if not pdus:
        sys.exit("no ATT traffic found in the capture")

    # 1) Handles from GATT discovery (Read By Type responses for characteristic declarations).
    handle_uuid = {}
    for _t, received, _c, pdu in pdus:
        if received and pdu and pdu[0] == 0x09 and len(pdu) > 2:
            entry_len = pdu[1]
            for i in range(2, len(pdu) - entry_len + 1, entry_len):
                e = pdu[i:i + entry_len]
                if entry_len == 7:  # handle(2) props(1) value handle(2) uuid16(2)
                    value_handle, uuid16 = struct.unpack("<HH", e[3:7])
                    handle_uuid[value_handle] = uuid16

    out_h = parse_handle(args.out_handle)
    in_h = parse_handle(args.in_handle)
    for h, u in handle_uuid.items():
        if u == 0xFEE2 and out_h is None:
            out_h = h
        if u == 0xFEE3 and in_h is None:
            in_h = h

    # 2) Heuristic from traffic.
    if out_h is None or in_h is None:
        writes, notifies = defaultdict(int), defaultdict(int)
        for _t, received, _c, pdu in pdus:
            if len(pdu) >= 5 and pdu[3] == 0xFE and pdu[4] == 0xEA:
                h = struct.unpack("<H", pdu[1:3])[0]
                if not received and pdu[0] in (0x12, 0x52):
                    writes[h] += 1
                elif received and pdu[0] in (0x1B, 0x1D):
                    notifies[h] += 1
        if out_h is None and writes:
            out_h = max(writes, key=writes.get)
        if in_h is None and notifies:
            in_h = max(notifies, key=notifies.get)

    src = "GATT discovery" if handle_uuid else "traffic heuristic"
    print("# data-out handle: %s, data-in handle: %s (from %s)" % (
        "0x%04X" % out_h if out_h is not None else "?", "0x%04X" % in_h if in_h is not None else "?", src))
    if out_h is None and in_h is None:
        print("# No FE EA frames found. Use --all to look at the raw ATT traffic.")

    asm = {"TX": Assembler(), "RX": Assembler()}
    for t, received, conn, pdu in pdus:
        if not pdu:
            continue
        op = pdu[0]
        ts = t.strftime("%H:%M:%S.%f")[:-3] if t else "?"
        h = struct.unpack("<H", pdu[1:3])[0] if len(pdu) >= 3 else None
        value = pdu[3:]

        if args.all and op in ATT_OPS:
            name = UUID_NAMES.get(handle_uuid.get(h, 0), "")
            print("%s  %s  ATT %-9s h=0x%04X %-10s %s" % (
                ts, "RX" if received else "TX", ATT_OPS[op], h or 0, name, hexs(value)))

        if not received and op in (0x12, 0x52) and h == out_h:
            direction = "TX"
        elif received and op in (0x1B, 0x1D) and h == in_h:
            direction = "RX"
        else:
            continue
        for ev in asm[direction].push(value):
            if ev[0] == "frame":
                print("%s  %s  h=0x%04X  %s" % (ts, direction, h, describe_frame(ev[1])))
            else:
                print("%s  %s  h=0x%04X  !! dropped %d bytes (%s): %s" % (ts, direction, h, len(ev[2]), ev[1], hexs(ev[2])))


if __name__ == "__main__":
    main()
