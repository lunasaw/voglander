# ONVIF Lab: Client / Server

The lab has two independent roles:

- **Server** emulates an ONVIF Media1 camera. It responds to WS-Discovery and SOAP, advertising a main and sub RTSP profile. It serves no video itself; point both profiles at your local FFmpeg/ZLMediaKit streams.
- **Client** acts as a VMS. It sends one Probe to a requested endpoint, or connects directly to a device service, reads camera information and Media1 services/profiles, then resolves the RTSP URI for each (or one selected) profile.

The lab is intended for loopback or an explicit, isolated IPv4 segment. It does not perform subnet scans. It does not simulate ONVIF Profile G, PTZ, Media2, or vendor-specific authentication and is not proof of hardware conformity.

Run commands from the Voglander backend repository root with Python 3.9+.

## Server role

```sh
python3 scripts/onvif-lab/server.py \
  --main-rtsp rtsp://127.0.0.1:8554/live/main \
  --sub-rtsp rtsp://127.0.0.1:8554/live/sub
```

The first stdout line is a JSON `ready` event with the assigned HTTP and UDP addresses. The loopback ports are allocated by the OS by default. Optional `--http-port` and `--discovery-port` arguments pin them. Stop with Ctrl-C or SIGTERM. The server writes sanitized JSON events for each discovery match and SOAP response, without request bodies, source URIs, or credentials.

For password testing set `ONVIF_LAB_PASSWORD` in the process environment and add `--username lab` to both server and client. Both use the ONVIF WS-Security UsernameToken PasswordDigest and reject an incorrect password. This is a synthetic device credential, not support for all camera authentication schemes.

## Client role

Use the UDP port and HTTP endpoint printed by the server:

```sh
python3 scripts/onvif-lab/client.py discover --host 127.0.0.1 --port 37020
python3 scripts/onvif-lab/client.py inspect --endpoint http://127.0.0.1:18081/onvif/device_service
python3 scripts/onvif-lab/client.py inspect --endpoint http://127.0.0.1:18081/onvif/device_service --profile sub
```

The first command sends a unicast WS-Discovery Probe to exactly that loopback endpoint. Empty discovery is a successful empty list. The second uses explicitly configured address instead of discovery. Returned URI query parameters are omitted for safe output. Profiles advertise H.264, 640×360 at 15 fps for main and 320×180 at 10 fps for sub; provide matching media when exercising the fixtures manually.

To use discovery multicast, set up a separate, isolated network where both processes and the media source can communicate. Start the server with `--bind PRIVATE_IPV4 --multicast` and use the client with `discover --host 239.255.255.250 --interface CLIENT_PRIVATE_IPV4`. Use a dedicated network; no discovery probes should be sent on a shared/public interface. A loopback smoke test alone does not validate multicast routing.

## Acceptance

```sh
python3 -m unittest discover -s scripts/onvif-lab -v
python3 scripts/onvif-lab/smoke.py --zlm-bin /path/to/MediaServer
```

The first runs both processes and checks WS-Discovery, the SOAP flow, wrong password, profile selection, and the empty discovery case. The second launches a loopback ZLMediaKit node and two FFmpeg synthetic sources, discovers the ONVIF endpoint with the independent client, resolves and actually decodes both profiles, independently calls ZLMediaKit's ONVIF URL resolver, then stops all child processes. It requires FFmpeg with libx264 and a ZLMediaKit binary built with ONVIF. Limit scope to an isolated test environment.
