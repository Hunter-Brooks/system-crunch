# ADR 0001: M01 readiness decisions

Status: Approved by developer (2026-12-01), except items marked PENDING.
Requirements: R01 R15 R19. Acceptance: AC01 AC21 AC24 (AC01 and AC21 partly deferred, see decision 4).

## Decisions

1. Java: JDK 21 LTS (Eclipse Temurin 21.0.13) installed, matching the architecture spec. User-level JAVA_HOME set to JDK 21 (approved).
2. Layout: monorepo. Backend in backend/ (Spring Boot, Maven); frontend in frontend/ (Vite, React, TypeScript).
3. Dependency pins: approved (2026-12-01) as listed in IMPLEMENTATION_STATUS.md. Backend Spring Boot 4.2.0 line; frontend TypeScript 5.9.3, react-router-dom 7.18.7. Installation not yet performed.
4. M01 acceptance scope: M01 covers localhost bind, origin validation, health endpoints and secret redaction in logs. Explicit mapping: AC01 (cross-world reference rejection) moves to M02; the AC21 upload traversal items move to M06; the AC21 malicious document instruction items move to M10. The AC21 invalid origin and secret-log items stay in M01. The traceability matrix must be updated to match when M01 starts.
5. PostgreSQL: custom Docker image based on the official postgres image that installs both PostGIS and pgvector.
6. Node: Node.js 22 LTS (22.23.5) installed side-by-side as a zip extract at C:\Users\Grand Nagus\tools\node-v22.23.5-win-x64 (approved). The MSI failed against the existing Node.js 25.9.0 and was not retried. Vite 8 requires Node ^20.19 or >=22.12; Node 20.12.2 does not satisfy it.
7. CI: GitHub Actions. Workflow runs Maven and Vitest suites.
8. Flyway V1 migration: enables PostGIS and pgvector and creates a health table only. Domain DDL begins in M02 and is finalized at that gate.
9. Frontend type packages: @types/react and @types/react-dom ^19 approved (2026-12-02). Not on the original pin list; required for TSX.
10. Local database port: 127.0.0.1:5433 (LWE_DB_PORT=5433), as approved 2026-12-02. Port 5432 is not used.
11. Local database volume reset (approved 2026-12-02, destructive, local dev data only): volume system-crunch_lwe-db-data was removed and recreated because its original password was unknown. The new password was generated locally and written to the git-ignored .env; it is not stored in the repo or the tracker. The other project's volume character-backend_pg_data was not touched.

12. Playwright (@playwright/test 1.65.2, approved pin) is not installed in M01. Judgement call (2026-12-03): M01 has no user-facing behavior beyond the Vite scaffold, so UI tests are Vitest only. Playwright is added at the first milestone with UI behavior, which needs browser downloads and disk space on C:. Reversible on developer request.
13. .env.example variable names (LWE_DB_NAME, LWE_DB_USER, LWE_DB_PASSWORD, LWE_DB_PORT, LWE_SERVER_PORT) are accepted as the M01 naming confirmation (judgement call, 2026-12-03). Values are placeholders; the real password lives only in the git-ignored .env.
15. Health contract (judgement call, 2026-12-03): GET /actuator/health is added to contracts/openapi.yaml with typed responses 200 (status UP), 403 (rejected Origin, empty body) and 503 (status DOWN). Operation-level servers override sets the root path, because the rest of the contract uses /api/v1. Other endpoints remain draft until their milestones.

## Consequences
- Decisions 1, 2, 5, 7 and 8 are implementable without further input once decision 3 is approved.
- Decision 4 changes the acceptance mapping and requires traceability update in docs/testing/traceability.md at M01 start.
- Nothing in this ADR authorizes commits or pushes.
