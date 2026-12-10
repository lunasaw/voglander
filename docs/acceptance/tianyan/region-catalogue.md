# Optional administrative region catalogue

The default is `offline-seed-v1`, coverage revision r2: 89 built-in entries,
including 34 province-level entries and 37 Chongqing districts/counties. It
does not require an AMap key or any registered devices and is not a complete
national city/county catalogue. The synthetic `fixture-v1` can still be selected
explicitly by setting `voglander.tianyan.region-catalog-seed-enabled=false`.

Operators may opt in to a deployment-supplied hierarchy with verified rights,
mounted as one absolute, regular, read-only UTF-8 JSON file. It is read only at
startup. See the [production source and rights checklist](../../architecture/tianyan-region-catalog-provenance.md):

```text
--voglander.tianyan.region-catalog-enabled=true
--voglander.tianyan.region-catalog-file=/etc/voglander/regions.json
--voglander.tianyan.region-catalog-version=operator-2026-01
--voglander.tianyan.region-catalog-sha256=<SHA-256 of exact bytes>
```

Supply exactly `version`, `asOf` (ISO calendar date), `publicationUri`,
`reuseReference`, and `regions`. Both references are HTTPS URIs; the server
never contacts them or verifies license rights. Operators are responsible for
checking the reference permits the intended reuse and for distribution rights.
For production deployments set both the version and hash; version is mandatory
when enabled and limited to 32 ASCII characters; the first must be alphanumeric,
then alphanumerics, period, underscore or hyphen. It must fit persisted task
versions on all three databases. The application permits an omitted hash, but
it should be pinned in production. The version is emitted in `/capabilities`. A
mismatch, malformed file or invalid hierarchy fails startup; it is never
silently replaced with fallback data. File size is capped at 4 MiB and the
directory at 12,000 rows; symlink input is not accepted.

Every row supplies a unique six-digit text `code`, `parentCode` (null only
for a province-level node), `level` (PROVINCE, CITY, or DISTRICT) and `label`.
A true `municipality` or `directDistricts` boolean on a province-level node
allows explicit province-administered districts. They are directory flags, not
permissions. Otherwise, a district must have a city parent. No codes are
truncated or interpreted as authoritative hierarchy. Every referenced parent
must exist and types must produce a full, acyclic path. Child flags are derived
from the provided tree. The file must preserve the synthetic base nodes and
their exact levels/parents: Guangdong 440000 and its Guangzhou 440100,
Shenzhen 440300 and Foshan 440600 cities. It may add licensed provinces,
cities, districts and labels, but no camera, coordinate, media, owner or task
permission.

Directory, event read filters and regional Feed use the validated hierarchy.
Existing camera/task zone permissions and explicit Guangzhou–Foshan adjacency
remain the built-in policy. A new district can be browsed without gaining any
tracking access. An enabled catalogue change invalidates old paging and Feed
cursors, even when bytes change without a version bump; clients must refresh
and use the returned capabilities version. An external version change does not
migrate existing live device bindings; prepare explicit rebinding before
cutover. Historical tasks retain their creation snapshot. No automatic
catalogue download, upload or republication is implemented. Optional AMap
verification is request-scoped and confirms only locally known codes and
direct children; it does not persist or expand the catalogue.


## Full-size independent acceptance snapshot

`scripts/tianyan-db/prepare-areacodes-2025.py` converts the pinned public CC0
compilation (2025-12-31 county-or-higher snapshot) supplied as a local file.
It verifies the exact source checksum and validates the expected hierarchy,
including 32 province-administered counties in four non-municipality regions.
This third-party snapshot is not bundled or automatically downloaded by the
product. Its 3,212-item count describes this normalized compilation only. It
is for repeatable acceptance, is not the original Ministry dataset and does
not certify current production geography, boundary geometry or redistribution rights.
