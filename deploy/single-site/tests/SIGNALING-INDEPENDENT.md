# Independent device recheck

The built-in single-process SIP fixture uses separate endpoints, but both endpoints
share the JAIN-SIP stack and the Sip-Proxy dialog registry. Run a separate JVM for
the device to distinguish shared-stack behavior from the platform's wire behavior.
This recheck used the same Voglander build and Sip-Proxy 1.8.7 in both JVMs, not a
third-party device or hardware certification.

## Isolated setup

Start two instances with separate disposable SQLite and Redis instances. Both
instances use `prod,repo,inte` and the same SIP domain. In this run the platform
had HTTP 28181, SIP 15060, server enabled and lab/client disabled; the device
had HTTP 28182, SIP client 15071, lab/client enabled and server disabled. Bind
all listeners to loopback. Give the device a distinct GB28181 ID and register to the
platform explicitly via the device's `POST /api/v1/lab/client/register` with
`serverIp`, `serverPort`, `serverId`, and `transport: "UDP"`. Push a one-channel
catalog from the device. Use different media ports from any other rehearsal
stack. For ZLM relay mode an isolated test hook must deliver stream registration
to both JVMs, because the device waits for its own hook event before starting RTP.
Do not enable the simulator, test subscription tick, or hook fan-out in production.

1. In the platform, enable `MOBILE_POSITION` with
   `PUT /api/v1/device/subscription/toggle`. For a bounded recheck only,
   configure `gateway.gb28181.subscription.default-expires=60` and
   `gateway.gb28181.subscription.refresh-interval-ms=1000`.
2. Compare the initial Call-ID and 200 with the next incoming device SUBSCRIBE
   and advancing CSeq. Disable the same subscription. Check both sides:
   distinguish gateway dispatch from successful lease application. A true
   platform dispatch return is not a substitute for the device applying
   refresh/unsubscribe.
3. Start a live stream on the fixture channel and check the INVITE 200 and ACK.
   Stop on the platform. Compare the platform's BYE, the device's incoming BYE
   and the platform's 200 for the original dialog. If media fails to establish,
   the timeout rollback also exercises the SIP BYE path; label the two cases separately.

## Observed results

| Check | Independent device result |
| --- | --- |
| Location subscription establishment | Passed: device recorded the initial request, then the platform received SIP 200 with its Call-ID. |
| Location subscription renewal and cancellation | Wire dispatch passed: the platform sent same-dialog SUBSCRIBE and the separate device received it at increasing CSeq. Application did **not** pass: Sip-Proxy's device request processor dropped bodyless in-dialog SUBSCRIBE; the simulated lease remained at its original sequence and expiry. The platform's accepted dispatch should not be interpreted as a device-side confirmation. |
| INVITE, ACK and rollback BYE | Passed on wire: device received ACK and BYE for the established INVITE Call-ID; platform received BYE 200. This run used the timeout rollback, because the relay hook reached only the platform and not the device. |
