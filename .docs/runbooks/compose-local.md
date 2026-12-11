# Local Compose Stack Runbook — `compose-local.md`

**Status**: Documented procedure (MIG-107 #473; SPEC-004 SHIP-004 frontend in stack). **Target: LOCAL ONLY.**
**Decision**: ADR-032 (Docker Compose target; Traefik ingress; SOPS secrets; manual deployment).
**Scope guard**: this runbook covers the local/dev target only. Staging/production profiles, host topology, public exposure (DNS, ACME, Cloudflare) are **deferred and separately founder-gated** — do not infer them from this document. The K3s/Helm runbooks (`helm-rollback`, `cutover-rehearsal`, `backup-restore`, `staging-api-evidence`) are untouched and transitional until MIG-080 (#364).

---

## 1. What is deployed

The app stack is `deploy/compose/docker-compose.yml`; the shared ingress is a separate Compose project at `deploy/compose/traefik/docker-compose.yml`. YACC joins the existing shared `treafik-proxy` network and opts into routing with Docker labels. If a shared Traefik is already running, do not start the bundled standalone gateway as it would contend for ports 80/443.

The app Compose file runs the YACC **backend** and **Angular frontend** and connects the backend to the shared `antpolis-database_database` Docker network. PostgreSQL is external to this Compose project: `antpolis-database-postgres-1:5432`, database `yacc_client` (created on the existing server; currently owned by `postgres`). The backend JDBC host/database are configurable through `YACC_DB_HOST` and `YACC_DB_NAME`; credentials still come from the SOPS env file.

| Service | Image | Exposure |
|---|---|---|
| `backend` | built from `services/backend-java/Dockerfile` (Temurin 21 JRE, uid 1000) | no host ports; joined to `treafik-proxy` and shared database network |
| `frontend` | built from `packages/frontend-angular/Dockerfile` (nginx unprivileged, port 8080) | no host ports; joined to `treafik-proxy` only |
| `traefik` | `traefik:v3.3.6` (separate Compose project) | `127.0.0.1:80/443` |

Traefik watches explicitly enabled Docker labels through a restricted socket proxy; it does not mount `docker.sock` directly. The **UI** is served on the same host (`yacc-ui` router, catch-all). The **API** router keeps higher priority and still owns `/api`, `/health/*`, `/oauth2`, `/.well-known`, `/ws`. WebSocket upgrade is passed through. Default local origin: `https://localhost` (`YACC_HOST=localhost`, `YACC_ORIGIN=https://localhost`); the backend issuer and WS allowlist are derived from `YACC_ORIGIN` in `deploy/compose/docker-compose.yml`. For public staging hostname tests on loopback, set `YACC_HOST`, `YACC_ORIGIN`, and `YACC_TLS_CERTRESOLVER=le` so the router requests a Let's Encrypt certificate.

To route another app, attach it to the external network and set labels (use a unique router and service name):

```yaml
services:
  my-app:
    networks: [default, proxy]
    labels:
      - traefik.enable=true
      - traefik.docker.network=treafik-proxy
      - traefik.http.routers.my-app.rule=Host(`app.example.test`)
      - traefik.http.routers.my-app.entrypoints=websecure
      - traefik.http.routers.my-app.tls=true
      - traefik.http.services.my-app.loadbalancer.server.port=8080
networks:
  proxy:
    name: treafik-proxy
    external: true
```

Runtime envelope (ADR-029 in container terms, verified — not assumed): non-root `user: "1000:1000"`, `read_only: true`, `cap_drop: [ALL]`, `no-new-privileges`, writable paths are tmpfs only (`/tmp`, `/app/heap-dumps`, `/app/logs`), `deploy.resources.limits.memory: 2g` (hard cgroup RAM cap), `reservations.memory: 1g` (**advisory in plain Compose — no scheduler admission; NOT a Kubernetes request equivalent**), `limits.cpus: "1.0"` (CFS quota).

## 2. Prerequisites

- Docker + compose plugin, `curl`, `openssl`, `python3`, `sops` (with **age**).
- The existing `antpolis-database-postgres-1` container must be running and attached to `antpolis-database_database`; `yacc_client` is created there by this change.
- The **private age identity** for the committed SOPS artifact is held by the operator/founder — never by the repo, a PR, a log, or an agent handover.

## 3. One-time setup

```bash
# 3.1 Decrypt secrets (operator with the private identity) → git-ignored path.
#     NEVER redirect (`>`) straight onto deploy/compose/secrets/local.env:
#     a shell redirect follows symlinks, so a stale or planted symlink at
#     that path would have its TARGET truncated before any content is
#     written (reviewer finding). Decrypt into a fresh mode-0600 temp file
#     and atomically rename it into place — rename(2) replaces the final
#     path WITHOUT following it, so a symlink there is displaced and its
#     target is never touched. mktemp creates the temp with O_EXCL (it can
#     never follow a pre-existing path), and umask 077 makes it 0600 at
#     birth:
cd <repo-root>
umask 077
TMPENV="$(mktemp deploy/compose/secrets/.local.env.XXXXXX)"  # fresh file, born 0600 (umask 077)
chmod 600 "$TMPENV"                              # ACTIVE enforcement — before any secret exists
stat -c '%a' "$TMPENV"                           # MUST print 600 — verify BEFORE decrypting
sops -d deploy/compose/secrets/local.sops.env > "$TMPENV"
mv -fT "$TMPENV" deploy/compose/secrets/local.env   # atomic rename (same dir; replaces any stale symlink, never follows it)
stat -c '%a' deploy/compose/secrets/local.env    # MUST print 600 — verify before use
#    If sops fails, remove the temp and stop: rm -f "$TMPENV" (the final
#    path was not touched). If local.env already exists as a symlink or
#    directory, investigate and remove it deliberately — the verification
#    script rejects both outright.

#    deploy/compose/secrets/*.env is git-ignored; the encrypted *.sops.env is
#    the only committed secret artifact. Never commit, log, or paste the
#    decrypted file or its values. Never `source` or `eval` the decrypted
#    file — the verification script parses it as strict KEY=value data
#    (allowlist only), and Compose consumes it via `--env-file` (data, not
#    code). The end-to-end verifier refuses to run against this persistent
#    shared database because its account/password test is mutating.
```

# 3.2 Local TLS certificate (self-signed; NO ACME/Let's Encrypt — a host with
#     no public DNS cannot complete the challenge). To generate manually,
#     first make sure the paths are not
#     symlinks — `openssl -keyout/-out` follows symlinks and would truncate
#     an unexpected target:
ls -l deploy/compose/tls/localhost.key deploy/compose/tls/localhost.crt 2>/dev/null   # must not show '->'
mkdir -p deploy/compose/tls
openssl req -x509 -newkey rsa:2048 -sha256 -nodes -days 825 \
  -keyout deploy/compose/tls/localhost.key -out deploy/compose/tls/localhost.crt \
  -subj "/CN=localhost" -addext "subjectAltName=DNS:localhost,IP:127.0.0.1"
```

**Certificate location**: `deploy/compose/tls/localhost.crt` + `localhost.key` (git-ignored), mounted read-only into Traefik at `/etc/traefik/certs/`. Regenerate the same way; restart Traefik after regenerating.

## 4. Start / stop / logs / health

```bash
# Shared ingress network (do not remove while any app/gateway uses it).
# Confirm the shared proxy network exists. The common Traefik project owns it.
docker network inspect treafik-proxy >/dev/null

# Traefik gateway (separate Compose project — start before the app stack if not
# already running on loopback 80/443):
docker compose -f deploy/compose/traefik/docker-compose.yml up -d
# Docker API negotiation: bundled traefik:v3.3.6 has failed on hosts whose
# daemon requires API ≥1.40 ("client version 1.24 is too old"). SHIP-005 smoke
# used Traefik ≥3.7.x as a session workaround. If the provider fails to start,
# pin a newer Traefik image in deploy/compose/traefik/docker-compose.yml or
# use the shared ingress already bound to 127.0.0.1:80/443 before bringing up
# yacc-app. Traefik still reaches Docker only via tecnativa/docker-socket-proxy
# (never mount docker.sock directly into Traefik).

# NOTE: every compose invocation needs --env-file — the compose file
# interpolates required secrets, so even read-only commands (`ps`, `logs`)
# fail without it. Start (builds backend + frontend images — local iteration path):
docker compose -f deploy/compose/docker-compose.yml \
  --env-file deploy/compose/secrets/local.env up -d --build

# Optional local routing test for the desired staging hostname. The gateway
# remains bound to loopback; --resolve avoids changing public DNS.
YACC_HOST=staging.riotingnerds.com YACC_ORIGIN=https://staging.riotingnerds.com \
  docker compose -f deploy/compose/docker-compose.yml \
  --env-file deploy/compose/secrets/local.env up -d --build
curl -k --resolve staging.riotingnerds.com:443:127.0.0.1 \
  https://staging.riotingnerds.com/health/ready

# State / logs (same --env-file rule)
docker compose -f deploy/compose/docker-compose.yml \
  --env-file deploy/compose/secrets/local.env ps
docker compose -f deploy/compose/docker-compose.yml \
  --env-file deploy/compose/secrets/local.env logs -f backend   # JSON logs (production profile)
docker compose -f deploy/compose/docker-compose.yml \
  --env-file deploy/compose/secrets/local.env logs -f frontend

# Health + UI (curl -k is REQUIRED and acceptable only for the local self-signed cert)
curl -k https://localhost/health/live
curl -k https://localhost/health/ready   # application readiness — NOT a database/dependency proof
curl -k -o /dev/null -w '%{http_code}\n' https://localhost/   # Angular SPA shell (expect 200)

# Stop the YACC app containers (shared Postgres and gateway are not stopped).
docker compose -f deploy/compose/docker-compose.yml --env-file deploy/compose/secrets/local.env down

# Do not run verify-local-stack.sh against this persistent shared database:
# its forced-password-change test mutates the bootstrap account and its data
# is no longer an isolated disposable volume. Use the health/API checks above.
```

Stop only the YACC app after testing. Leave shared PostgreSQL, Traefik, and their networks running for other applications:

```bash
docker compose -f deploy/compose/docker-compose.yml --env-file deploy/compose/secrets/local.env down
```

**Ports in use?** 127.0.0.1:80/443 must be free. If taken, stop the conflicting listener — including a stack previously left running with `--keep` (find it with `docker compose ls` / `docker ps`; the verifier prints its unique project name at exit) — or add a `deploy/compose/docker-compose.override.yml` remapping the published ports — then update the origin values in `deploy/compose/backend.env` (issuer/origins must match the origin actually served).

## 5. Verification

The previous end-to-end verifier is intentionally disabled for this configuration: it changes the bootstrap password and assumes a disposable database, while `yacc_client` is persistent. For the manual staging-host routing check above, verify `/health/ready`, an authenticated API request, and `/ws` using the existing operator account. A safe automated full verifier needs its own disposable database and credentials.

### 5.1 Bootstrap / recovery after credential loss

On a **persistent** `yacc_client` database, a prior smoke or manual test may leave the bootstrap Super Admin in `mustChangePassword` or an unknown credential state. Do **not** run `verify-local-stack.sh` here (it mutates the bootstrap account). Operator options:

- Sign in with the last known bootstrap credential and complete `change-password` through Traefik (`/api/auth/*`), or
- One-time reprovision: set `RECOVERY_MODE=once` in the SOPS artifact (re-encrypt), decrypt to `local.env`, recreate the backend container, complete recovery per ADR-025, then clear `RECOVERY_MODE` and rotate secrets as usual.

### 5.2 Channel credentials (Telegram + IRC live traffic)

SPEC-004 live round-trips require rows in `integration_connection_profiles` (encrypted Telegram bot token and IRC profile credentials), normally created through the admin integration UI/API after login. Missing profiles leave connectors in `not_configured` at boot (healthy `/health/ready` is still expected). Host smoke evidence and gaps: [csim-sg/yacc#531](https://github.com/csim-sg/yacc/issues/531).

## 6. What health/restart/recovery actually give (read this before trusting the stack)

- `healthcheck` provides **visibility only**: `docker compose ps` and `docker inspect` show `healthy`/`unhealthy`. **Docker does not restart a still-running unhealthy container.**
- `restart: unless-stopped` acts on **process exit** only (crash/OOM). It does nothing for an unhealthy-but-running backend.
- **Traefik is not readiness-gated**: routers forward to the backend unconditionally (file-provider static config, no health-aware policy configured or verified). While the backend boots or runs unhealthy, requests through Traefik fail (502/504). This accepted loss is recorded in ADR-032.
- **Recovery is manual**: check `docker compose ps` (health column), `docker compose logs backend`, restart the service (`docker compose restart backend`), or re-deploy the pinned image. No self-healing exists or is claimed.

## 7. Secrets discipline (binding)

- The only committed secret artifact is `deploy/compose/secrets/local.sops.env` — SOPS-encrypted to the two founder-supplied public age recipients (`.sops.yaml` creation rule is path-scoped to `deploy/compose/secrets/*.sops.env`).
- Decrypted output (`deploy/compose/secrets/local.env`) is git-ignored and transient; never commit it, never print its values into logs, PRs, or handovers. It must be a **regular file**, owned by the invoking user, mode **0600** (§3.1 creates it 0600 from birth via temp + atomic rename; the verifier rejects symlinks/non-regular paths and enforces owner+0600 before reading it).
- **Never `source` or `eval` the decrypted file** — treat it as data only (strict `KEY=value` parsing / Compose `--env-file`). A crafted or compromised value must never be able to execute shell code.
- Private age identities never enter the repository, a PR, a log, or chat.
- No plaintext secret defaults exist anywhere in the stack: the compose file requires `POSTGRES_USER`/`POSTGRES_PASSWORD` via interpolation from the decrypted file (fails closed if absent) and the backend gets secret values only through the decrypted `env_file`.

### 7.1 Compose `$` interpolation (POSTGRES_PASSWORD)

Docker Compose **re-expands `$` inside `env_file` values** when wiring the container environment. A database password that contains `$` (common in generated secrets) is **truncated** at the first `$`, which surfaces as JDBC `password authentication failed` and a restart loop even when `local.env` decrypts correctly.

**Operator pattern (git-ignored; never commit):**

1. After §3.1 decrypt, copy the file to `deploy/compose/secrets/local.compose.env` (same keys, mode `0600`).
2. In `local.compose.env` only, escape each literal `$` in `POSTGRES_PASSWORD` (and any other value containing `$`) as `$$` — Compose reduces `$$` → `$` in the container.
3. Recreate the backend using a override that points `env_file` at `local.compose.env` instead of `local.env`.

Example override (`deploy/compose/docker-compose.host-smoke.override.yml`, operator-local, optional commit of the skeleton only):

```yaml
# Git-ignore or keep untracked if it references operator paths. Use with:
#   docker compose -f deploy/compose/docker-compose.yml \
#     -f deploy/compose/docker-compose.host-smoke.override.yml \
#     --env-file deploy/compose/secrets/local.env up -d backend
services:
  backend:
    env_file:
      - ./backend.env
      - path: ./secrets/local.compose.env
        required: true
```

Keep `--env-file deploy/compose/secrets/local.env` on the **CLI** for Compose interpolation of non-secret `${YACC_*}` variables; the override replaces only the backend container secret wiring. Verify inside the running container without printing the secret: `docker exec <backend> sh -c 'test ${#POSTGRES_PASSWORD} -gt 0 && echo ok'` (expect `ok`; length should match the real password, not half-length).
