# Phase 5B real GitHub expansion

Phase 5B runs from the feature branch on standard Linux GitHub Actions runners with disposable PostgreSQL 17 and the Maven Wrapper on Java 21. Each repository gets a fresh database schema, one historical backfill, serial requests and capped slices. The existing worker validates public visibility and repository identity, ingests default-branch commits and all PR states, and persists checkpoints transactionally. At each slice-budget pause the test resumes the stored run with a new worker instance. It verifies database totals against committed inserts, checks for repeated repository-scoped keys, and requires terminal success and both feed completion timestamps.

The anonymous experiment completed Prometheus and Spring Boot. Spring Framework stopped in its PR feed at the quota reserve, and the other three jobs were rate-limited at metadata. Its partial counts are independent and excluded from the final totals. [Anonymous run](https://github.com/moto23/Devdynamics-Platform/actions/runs/47317445002)

The serial rerun uses the ephemeral GitHub Actions token with repository contents read access, attached only by the test transport to HTTPS GET requests to `api.github.com`. The production client's credential and visibility rules are unchanged. Each job caps requests at 85 and uses seven-page, 700-record, 90-second work slices under an outer test and workflow deadline. The matrix runs one job at a time. [Serial run](https://github.com/moto23/Devdynamics-Platform/actions/runs/47317748219) · [GitHub rate limits](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api) · [Actions billing](https://docs.github.com/en/billing/concepts/product-billing/github-actions)

## Verified measurements

All six repositories completed both feeds on 4 December 2026 UTC. The table uses the frozen requested windows and elapsed ingestion time measured around worker execution, excluding job setup and schema migration.

| Repository | UTC window start | UTC window end | Commits | PRs | HTTP requests | Ingestion seconds | Checkpoint resumes |
|---|---|---|---:|---:|---:|---:|---:|
| spring-projects/spring-boot | 2026-06-12 10:38:33 | 2026-12-04 10:38:33 | 2,882 | 562 | 37 | 18.771 | 4 |
| spring-projects/spring-framework | 2025-02-22 10:39:29 | 2026-12-04 10:39:29 | 3,822 | 1,118 | 53 | 34.784 | 7 |
| angular/angular | 2026-06-17 10:40:42 | 2026-12-04 10:40:42 | 1,867 | 2,434 | 46 | 35.846 | 6 |
| micrometer-metrics/micrometer | 2025-09-10 10:45:58 | 2026-12-04 10:45:58 | 1,527 | 1,365 | 32 | 27.811 | 4 |
| prometheus/prometheus | 2026-05-08 10:42:27 | 2026-12-04 10:42:27 | 1,914 | 1,734 | 40 | 30.087 | 5 |
| grafana/grafana | 2026-11-05 10:43:43 | 2026-12-04 10:43:43 | 1,565 | 2,217 | 41 | 31.550 | 5 |
| **Total** | | | **13,577** | **9,430** | **249** | **178.849** | **31** |

PostgreSQL stored **23,007 unique repository-scoped records** at **128.64 records per summed ingestion second**. All six database counts matched the worker's inserts. The successful runs recorded zero duplicate keys, zero ingestion retries and zero ingestion failures. Micrometer required one targeted CI job retry after Maven's distribution download failed before ingestion. Each successful job emits sanitized JSON with counts, exact coverage timestamps and key checksums in its log and uploads it as a seven-day artifact. [CI and artifacts](https://github.com/moto23/Devdynamics-Platform/actions/runs/47317748219)

Completed coverage means both API feeds reached their bounded traversal endpoints. This run has no independent upstream completeness denominator. GitHub filters commits by its request date semantics while ingestion stores the commit author timestamp. It counts the same SHA in separate repositories separately and never adds the Phase 3C synthetic workload or earlier live samples to these totals.

For a larger history, keep the frozen window, queue, checkpoint and records in the same approved disposable database for the duration of the job. Resume the stored run after a slice pause or when GitHub's authoritative retry deadline arrives. Continue one worker at a time and exit at the CI deadline. If a window cannot fit, split it into explicit UTC windows sized for the request allowance and ingest overlaps idempotently in the same database. A fresh runner has no previous database state. Counts from independent overlapping attempts cannot be summed. Do not upload database dumps containing raw GitHub records.
