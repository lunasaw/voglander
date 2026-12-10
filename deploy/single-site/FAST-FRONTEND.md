# Frontend-only fast swap

This is for one **already running, disposable single-site Compose project** with a name starting with `vg-fast-`, on a local Docker context. All its published sockets must be loopback. The edge must be `127.0.0.1:18100` or higher; port 18080 and production project names are rejected. Start and validate that lab with the normal Compose workflow first; the helper does not bootstrap a second stack or resolve clashes in shared media/SIP ports.

1. Compile the frontend on the host from its reviewed checkout, using its locked versions. Run the normal frontend repository command: `pnpm --filter @vben/web-antd build`. The artifact directory is `apps/web-antd/dist`.
2. From the backend checkout, first plan and inspect the **single existing lab** target. No Docker pull, build, or recreate is executed in dry-run.
3. Append `--apply` once the project and port are correct.

```sh
python3 deploy/single-site/fast-frontend.py \
  --project-name vg-fast-dev --edge-port 18180 \
  --env-file /path/to/isolated.env \
  --dist /path/to/frontend/apps/web-antd/dist
# Run the same command with --apply.
```

The helper snapshots the artifact by content hash before mounting it read-only into the existing nginx document root. It does not touch nginx config, media/Redis containers, database volumes, Docker settings, or the conventional deployment files. Only `frontend` is replaced, with `--no-deps --no-build --pull never`. It checks that all other container IDs stayed unchanged and that the published loopback HTML matches the expected index SHA-256. This verifies correct served artifact identity, not the API or every end-user browser flow. If nginx configuration changed, use the normal frontend image build, not this shortcut.

Return to the previously built stock frontend image:

```sh
python3 deploy/single-site/fast-frontend.py \
  --project-name vg-fast-dev --edge-port 18180 \
  --env-file /path/to/isolated.env --rollback --apply
```

To reapply a previous artifact instead, pass its cached snapshot directory as `--dist`. Snapshots and overrides under `~/.cache/voglander-fast/frontend/<project>` are not removed automatically. Coordinate frontend and backend swaps sequentially. A failure reports non-success, does not attempt global cleanup, and leaves the rollback path available.
