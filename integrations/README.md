# Integrations module

This module owns external-system adapters and their runtime management. Package ownership is vertical:

This README is the module boundary summary. Provider-specific operational details and contracts
belong in the relevant integration documentation under [`docs/`](../docs/).

- `management`: integration metadata, base plugin SPI, configuration, persistence, and scheduling;
- `market`, `fx`, `export`, and `importing`: external provider/file adapters grouped by provider;
- `bank`: external bank data contracts and the mBank statement parser;
- `telegram`: Telegram bot, commands, and notification delivery;
- `notifications`: provider-neutral notification application and persistence;
- `ai.openai`: OpenAI client and portfolio-analysis orchestration;
- `health`: integration-related health indicators.

Dependency direction:

```text
provider adapter -> feature SPI/model -> management SPI/model
management application -> management SPI/model + persistence
notification application -> notification delivery interface
telegram delivery -> notification delivery interface
integrations -> investment.api / investment.port
```

Broker file adapters (`importing.ibkr` and `importing.xtb`) are registered here and implement the
`investment.port.importing.BrokerImportParser` port. Investment retains import orchestration,
import audit, and canonical ledger writes; the adapter boundary keeps those responsibilities out
of the integrations module.

The mBank parser accepts CP1250 semicolon CSV with booking and operation dates, signed amounts,
per-row balances, and statement totals. It rejects unreconciled statements and returns rows in file
order (including identical rows), along with a SHA-256 of the original bytes. The bank ledger
stores reconciled statements against a profile-owned account and explicitly supplied inclusive
booking period. Importing the same file for the same account and period is a no-op. Different
files with overlapping periods are refused rather than guessing which rows duplicate, and
adjacent statements must reconcile at their shared boundary. The ledger never rewrites source
statement or transaction evidence.

Profile links to the Annual Bank Review. Profile owners can register an account, import a
statement, and classify or reset selected rows without changing the ledger. For each registered
account, coverage counts the days inside imported statement periods within the selected calendar
year; it cannot establish whether every owned account was registered. The review shows booked cash
separately from classified income and spending and exports provisional totals per currency.
Normalized totals use the portfolio base currency and the canonical neutral FX rate for each
booking date. If any booking cannot be converted, only the original-currency totals are available.
Unmatched or ambiguous transactions stay in review. Adjustments link to a spending
row and affect spending in their own booking year, not in the original booking year.
An owner can mark an outgoing allocation to a registered account with no statement coverage
as estimated spending. A uniquely matched reciprocal booking replaces the estimate with an
owned transfer. If statement coverage arrives without a unique match, the allocation goes back
to review. Estimates never enter classified or Planning spending; tax payments and refunds are
reported separately as signed net tax paid.

Management contracts must not depend on persistence or provider implementations. Notification
application code must not depend directly on Telegram.

## Job execution

`IntegrationJobScheduler` owns polling, due-time calculation, PostgreSQL advisory locking, and
execution state. It delegates every declared job through `IntegrationJobHandlerRegistry`; startup
validation requires exactly one handler for each plugin-declared job and duplicate keys fail fast.
Job handlers call public Investment APIs or ports. Financial calculations stay in Investment, while
notification-specific audit and delivery orchestration stays in its handler.

Provider routing is explicit: `ConfiguredMarketDataProvider` uses Yahoo for current quotes and
Yahoo Finance for historical daily/monthly closes. FX configuration currently resolves the
NBP adapter. Provider-specific configuration remains JSON and secrets remain encrypted persistence
values.

## Management contract

The persisted `integration_instances.enabled` flag is the only provider enablement
flag. Provider configuration must not contain an `enabled` field. A persisted
disabled instance shadows environment configuration; environment settings are
bootstrap-only fallback when no persisted instance exists.

The management UI exposes connection tests as transient, read-only probes. Test
payloads and secrets are never persisted by the test operation. Persisted jobs run
through `IntegrationJobHandler` implementations and must have a matching handler
before being declared by a plugin. Telegram daily notifications use this scheduler
with their cron and timezone stored in `integration_jobs`.
# Integrations
