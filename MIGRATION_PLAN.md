# DevDynamics Platform migration plan

## Stage 1 findings

| Legacy area | Reuse in the target |
| --- | --- |
| `DevDynamics.API/Models` and `Data/AppDbContext.cs` | Port repositories, contributors, commits, PRs, languages, and sync runs. Keep unique provider/external IDs and repository-scoped SHA, PR number, and language constraints. Retain repository/time and contributor/time indexes for lists and aggregates. |
| `GraphQL/Query.cs`, `Mutation.cs`, and `Analytics/GitHubAnalyticsQueries.cs` | Map registry CRUD, activation, sync and history, summary, trends, heatmaps, language mix, repository health, and contributor list/detail to REST. Port real-data metric definitions and filter behavior. PR cycle time is open-to-merge for merged PRs, grouped by UTC merge day. |
| `SourceControl/GitHub/GitHubProvider.cs` and `Sync/` | Port metadata and language fetching, GitHub Link pagination, retry and rate-limit handling, overlap windows, stable identities, and manual/scheduled runs. Legacy code can advance watermarks after a truncated fetch. Persist resumable progress and advance completed watermarks only after each feed's window is consumed. |
| `devdynamics-frontend/src/app/` | Reuse the shell, dashboard, repository list/detail and dialogs, contributor pages, and shared charts, filters, tables, and states. Adapt the DTOs and observable service methods in `graphql.service.ts` to Angular HttpClient. Replace Apollo and adapt the settings/admin flow to the target authentication. |
| `Program.cs`, `DevDynamics.API/Dockerfile`, and `render.yaml` | Preserve health checks, environment configuration, and SPA routing through the new Compose stack. The legacy app uses .NET 8, HotChocolate, SQL Server or SQLite, and Render. The Python Flask/RAG toolkit, synthetic DevActivity path, legacy seeds, and benchmark route are outside this migration. |

## Target architecture

- Serve Angular and versioned `/api/v1` REST routes from one origin. Use one Spring Boot service, a simple single-operator authentication model, and server-side access checks for mutations and any private data. GitHub credentials stay server-side.
- Use PostgreSQL with versioned schema migrations and Spring Data JPA. Keep analytics in SQL over stored GitHub facts. Start with a fresh dataset re-ingested using independent credentials.
- A single scheduled worker processes the PostgreSQL sync queue in bounded batches. A partial index prevents duplicate unfinished jobs, and each transaction stores a page with its resume checkpoint. Commit and PR watermarks advance independently at feed completion. A rate-limit reset pauses GitHub work across the queue. [GitHub REST commits](https://docs.github.com/en/rest/commits/commits#list-commits) · [GitHub REST pulls](https://docs.github.com/en/rest/pulls/pulls#list-pull-requests)
- Index commits and PRs in Elasticsearch by stable IDs. Apply scope and authorization filters, cap page sizes, use a deterministic sort, and provide a rebuild from PostgreSQL to repair stale documents or recover from indexing failures. Keep ordinary registry and contributor lists in PostgreSQL.
- Use independent Neon PostgreSQL over verified SSL. Run Angular and Spring Boot locally through one Windows launcher. The Render image packages Angular into the Spring Boot JAR and uses the platform port. Compose keeps optional search and observability services separate.

## Stages and acceptance

| Stage | Acceptance criteria |
| --- | --- |
| 2. Backend foundation | Java 21 Maven Wrapper build, native Spring Boot startup with Neon, Flyway migration on a clean database, health check, and authenticated repository create/read/update, enable/disable, and remove. Verify duplicate identity rejection. Provide Docker and Compose configuration for remote deployment and exclude `/.reference/` from Git and build contexts. |
| 2C. Core backend MVP | Implemented. `POST/GET /api/v1/repositories/{id}/sync` queues and reads sync runs. Authenticated PostgreSQL summary, demo seed, analytics, filters, activity pagination, and database health passed against Neon. |
| 3. Search and observability | Implemented. `GET /api/v1/search` identifies the serving engine and falls back to PostgreSQL. `POST /api/v1/search/reindex` rebuilds the optional index. Protected Actuator metrics and Prometheus/Grafana profiles are configured. Verify V3 on Neon and reindex, scrape, and dashboard behavior on the optional services. |
| 4. Angular frontend | Implemented in `frontend/` using Angular 21, Hallmark Custom, and typed REST services. Overview, repositories, commits, PRs, contributors, search, and system health verified in Chrome at 390, 768, and 1440px against the Neon-backed preview. The public demo is read-only and the GitHub workspace is available through the local operator gateway. |
| 5. Integration and deployment readiness | Fresh DPAPI launcher, job cleanup, 21 Maven tests, live Chrome smoke, and anonymous GitHub initial sync, incremental check, and duplicate replay verified. A production-equivalent JAR served Angular and REST on the runtime port and kept the public fixture isolated. |
| 6. GitHub and Render deployment | Published to GitHub. The Docker image built on Render and runs on one Free Singapore web service in a cardless Hobby workspace. The existing independent Neon project is on the Free plan. Hosted health, demo analytics, filters, pagination, PostgreSQL fallback, Chrome routes, and authentication boundaries passed. [Live demo](https://devdynamics-platform.onrender.com/) |

## Readiness and blockers

- Target `origin` fetch/push URLs match. The repository-level ignore rule excludes `.reference/`. [Target repository](https://github.com/moto23/Devdynamics-Platform)
- Stage 2 live Neon smoke passed per the operator. Run `.\scripts\dev-local.ps1` to apply current migrations and verify the PostgreSQL path. The launcher reuses a checkout-specific Windows DPAPI store. With Elasticsearch configured separately, run `.\scripts\smoke-local.ps1 -SeedDemo -Reindex -ExpectedEngine elasticsearch`.
- Angular 21 builds on Node 24. Start the full local workspace with `.\scripts\dev-local.ps1 -Frontend`. [Angular compatibility](https://angular.dev/reference/versions)
- The Stage 5 GitHub check stored 6 unique commits and 7 unique pull requests. An unchanged incremental run processed zero, and a replay left both counts unchanged. Private ingestion needs a least-privilege GitHub token. No private repository was loaded during hosted verification.
- The hosted app uses runtime-only secret files with verified Neon SSL and channel binding. Free Render instances can take more than a minute to start after idling. External Elasticsearch, containerized Prometheus/Grafana, and a clean-host EC2 backup and restore exercise remain unverified.
