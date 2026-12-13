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
`ADMIN_EMAIL` / `ADMIN_PASSWORD`. The proxy keeps the browser's `Origin`, so the dev compose allows
`http://localhost:5173` and `http://127.0.0.1:5173` by default (`APP_CORS_ORIGINS`); if Vite runs on another port (5173 taken), set
`APP_CORS_ORIGINS=http://localhost:<port>` in `.env` and `docker compose up -d backend`, otherwise login answers 403.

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

## Teams, workflows and requirements

An owner builds a **workflow** (steps from a fixed menu: `clarify`, `meeting`, `plan`, `approval`, `assign`, `review`,
`report`; templates "Software feature" and "Business request" are seeded) and a **team** (a leader agent, members with a
role, one workflow). A **requirement** given to a team runs the workflow version it started with, one step at a time:
the leader asks back, the team meets (the 3D meeting room and its TV follow the meeting), the leader writes a plan the
owner approves, parts run in parallel on members, reviewers check them, and the leader's final report closes it.
Design: `docs/superpowers/specs/2026-12-13-team-workflow-design.md`, requirements: `…-team-workflow-srs.md`.

A rule-based **tracker** (every minute, every instance) alerts the leader once per problem (failed or overdue part,
stalled agent, meeting turn waiting, "ask first" approval waiting, budget, a needed person unavailable); the leader
decides and the tracker applies it, never retrying on its own. Every workspace has a **Tracker** agent whose only tool
reads the status overview (steps, counts, alerts, people's availability, never content): ask it "nhóm A đang ở đâu" on
the web or in Telegram.

## Telegram

1. Create a bot with [@BotFather](https://t.me/BotFather) (`/newbot`), copy the token.
2. Owner adds it in **Kết nối**: `POST /api/connections {"kind": "telegram", "name": "Bot", "token": "<token>"}` (one bot
   per workspace; the token is checked with `getMe` and stored encrypted with `MASTER_KEY`). Set `APP_WEB_URL` to the
   web app's URL so messages link to plans.
3. Each owner links their own chat: **Liên kết Telegram** on the web shows a one-time code and a `t.me/<bot>?start=<code>`
   link (valid 10 minutes). Strangers get no answer at all.

Owners then get the leader's questions (reply to answer), plans with Duyệt / Từ chối / Góp ý buttons, meeting starts
(reply to speak in the meeting), alerts that ask for the owner, the final report, and the **morning report** at the
workspace's hour and time zone (`GET/PUT /api/workspaces/{id}/digest {"hour": 8, "timeZone": "Asia/Ho_Chi_Minh"}`).
`/new <team> <text>` gives a team a requirement; any other plain message is a status question for the Tracker.
The backend long-polls Telegram (no webhook, nothing to expose); see the runbook for the outbox and the poller.

## Real people (Microsoft 365)

An agent can stand for a real person: their availability (and busy-until) shows on the agent, in requirements, Tracker
answers and the morning report, and workflow steps or parts marked `needsPerson` wait for them (busy), let the agent stand
in (`agentFallback`), or ask the owner (away). Setup and the permissions IT must grant: `docs/microsoft-365-spike.md`.

1. Owner adds the company app: `POST /api/connections {"kind": "microsoft", "name": "M365", "tenantId": "…",
   "clientId": "…", "token": "<client secret>"}`.
2. Owner picks the person for an agent by email: `POST /api/agents/{slug}/person {"connectionId", "email"}` returns a
   consent link (7 days). Nothing is read before the person signs in with Microsoft on that page and agrees; they can
   pause or withdraw there at any time, which deletes their status immediately.
3. Only presence and calendar free/busy times are read; titles, attendees and messages never are.

Demo without Microsoft: `APP_PEOPLE_FAKE=true` (dev only) allows a fake connection (`"fake": true`) whose people are set by
hand: `PUT /api/agents/{slug}/person/fake-status {"availability": "in_meeting", "busyUntil": "…"}`.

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
