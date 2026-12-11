# Managed Voglander cascade attempt proof (draft, not enabled)

The 1.0.28 migration and CascadeAttemptStore provide immutable attempt/resource
binding plus revision CAS. They neither stop media nor delete regional leases.
This protocol is an integration contract, **not an available API**. Do not
enable combined-lease recovery until both production paths are wired and the
failure-mode tests below pass. Existing attempts are intentionally not backfilled.

## Pair agreement and identity

Enable only for explicitly configured Voglander peers that mutually advertise v1.
Use mutually authenticated TLS and map the certificate to a pinned site/peer
identity independently of SIP and SDP. Do not accept an authority or node URL
from a request, SDP, or a proof. Legacy endpoints and existing signaling and
media behavior are unchanged. No remote keys, media URLs, or user secrets are
included in the exchange. Limit checks to the authenticated pair and budget call
rate and timeout. All API examples below describe the managed control plane only.

Upper reserves a random attempt UUID, binds its authenticated peer, unique
owner epoch, node ID and immutable node generation and attempt-scoped RTP stream
before opening a receiver. An authenticated prepare for that attempt ties its
preallocated Call-ID to the existing SIP peer/channel and exact SDP binding.
The lower peer binds this Call-ID to the matching validated SIP request, never
to Call-ID alone. Lower reserves its exact local lease, proxy and relay tuple in
the same DB transaction as its attempt row before any ZLM side effect. Redelivery
is allowed only for identical bindings; conflicts fail without rewriting rows.
On restart, missing attempt data never gets guessed from aliases/SSRC.

Production integration requires a durable terminal record that cannot be
reopened. An owner epoch in the DB is not a media command fence by itself: an
already queued stale request must not be able to reopen either attempt-scoped
resource after the terminal proof. Fence every resource mutation and drain
in-flight mutations, or use an enforcing proxy at the resource boundary before
issuing a terminal proof. Use unique resource IDs per attempt; mutable producer
or ZLM generation, missing peer config or rollback must invalidate observations.
A timeout, weak owner liveness inference or DB revision change alone cannot
produce terminal or confirmed absence.

## Proof request/response

Reserve an authenticated HTTPS POST (/internal/cascade/v1/attempts/{uuid}/proof).
Request body fields: expected side, requested binding revision/resource generation,
and a single-use, unpredictable request nonce. Response: v1, attempt UUID, side,
responder and audience site identities, echoed nonce, exact immutable binding,
terminal revision (or null), and status PRESENT, UNKNOWN or TERMINAL_ABSENT.
Derive responder/audience from mutual auth and compare against the stored pair.
Responses are private and non-cacheable; peers cannot query other pairs. Reject
unexpected fields, identifiers, side/generation or replayed nonce. A transport
failure, invalid response, 401/403, missing attempt even if HTTP 404, unsupported
version, unregistered or unreachable media node all mean UNKNOWN. An app-only
error or a media endpoint unable to attest its generation is also UNKNOWN.
PRESENT means at least one bound resource remains. Only TERMINAL_ABSENT means
the exact attempt is irrevocably terminal and a fresh authoritative check found
all bound resources absent. Upper verifies RTP receiver and its media; lower
verifies proxy, media and managed relay/egress, not just a generic device status.

## Recovery and acceptance gate

Read a coherent upper/lower proof pair, then repeat with new nonces and fresh
local checks after a minimum observation gap using the recovering process's
monotonic clock. Restart discards first samples. Invalidate on PRESENT, UNKNOWN,
identity/version/generation mismatch or an excessively old sample; no degraded
fallback deletion. Immediately before commit, CAS the same local attempt,
terminal revision, fence and exact lease selection (operation and lease identity)
and release only that lease atomically. A stable immutable remote terminal proof
and media-side no-reopen guarantee are required for that CAS to be meaningful.
Keep terminal receipts until both sides confirm disposition; unbound legacy
leases remain for operator review. No delete path is included in the foundation.

Run two actual isolated Voglander sites and ZLM with synthetic ONVIF; decode the
first stream before killing the owner. Assert separately that upper-only present,
lower-only present, unreachable peer/media nodes, changed identity/generation,
replayed/stale proof and older/unsupported peers retain capacity reservations.
Exact dual absence twice plus CAS frees only the matching reservation; repeated
recovery is harmless. A concurrently active second attempt sharing a channel
alias keeps its media and lease and an old owner cannot reopen an attempt. Also
exercise SQLite upgrades and fresh installs, MySQL/PostgreSQL migrations, stable
ordinary GB live/playback and ONVIF preview, and downstream media cleanup.

## Implemented preflight boundary: registration only

The optional management endpoint `POST /internal/cascade/v1/attempts/{uuid}`
accepts exactly `site`, `role` and `peerOwnerEpoch` (all strings). The path is
a canonical unique UUID; a repeated submission of the exact same paired
identity/role/owner is idempotent across restarts. It rejects an incompatible
second owner with 409 and does not change the original offer. GET on the same
path returns only `registration: REGISTERED|UNKNOWN`, with `Cache-Control:
no-store`. Neither says anything about stream, lease, or attempt termination;
the proof endpoint documented above is not implemented. A remote offer cannot
create, edit, or authorize a local attempt/lease/resource; reconcile it against
the real authenticated SIP dialog in a later increment.

Registering this endpoint requires the opt-in `voglander.cascade.managed-peer.enabled=true`
and explicit `.local-site`, `.peer-site`, `.local-role` (UPPER or LOWER), and
`.peer-cert-sha256` (lowercase DER SHA-256 hex) under the same prefix. One fixed
pair per process. Configure native Spring Boot TLS key/trust stores and client
authentication; the servlet connector, not a request header, must furnish the
client certificate. Termination at a proxy without certificate pass-through
fails closed. Do not install a filter that converts forwarded certificates to
servlet certificate attributes. If the existing internal affinity HMAC filter
is enabled it remains an additional gate but never substitutes for this TLS
check. Restrict access to a management listener/network and enforce request
size/rate/admission capacity outside this draft before opting in outside a lab.

## Initial SIP ticket and media activation boundary (follow-up draft)

1.0.30 adds a one-use lower-party admission primitive, not an enabled API.
An authenticated prepared UPPER offer must already be stored. Prepare adds
an attempt-specific 30-second maximum ticket for a length-prefixed SHA-256
digest covering exact SIP Call-ID and From tag, platform ID, mapped channel,
RTP destination and SSRC and a hash of the exact SDP octets. The caller must
use the actual received SIP transaction (including existing platform/source
and mapping validation). Never construct its received tuple from the HTTPS
registration or trust the RTP endpoint by this digest alone. Only consume one
matching, unspent, unexpired ticket and only when committing the lower-node
binding transaction. Any SQL/authorization failure must abort that transaction;
it must not admit media or replace an existing ticket. Ticket consumption is
not authority for a subsequent BYE/INFO, a media shutdown, or lease recovery.

For the producer, Sip-Proxy's published sip-common 1.8.10 can transmit a
preallocated Call-ID with `SipSender.request(..., INVITE).subject(...).callId(...)`;
isolated UDP observed that exact Call-ID, From port, target channel,
Subject/SSRC and SDP receiver. The existing gateway InviteCommandStrategy does
not expose an equivalent managed endpoint and returns Call-ID after sending;
do not reinterpret its existing backfill as preauthorization. The new upper
sender must preserve ordinary gateway routing, response processing and context
ownership, not bypass them in production. The existing lower preview reserves
a regional claim before opening the proxy but does not yet perform the new
ticket, lease and resource binding in the same transaction. Neither adapter is
connected in this draft; do not enable recovery. A valid ticket cannot prove
that older in-flight ZLM methods are fenced or that either media leg is absent.

## Durable preflight and crash uncertainty (follow-up draft)

1.0.35 stages a durable local state without making media requests:
- RESERVED: the immutable binding has been staged. For LOWER, the same
  original reserve/bind JDBC transaction must pin the exact pending combined
  lease so the legacy pending-expiry delete cannot take it.
- MUTATION_POSSIBLE: one owner/revision CAS committed the sole initial media
  slot before a request could begin. A kill before send, interrupted write,
  timeout or response loss all leave this state uncertain after restart.
  A committed slot is never reissued by this primitive, even to the same owner.
- EVIDENCE_PENDING: after failure/stop intent, resources still need independent
  proof. This is not terminal and cannot release a lease.

Only the first two transitions are provided. There is no VERIFIED_TERMINAL
writer or cleanup API, no interpretation of ticket validity as evidence, and
no use of elapsed time, restart, serverId or configured endpoint address as
a media-node generation. A future verified terminal implementation requires
a media-side generation fence that actually prevents pending old commands from
recreating state, and authoritative dual observations with CAS. If that proof
is missing, the reservation remains pinned and is an operator-visible exception
in the future; no automatic capacity-change action is hooked up here.

Production remains unwired. In particular the service must use the actual
Spring transaction-bound connection for existing regional capacity reservation,
ticket, resource binding and staging. It must commit before placing the
mutation record or starting external media. A matching test row and a fixture
node generation do not prove existing production reserve or ZLM are wired.
