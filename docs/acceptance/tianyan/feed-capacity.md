# Tianyan synthetic feed capacity

Clients may send `X-Tianyan-Consumer` with a canonical lowercase UUID. Keep it in
memory and reuse it across reconnects of one logical browser subscription. It
is not authentication or a resume cursor. A replacement is scoped by
authenticated owner and server-normalized subscription (workspace, region, or
task), and does not terminate observers with another consumer, owner or scope.
Requests without a header remain valid but count as separate connections.

At most 24 logical connections are admitted globally, with at most 20 per
owner: 10 browsers × workspace plus task subscription, reserving four global
slots for other owners when one fills its allowance. Pool and handoff queue
are bounded; the existing logical worker follows the newest generation, not a
new thread per reconnect. There is at most one pending generation for a slot.
An old emitter callback only retires its own generation. Cursor validation,
owner/region authorization and ordered replay before ready are unchanged.
Distinct consumers over the cap receive HTTP 503; malformed identifiers receive
HTTP 400. A connection whose socket is stuck in a container write remains
subject to container write/timeout policy; replacements don't launch parallel
writers to bypass that limit. This is a synthetic-workspace budget, not
production SSE capacity certification.
