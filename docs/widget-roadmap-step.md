# Roadmap step for the widget: Band Probe link

Paste into the widget's ROADMAP.md (renumber as needed).

**Step: Band Probe link (heart rate + band buzzes).** Band Probe (Android app for the LC116
band) connects to the widget over the home network as described in `stream-link.md` (copy it
from the Band Probe repo, `docs/stream-link.md`).

1. Serve `/api/band/hello`, `/api/band/events` (long poll), `/api/band/hr`, `/api/band/sleep`
   on the LAN address as well as localhost. Require `X-Band-Token`; the token is set in
   `localhost:7777/config` (new field "Band Probe token"). Add a Windows Firewall rule for
   private networks only.
2. Events: queue with increasing ids; push `buzz` 2 on match found, `buzz` 1 at 10 s left in
   agent select when not locked, `buzz` 3 + long when the BRB/Break timer ends, `match`
   start/end with the Game scene, `stream` start/end with Starting Soon / Ending. Each trigger gets an on/off switch in the config page.
3. Heart rate: keep the last samples in memory, store them per match (timestamps) for the
   clipper. Show ❤️ BPM in the Game frame when a sample is newer than 10 s: port the design in
   Band Probe's `tools/heart_overlay.html` (pulsing heart at the real rate, colour by zone,
   60 s line). Then retire `mock_widget.py` as the overlay source in Streamlabs.
4. Sleep: store each night by `date`; show last night's score on the Lobby card.
5. Status line in the config page: "Band Probe: linked, last contact 21:03" / "not linked".
6. Test with Band Probe's `tools/mock_widget.py` turned around: the phone app itself, or curl
   with the token.

Later steps: Tofu lines on heart-rate spikes; clipper heart rate per round/death/clutch and a
tilt flag; win rate and RR after good vs bad nights.
