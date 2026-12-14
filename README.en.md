# Model Gateway

![Model Gateway — Deterministic routing. Cost control. Auditable failover.](docs/branding/banner.svg)


[中文完整文档](README.md)

A Java engineering demo of a unified LLM gateway, focused on deterministic routing, failure classification, budget accounting and provider-key custody.

## Highlights

- OpenAI-compatible `POST /v1/chat/completions` entry point; an adapter for Anthropic Messages text requests.
- Caller-selected routes with data-residency and model-capability filters.
- Failure-aware failover, circuit breakers and per-upstream concurrency limits.
- Per-key RPM limits and team budgets with reservation and settlement.
- AES-256-GCM provider-key storage with versioned master keys.
- Request correlation, synchronous usage ledger, served-model checks and reconciliation.

## Architecture

```mermaid
flowchart TD
    Client["API client"] --> Auth["Authentication / RPM limit"]
    Auth --> Route["Route and capability filters"]
    Route --> Candidate["Candidate attempt"]
    Candidate --> Guard["Circuit breaker / concurrency limit"]
    Guard --> Reserve["Budget reservation"]
    Reserve --> Provider["Provider adapter"]
    Provider --> Ledger["Durable usage ledger"]
    Ledger --> Settle["Budget settlement"]
    Settle --> Decision{"Attempt outcome"}
    Decision -->|Success| Response["Response"]
    Decision -->|Eligible failover| Candidate
    Decision -->|Billing unknown or terminal error| Stop["Stop; report failure"]
```

Logical request path; some rejection and skipped-candidate paths are omitted for readability. See the full Chinese README for the exact failure and accounting rules.

```text
Client -> Authentication / RPM -> Route planner
       -> Budget reservation -> Provider adapter
       -> Usage ledger / Settlement -> Response
```

A billing-unknown outcome (such as a read timeout) is deliberately not retried or failed over: the upstream may already have charged. Data-residency restrictions also apply to fallback candidates.

## Run locally

Requirements: JDK 25, Maven, MySQL 8. See the [Chinese README](README.md#运行) for database configuration, master-key setup, client-key issuance and request examples. Use locally generated secrets; never commit credentials.

Run the test suite with JDK 25:

```bash
mvn test
```

The default regression suite uses mock upstreams and H2 in MySQL mode. See CI for actual test counts and results.

## Durable attempt ledger

Before dispatch, an estimated-cost `PENDING` row is committed. The `(request_id, attempt_no)` uniqueness constraint and a conditional update prevent a second terminal write. A settlement write failure stops failover with `BILLING_OUTCOME_UNKNOWN`; do not automatically retry. Pending estimates remain budget exposure on restart. A pending row may represent an active attempt or a crash; operator reconciliation and safe release are not implemented. This is single-instance accounting, not exactly-once vendor execution.

## Known limitations

Billing dates are assigned when each attempt reserves its budget, even when completion crosses midnight. Vendor HTTP error bodies are not forwarded; malformed required usage counts are handled as unknown outcomes. Reservation costs remain estimates, not strict upper bounds.

- Single-JVM budget, rate limit and circuit-breaker state; not a multi-instance production gateway.
- Full MySQL end-to-end and overseas proxy paths remain unverified; live-provider testing is limited. A separate real MySQL ledger suite is provided; see CI for its result.
- Streaming is not supported; the Anthropic adapter is limited to text conversations.
- Most configured prices are placeholders; verify provider pricing before deployment.
- Administrative authentication uses a static token; production deployments require stronger controls.

See [full design rationale and limitations](README.md) and the [recorded provider smoke test](docs/smoke-test-2026-10-22.md).


### Unresolved attempts and settlement recovery

Use the authenticated read-only endpoint `GET /admin/unresolved-attempts?afterId=0&limit=100`, passing the last row ID as the next cursor. PENDING and UNKNOWN rows retain their estimated exposure.

Startup recovery is disabled by default. **Only after every previous gateway process has stopped and no other instance accesses the ledger**, start with `GATEWAY_RECOVER_PENDING_ON_STARTUP=true`. This marks remaining PENDING rows UNKNOWN with RESTART_RECOVERY, preserving estimated cost and billing date. Disable the option after recovery. Never enable it during rolling upgrades or overlapping instances. No upstream requests are replayed and no charges are automatically waived.

Within one process, identical settlement retries for the same reservation are no-ops; conflicting amounts and foreign reservations are rejected. This is not distributed idempotency. Manual evidence-backed cost adjustments remain unimplemented.


### Real MySQL integration tests

With JDK 25, Maven and Docker running, execute:

```bash
mvn -B -ntp clean test -Dgateway.mysql.it=true -Dtest=MySqlLedgerTest
```

Testcontainers creates an isolated MySQL 8.4 database. The suite exercises V2-to-V3 upgrade with existing data, decimal precision, uniqueness, competing terminal writes, rollback, and recovery. The regular H2 suite does not require Docker. The dedicated CI job opts in explicitly; container startup failure fails the job. No production database or vendor secrets are used.
