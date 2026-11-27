# DevDynamics Platform migration and release status

The platform was published as an independent Java and Angular application. The original project and its infrastructure are separate. See the [README](README.md) for current setup and deployment instructions and the [live demo](https://devdynamics-platform.onrender.com/) for the released application.

| Area | Released implementation | Evidence |
| --- | --- | --- |
| Backend | Java 21, Spring Boot REST, PostgreSQL, Flyway, and a protected repository registry. | 21 Maven regression tests passed. Hosted Neon health and migration validation passed. |
| Ingestion | GitHub REST pagination, per-feed watermarks, transactional checkpoints, overlap, and repository-scoped upserts. | A public-repository run stored 6 commits and 7 pull requests. An unchanged sync processed zero records. Replay preserved the stored counts. |
| Frontend | Angular workspace with analytics, repository views, activity search, and health. | Chrome checks at 390, 768, and 1440 px on the Neon-backed preview. Hosted route and refresh smoke checks passed. |
| Search and metrics | PostgreSQL full-text search, optional Elasticsearch, Actuator and Micrometer metrics, and optional Prometheus/Grafana Compose profiles. | Hosted PostgreSQL search and protected metrics passed. External Elasticsearch and Grafana execution remain unverified. |
| Deployment | A single free Render Docker service serves Angular and Spring Boot against independent Neon. The browser uses a read-only demo workspace. | Hosted Docker build, HTTPS, demo initialization, verified SSL configuration, and authorization checks passed. Hosted verification did not load a private repository. |

The ingestion scope is the default branch and a bounded history window. Older history and force-push reconciliation are outside the current release. No EC2 deployment or clean-host backup and restore exercise was performed. Free hosting can introduce cold starts.
