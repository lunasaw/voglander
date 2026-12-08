# Startup analysis, runtime settings and Beijing/Shanghai acceptance

Local Mac (ARM64 Docker Desktop) verification, December 8, 2026. This is a single laptop with two native ZLMediaKit processes; it does not certify physical cross-region network behavior.

- Stock isolated Compose booted from empty volumes with eight healthy services. The registry showed exactly the two product nodes; the separate GB28181 protocol lab was not counted.
- Beijing and Shanghai both delivered three independently advancing native keepalives, approximately 10 seconds apart, to the synchronous peer-checked endpoint. Both participated in the real management API; native node identities and their distinct RTC ports (18000, 18001) were verified. No synthetic heartbeat writes were used.
- Chrome verified startup analysis, the absence of the enable-samples control, actual node preparedness, the authorized isolated lab's configured state, both topology entries, and the sessions/audit view. The protocol lab setting was changed in the browser, read from the isolated lab's SQLite K/V store, retained after a restart, and restored.
- Application SQLite snapshots were made read-only against the prior live volumes and passed integrity checks. A separate non-egress stack upgraded copied site and lab data (one additive settings table each) with core user, device and channel counts unchanged. The prior exact application images then booted the restored copies. No copied database was written to the existing production volumes.
- The verified candidate was switched to the existing loopback entrance on 18080 with the original volumes retained. Browser login and both live nodes' continuing keepalives passed. The existing three stable device records matched before and after the switch. Previous images and database snapshots were retained for rollback.

Regional dispatch stays disabled by default. High-load media, real cross-region connectivity and a production AMap-provider acceptance are not part of this report.
