# Trusted Generation Gap Analysis — Production Path Missing Node Epoch

> **历史方案记录，不是当前运行路径。** 本次冲突收拢只保留这份代际缺口分析和不接入生产的纯租约判定；下文所述旧 `CascadeManagedAdmission`、监听器改造和票据读取路径未合入。不修改现有 SIP 准入，也不会自动发令或释放租约。真实代际、事务队列执行与跨站验收仍由 #177 跟踪。

## Executive Summary

**Baseline**: Voglander #159 commit `495e5bb2` staged one-use SIP binding contract and admission gate.  
**Core Gap**: Production path **cannot obtain trusted media node generation** because no implementation of `CascadePinnedPeer.LocalMediaGeneration` exists, and ZLM `mediaServerId` is **stable across restarts** (see the [durable preflight constraints](managed-attempt-proof.md#durable-preflight-and-crash-uncertainty-follow-up-draft)).
**Current State**: `CascadeManagedAdmissionConfig:38` warns "No media node generation is wired; every managed INVITE will be rejected" when enabled.  
**Consequence**: Managed admission gate rejects all requests with `Decision.REJECTED` due to missing trusted peer attestation.

## Architecture Context

### Three-Party Attestation Model (design requirement)

```
CascadeManagedAdmission.admit(Request)
  ↓
TrustedPeer.attest(Request) → Optional<Attestation>
  ↓
CascadePinnedPeer.attest(Request)
  ├─ Query ticket store for peer owner epoch (server-side authenticated)
  ├─ Call LocalMediaGeneration.lease(request, attemptId)
  └─ Return Attestation(peerSite, peerOwnerEpoch, LocalLease)
       ↓
LocalLease record: nodeId, nodeEpoch, vhost, app, streamId, ownerEpoch, leaseId
```

**Contract**: `LocalMediaGeneration` must vouch for the **exact local lease** (ZLM stream identity) and **current node generation** (restart-unique epoch), never from SIP headers or SDP.

### Why ZLM mediaServerId Cannot Serve as Generation

The earlier analysis recorded this limitation.

> No node generation source exists in this codebase (ZLM `mediaServerId` is stable across restarts)

**ZLM `mediaServerId` behavior**:
- Configured via `general.mediaServerId` in ZLM config
- Persists across process restart
- Cannot distinguish pre-crash lease from post-restart state

**Required property** (from design):
- Node generation must be **unique per startup**
- Old in-flight commands after crash must not reopen terminated attempts
- CAS release requires immutable generation fence

## Production Path Gaps

### Gap 1: No LocalMediaGeneration Implementation

**Location**: Spring application context when `voglander.cascade.managed-peer.enabled=true`

**Evidence**:
```java
// CascadeManagedAdmissionConfig.java:36
var trusted = new CascadePinnedPeer(dataSource, localSite, peerSite, 
    mediaGeneration.getIfAvailable());  // ← Returns null, no @Bean exists
if (!trusted.attestsMedia()) {
    log.warn("No media node generation is wired; every managed INVITE will be rejected");
}
```

**Missing Component**: A Spring `@Bean` implementing:
```java
@Bean
public CascadePinnedPeer.LocalMediaGeneration localMediaGeneration(...) {
    return (request, attemptId) -> {
        // Must return: nodeId, restart-unique nodeEpoch, exact lease identity
        // Cannot use: stable mediaServerId, SIP headers, or SDP fields
        return Optional.of(new LocalLease(...));
    };
}
```

### Gap 2: No Restart-Unique ZLM Node Epoch Source

**Current ZLM Integration**:
- `ZlmIntegrationConfig`: manages ZLM server list (host:port + secret)
- `VoglanderZlmHookServiceImpl`: receives lifecycle/stream callbacks
- No startup hook captures ZLM process start time or unique epoch

**Required but Missing**:
1. **ZLM startup detection**: webhook callback or polling to detect restart
2. **Epoch generation**: UUID or timestamp at ZLM process start
3. **Epoch storage**: in-memory or DB, associated with ZLM nodeId
4. **Epoch invalidation**: on ZLM unavailable → mark all leases unknown

**Alternative Approaches Rejected** (per design):
- ❌ Using stable `mediaServerId` (no restart fence)
- ❌ Inferring from heartbeat timeout (not authoritative terminal proof)
- ❌ Database revision alone (no media-side fence, see [Pair agreement and identity](managed-attempt-proof.md#pair-agreement-and-identity))

### Gap 3: No Exact Lease Tracking at Admission Point

**Current Flow** (`CascadeMediaInviteListener.onInvite:111-121`):
```java
if (managedAdmission != null) {
    var decision = managedAdmission.admit(managedRequest(request, ...));
    if (decision == REJECTED) { return 403; }
    if (decision == REPLAY) { return; }
}
// ← Admission passed, but LocalLease identity not yet known
// THEN: source.acquire(channel) allocates ZLM stream
// THEN: startAdaptedLive(...) starts RTP relay
```

**Gap**: At admission time (line 112), the exact ZLM `vhost/app/streamId` and `leaseId` have not been allocated yet. `LocalMediaGeneration.lease(request, attemptId)` cannot return a lease that doesn't exist.

**Design Requirement** from the [SIP ticket draft](managed-attempt-proof.md#initial-sip-ticket-and-media-activation-boundary-follow-up-draft)

> Only consume one matching, unspent, unexpired ticket and only when committing the lower-node binding transaction. [...] it must not admit media or replace an existing ticket.

**Implies**: Lease must be **pre-allocated or reserved** before admission, or admission deferred until after allocation but before any side effect.

### Gap 4: No Media-Side Fence for Terminal Proof

**Current State**: `CascadeLeaseReleaseJudge` exists (judges dual-side ENDED) but:
- No production endpoint implements proof request/response (design lines 40-56)
- No media proxy enforces generation fence before resource mutation
- No drain mechanism for in-flight ZLM commands after owner epoch change

**Consequence**: Even if generation is available, old commands could reopen after terminal proof.

## Impact on Current Implementation

### Admission Gate Behavior When Enabled

**Configuration**:
```yaml
voglander.cascade.managed-peer.enabled: true
voglander.cascade.managed-peer.local-site: site-lower
voglander.cascade.managed-peer.peer-site: site-upper
voglander.cascade.managed-peer.upper-platform-id: 34020000002000000001
```

**Actual Execution** (`CascadeManagedAdmission.admit:100-105`):
```java
Attestation proof = trusted.attest(request).orElse(null);  // ← Returns null (no media generation)
if (proof == null || proof.lease() == null || !peerSite.equals(proof.peerSite())) {
    return reject(request, "no trusted peer identity");  // ← ALWAYS THIS PATH
}
```

**Result**: Every managed INVITE → `Decision.REJECTED` → HTTP 403 Forbidden

### Fallback to Ordinary Lane

**Current Protection** (`CascadeMediaInviteListener.onInvite:88`):
```java
if (!upperPlatformId.equals(request.platformId())) {
    return Decision.ORDINARY;  // ← Non-managed platforms bypass gate
}
```

**Workaround**: If `upper-platform-id` is not configured or mismatches, requests treated as ordinary (legacy lane, no ticket check).

## Required for Production Enablement

### Minimum Viable Path (this increment)

1. **Document the gap explicitly** in code comments and design docs
2. **Fail-closed assertion**: Confirm rejection prevents resource allocation
3. **Test coverage**: Verify REJECTED decision blocks acquire, leaves no lease
4. **Operational guard**: Ensure config flag defaults to `false`, requires explicit opt-in

### Next Increment Prerequisites (not in scope)

1. **ZLM node epoch tracking**:
   - Webhook or startup hook to capture ZLM process start
   - Generate restart-unique UUID per ZLM node
   - Store in-memory or DB, invalidate on unavailable
   
2. **Lease pre-allocation or reservation**:
   - Before admission, reserve ZLM stream identity (vhost/app/streamId)
   - Return reservation token to `LocalMediaGeneration`
   - On REJECTED, release reservation atomically
   
3. **Media-side generation fence**:
   - Proxy layer validates generation before ZLM API calls
   - Drain in-flight commands on epoch change
   - Terminal proof endpoint implementation

4. **Upper sender integration**:
   - Pre-allocate Call-ID before INVITE (sip-common 1.8.10)
   - POST ticket announcement to lower peer
   - Send INVITE with exact announced identity

## Testing Strategy (this increment)

### Unit Tests (already exists)

- `CascadeManagedAdmissionTest`: verifies REJECTED when no attestation
- `CascadePinnedPeer` attestation logic (synthetic LocalMediaGeneration)

### Integration Tests (to add)

1. **Admission blocks resource allocation**:
   - Enable managed-peer config (no LocalMediaGeneration bean)
   - Send valid INVITE from configured upper platform
   - Assert: HTTP 403 response, no ZLM stream created, no DB lease row

2. **Ordinary lane unaffected**:
   - Send INVITE from non-managed platform
   - Assert: normal processing, media allocated

3. **Replay detection without generation**:
   - Even with no generation, duplicate INVITE identity should be idempotent
   - (Covered by existing ticket store tests)

### Negative Tests (critical)

1. **No fallback to insecure defaults**:
   - Verify no code path uses stable mediaServerId as generation
   - Verify no code path constructs lease from SIP headers alone

2. **Config validation**:
   - Enable flag without local-site/peer-site → startup fails
   - Enable flag without upper-platform-id → startup fails

## Recommendations

### For This Increment (cascade-trusted-generation-wip branch)

✅ **Document gap in code comments**: Add explicit warning in `CascadePinnedPeer` and `CascadeManagedAdmissionConfig`  
✅ **Add integration test**: Verify REJECTED blocks allocation  
✅ **Update design doc**: Mark LocalMediaGeneration as "required, not implemented"  
✅ **Operational safety**: Confirm config flag defaults `false`, log warning on enable

### For Next Increment (separate PR, separate planning)

🔲 **ZLM epoch tracking**: Design and implement restart-unique generation  
🔲 **Lease reservation**: Pre-allocate before admission or defer admission  
🔲 **Upper sender**: Integrate pre-announced INVITE  
🔲 **Terminal proof**: Implement dual-side proof endpoint  
🔲 **End-to-end test**: Two real Voglander sites + synthetic ONVIF

## References

- [Managed cascade attempt proof](managed-attempt-proof.md)
- Baseline: Voglander #159, commit `495e5bb2`
- Ticket store: `voglander-repository/src/main/java/io/github/lunasaw/voglander/repository/cascade/CascadeInviteTicketStore.java`
- Admission gate: `voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeManagedAdmission.java`
- Pinned peer: `voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadePinnedPeer.java`
- Listener: `voglander-integration/src/main/java/io/github/lunasaw/voglander/intergration/wrapper/gb28181/cascade/CascadeMediaInviteListener.java:111-121`

---

**Analysis Date**: 2024-12-10  
**Analyst**: Mac Claude (cascade-trusted-generation-wip branch)  
**Status**: Gap documented, no production media generation source exists
