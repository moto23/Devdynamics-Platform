# DevDynamics Platform

**[Open DevDynamics](https://devdynamics-platform.onrender.com/)** · **[Open the public GitHub dashboard](https://devdynamics-v2-static-preview.vercel.app/dashboard)** · [API documentation](#repository-api) · [Interview notes](docs/interview-notes.md)

DevDynamics turns verified public GitHub activity into read-only repository, commit, pull request, and contributor analytics. The dashboard distinguishes historical coverage, the last successful sync, live API availability and current publication eligibility.

## Production GitHub analytics

The [Render dashboard](https://devdynamics-platform.onrender.com/dashboard) serves Angular, the public Spring API, and the protected operator workspace. The [Vercel dashboard](https://devdynamics-v2-static-preview.vercel.app/dashboard) serves the same public views, uses Render for live data, and can show an independently published aggregate snapshot during a Render outage.

### Production coverage on 5 December 2026

| Repository | Backfill window (days) | Unique commits | Unique PRs | Latest sync |
| --- | ---: | ---: | ---: | ---: |
| angular/angular | 170 | 1,864 | 2,423 | 12 |
| grafana/grafana | 29 | 1,548 | 2,199 | 15 |
| micrometer-metrics/micrometer | 450 | 1,528 | 1,372 | 8 |
| prometheus/prometheus | 210 | 1,923 | 1,740 | 13 |
| spring-projects/spring-boot | 175 | 2,882 | 558 | 14 |
| spring-projects/spring-framework | 650 | 3,822 | 1,120 | 11 |
| **Total** | | **13,567** | **9,412** | |

The protected operator API confirmed **22,979 unique repository-scoped records**, six successful runs, and an empty queue with zero paused runs. The production database audit recorded both feed checkpoints complete for all six repositories, zero duplicate keys, and 31,301,632 database bytes. The live coverage API confirmed both feed watermarks and current publication eligibility for all six. Windows describe bounded backfills. They do not guarantee complete GitHub history. [Isolated 23,007-record CI benchmark](docs/phase5b-expansion.md)

Both hosted dashboards showed **11,405 commits, 8,846 PR openings and 5,688 PR merges** in the snapshot's bounded 366-day UTC window. Browser checks confirmed all six entries in the repository list and exercised the activity charts, filtered commit history and pagination, PR history, contributor rankings, and exact SHA-prefix lookup. [Render screenshot](docs/production-render-overview.png) · [Vercel screenshot](docs/production-vercel-overview.png)

### Publication and recovery

Production uses a dedicated zero-scope GitHub credential for public metadata and numeric feeds. Credentialed public responses must carry an explicitly empty OAuth scope header. The metadata must confirm public visibility for the stored GitHub repository ID. Only successful metadata verification renews the deadline. PostgreSQL applies the current approval epoch to public rows. Public endpoints omit commit messages, PR titles, author names, and email addresses.

While Render is awake, the visibility worker starts checking repositories after 20 minutes. PostgreSQL expires eligibility after 30 minutes. During a cold-start check, Render initially timed out and subsequently served live data for all six repositories. Public coverage showed renewed verification timestamps with the same completed feed watermarks. With the previous Blob expired, both hosts rendered from the live API. Vercel hid expired data when Render was blocked in the test browser and rendered the refreshed Blob under the same simulated outage. Commit and PR history, live-only contributor queries, and reference lookup require the API.

The refreshed snapshot was published at **12:03:42 IST** with an expiry deadline of **12:31:42 IST** on 5 December 2026. Public readback confirmed the six repository names, the manifest's SHA-256 digest, and a 90,122-byte envelope. The deadline is the earliest included repository's current visibility deadline. Publication and historical ingestion remain operator-triggered. The static shell loads independently, and expired data is hidden when live data is unavailable. A 20-minute publishing schedule would require 2,160 Blob writes in 30 days before retries, above the Hobby allowance of 2,000 advanced operations. [Render Free](https://render.com/docs/free) · [Vercel Blob allowances](https://vercel.com/docs/vercel-blob/usage-and-pricing)

The [one-shot publisher](scripts/publish-verified-snapshot.mjs) checks the existing pointer, the six approved sources, the authoritative deadlines, and payload integrity. It conditionally overwrites the existing object using its ETag, then reads back the stored bytes. A withdrawn pointer requires a separate release decision. From the checkout, use Node 22.23 with `@vercel/blob` 2.8 on the module path and the project's configured development OIDC environment.

```powershell
vercel env run -p devdynamics-v2-static-preview -e development -- node scripts/publish-verified-snapshot.mjs --check
```

Use `--publish` for an authorized write and `--verify` to check a current pointer. Expiry and withdrawal cannot recall previously downloaded copies.

### Deployed revisions

Render deploy `dep-dc9q6c0u01pc73b0e4p0` runs `69f2574` with Java 21 and the existing Flyway V8 schema on Neon PostgreSQL 18. Vercel deploy `dpl_9NmxkXWYYPs9swj5qHGHusArbhp3` serves the unified frontend built from `35f313d`. An unauthenticated request to the protected operator API returned HTTP 401. Public search uses PostgreSQL. The release uses Render Free, Neon Free, and Vercel Hobby. No paid resource or upgrade was used for the release continuation. [CI run for `69f2574`](https://github.com/moto23/Devdynamics-Platform/actions/runs/47484797870)

## Phase 4C operator workspace

The Spring Boot origin serves the session-authenticated operator at `/operator`. Its overview shows queue, search and publication readings. Repository settings, bounded sync controls and publication decisions share a searchable registry. The independent static build includes public analytics only. The release review contains measured landing timings, verification limits and the cutover and rollback procedure. [Phase 4C release review](docs/phase4c-release.md)

Isolated release acceptance exercised the combined browser against Spring Security and PostgreSQL 17. Chromium, WebKit and the pinned Firefox build each passed 42 responsive accessibility checks. [Browser and database results](docs/phase4c-release.md#verification-and-review)

## Phase 4B public analytics

On the independent static build, open the activity atlas at `/commits`, contributor constellation at `/contributors`, PR intelligence at `/pulls`, coverage at `/repositories`, public operations at `/system`, or reference lookup at `/search`. Public identifiers link to GitHub. Filters, selected days and graph nodes are shareable in the URL. Search takes a repository and a SHA prefix or exact PR number. Numeric input can match either.

The public viewer uses credential-free GETs. Eligible snapshots supply daily activity and full-export merge statistics during a live outage. Relationship edges, filtered contributor activity, history, open PR age, verification deadlines and reference lookup require a live response. Operator routes remain on Spring Boot.

From `frontend`, run `npm run build:static`, `node --test snapshot-contract.test.mjs intelligence-contract.test.mjs`, `node verify-static.mjs` and `node verify-intelligence.mjs`. The browser tests use Chrome, loopback servers and synthetic test fixtures. [Source behavior and verification](V2_PLAN.md#phase-4b-public-analytics)

## Phase 4A feature-branch frontend

The redesigned application opens at `/`. Choose **Explore dashboard** or visit `/dashboard` directly. Existing repository, activity, search and operations URLs still work. Administration uses the configured Spring origin. The landing renders without an API connection, and the dashboard explains withdrawn or expired publication.

Inspect the original hero, themes and responsive screenshots in the [design notes](frontend/DESIGN.md#phase-4a-observatory). To reproduce the browser checks, run `npm run build:static`, `node verify-static.mjs` and `node verify-observatory.mjs` in `frontend` with Node 24 and Chrome. All test servers bind to loopback. See the [Phase 4A measurements](V2_PLAN.md#phase-4a-visual-foundation).

## Features

- Filter commit trends, PR merge times, and contributor activity by repository and time range.
- Look up public commit SHA prefixes and exact PR numbers. Authorized machine clients can use protected full-text search.
- Register repositories and queue resumable GitHub syncs through the authenticated operator workspace.
- Inspect public service health and protected HTTP, JVM, and ingestion metrics.

## Architecture

```mermaid
flowchart LR
    Browser["Angular 21 browser"] -->|Static frontend| Vercel["Vercel CDN"]
    Browser -->|Verified snapshot| Blob["Vercel Blob"]
    Browser -->|Live HTTPS API| App["Spring Boot REST + Angular assets<br/>One Render Docker service"]
    App -->|Verified TLS| DB[("Neon PostgreSQL<br/>Data, analytics, sync queue, search")]
    App -->|Resumable REST ingestion| GH["GitHub API"]
    App -.->|Optional search index| ES["Elasticsearch"]
    Metrics["Optional Prometheus + Grafana"] -.->|Protected scrape| App
```

The frontend uses Angular 21 and TypeScript. The backend uses Java 21, Spring Boot 3.5, Spring Data JPA, JDBC, and Flyway. Docker packages both layers into one service. PostgreSQL is authoritative for publication eligibility and public search. Micrometer produces Prometheus metrics, with an optional Grafana dashboard.

## Verified results

- **21 Maven regression tests passed.** Chrome smoke tests covered desktop, tablet, and mobile layouts.
- A live GitHub sync stored **6 unique commits and 7 unique pull requests**. An unchanged incremental sync processed zero records, and checkpoint replay left both stored counts unchanged.
- The hosted Docker release passed health, demo analytics, PostgreSQL search and pagination, direct route refresh, and authentication checks. [Detailed verification](#verification)

## Build and test in PowerShell

With JDK 21 configured in `JAVA_HOME`, run from the repository root.

```powershell
.\mvnw.cmd --version
.\mvnw.cmd clean verify
```

The backend regression suite includes mocked data-access cases and real loopback HTTP checks. Live checks are listed under [Verification](#verification).

## Run natively with Neon

For first-time setup, copy the direct connection string or quoted `psql` command from the independent Neon project. Run the same command for setup and every subsequent session. The launcher saves the connection and generated admin key with Windows DPAPI under `%LOCALAPPDATA%\DevDynamics-Platform`, in a directory specific to the checkout. The same Windows account can reuse them after closing PowerShell, restarting VS Code, or rebooting. [Neon Java connection guide](https://neon.com/docs/guides/java) · [pgJDBC SSL configuration](https://jdbc.postgresql.org/documentation/ssl/)

```powershell
.\scripts\dev-local.ps1
```

### Run the Angular workspace

With Node.js 24 and Java 21 available, start both services from the project root.

```powershell
.\scripts\dev-local.ps1 -Frontend
```

Open the printed frontend URL, normally `http://127.0.0.1:4200`. The launcher builds Angular, runs the backend smoke suite, and passes the actual backend port to the loopback gateway. Stop an earlier `dev-local.ps1` session before starting the combined launcher. The same saved DPAPI credentials are reused.

The local development gateway keeps the machine credential server-side. Use the same-origin operator workspace to edit repository settings and queue synchronization.

The Docker build packages Angular inside the Spring Boot JAR and serves it on the same origin. The loopback operator gateway runs exclusively during local development. [Frontend design system](frontend/DESIGN.md)

Run `npm ci` and `npm run build` from `frontend/` for a standalone frontend build. From the root, `.\scripts\dev-local.ps1 -Frontend -VerifyOnly` starts both services, runs the backend and Chrome smoke suites, and stops the session. It uses installed Chrome, or the executable at `CHROME_PATH`.

The launcher ignores inherited credentials and passes its selected backend port directly to the frontend. If a preferred port is occupied, it prints the alternate port. It leaves existing listeners alone. Press Ctrl+C to stop the session. Its Windows Job Object also closes the session’s child processes when the launcher exits.

```powershell
# Run only when the independent Neon connection details change. Copy the new connection first.
.\scripts\dev-local.ps1 -ImportNeon
```

For optional Elasticsearch verification or other manual startup, set the variables in the terminal first. The managed launcher uses PostgreSQL search.

```powershell
$neonHost = Read-Host 'Neon direct endpoint hostname'
$neonDb = Read-Host 'Neon database name'
$env:SPRING_DATASOURCE_URL = "jdbc:postgresql://${neonHost}:5432/${neonDb}?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory&channelBinding=require"
$env:SPRING_DATASOURCE_USERNAME = Read-Host 'Neon database role'
$env:SPRING_DATASOURCE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Neon password' -AsSecureString)).Password
$env:DEVDYNAMICS_ADMIN_KEY = [System.Net.NetworkCredential]::new('', (Read-Host 'DevDynamics admin key' -AsSecureString)).Password
.\mvnw.cmd spring-boot:run
```

Set `GITHUB_TOKEN` in the backend process for private repositories or a larger request budget. A fine-grained token needs repository Contents and Pull requests read access for the repositories you intend to ingest. An unset token enables rate-limited public ingestion. [GitHub REST rate limits](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api)

## Repository API

Send `X-Admin-Key` with every `/api/v1/` request. The Actuator health endpoint is public.

| Method and path | Behavior |
| --- | --- |
| `GET /api/v1/repositories` | List active repositories by default. Accepts zero-based `page`, `size` from 1 to 100, and `includeInactive`. |
| `POST /api/v1/repositories` | Register `{"fullName":"owner/name"}`. Names are canonicalized to lowercase and duplicates return HTTP 409. |
| `GET /api/v1/repositories/{id}` | Read a repository by ID. |
| `PUT /api/v1/repositories/{id}` | Replace `nickname`, `notes`, `pinned`, and `syncIntervalMinutes`. Supply `pinned` as a boolean. Use null for optional unset values. |
| `PATCH /api/v1/repositories/{id}/activation` | Set `{"active":false}` to disable or `{"active":true}` to enable. |
| `DELETE /api/v1/repositories/{id}` | Delete the repository and its associated ingestion records. |
| `POST /api/v1/repositories/{id}/sync` | Queue a sync for an active GitHub repository. Returns HTTP 202 with the queued or existing unfinished run. |
| `GET /api/v1/repositories/{id}/sync` | Read the latest run, including status, phase, retry time, and counts. |

Sync imports default-branch commits and pull requests updated within the initial 30-day window. Later runs use separate completed watermarks and a ten-minute overlap. Commit pages are anchored to a head SHA. PR pages are scanned in creation order and filtered by update time so edits to old PRs can be picked up without reshuffling pages. Page data and checkpoints commit together. Rate-limit pauses resume automatically. A repository opts into scheduled sync when `syncIntervalMinutes` is set.

The released sync scope is the default branch and its timestamp window. Force-push reconciliation and backdated commits outside the overlap may require a backfill. Run counters describe rows processed, so overlaps can contribute to more than one run. Analytics count stored rows.

### V2 Phase 1A ingestion and publication

The feature branch adds the following administrator routes under `/api/v1/repositories/{id}/sync`. Continue to use `X-Admin-Key`.

| Method and suffix | Behavior |
| --- | --- |
| `GET /policy`, `PUT /policy` | Read or replace repository defaults. Supply `lookbackDays`, `requestBudget`, `pageBudget`, `recordBudget` and `executionSeconds`. Optional `startDate` is an ISO-8601 timestamp and takes precedence over lookback. |
| `POST /backfill` | Queue a historical run, with independent commit and PR completion timestamps and no change to incremental watermarks. One unfinished run is allowed per repository. |
| `POST /pause`, `POST /resume` | Pause safely at the last committed checkpoint or begin a new work slice with the same run, plan and checkpoint. A GitHub cooldown still applies after resuming. |
| `PUT /publication` | Set `{"approved":true}` to opt in, or `{"approved":false}` to withdraw. Approval alone does not publish any rows. |

Default slices allow 24 requests, 20 committed pages, 1,000 decoded source records and 300 elapsed seconds. The worker reserves the next full page before fetching it and pauses before starting another request near the deadline. GitHub connect and read timeouts still apply to the in-flight request. The request counter covers HTTP attempts recorded by a committed transaction, so abrupt termination or DB rollback can replay an unrecorded request. Track request attempts, committed pages, received records, inserts, substantive updates, retries, failures and both feed completions through `GET /sync`. Overlap replays can count as processed without inserting or changing rows.

Commits are pinned to the resolved default-branch head. Explicit historical PR backfill pages newest creation first and stops when it crosses the selected start date. Historical PRs represent the state observed during the import. Incremental PRs scan oldest creation first and apply the frozen update window with a ten-minute overlap. This preserves coverage of edits to old PRs and can require multiple bounded slices for large repositories. It does not reconcile force-pushed commits, transferred/deleted PRs or backdated commits outside the overlap. Metadata and head requests use scoped ETags in the running worker.

Public reads are available at `GET /api/public/repositories`, `GET /api/public/analytics/{summary,commit-trends,pr-cycle-time}` and `GET /api/public/search?repository=owner/name&q=123`. Public search matches a commit SHA prefix or exact PR number. Results link back to GitHub and omit names, email, messages, titles and internal IDs. Analytics use bounded UTC date ranges and aggregate contributor activity as an engineering activity indicator. The existing fixture retains its own endpoints. Authenticated search and optional Elasticsearch remain available on the existing admin API.

Run a backfill after approval to attest source rows in the current approval epoch. A worker rechecks availability on GitHub starting 20 minutes after the last verification. The PostgreSQL publication view expires verification at 30 minutes if rechecks cannot run. Observed loss of access or a changed repository identity revokes approval. Transient verification failures suppress visibility. Withdrawal, disablement and deletion exclude rows on subsequent reads. GitHub changes between observations can only be detected at the next check. Snapshot exports use the same view and row epoch, include an expiry, and support withdrawal at the publication pointer. Previously downloaded copies cannot be recalled.

For the optional PostgreSQL test, point `DEVDYNAMICS_TEST_JDBC_URL` at an explicitly disposable loopback PostgreSQL database and set `DEVDYNAMICS_TEST_DB_USER` and `DEVDYNAMICS_TEST_DB_PASSWORD` through protected environment variables. The test creates and drops a unique schema. Ordinary verification runs without these settings. For this checkout’s local launcher, use the supported `-ImportNeon` flow only with a confirmed non-production endpoint. The existing launcher reuses DPAPI vaults only at their original checkout path under the same account and machine. It does not import another checkout’s vault or identify whether an endpoint is production.

### V2 Phase 1B operator workspace

Open `/operator` on the Spring Boot origin. Browser sign-in uses the fixed `operator` account and a bcrypt password hash from `DEVDYNAMICS_OPERATOR_PASSWORD_HASH`. Supply a cost 10–14 bcrypt hash as a server secret when enabling the workspace. An absent hash disables sign-in. The existing `DEVDYNAMICS_ADMIN_KEY` and `DEVDYNAMICS_METRICS_KEY` continue to protect their original stateless routes. The browser never receives either key. The path-scoped session cookie defaults to Secure, HttpOnly and SameSite=Strict. The session ID rotates on sign-in, with a 20-minute idle timeout and an eight-hour maximum age. The single operator account gets five sign-in attempts per minute per backend instance. For a deliberate local HTTP test, set `DEVDYNAMICS_OPERATOR_SECURE_COOKIE=false` only on the loopback process.

The operator API shares the registry and queue. It verifies a new repository with GitHub before registration. Approval requires known public metadata and publication still depends on current public visibility verification. Browser deletion requires prior deactivation and the typed repository name. Status includes distinct stored row counts, retry and checkpoint state, last successful incremental sync and next eligible scheduled time. Intervals range from 5 to 10,080 minutes. `DEVDYNAMICS_SCHEDULE_ENABLED` defaults to false. When enabled, scheduled enqueueing works while Spring Boot is awake. Manual queue processing and public visibility rechecks use their existing independent worker control. Audit records contain fixed action/outcome labels, a time and optional repository ID.

The feature-branch integration workflow uses disposable PostgreSQL 17 on a standard Ubuntu runner and Java 21 via Maven Wrapper. A feature-branch commit containing `[github pilot]` also enables the bounded anonymous Micrometer pilot. Production snapshot publication is manual and scheduled ingestion is disabled.

### V2 Phase 2A static delivery

`GET /api/public/snapshot` returns a versioned GitHub aggregate export from a read-only PostgreSQL repeatable-read transaction. Each included repository has a successful run in its current approval epoch and current public visibility verification. The export covers up to 12 repositories and 366 UTC dates, with a 512 KiB payload ceiling. It includes counts, anonymous contributor aggregates, event days, cycle-time statistics, observed ranges and sync times. Raw messages, identities, emails and fixture data are excluded. Observed ranges describe stored activity and do not guarantee complete source history.

Build from `frontend/` with `npm run build:static`. Set `DEVDYNAMICS_PUBLIC_API_ORIGIN` and optionally `DEVDYNAMICS_OPERATOR_ORIGIN` to exact HTTPS origins. On Spring Boot, set `DEVDYNAMICS_PUBLIC_ORIGINS` to the comma-separated exact origins allowed to read the public APIs. The browser sends no credentials to the public APIs. The combined build reads the same public API on its own origin and keeps operator traffic same-origin. Static hosting serves `dist/static/browser` with client-route fallback and `Cache-Control: no-store` on `/delivery/*`. See the independent [Vercel configuration](frontend/vercel.json) and [Render Static Site template](frontend/render-static.yaml).

Stage an approved export alongside that build with `node prepare-delivery.mjs --snapshot <file>`. It validates the schema, byte size and expiry, stages the versioned payload, then atomically replaces the SHA-256-bound manifest. An empty or expired export cannot be staged as published. `node prepare-delivery.mjs --withdraw` replaces the pointer with a withdrawal and removes staged versions. The publishing destination must publish the directory as one release and purge its old CDN artifacts where supported. Keep exports out of Git and do not extend their deadlines during packaging. Downloaded copies cannot be recalled.

The static viewer checks its manifest independently of Spring, rechecks it every 30 seconds while visible, and hides invalid, revoked or expired data. It tries live refresh in the background with three bounded attempts; live search requires an available API. A valid observed live response supersedes earlier cached content, including an empty eligibility result. The hard deadline is the earliest included repository’s existing 30-minute visibility deadline. Infrequent refresh therefore leaves deliberate gaps when live data is unavailable. The shell still loads. The preview workflow uses at most 60 anonymous GitHub API reads, exports only from disposable PostgreSQL and uploads a one-day review artifact. Its contents still expire at the original deadline. The manual trigger becomes available when the workflow exists on the default branch. Feature-only CI can opt in using the documented commit marker. Production snapshot publication is manual. Scheduled production refresh remains disabled.

## Analytics API

All routes are GET under `/api/v1/analytics`. They accept `repository` as `owner/name`, `contributor` as a GitHub login, `excludeBots`, `startDate` and `endDate` as ISO-8601 instants, and `demo=true` to query only the fixture.

| Path | Result |
| --- | --- |
| `/summary` | Commit, repository, and contributor counts, PR totals, and average, median, and p95 merge cycle hours. PR totals retain the legacy repository/contributor scope. Dates scope commits and cycle-time metrics. |
| `/commit-trends` | Daily commit counts by UTC author date. |
| `/pr-cycle-time` | Average open-to-merge hours and merged count by UTC merge day. |
| `/contributors` | Commit-based rankings with PR totals and the legacy activity score. Supports `search`, `sortBy` (`commits`, `repositories`, `lastActivity`, or `score`), and `descending`. |
| `/activity` | Commit or pull request rows. Set `type=commits` or `type=pull-requests`. PR activity accepts `state=open\|closed\|merged` and uses PR update date. |

Contributor and activity responses use `{items,pageInfo}`. Set `first` from 1 to 100 and pass the returned `pageInfo.endCursor` as `after` with the same filters. Normal analytics exclude all synthetic fixture rows.

## Activity search

`GET /api/v1/search` accepts `q`, `repository`, `contributor`, `type=commit\|pull-request`, and `demo=true`. Set zero-based `page` and `size` from 1 to 100. Results are newest first, with a 10,000-result window. The response includes `items`, `page`, `size`, `hasNext`, and `engine` (`postgresql` or `elasticsearch`). Both engines search commit messages or SHAs and PR titles or numbers. Tokenization can differ for punctuation.

Elasticsearch is off by default. Set `DEVDYNAMICS_SEARCH_ENABLED=true` and `SPRING_ELASTICSEARCH_URIS`. For a secured cluster, set `SPRING_ELASTICSEARCH_USERNAME` and `SPRING_ELASTICSEARCH_PASSWORD`; use HTTPS when the cluster is off-host. Set a distinct `DEVDYNAMICS_SEARCH_INDEX` for each backend using a shared cluster. The configured role needs read, write, and index/alias management on that prefix. [Spring Boot Elasticsearch configuration](https://docs.spring.io/spring-boot/3.5/reference/data/nosql.html)

After ingestion or repository changes, the app rebuilds the derived index in batches at the next scheduled refresh, normally within one minute. It publishes the new index through an alias only after a complete build. Requests fall back to PostgreSQL while the index is absent, stale, or unreachable. `POST /api/v1/search/reindex` forces a rebuild and uses the same admin authentication as search.

```powershell
.\scripts\smoke-local.ps1 -Reindex -ExpectedEngine elasticsearch
```

## Metrics

`GET /actuator/metrics`, `/actuator/metrics/{name}`, and `/actuator/prometheus` accept `X-Admin-Key` or the dedicated `X-Metrics-Key` set by `DEVDYNAMICS_METRICS_KEY`. The metrics key grants access only to metrics. Actuator publishes JVM memory, CPU, HTTP request counts, latency histograms and status codes. The ingestion counters and duration timer record committed pages and terminal success or failure. Processed record counts include upserted overlap rows. Cancels and retry pauses are excluded from the success-rate denominator. Grafana leaves the success rate blank when no runs finished in the query window.

## Verification

- A fresh PowerShell process reused the saved credentials and passed the full Neon and Chrome smoke suites. The browser checked navigation, analytics filters, search pagination, authentication boundaries, and 390, 768, and 1440px layouts.
- Anonymous GitHub ingestion of `yii2-extensions/template` stored 6 unique commits and 7 unique pull requests. The incremental run processed 0 new records. Rewinding the checkpoints reprocessed 6 commits and 7 pull requests, with stored counts still 6 and 7. The public demo excluded those records. The temporary registry entry was removed.
- The production-equivalent JAR served Angular and the REST APIs together using a dynamically selected `PORT`. Chrome verified direct route refresh and the demo workspace against live Neon. All 21 Maven tests passed.
- Render built and deployed the Docker image on Free compute. The live demo passed health, repository, commit, PR and contributor analytics, filtered PostgreSQL search, cursor and page navigation, and direct route refresh in Chrome.
- Live authorization checks rejected anonymous mutations, synchronization, reindexing, and metrics requests. The independent production key authenticated server-side requests. A scan of the deployed Angular assets and sampled public responses found no matching credential values. Public endpoints served only demo fixtures. The hosted check did not load a private GitHub repository.
- External Elasticsearch, Grafana, and EC2 execution remain unverified. Flyway validated all three migrations on hosted Neon PostgreSQL 18 and reported a compatibility warning for that PostgreSQL version.

## Render deployment

[render.yaml](render.yaml) describes one free Docker web service in Singapore tracking `main`. The hosted service has automatic deployment disabled. The image builds Angular and Maven separately and runs Java 21 with a container-aware heap limit. Spring Boot binds to Render’s `PORT` and serves Angular and REST on one origin. Render checks `/actuator/health`. [Render Docker deployment](https://render.com/docs/docker) · [Render port binding](https://render.com/docs/web-services#port-binding)

The live deployment uses one Free instance, the Starter build pipeline on a Hobby workspace without a payment method, and the independent Neon Free project. Preview instances and additional infrastructure are disabled. [Live health endpoint](https://devdynamics-platform.onrender.com/actuator/health)

| Variable | Configuration |
| --- | --- |
| `SPRING_DATASOURCE_URL` | Required. Use `jdbc:postgresql://<neon-host>:5432/<database>?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory&channelBinding=require`. Keep user and password separate. |
| `SPRING_DATASOURCE_USERNAME` | Required. Role for the independent Neon database with access to the app schema and Flyway migrations. |
| `SPRING_DATASOURCE_PASSWORD` | Required. Store in a Render Secret File. |
| `DEVDYNAMICS_ADMIN_KEY` | Required. Generate a separate production key and store it in a Render Secret File. |
| `GITHUB_TOKEN` | Optional. Enables private repository reads or higher GitHub quotas. |
| `DEVDYNAMICS_METRICS_KEY` | Optional. Separate credential for metric scrapers. |
| `DEVDYNAMICS_SEARCH_ENABLED` | Defaults to `false` in the Blueprint. For Elasticsearch, set `SPRING_ELASTICSEARCH_URIS` and any required `SPRING_ELASTICSEARCH_USERNAME`, `SPRING_ELASTICSEARCH_PASSWORD`, and `DEVDYNAMICS_SEARCH_INDEX`. |

Use the independent Platform repository and a Hobby workspace without a payment method. To keep credentials out of Docker build arguments, attach four Render Secret Files named `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, and `DEVDYNAMICS_ADMIN_KEY`. Each file contains only its corresponding value. The deployment sets `SPRING_CONFIG_IMPORT=configtree:/etc/secrets/` so Spring reads them at runtime. Keep optional credentials in server-side secret files if enabled. After health reports `UP`, verify the public API and sign in to the same-origin operator workspace before starting ingestion. Free instances sleep after 15 minutes of inactivity. The first request after idle may take more than a minute. [Render Docker secrets](https://render.com/docs/docker-secrets) · [Render Free limits](https://render.com/docs/free)

## Optional Docker Compose services

On a future Docker-enabled host, export the JDBC and admin variables. Run `docker compose up -d --build` for the backend and PostgreSQL search. To include Elasticsearch, set `ELASTIC_PASSWORD` and `DEVDYNAMICS_SEARCH_ENABLED=true` and add `--profile search`. For the `observability` profile, set `DEVDYNAMICS_METRICS_KEY` and `GRAFANA_ADMIN_PASSWORD`. Prometheus reads its scrape key from a Compose secret. Grafana binds to host loopback on port 3000, while Elasticsearch and Prometheus stay on the Compose network. Use the Elasticsearch host prerequisites before enabling its profile. [Prometheus scrape configuration](https://prometheus.io/docs/prometheus/latest/configuration/configuration/) · [Grafana provisioning](https://grafana.com/docs/grafana/latest/administration/provisioning/) · [Elasticsearch Docker requirements](https://www.elastic.co/docs/deploy-manage/deploy/self-managed/install-elasticsearch-docker-prod)

```powershell
docker compose --profile search --profile observability config --quiet
docker compose --profile search --profile observability up -d --build
docker compose --profile observability exec prometheus promtool check config /etc/prometheus/prometheus.yml
```
