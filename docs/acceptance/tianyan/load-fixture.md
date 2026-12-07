# 50-camera synthetic event load

The regular fixture retains A/B/C/D. This opt-in publisher emits events from
those four plus `LOAD-005` through `LOAD-050`, an illustrative coordinate
grid in the two existing simulated cities. It exposes no ingest endpoint,
live camera, player, inference worker, plate/person matching, or event media.
Its data is confined to one explicitly enrolled actor, and does not expand
any tracking task's A/B/C/D camera selection.

Example isolated configuration (options to pass to the backend):

```text
--voglander.tianyan.enabled=true
--voglander.tianyan.actor-ids=1,2
--voglander.tianyan.load-fixture-enabled=true
--voglander.tianyan.load-fixture-owner=1
--voglander.tianyan.load-fixture-run=LOAD-001
--voglander.tianyan.load-fixture-rounds=360
--voglander.tianyan.load-fixture-period-ms=5000
--voglander.tianyan.load-fixture-initial-delay-ms=25000
```

The default is off. When explicitly enabled the default is one round, each
round atomically inserting 50 event rows and 50 durable Feed rows in camera
order. The fixed delay is measured after the prior batch completes. Delay
limits: initial 0–120 s, fixed 1–60 s; workloads above 20 rounds require at
least 5 s between rounds, and the maximum is 360 rounds (18,000 events per
run). Budget limits make a 30-minute acceptance workload representable; they
do not claim that it has been executed or passed. Set the initial delay to
leave time for connecting observers before the first round.

Reuse the same run tag on restart to continue without republishing committed
rounds; select another explicitly configured numeric tag for a new run in a
disposable environment. Snapshots can filter `kind=LOAD_FIXTURE`; titles show
run, round, and synthetic camera. No evidence ID or play URL is attached.
Already persisted fixture events remain historical when the publisher is
disabled, under normal actor authorization and feed retention.
