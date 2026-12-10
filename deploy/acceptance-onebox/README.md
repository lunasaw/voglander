# Voglander acceptance onebox (Mac / Linux ARM64)

**Disposable QA only.** This assembles one image running five service groups: ZLMediaKit, Redis, Voglander backend, the external synthetic GB simulator, and nginx with the existing frontend build. Each run owns fresh data. This is not production Compose, a release image, a two-center topology, or SIP/ONVIF/WebRTC functional or capacity evidence. It never requires reading or changing an existing site.

## Assemble from approved, preloaded images

Use Docker Desktop with ARM64 Linux images and a Docker-backed default Buildx builder on the Mac; use already-approved sources (load/build them separately). The resulting backend and frontend are whichever exact images you supplied, not whatever is current in Git. All five input references are mandatory and checked locally before the build. Pin each using a reviewed local tag bound to an inspected image ID or a preloaded repository digest:

| Env | Expected content |
| --- | --- |
| BACKEND_IMAGE | Reviewed single-site backend runtime layout: /opt/java/openjdk, /opt/voglander/start.sh and JAR, /sim, and /usr/bin/ffmpeg with compatible glibc libraries |
| FRONTEND_IMAGE | Matching production frontend assets at /usr/share/nginx/html and compatible ARM64 Alpine nginx + musl runtime layout |
| SIMULATOR_IMAGE | Approved external device-simulator image with /app/classes and /app/lib; no native or real device profile required |
| ZLM_IMAGE | Reviewed ZLMediaKit runtime with /opt/media/bin/MediaServer, shell, glibc, curl, and configurable network-private services |
| REDIS_IMAGE | Compatible ARM64 Alpine Redis 7.2 runtime with Redis server/CLI, MUSL, libssl and libcrypto |

Run with locally staged refs:

    BACKEND_IMAGE=local-backend:approved FRONTEND_IMAGE=local-frontend:approved \
    SIMULATOR_IMAGE=local-simulator:approved ZLM_IMAGE=local-zlm:approved \
    REDIS_IMAGE=local-redis:approved bash deploy/acceptance-onebox/build-local.sh local-voglander-onebox:qa-candidate

The wrapper prints input and output image IDs and refuses an existing output tag. It uses local preflight, --pull=false and networking disabled for Dockerfile RUN, with no apt or Maven downloads. Some Docker builders still resolve FROM metadata; if disconnected assembly fails, confirm the preloaded refs are visible to the Docker-backed default builder. No images, drivers, Java JARs, media binaries, local paths, or test credentials are shipped in this source. The original Mac Docker witness was Linux ARM64; the musl loader paths are intentionally ARM64-specific. No x86 support is claimed.

## Two simultaneous isolated instances

Use Python 3.10+, Node, audited installed Playwright and native sandbox-capable Chrome. Install/approve those before running (the script does not download them). Pass the exact image ID printed by assembly:

    python3 deploy/acceptance-onebox/smoke.py sha256:PASTE_VERIFIED_LOCAL_IMAGE_ID \
      --playwright-module /absolute/path/to/playwright/index.mjs \
      --chrome '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'

The test starts exactly two containers of the same image, each on its own Docker network and volume, with different randomly allocated IPv4 loopback ports. It checks the HTML root and backend health, puts separate harmless marker files in the two data volumes, and opens both login entry screens concurrently in fresh native Chrome profiles with sandbox enabled and requests restricted to the associated origin. No login credentials are read or exposed. Removing the first instance must leave the second healthy with its own marker. Cleanup removes only the exact invocation-owned containers/networks/volumes, never prunes or cleans unrelated resources. The server generates temporary local secrets, which must not be exported; no existing config or browser profile is read. Run only on a test machine/namespace with room for two isolated backends.

The script deliberately publishes only HTTP on 127.0.0.1. Parallel RTC, if added after review, requires distinct real TCP **and** UDP endpoint mappings for each instance and its own E2E. The protocol simulator processes are available inside each box, not evidence of a successful REGISTER, playback, or decode. For unit checks with no Docker/browser:

    cd deploy/acceptance-onebox
    PYTHONDONTWRITEBYTECODE=1 python3 -m unittest -v test_smoke
    bash -n build-local.sh start-onebox.sh
    sh -n ffmpeg zlm-entrypoint.sh
    node --check browser.mjs

## Evidence boundary

The earlier independent Mac prototype used local image ID
sha256:14136f9602494a504866a190ce1df48f0855f6d92776807066f3c56b2d0e27b7
with different Docker networks/data and native profile per instance. It checked both entry screens and that shutting down A left B healthy. This historical fingerprint is an image identity, not a publicly pullable ref and not a claim that the reusable wrapper above has rebuilt and exercised that image. Record the actual rebuilt ID and fresh test output before claiming the reusable setup passes.
