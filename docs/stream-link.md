# Band Probe ↔ stream widget link

Band Probe (phone) talks to the stream widget (Go, on the PC) over the home network. Band Probe
is the client: it long-polls the widget for events and posts heart rate and sleep. The widget
never needs to reach the phone.

## Safety rules (Band Probe side, already built)

- Only one address, typed in the app, and only a private IP: `10.x`, `172.16–31.x`,
  `192.168.x`, `fc00::/7`, `fe80::/10`. Host names are refused (they could resolve anywhere).
  Checked when saving and again before every request (`StreamLinkProtocol.isPrivate`, tested).
- Redirects are never followed. Replies are read up to 64 KB.
- Every request carries `X-Band-Token: <16 hex chars>`, generated on the phone. The widget must
  answer `401` to anything without the right token.
- No analytics, nothing else goes out. The INTERNET permission exists only for this.

## What the widget serves

All under the widget's port (e.g. 7777). The widget must listen on the LAN address too, not
only `localhost`, at least for `/api/band/*`, and Windows Firewall must allow it on private
networks.

| Method + path | Body / query | Reply |
|---|---|---|
| `POST /api/band/hello` | `{"app":"band-probe","version":1,"bandConnected":true,"battery":80}` | `200 {"ok":true}` |
| `GET /api/band/events` | no `since` | right away: `{"events":[],"next":<latest id>}` |
| `GET /api/band/events?since=N&wait=25` | | events with `id > N`; if none, hold up to `wait` s (max 30), then `{"events":[],"next":N}` |
| `POST /api/band/hr` | `{"samples":[{"t":<epoch ms>,"bpm":123}],"battery":80,"worn":true}` every ~3 s while live heart rate runs | `200` |
| `POST /api/band/sleep` | once per night, see below | `200` (anything else: sent again after the next sync) |

### Events (widget → band)

```json
{"events":[
  {"id":12,"type":"buzz","count":2,"long":false,"reason":"Match found"},
  {"id":13,"type":"match","state":"start","map":"Haven"},
  {"id":14,"type":"match","state":"end"},
  {"id":15,"type":"stream","state":"start"}
],"next":15}
```

- `buzz`: `count` 1–3 short buzzes, then a 2 s buzz if `long`. At most one every 3 s; skipped
  if the band is busy or not connected. `reason` (≤ 60 chars) shows in Band Probe's log.
- `match`: `start` turns live heart rate on (even at night), `end` turns it off. Band Probe
  turns it off by itself after 2 h without an `end`, or when the link drops.
- `stream`: `start` keeps live heart rate on for the whole stream (for the overlay), `end` stops
  it. Off by itself after 8 h, or when the link drops. Band Probe also has its own switch
  ("Live heart rate for stream now") for when the widget doesn't send this.
- Ids only go up. Unknown types are ignored.

Suggested triggers (the widget already knows these moments):

| Moment | Event |
|---|---|
| Match found (queue pops) | `buzz` 2 |
| Agent select: 10 s left and not locked | `buzz` 1 |
| BRB / Break timer over | `buzz` 3 + `long` |
| Game scene starts / match ends | `match` start / end |
| Starting Soon scene / Ending scene done | `stream` start / end |

### Sleep (band → widget)

```json
{"date":"2026-12-12","asleepMin":544,"inBedMin":561,"efficiency":96,"inBed":"00:09","wokeUp":"09:30",
 "latencyMin":17,"score":79,"scoreLabel":"Good","stages":{"deep":190,"rem":112,"light":242,"awake":0},
 "lowestHr":55,"avgHr":73,"avgHrv":45,"fromBand":true}
```

`date` is the morning the night ended. Fields after `wokeUp` may be missing.

## What the widget/clipper can do with it

- **Game frame:** ❤️ live BPM (hide it when no sample for 10 s). `tools/heart_overlay.html` is a
  finished design to port to React: pulsing heart at the real rate, number orange from 120 and
  red from 145, a 60 s line. Samples arrive every second while live heart rate runs.
- **Tofu:** lines on spikes ("chat, 140 bpm on that 1v3").
- **Clipper reviews:** keep the samples with their timestamps; heart rate per round, death and
  clutch; a tilt flag when it stays high for several rounds; spikes as a clip signal.
- **Lobby:** last night's sleep score; win rate and RR after good vs bad nights.

## Testing without the widget, and an overlay until it has one

`python tools/mock_widget.py --token <token>` on the PC (port 7778, so it doesn't clash with the
widget) stands in for these endpoints: type `stream on`, `buzz 2`, `start Haven`, `end`; heart
rate and sleep from the phone are printed. It also serves the heart overlay at
`http://localhost:7778/overlay` (only to the PC itself) for a Streamlabs Browser Source.
