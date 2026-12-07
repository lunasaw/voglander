# Deterministic Tianyan integration fixture

Use only on an isolated, synthetic-enabled installation. No ingestion or seeding HTTP endpoint is provided.

- Start with `voglander.tianyan.enabled=true`, an explicit synthetic actor allow-list, the existing business-task runtime, and `voglander.tianyan.fixed-fixture-enabled=true`. SQLite migration is automatic; apply both incremental Tianyan scripts (`1.0.16` and `1.0.17`) on PostgreSQL/MySQL before enablement.
- Newly created tasks for Guangzhou (440100) freeze `UTC_REPLAY_V1`; default demo tasks elsewhere and existing tasks remain unchanged. Disabling the enrollment option does not change previously frozen tasks or their evidence.
- Seven samples, emitted in this order; source UTC is 2026-12-06. Receipt time, scheduler and media grant expiration still use actual wall time, not the fixture capture clock.

| Emission | UTC capture | Camera | Evidence |
| --- | --- | --- | --- |
| 1 | 12:00:00Z | A | Red still and 2s recording |
| 2 | 12:00:20Z | B | Blue still and 2s recording |
| 3 | 12:00:30Z | — | SOURCE_GAP; no coordinates or evidence |
| 4 | 12:00:40Z | C | Green still and 2s recording |
| 5 | 12:00:50Z | C | Green still; explicitly NO_RECORDING, no signed URL |
| 6 | 12:01:00Z | A | Yellow still and independent 2s recording |
| 7 | 12:00:15Z | B | Late purple still and recording; does not replace the newer blue B pointer |

Recordings and stills are generated synthetic colors with UTC stamps, not copies of live inputs. Asset mapping is a server-side enumerated key plus a durable binding to each scoped evidence ID. Opaque grant URLs do not encode filenames; the absence of an archive never falls through to a live feed or generic camera clip. The finite cassette stops emitting after its seven samples; the task can still be explicitly stopped. This profile is an integration fixture, not network camera, high-map or production capacity proof.
