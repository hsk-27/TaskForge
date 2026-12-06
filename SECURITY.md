# Security Policy

## Supported Versions

| Version | Supported          |
| ------- | ------------------ |
| 1.0.x   | :white_check_mark: |

## Reporting a Vulnerability

TaskForge takes security and software reliability seriously. If you discover a vulnerability or potential security flaw:

1. **Do not create a public GitHub issue.**
2. Please report the issue privately by emailing the maintainers or using GitHub Private Vulnerability Reporting.
3. Include:
   - Detailed description of the vulnerability.
   - Steps to reproduce or proof-of-concept code.
   - Potential impact on concurrent workers, database connections, or API endpoints.

We will acknowledge receipt within 48 hours and work with you to test and deploy a fix.

## Deployment & Credential Hardening Baseline

- **Externalized Credentials:** Configure `DB_USER` and a strong `DB_PASSWORD` via environment variables or an untracked `.env` file (never commit `.env`, `.key`, `.pem`, or keystore files). Under the `postgres` profile, `ProductionConfigValidator` fails startup cleanly when credentials are missing, unresolved, or weak defaults.
- **Database Least Privilege:** For managed PostgreSQL instances, provision a dedicated non-superuser role (`NOSUPERUSER NOCREATEDB NOCREATEROLE`) owning only the TaskForge database/schema (e.g., `taskforge_app`). In Docker Compose, PostgreSQL binds strictly to `127.0.0.1`.
- **Secret Redaction & Error Safety:** `SecretRedactor` masks embedded database passwords, bearer tokens, API keys, and sensitive JSON fields before storage or serialization across API responses, lifecycle events, metrics aggregates, and `/api/v1/jobs/export`. Generic internal errors return sanitized messages to clients without internal exception details.
- **Minimal Production Exposure:** Under the `postgres` profile, Actuator exposes only `/actuator/health` without internal detail dumps, Swagger UI defaults to disabled (`SPRINGDOC_ENABLED=false`), CORS disallows credentials (`allowCredentials=false`) and wildcard `*`, and the frontend includes zero `VITE_*` secrets.
