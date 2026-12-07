# Individual savings history read projection

Implements the savings increment of the [global account-history plan](../../../docs/ACCOUNT_HISTORY_VIEWERS_PLAN.md). The owning service is [SavingsHistoryReadService](../../fineract-provider/src/main/java/org/apache/fineract/portfolio/savings/history/SavingsHistoryReadService.java); no financial command, new posting, migration or role grant is introduced.

## Read contract

- `GET /v1/savingsaccounts/{accountId}/history`: `includeAccruals=false`, `category=all|transaction|lifecycle|passbook`, inclusive ISO `fromDate`/`toDate`, nonnegative `offset`, `limit` 1–100 (default 30). Returns decimal-string amounts/balances, stable namespaced event IDs, filtered total and source coverage.
- `GET /v1/savingsaccounts/{accountId}/history/{eventId}`: exact event plus supporting records. Hidden routine accruals can be selected directly; event identity is checked against that account. A missing/invalid event returns a controlled domain error, never an unrelated fallback record.

The existing scoped savings read authorizes the account before evidence access. The account must be an individual savings deposit (100), have a client and no group or GSIM relationship. Group savings/GSIM and fixed/recurring/current accounts cannot enter this endpoint.

Transactions and available lifecycle milestones are mandatory sources. Passbook events are optional and require `READ_SAVINGSPASSBOOK`. Event details independently gate transfer, GL, cashier, Treasury and charge evidence with their existing read permissions. Failed optional SQL reads yield `unavailable`, absent links `not_recorded`, denied sources `restricted`; mandatory-source failures fail the request. Do not reinterpret those states as an empty history.

## Identities, dates and pagination

Native transactions include reversed originals and explicit reversal rows. Holds/releases describe availability, not physical cash direction. Normal accrual type 10 starts hidden; reversed accrual originals and reversal rows stay visible. Filtering happens over the combined source event set before counting/pagination. Effective calendar date sorts descending, then stable event ID; the tie-breaker does not assert intraday chronology.

Transaction actor/time use the native UTC audit columns (`created_by`, `created_on_utc`) through `AuditableFieldsConstants`. Recorded transaction timestamps serialize as UTC instants. Lifecycle milestones have no invented recorded timestamp. Passbook `created_at` is retained as its recorded local timestamp without inventing a UTC offset. Amounts retain source decimal precision as strings.

Journal links come from actual `acc_gl_journal_entry.savings_transaction_id` and persisted `reversal_id` references, not a guessed `S` prefix. Transfer, charge, hold/release/original/reversal, tax and instrument links use persisted IDs. Cashier/Treasury custody rows are projected with exact source IDs and whitelisted details; Mifos renders those records inline rather than sending users to an unselected general list.

## Coverage limits

This first release reads recorded transactions, current lifecycle milestone dates and persisted passbook events. It does not create past account restriction/configuration/party-change history or add future immutable capture. It does not add an Arissto provenance viewer, infer imported journal links, reconstruct gross-interest/ISR operation grouping, expose a complete counterpart-loan transaction chain or reverse-classify generic dividend/yield credits from shares. Those remain explicit items in the global plan. Charge payments/waivers appear when native transactions exist; charge assessment dates are not fabricated from due dates.

The combined projection currently materializes the account's retained sources in memory before paging. This matches the existing account transaction read pattern, but an indexed/keyset read should replace it if measured account size warrants it. Detail selection reloads retained sources to verify account membership. No performance benchmark or deployed-tenant acceptance is claimed.

## Verification

[Read-service tests](../../fineract-provider/src/test/java/org/apache/fineract/portfolio/savings/history/SavingsHistoryReadServiceTest.java) cover filtering, permissions, exclusions, failures, dates and exact journal groups. [JDBC contract test](../../fineract-provider/src/test/java/org/apache/fineract/portfolio/savings/history/SavingsHistoryJdbcContractTest.java) executes all projections against an isolated H2 PostgreSQL-mode fixture using native table/column names, including UTC audit columns. H2 is a test-runtime dependency only; these fixtures do not access an operational database. Production PostgreSQL/API acceptance remains a separate check.
