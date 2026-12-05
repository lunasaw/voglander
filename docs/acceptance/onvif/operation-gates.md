# ONVIF device-operation release gates

This is a checklist, not a certification. Test an enrolled device from the unified device list, with separately controlled camera credentials and transport. Use synthetic media only. Test conditions and errors must not be reported as success. The same ONVIF camera may have multiple profiles; use the concrete profile token to select its media and controls.

| Operation | Pass requires | Do not count |
| --- | --- | --- |
| Discover, enroll, reconnect | Unknown candidate needs review; one scoped rule after approval; confirmed first probe, authentication failure without offline, interrupted network and recovery | Broadcast response alone or a SIP heartbeat |
| Live media | RTSP resolves from the selected profile; HTTP-FLV and WebRTC decode; switching and closing destroy the old preview | An API URL without decoded frames |
| PTZ | Current position/status, finite movement and explicit stop; read back actual position; create, list, call and delete a preset | A generic ACK with no state change |
| PullPoint events | Advertised service, create, actual simulated event, retrieve, renew and unsubscribe; no events accepted for released session | Human detection presented as camera motion alert, or acknowledging a request without an event |
| Device recording | Device capability; recording lifecycle when supported, time-window results on that device, decoded replay and stop; empty and outside ranges | An unrelated cloud clip or manually picked MP4 |
| Platform recording | Start ONVIF source egress, record via ZLM, finalize, list by approved camera/profile/range, decode archive and stop | Device Replay response used as evidence of platform recording |
| Person detection | Explicitly selected ONVIF source; genuine encoded synthetic input, frames delivered to generic person detector, persisted event(s) and visible playback/snapshot, negative empty case | Injected detections, face recognition, or an RTSP stream unrelated to detector input |
| Device configuration and audio | Test only declared supported services; write and re-read safe mutable fields; authorized fixture if testing reboot or backchannel | Faking vendor commands; changing real hardware |
| Compatibility scope | Separate local synthetic, same-LAN multicast, and vendor hardware tests | Calling a simulator-only result multi-vendor or ONVIF certified |

ONVIF does not have a universal one-to-one equivalent for SIP REGISTER/BYE, GB28181 position reports, device-specific arm/disarm or GB audio broadcast. Keep unsupported functions explicit and extensible; do not manufacture matching protocol commands.

Presence monitoring, when available, is opt-in via `voglander.onvif.presence-monitoring`. Default operation is a manual probe. A rejected identity/authentication is distinct from an unreachable connection. Probes use registered addresses; automatic probes require the device's explicitly confirmed enrollment and a matching saved rule. Status samples are in-memory; a restart returns them to “not checked” rather than making stale online claims.
