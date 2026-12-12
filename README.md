# Virtual Office backend

[![backend](https://github.com/philconal/virtual-office-backend/actions/workflows/backend.yml/badge.svg)](https://github.com/philconal/virtual-office-backend/actions/workflows/backend.yml) [![worker](https://github.com/philconal/virtual-office-backend/actions/workflows/worker.yml/badge.svg)](https://github.com/philconal/virtual-office-backend/actions/workflows/worker.yml) [![edge](https://github.com/philconal/virtual-office-backend/actions/workflows/edge.yml/badge.svg)](https://github.com/philconal/virtual-office-backend/actions/workflows/edge.yml)

The server side of Virtual Office, a 3D office where you give tasks to AI agents: `backend/` (Java Spring Boot API,
PostgreSQL) and `agent-runtime/` (the worker, Python + LangGraph). They share the `/internal/*` contract and the
Postgres database, so they live in one repo but ship as two images and deploy separately. This repo also holds the
production setup of the API host (`deploy/`: compose with Postgres, backups and the edge Caddy) and the project docs
(`docs/`: runbook, specs, plans, roadmap).

| Repo | Contents | Deploys |
|---|---|---|
| virtual-office-backend (this one) | API, worker, `deploy/`, `docs/` | `API_DOMAIN`: edge, backend, worker, postgres, backup |
| [virtual-office-web](https://github.com/philconal/virtual-office-web) | browser app (React Three Fiber) | `WEB_DOMAIN`: its own Caddy + TLS |
| [virtual-office-kit](https://github.com/philconal/virtual-office-kit) | 3D office kit (Blender, CC0 assets, `out/kit`) | nothing: image `vo-kit`, embedded in the backend image and served under `/kit` |

The old monorepo `philconal/virtual-office` is archived.

## Run with Docker Compose (dev)

```bash
cp .env.example .env
# POSTGRES_PASSWORD, JWT_SECRET and INTERNAL_TOKEN: `openssl rand -hex 32` each; MASTER_KEY: `openssl rand -base64 32`;
# ADMIN_EMAIL and ADMIN_PASSWORD (>= 8 characters) are the login seeded on first start.
docker compose up -d --build
```

Services: `postgres` (volume `pgdata`), `backend` on `127.0.0.1:8080` (first free port of 8080-8089; its image copies
the kit from `ghcr.io/philconal/vo-kit:latest`), `worker` (reads one repo through a read-only mount at `/workspace`:
this repo by default, `WORKSPACE_DIR=<path>` in `.env` points the Coding Agent elsewhere; it refuses `.env` files).
`docker compose down` stops everything and keeps the data.

The UI: clone [virtual-office-web](https://github.com/philconal/virtual-office-web) and
[virtual-office-kit](https://github.com/philconal/virtual-office-kit) next to this repo, then
`cd ../virtual-office-web && npm install && npm run dev`: Vite proxies `/api` and `/ws` to `http://localhost:8080`
(`API_URL`) and serves `../virtual-office-kit/out/kit` under `/kit`. Open http://localhost:5173 and log in with
`ADMIN_EMAIL` / `ADMIN_PASSWORD`.

Two backend instances (events and presence fan out through Postgres LISTEN/NOTIFY):
`docker compose --profile scale up --scale backend=2` (Caddy round-robins on `127.0.0.1:8090`; run the web dev server
with `API_URL=http://localhost:8090`).

After logging in you see three agents:

- **Conal Assistant** (robot): coordinates; hands sub-tasks to the others with its `delegate` tool.
- **Coding Agent**: reads files, read-only (`list_dir`, `grep`, `read_file`).
- **Research Agent**: web search.

Tasks queue in Postgres. The worker (`agent-runtime/`, Python + LangGraph) claims them and builds each agent from
its row in the `agents` table (model, prompt, tools); the Assistant's sub-tasks go through the same queue.

## Models

An agent's `model` column picks its LLM: `ollama:<name>`, `anthropic:<name>` or `demo` (scripted, no LLM, but it
still reads the `README.md` of the mounted repo and delegates). The seed puts every agent on `ollama:qwen3`, served by Ollama on
your machine (the app, or `ollama serve`):

```bash
ollama pull qwen3
```

`anthropic:*` models use the workspace's own key: the owner adds it under "Kết nối" (Anthropic API key, checked
against `GET /v1/models`). Without one the task fails with "Workspace chưa có API key Anthropic"; for local dev only,
`ALLOW_ENV_ANTHROPIC_KEY=true` lets the worker fall back to `ANTHROPIC_API_KEY` from `.env`. `web_search` (Research
Agent) needs an `anthropic:*` model; on Ollama its tasks fail with that error.

Usage is billed per workspace from the prices in `app.pricing` (`backend/src/main/resources/application.yml`, USD per
million tokens; a model missing there costs 0 and logs a warning). Once this month's spend reaches the workspace budget
(default 20 USD, owner edits it under "Chi phí"), `anthropic:*` tasks stay queued until the budget is raised or the
month rolls over (UTC); Ollama and `demo` tasks keep running.

Change models with SQL; the change applies to tasks created afterwards:

```bash
docker compose exec postgres psql -U postgres -d virtual_office -c "UPDATE agents SET model = 'demo'"   # no Ollama, no key
docker compose exec postgres psql -U postgres -d virtual_office -c "UPDATE agents SET model = 'ollama:qwen3'"
docker compose exec postgres psql -U postgres -d virtual_office -c "UPDATE agents SET model = 'anthropic:<model>' WHERE slug = 'research'"
```

Worker environment (set in `docker-compose.yml`, the optional ones come from `.env`): `BACKEND_URL`,
`INTERNAL_TOKEN`, `DATABASE_URL` (the same Postgres; LangGraph checkpoints live in schema `langgraph`),
`OLLAMA_BASE_URL` (default `http://host.docker.internal:11434`), `ANTHROPIC_API_KEY` + `ALLOW_ENV_ANTHROPIC_KEY` (optional, dev only), `WORKSPACE_ROOT`
(`/workspace`), `WORKER_CONCURRENCY` (default 4).

## GitHub tools and approvals

The backend stores GitHub tokens encrypted with `MASTER_KEY` (base64 of exactly 32 bytes; a wrong length stops it from
starting). Add it to `.env` before `docker compose up`:

```bash
MASTER_KEY=$(openssl rand -base64 32)
```

Create a fine-grained personal access token on GitHub (Settings → Developer settings → Fine-grained tokens), limited
to the repos the agents may touch, with **Contents: Read** and **Pull requests: Read and write**. Paste it under
"Kết nối" in the web sidebar; the list then shows the GitHub login and how many tools the connection offers. The token
is never sent back by the API.

Read-only GitHub tools run on their own. Tools with side effects (for example a PR review) pause the agent: it stands
at its desk and an approval card appears in its panel; "Phê duyệt" runs the tool, "Từ chối" (with an optional reason)
tells the agent it was rejected.

## Tests

`cd backend && mvn verify` (Java 21, Testcontainers, needs Docker), `cd agent-runtime && uv run pytest`.

## API

API (JSON, errors are `{"error": "..."}`; everything under `/api` except login needs `Authorization: Bearer <token>`):
`POST /api/auth/login {email, password}` (200 `{token, expiresAt}`, token valid 12 h; 401), `GET /api/me`,
`GET /api/agents`, `POST /api/agents/{id}/tasks {"text"}` (202 `{taskId}`; tasks queue, no 409 when busy),
`GET /api/tasks?agent=&limit=`, `WS /ws?token=<token>` (a `SNAPSHOT`, then events
`{eventId, type, agentId, taskId, ts, payload}`: `AGENT_STATUS_CHANGED`, `TASK_STARTED`, `AGENT_MESSAGE`,
`AGENT_TOOL_STARTED`, `AGENT_TOOL_COMPLETED`, `TASK_COMPLETED`, `TASK_FAILED`). The worker API lives under
`/internal` (header `X-Internal-Token`) and is not exposed by the edge. `GET /kit/*` serves the 3D kit (public,
`Cache-Control: max-age=300`). The web app runs on another origin: list it in `APP_CORS_ORIGINS` (comma-separated);
CORS allows `Authorization`, `Content-Type`, `If-Match`, `X-Workspace-Id`, without credentials (no cookies).

Internal endpoints only ever get added to; when the worker needs a new one, deploy the backend first.

## CI

`backend.yml` (`backend/`: `mvn -B verify`) and `worker.yml` (`agent-runtime/`: `uv run pytest`), each triggered only by
changes under its own folder; `edge.yml` (`deploy/`: shellcheck, compose config, `caddy validate`). On `main` each
pushes `ghcr.io/philconal/vo-<backend|worker>:<sha>` (no `latest`), then, when the repo variable `DEPLOY_HOST` is set,
SSHes to it and runs `deploy/deploy.sh <backend|worker|edge> <sha>` in `$DEPLOY_PATH/virtual-office-backend`.
`backend.yml` can also be run by hand (Actions → backend → Run workflow on `main`) to rebuild with the latest kit and
redeploy.

## Deploy

`deploy/docker-compose.prod.yml` (project `virtual-office-backend`): `edge` (`caddy:2` + `deploy/Caddyfile`: TLS for
`API_DOMAIN`, routes `/api/*`, `/ws`, `/actuator/health`, `/kit/*` to the backend, 404 for the rest incl.
`/internal/*`), `backend`, `worker`, `postgres`, `backup` (daily `pg_dump`). `deploy/deploy.sh <backend|worker|edge|all> <tag>`
deploys one service with health check and automatic rollback; `restore.sh` restores a dump. Setup, secrets, CD,
backups, migration from the monorepo: [`docs/runbook.md`](docs/runbook.md).
