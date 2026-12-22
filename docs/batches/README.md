# Batch Specifications

> Auto-generated from `docs/batches/*.batch.yaml` via `npm run generate:batch`. Do not edit manually.

## Cleanup Expired Idempotency Records (`cleanup-expired-idempotency-records`)

Periodically deletes expired rows from idempotency_records whose expires_at timestamp is before the current UTC cutoff instant.

- **Owner**: `todo-service`
- **Schedule**: `fixedDelayMs=3600000` (UTC)
- **Idempotency**: `reentrant=true` (`timestamp-cutoff-delete`)
- **Retry Policy**: `maxAttempts=3`, `backoffMs=0`
- **Target Table / Operation**: `idempotency_records` (`DELETE`)

```mermaid
flowchart LR
  Start([Schedule: 3600000ms]) --> S1["resolve-cutoff-timestamp"]
  S1 --> S2["delete-expired-records"]
  S2 --> S3["emit-completion-log"]
  S3 --> End([Done])
```

### Data Contract (`idempotency_records`)

| Column | Type | Nullable |
| --- | --- | --- |
| `user_id` | `STRING(36)` | NO |
| `key` | `STRING(255)` | NO |
| `request_fingerprint` | `STRING(64)` | NO |
| `response_snapshot` | `STRING(MAX)` | NO |
| `expires_at` | `TIMESTAMP` | NO |

### Derived Test Scenarios

| Scenario ID | Description |
| --- | --- |
| `deletes-only-expired-records` | Invokes deleteExpiredBefore with the exact cutoff instant and completes all steps |
| `idempotent-on-repeated-execution` | Repeated execution with the same cutoff succeeds without error |
| `retries-transient-failure` | Retries transient failures up to maxAttempts before succeeding |
| `fails-after-max-attempts` | Propagates failure once maxAttempts is exhausted |

