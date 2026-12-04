# Synthetic vision task acceptance

Target: isolated single-site deployment, explicitly enabled with the vision-task compose overlay. Use only generated fixtures and enrolled synthetic roles. Device management provides registration and historical position facts; the task page is the only trigger in this flow.

## What the acceptance exercises

- Five separate SIP UAs register, return Catalog items, and notify MobilePosition. Five corresponding independent FFmpeg streams are confirmed on ZLMediaKit. This task fixture uses local RTMP for the generated pixels; it does not replace the separate GB28181/RTP transport acceptance.
- A single online task scans all five fixture channels. Its idempotency key replays the same task identity without starting another scan. Each channel has its own verdict; only hits reach the persisted event map.
- A continuous task emits persisted rounds. The browser checks a real 640×360 WebRTC frame from the hit channel, disappearance after confirmed misses, then a new hit. Stop verifies no further events and a different task cannot read the batch.
- An archive search decodes the original clips. Five channel events retain the source timestamp, historical coordinates, original clip and seek position. The browser checks original-video replay from timeline clicks after database re-open.
- A separate YOLO person task can be restricted to one registered fixture channel and does not need a face template. Optional priority resampling refreshes a hit channel once within a continuous round; it does not create a separate recurring task or block cancellation.
- With a configured AMap JS key and same-origin proxy, the browser checks that the real walking API supplies geometry and that the page renders a segment. It never replaces a failed walking request with a straight line. The path is a route suggestion, not measured movement.

## Repeatable checks

1. Start the isolated stack with all required single-site overlays, a new SQLite database, the five fixture bindings, existing face assets, and the trusted local YOLO model.
2. Run `python3 deploy/single-site/tests/vision-tasks-e2e.py` with the initial test admin and SIP passwords set in the test environment (not checked into Git). The test is restricted to loopback.
3. Serve the matching frontend build and run `apps/web-antd/tests/vision-tasks-live-smoke.mjs` by passing its absolute path as `VOG_LIVE_SMOKE_PATH` before step 2. Run `apps/web-antd/tests/vision-tasks-smoke.mjs` after step 2. Set `VOG_EXPECT_MAP=1` to require real high-quality provider responses and at least one rendered route segment.
4. Record each scenario separately; screenshots show only synthetic camera data. No result here implies camera-vendor interoperability, a production deployment, or coverage of arbitrary person identification.
