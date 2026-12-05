# ONVIF device management and Lab

## Device model

The shared device list continues to use `tb_device`. An enrollment creates a stable `onvif-<uuid>` asset with existing agreement type 3 (ONVIF IPC). A small `tb_onvif_device` companion stores the chosen media node and ONVIF endpoint under the same ID suffix. Save/edit/remove are transactional; the GB28181 registration and channel flows stay separate. ONVIF rows open the ONVIF detail page; they do not report SIP heartbeat status or pretend that media profiles are GB28181 channels. A dual-protocol camera can be enrolled via both protocols; the app does not automatically merge identities by IP.

## Installation

- A normal Maven build resolves `io.github.lunasaw:onvif-client:0.1.0` from [Maven Central](https://repo.maven.apache.org/maven2/io/github/lunasaw/onvif-client/0.1.0/), without a script or GitHub Packages credentials.
- To stage the separate Lab simulator, run `mvn -B -Ponvif-lab -pl voglander-web -am -DskipTests package`. The simulator is resolved from Maven Central and copied to `voglander-web/target/onvif-server.jar`; it is not embedded in the Spring Boot application. The two Docker builds use this same profile.

- The SQLite startup migration is idempotent. Existing MySQL/PostgreSQL deployments run their respective non-destructive `sql/migration/<dialect>/1.0.12-onvif-devices.sql` before using the pages. Sign out/in after changing permissions or installing the menu.
- For manual enrollment and ONVIF requests, set `voglander.onvif.allowed-subnets` to the operator-approved IPv4 camera CIDRs (empty by default). Device, media and RTSP targets are constrained; configure egress rules for both the application and the ZLM node as defense in depth.
- On an approved camera LAN, enable `voglander.onvif.discovery-enabled=true` to allow the configured node to make a multicast discovery request. No subnet is scanned from UI input. Discovery and manual enrollment are separate operations.
- User permissions are `Media:Onvif:List` (view) and `Media:Onvif:Operate` (connect/manage/temporary preview).
- Lab Server is opt-in: set `voglander.onvif.lab-server-jar` to the absolute path to the standalone Java simulator JAR, and `voglander.onvif.lab-main-rtsp` / `voglander.onvif.lab-sub-rtsp` to local synthetic streams. For browser Lab using the integrated loopback server, allow its explicit `127.0.0.1/32` address on the dedicated test instance only. The simulator binds loopback and has one operator-owned process per application instance. Use the [standalone simulator guide](https://github.com/lunasaw/Onvif-Proxy) for optional isolated multicast and credential tests. The earlier Python fixture is only a cross-implementation test peer.

## Scope and boundaries

Supports Media1 device information, profile selection, RTSP address resolution, and short-lived ZLM HTTP-FLV/WebRTC preview. Camera credentials are not persisted or put in app response, SSE or playback HTTP URLs. Every preview expires and may be closed sooner; a node also auto-closes unused proxies. The browser Lab reuses the existing SSE transport and shows a private actor-scoped protocol trace. The standalone Lab CLI provides independent WS-Discovery unicast and SOAP test modes.

This does not claim Media2, vendor-specific authentication, PTZ, device-side recording, mixed-network WS-Discovery or ONVIF certification. Use existing platform recording and player features for their independently verified scope.

## Discovery and playback options

- The scheduled discovery worker is opt-in by node using `voglander.onvif.auto-enroll-nodes=node-a,node-b`. It uses the same enrollment processor as the manual form, considers only allowed endpoints, checks the device before automatic creation, and is deduplicated by node and service address. `voglander.onvif.discovery-interval-ms` defaults to 300000; an absent response never writes an offline state. Cameras that require credentials can be enrolled manually.
- `tb_device.extend.onvif` stores a schema version, validated service endpoint and media-node ID; no account or password is persisted.
- Discovery uses ZLM's `searchOnvifDevice`. The optional **默认码流（ZLM）** action calls native `getStreamUrl` where `voglander.onvif.native-uri-enabled=true` is configured. Enable this only where the ZLM node has enforced camera-network egress, since it makes its own ONVIF/SOAP queries. For a specific Media1 profile the application validates and queries that same camera directly, then uses ZLM to pull the returned RTSP URI. Both paths reuse the existing platform preview player.

## Protocol boundary

The ONVIF wrapper is separate from GB28181: `OnvifSoap` adapts the standalone SDK to Voglander address policy and HTTP errors. The SDK handles Device and Media1 SOAP and WS-Security. The app caches only validated Media1 addresses for five minutes, not credentials, so a warm profile lookup makes one SOAP request. `OnvifMedia` adapts ZLM discovery/default URI/preview leases, and `OnvifEnrollment` translates a verified result to the shared asset model. The standalone simulator is intentionally a test peer, not a production camera registration service. Product UI controllers use HTTP for commands and a shared actor-scoped SSE topic for Lab observations. Voglander does not expose PTZ, events or device replay controls from the standalone SDK in this screen.

## End-to-end acceptance: released SDK 0.1.0

Test topology: independent Java camera simulator, FFmpeg synthetic encoded video, local ZLMediaKit, Voglander API with SQLite/Redis and the built web app in Chromium. The backend dependency and Lab executable were downloaded from the official [0.1.0 release](https://github.com/lunasaw/Onvif-Proxy/releases/tag/v0.1.0), SHA-256 checked and compared byte-for-byte against the packaged application dependency and simulator.

| Check | Evidence |
| --- | --- |
| Independent Java Client and Server | Unicast WS-Discovery, WS-Security and wrong-password rejection, Device and Media1, PTZ incl. stop/presets, PullPoint lifecycle and the read-only Replay fixture. See the [standalone acceptance report](https://github.com/lunasaw/Onvif-Proxy/blob/v0.1.0/docs/acceptance.md). |
| Browser Lab | Real SOAP operations are observed over the actor-scoped SSE stream. Client and Server actions are independently controlled; the Lab run itself creates no device rows. [Screenshot](evidence/lab.jpg) |
| Device management | Explicit manual enrollment creates an ONVIF IPC, existing type 3. The shared device list opens ONVIF details, duplicate returns 409, and deletion clears the device and the ONVIF companion entry. |
| Platform video | Main Media1 at 640 × 360 decoded in the browser over [HTTP-FLV](evidence/device.jpg) and [WebRTC](evidence/webrtc.jpg). Sub Media1 at 320 × 180 decoded over [HTTP-FLV](evidence/sub.jpg). Switching profiles closed the old preview lease via the actual UI. ZLM native default URI also returned the main profile. |
| Access and regression | Anonymous API 401; forbidden address rejected; actor-scoped SSE, playback controller, existing GB28181 media routing covered by 14 passing focused tests. Repeated cached lookup makes exactly one GetStreamUri request each. |

The playback test uses H.264 Baseline synthetic streams. Chromium's loopback ICE option is a test-lab setting, not a deployment requirement; production media nodes must advertise a reachable candidate. Vendor cameras, cross-subnet multicast and public-network TURN were not in this run. PTZ and PullPoint were validated at the SDK boundary, not added as Voglander device-page controls by this PR.

[Machine-readable result](evidence/result-0.1.0.json).

- “设备管理 → ONVIF 设备”使用原有 URL 与权限。SQLite 启动自动调整；已有 MySQL/PostgreSQL 使用对应方言的 `1.0.15-onvif-menu-placement.sql`。ONVIF Lab 仍归“协议验证 → ONVIF Lab”。
