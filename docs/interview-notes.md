# DevDynamics Platform interview notes

**30-second overview.** I built an Angular 21 and Java 21 engineering analytics workspace. Spring Boot serves the Angular bundle and REST API from one Docker service. Neon PostgreSQL stores repository data and sync state and computes analytics. The live site shows an isolated, read-only demo.

| Interview topic | Talking points |
| --- | --- |
| Architecture | One service and one authoritative database suit the workload and simplify same-origin requests and deployment. JPA handles registry CRUD. SQL handles aggregates, queue operations, and search where control over queries matters. Flyway owns schema changes. |
| GitHub ingestion | A scheduled worker consumes queued runs in bounded batches. It follows GitHub page links, anchors commit scans to a head SHA, and scans PRs in creation order while filtering by update time. Per-feed watermarks advance only on completion. The overlap catches recent changes, and rate-limit pauses preserve the checkpoint. |
| Idempotency | Commit and PR pages are upserted with keys of repository plus SHA or PR number. A transaction writes the page and checkpoint together. A partial unique index allows one unfinished run per repository. Replay of 6 commits and 7 PRs preserved those stored counts. |
| Pagination and PostgreSQL indexes | Activity and contributor APIs return cursors. Registry and search use bounded page sizes, and search has a capped result window. Composite indexes support repository/time queries. GIN indexes support PostgreSQL full-text search on commit messages and SHAs and on PR titles and numbers. |
| Elasticsearch fallback | Elasticsearch stores a derived copy. Reindex in batches, match its revision to PostgreSQL, and switch the alias after a complete build. Use PostgreSQL if Elasticsearch is disabled, stale, or unavailable. The hosted demo uses PostgreSQL. Elasticsearch behavior was tested with mocks. |
| Security | Spring Security protects operator and reindex routes with a server-side admin key. Public routes force demo scope. A separate key can grant metrics-only access. Render loads credentials as runtime secret files. Neon uses certificate verification and channel binding. |
| Monitoring | Actuator and Micrometer expose health, HTTP latency and counts, JVM metrics, and sync outcomes. Prometheus-format output and access control passed live checks. Grafana provisioning is available through Compose. The success-rate panel uses completed outcomes, excluding pauses and cancellations. |
| Deployment trade-offs | A multistage Dockerfile compiles Angular and packages it into Spring Boot. Render supplies the port and health checks. Free compute keeps hosting cost at zero and can introduce cold starts. Default-branch sync and bounded history keep ingestion manageable. Older history and force-push reconciliation would need a separate backfill strategy. |

## Resume bullets

- Built and deployed a GitHub engineering analytics dashboard with Angular 21, TypeScript, Java 21, Spring Boot REST APIs, and Neon PostgreSQL, serving commit, pull request, and contributor insights from one Docker service on Render.
- Implemented resumable GitHub REST ingestion with pagination, transactional checkpoints, rate-limit handling, and PostgreSQL upserts. Verified a replay of 6 commits and 7 pull requests preserved the stored counts.
- Implemented paginated PostgreSQL full-text search, protected REST endpoints, and Micrometer Prometheus metrics. Verified the hosted PostgreSQL search, authentication boundaries, and responsive Angular workflows, with 21 passing Maven regression tests.
