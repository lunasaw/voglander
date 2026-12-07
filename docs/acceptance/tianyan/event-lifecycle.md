# Synthetic site-event lifecycle

The internal rehearsal bean is disabled by default. It requires both
`voglander.tianyan.enabled=true` and
`voglander.tianyan.synthetic-event-mutations-enabled=true`, plus an explicit
`voglander.tianyan.fixture-alpha-owner` or `fixture-beta-owner` configured
for an existing enrolled Tianyan actor. There is no HTTP mutation endpoint,
event listener, live camera connector, external producer, or actual identity
ingest. The trusted in-process fixture source selects its named binding;
commands cannot provide an owner, location coordinates, custom title, or media.

A source ref identifies a synthetic event within one server-bound source. Each
command has a separate idempotency key; only the key and request hashes and
original response facts are retained. Replays return that response without
republishing. A conflicting key or stale revision returns a domain conflict.
Creation starts at revision 1; a correction updates bounded occurrence time and
a fixed label, but cannot move the original catalog camera/region. Retraction
removes the current row from read models, advances its permanent tombstone
revision, and emits `event.remove` with `eventId` and `regionCode`. All
mutations are atomic with their receipts and owner-scoped durable feed rows.
Tombstones and receipts do not expire in this bounded fixture; this is not an
unbounded production retention policy. Mutated fixture events have no evidence;
image/recording access and the original seeded evidence are unchanged.

Fresh SQLite enrollment applies the additive migration automatically; deployments
using MySQL or PostgreSQL apply that dialect's
`1.0.18-tianyan-event-lifecycle.sql` after `1.0.17`. This does not enable a live
ingestion connector or establish production scale, external auth or moderation.
