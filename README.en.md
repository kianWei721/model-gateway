# Model Gateway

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

The existing README documents 59 tests using mock upstreams and H2 in MySQL mode. This documentation change does not rerun or independently certify those tests.

## Known limitations

- Single-JVM budget, rate limit and circuit-breaker state; not a multi-instance production gateway.
- Real MySQL and overseas proxy paths remain unverified; live-provider testing is limited.
- Streaming is not supported; the Anthropic adapter is limited to text conversations.
- Most configured prices are placeholders; verify provider pricing before deployment.
- Administrative authentication uses a static token; production deployments require stronger controls.

See [full design rationale and limitations](README.md) and the [recorded provider smoke test](docs/smoke-test-2026-10-22.md).
