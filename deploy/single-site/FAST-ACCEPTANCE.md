# Single-site fast acceptance

For small changes, use a disposable loopback Compose project and run relevant smoke/regression tests. Do not use these helpers on the active `18080` instance. For Compose, runtime image, startup-default or release changes, validate the actual images and stock Compose from empty storage; validate upgrades separately on a disposable copy of representative old data. JAR rollback does not undo database changes.

## Java changes

1. Start stock Compose once in an isolated project named `vg-fast-…`. Use a dedicated env file with a free edge port ≥18100, loopback binds, dedicated SIP/RTC/RTP ports and fixture-only credentials. Do not use external/named shared volumes. Set `COMPOSE_PROJECT_NAME` in that file to the same test project name.
2. Package once with Java 17, e.g. `mvn -B -Ponvif-lab -Dmaven.javadoc.skip=true -DskipTests -pl voglander-web -am package`. Run separately selected tests as needed.
3. From the repository root, use:

   ```sh
   python3 deploy/single-site/fast-backend.py \
     --project vg-fast-local --env-file "$VOG_FAST_ENV" \
     --state-dir "$VOG_FAST_STATE" --artifacts voglander-web/target
   ```

   The command keeps stable, read-only copies of both JARs and prints their SHA-256 digests. It recreates the backend services only (including the managed lab when present), waits for health, and does not build or pull images or recreate Redis, media, or the frontend. Run the real functional checks against this project's edge port. Re-run the command for the next JAR pair. Use the same project, env and state paths.

4. To roll back, use the same command but replace `--artifacts voglander-web/target` with `--rollback`. This restores the previous working JAR pair, or stock if it was the first fast swap. The health-gate failure path attempts this same recovery automatically. Use only compatible code revisions with shared test data; use isolated DB fixtures for migration testing.
5. Keep the state directory until the test project is stopped. Tear down only the test project with the original Compose file and env; do not prune other projects.

## Package the accepted bytes into a runtime image

Use the two tested JAR files from the printed revision directory and a trusted local tag for the exact stock runtime image used for the acceptance (including startup scripts and native dependencies). Package in the same Docker image store, with no Maven step:

```sh
docker build --pull=false --network=none \
  -f deploy/single-site/Dockerfile.artifacts \
  --build-arg VOG_RUNTIME_BASE_IMAGE="$PINNED_STOCK_RUNTIME_IMAGE" \
  -t "$CANDIDATE_IMAGE" "$VOG_FAST_STATE/vg-fast-local/$ACCEPTED_REVISION"
```

Use a dedicated staging directory containing only the two tested JARs if exporting the build context off-machine. Before release, extract both JARs from the result and compare their SHA-256 digests with the accepted outputs. This packaging route is for Java-only changes; use the full build when the runtime base, startup script, or native dependency changes. Image packaging alone does not prove a production upgrade or deployment.

## Maven dependency cache

The normal Docker build caches only the Maven repository on the local BuildKit builder, scoped by the target OS/architecture. It does not cache Maven settings, credentials, databases or Compose volume contents. Run a normal-network reuse check with `deploy/single-site/tests/verify-maven-buildkit-cache.sh /path/to/git/checkout linux/arm64` (use the matching platform). It builds on the existing local builder, changes a Java source comment, and checks that Maven really rebuilt without downloading the same JARs again. New or updated dependencies can still be fetched.

An authorized local Maven settings file is optional. Keep it outside the checkout (for example under `~/.m2`) and pass it as a BuildKit secret, never as a build argument or as build-context content. Set a separate nonsecret cache-scope label per repository or trust boundary. Example for an existing isolated Compose project (save the overlay outside the checkout):

```yaml
services:
  backend:
    build:
      args:
        VOG_MAVEN_CACHE_SCOPE: local-settings
      secrets:
        - vog_maven_settings
secrets:
  vog_maven_settings:
    file: ${HOME}/.m2/settings.xml
```

Append `-f /path/to/local-overlay.yml` when building the backend with Compose. The mount is visible only to the Maven build step; the Maven repository cache remains separate. Use HTTPS for authenticated repositories.
