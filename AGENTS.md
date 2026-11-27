# DevDynamics Platform

- Work in the target workspace. Its Git remote is `https://github.com/moto23/Devdynamics-Platform.git`.
- Treat `.reference/legacy/` as strictly read-only and keep it ignored and outside commits, build contexts, and deployment artifacts. Never modify, push to, or redeploy the original repository or its live application.
- Use independent databases, credentials, storage, and deployment resources. Keep secrets out of Git, frontend bundles, and logs.
- Follow the authorized stage in `MIGRATION_PLAN.md`. Use Maven Wrapper in PowerShell for local builds and tests and run Spring Boot natively. Use an independent Neon PostgreSQL database with SSL. Reserve Docker and Compose execution for remote deployment.
- Avoid global Maven, Docker Desktop, WSL, virtual machines, and local PostgreSQL installation. Use mocks when credentials are unavailable and report any unverified integration.
- Keep the stack simple. Use Java 21, Spring Boot, Spring Data JPA, REST, Angular, PostgreSQL, Elasticsearch, Docker Compose, and Actuator/Micrometer with Prometheus and Grafana. Target a single AWS EC2 host.
- Reuse the legacy Angular components, analytics definitions, ingestion patterns, and schema where practical. Keep PostgreSQL authoritative, sync retry-safe, and list/search APIs bounded.
- Use Hallmark only in Stage 4 for the dark forest-green and emerald glassmorphism dashboard.
- Report only verified results. Never fabricate analytics, benchmarks, or tests. Use explicit test fixtures and keep them out of operational data.
