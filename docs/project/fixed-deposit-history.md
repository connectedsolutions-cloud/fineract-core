# Fixed-deposit history read projection

Implements the fixed-deposit increment of the [global plan](../../../docs/ACCOUNT_HISTORY_VIEWERS_PLAN.md), following the [savings](savings-history.md) and shares read-only history pattern. The owner is [FixedDepositHistoryReadService](../../fineract-provider/src/main/java/org/apache/fineract/portfolio/savings/history/FixedDepositHistoryReadService.java). It reuses `SavingsHistoryData` as the existing event/evidence response shape. No new financial command, posting, migration, permission or role grant is introduced.

## API and authorization

- `GET /v1/fixeddepositaccounts/{accountId}/history`: `includeAccruals=false`, `category=all|transaction|lifecycle|renewal`, inclusive ISO `fromDate`/`toDate`, offset >= 0 and limit 1–100, default 30.
- `GET /v1/fixeddepositaccounts/{accountId}/history/{eventId}`: exact account-owned event and supporting evidence, including direct reads of hidden accruals. Invalid/foreign event IDs return controlled errors.

The account must have deposit type 200, an individual client, account type 1, no group and no GSIM. `READ_FIXEDDEPOSITACCOUNT` is checked first. `DataScopeService.forSavings(sa,c)` restricts the eligibility query before calling the legacy deposit reader, which does not apply this scope itself. Transactions and current milestone dates are mandatory sources. Optional renewal/evidence reads report restricted, unavailable and not-recorded status separately. Counterpart savings/fixed-deposit records are independently checked against their own account scope and existing read permission before their identities/details are exposed.

## Recorded events and links

All native account transactions are included, retaining reversed originals, explicit reversal rows, UTC creation audit fields, exact decimal-string amounts, running balance and original/hold-release references. Routine nonnegative type-10 accruals start hidden. Negative accrual adjustments, reversed originals and reversal rows stay visible. Date/category/accrual filters apply to the combined event set before sorting/counting/pagination. Date descending plus stable event ID is a deterministic tie-breaker, not a claim of intraday chronology.

Lifecycle events use retained submitted/approved/activated/rejected/withdrawn/closed dates and actors. Premature closure is labelled from the retained closed milestone and current native premature-closed state. Repeated transitions not retained by native milestones are not reconstructed.

An activated successor with the exact persisted `reinvestment_source_account_id` produces `renewal:{successorAccountId}`. A submitted successor alone does not establish completed reinvestment. Scope and same-client ownership are applied to successor reads. Detail links the successor account, and the origin of a reinvested account is independently retrieved through the same persisted relation. No balance/date matching is used.

Transaction detail resolves original/reversal/release transactions; exact account-transfer records and independently authorized savings/fixed-deposit counterpart transactions; persisted GL group IDs and journal counterentries through `reversal_id`; cashier custody; linked Treasury movements; charge-paid-by and tax-component records. Their existing read permissions remain independent of account access. Cashier, bank, tax and charge evidence is projected with exact IDs and whitelisted fields inline, rather than linking to an unselected management page. Group/current/recurring accounts cannot enter this endpoint.

Every detail also provides an explicitly **current, not historical** terms record: principal, annual rate, term and scheduled maturity. It links to current account details. The maturity date is not fabricated into a completed lifecycle event and a current term snapshot is not attributed to a past posting.

## Coverage limits

This increment reads retained records; it does not add immutable capture for future term/restriction/party changes or recover missing historical closure calculations. It does not infer a gross-interest → transfer → VISTA ISR chain when an exact relation is absent, or manufacture native GL for source-exact imported transactions. Migration-cycle relationships not represented by the native reinvestment pointer and a source-provenance viewer remain separate backlog work. DPF certificate downloads are not confirmed-print events. Accrual base/rate-period calculations are not reconstructed from today's account rate.

As in savings/shares, the service materializes account events before combined filtering/paging and revalidates membership on detail reads. No operational benchmark is claimed. Existing native custody/reinvestment tables are optional evidence sources; a missing schema/read produces `unavailable`, not fake empty evidence. No operational tenant was changed for this implementation.

## Verification

[Unit tests](../../fineract-provider/src/test/java/org/apache/fineract/portfolio/savings/history/FixedDepositHistoryReadServiceTest.java) cover filtering, permissions, scoping before evidence, excluded account types, optional-source failure, exact journals, hidden-event access, negative adjustments and activated renewals. The [JDBC contract fixture](../../fineract-provider/src/test/java/org/apache/fineract/portfolio/savings/history/FixedDepositHistoryJdbcContractTest.java) executes all evidence projections against isolated H2 tables with the actual native column names, including precise amounts, original/counter GL, VISTA linkage, permission denial, renewal and group/GSIM/type exclusions. It does not connect to an operational database. Local sandbox PostgreSQL/API/browser checks have now compared retained events and exact supporting records, with no financial writes. The observed code/tenant identity, commands, results and limitations are retained in the project tracker. Restricted-role runtime checks and verification of a future production release remain separate pending checks; local administrative acceptance does not establish those results.
