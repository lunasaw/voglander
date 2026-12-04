# ONVIF device management and Lab

## Device model

The shared device list continues to use `tb_device`. An enrollment creates a stable `onvif-<uuid>` asset with existing agreement type 3 (ONVIF IPC). A small `tb_onvif_device` companion stores the chosen media node and ONVIF endpoint under the same ID suffix. Save/edit/remove are transactional; the GB28181 registration and channel flows stay separate. ONVIF rows open the ONVIF detail page; they do not report SIP heartbeat status or pretend that media profiles are GB28181 channels. A dual-protocol camera can be enrolled via both protocols; the app does not automatically merge identities by IP.

## Installation

- The SQLite startup migration is idempotent. Existing MySQL/PostgreSQL deployments run their respective non-destructive `sql/migration/<dialect>/1.0.12-onvif-devices.sql` before using the pages. Sign out/in after changing permissions or installing the menu.
- For manual enrollment and ONVIF requests, set `voglander.onvif.allowed-subnets` to the operator-approved IPv4 camera CIDRs (empty by default). Device, media and RTSP targets are constrained; configure egress rules for both the application and the ZLM node as defense in depth.
- On an approved camera LAN, enable `voglander.onvif.discovery-enabled=true` to allow the configured node to make a multicast discovery request. No subnet is scanned from UI input. Discovery and manual enrollment are separate operations.
- User permissions are `Media:Onvif:List` (view) and `Media:Onvif:Operate` (connect/manage/temporary preview).
- Lab Server is opt-in: set `voglander.onvif.lab-server-script` to the deployed absolute path to `scripts/onvif-lab/server.py`, and `voglander.onvif.lab-main-rtsp` / `voglander.onvif.lab-sub-rtsp` to local synthetic streams. For browser Lab using the integrated loopback server, allow its explicit `127.0.0.1/32` address on the dedicated test instance only. The simulator binds loopback and has one operator-owned process per application instance. See [simulator guide](../../../scripts/onvif-lab/README.md) for optional isolated multicast and credential tests.

## Scope and boundaries

Supports Media1 device information, profile selection, RTSP address resolution, and short-lived ZLM HTTP-FLV/WebRTC preview. Camera credentials are not persisted or put in app response, SSE or playback HTTP URLs. Every preview expires and may be closed sooner; a node also auto-closes unused proxies. The browser Lab reuses the existing SSE transport and shows a private actor-scoped protocol trace. The standalone Lab CLI provides independent WS-Discovery unicast and SOAP test modes.

This does not claim Media2, vendor-specific authentication, PTZ, device-side recording, mixed-network WS-Discovery or ONVIF certification. Use existing platform recording and player features for their independently verified scope.

## Discovery and playback options

- The scheduled discovery worker is opt-in by node using `voglander.onvif.auto-enroll-nodes=node-a,node-b`. It uses the same enrollment processor as the manual form, considers only allowed endpoints, checks the device before automatic creation, and is deduplicated by node and service address. `voglander.onvif.discovery-interval-ms` defaults to 300000; an absent response never writes an offline state. Cameras that require credentials can be enrolled manually.
- `tb_device.extend.onvif` stores a schema version, validated service endpoint and media-node ID; no account or password is persisted.
- Discovery uses ZLM's `searchOnvifDevice`. The optional **默认码流（ZLM）** action calls native `getStreamUrl` where `voglander.onvif.native-uri-enabled=true` is configured. Enable this only where the ZLM node has enforced camera-network egress, since it makes its own ONVIF/SOAP queries. For a specific Media1 profile the application validates and queries that same camera directly, then uses ZLM to pull the returned RTSP URI. Both paths reuse the existing platform preview player.

## Protocol boundary

The ONVIF wrapper is separate from GB28181: `OnvifSoap` handles the camera's Device and Media1 operations and WS-Security, `OnvifMedia` adapts ZLM discovery/default URI/preview leases, and `OnvifEnrollment` translates a verified result to the shared asset model. The standalone simulator is intentionally a test peer, not a production camera registration service. Product UI controllers use HTTP for commands and a shared actor-scoped SSE topic for Lab observations. The packages are not independently published as a Maven SDK by this change.
