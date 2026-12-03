# Loan balloon CxC implementation

The first implementation delivers a final, dated balloon on the existing loan.
It moves recognized overdue principal, earned interest, fees and assessed
penalties into a native additional schedule row and a product-configured CxC
asset. It creates no borrower payment or new income. The original reference PRD
is preserved; [PRD v3](../../docs/LOAN_BALLOON_CXC_PRD_V3.md) owns the product decisions.

## Supported scope

- Active individual cumulative loans with periodic accrual accounting and a
  configured delinquency bucket. Blocked, frozen, charged-off, multi-disbursement,
  progressive and interest-recalculation loans are rejected.
- `credesal-penalties-fees-interest-principal-strategy` and
  `credesal-accrued-interest-first-strategy`. Positive rates require daily
  declining-balance terms; zero-interest loans are supported.
- Current business date only. One outstanding balloon per loan. Balloon maturity
  must be at or after regular maturity, after execution, and within the mandatory
  product extension limit. Future principal and unearned interest are ineligible.
- Four component amounts. Each amount consumes the oldest eligible overdue rows
  first. Partial amounts are allowed. Fees and penalties require complete links
  to their original native charge records.
- No automatic interest, mora or other monetary charge on the carried balloon,
  including after its maturity. An unpaid matured balloon still ages as overdue.

## Native ownership

The versioned tenant migrations
[0446](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0446_add_balloon_schedule_dimensions.xml),
[0447](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0447_add_balloon_operations.xml),
[0448](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0448_add_balloon_charge_and_product_configuration.xml),
[0449](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0449_add_balloon_review_evidence.xml) and
[0450](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0450_balloon_native_report_metrics.xml)
are authoritative for schema details. They do not enable products or assign staff
permissions automatically. Migration 0450 updates the PostgreSQL native report
projection; no Arissto schema or sync behavior is changed.

`m_loan_balloon_operation` holds the immutable reviewed allocation, source
before-images, charge provenance, original carrying accounts, business dates,
preparer/validator and journal identity. Native repayment schedule and transaction
mappings own the unpaid balances. There is no independent shadow balance to repay.
The source rows retain actual historical payments and are labeled restructured;
a relocation does not create a payment date or cash receipt. Native maturity
refresh includes the balloon even though its row is additional.

Execution locks the loan, validates scope and the quote fingerprint, applies the
schedule and charge transformation, recalculates summary and current delinquency
classification, and posts the balanced reclassification in one transaction.
The fingerprint binds normalized currency amounts, schedule, transactions, loan
version, last closed date, selected dates and product/accounting configuration.
Execution and reversal force a native loan-version update even when maturity
and all parent totals are unchanged, protecting against concurrent old-state
repayment writes. A changed state requires a new reviewed proposal. An execution key makes a
successful validation retry idempotent.

Native reprocessing restores the source snapshots and replays the noncash event
at its original date and transaction position. Earlier actual payments are not
retroactively reallocated by the restructuring. Persisted target identity survives
native payment replay and ordinary payment undo. Original charge paid mappings
are aggregated when one receipt settles regular and carried portions of a charge.

## Staff workflow and permissions

1. Finance configures the product's active detail-level asset CxC GL and maximum
   extension in Mifos loan-product details, then enables the feature. Existing
   `UPDATE_LOANPRODUCT` and GL read access apply. Product readers see saved settings
   without requiring access to the complete GL catalog.
2. A preparer with `CREATE_LOAN_BALLOON` opens the loan's **Pago Balloon CxC** panel,
   enters the four component amounts, due date, internal reason and repayment
   source, and reviews the authoritative before/after quote.
3. Submission freezes that review. Another staff member with
   `VALIDATE_LOAN_BALLOON` validates it; this final validation executes the change.
   Having both permissions does not permit self-validation.
4. Repayment uses the existing native repayment screen. The allocation preview
   is optional. When the collector does preview, the native repayment command
   carries `balloonId` and `balloonQuoteHash`, and the server rejects a quote
   that no longer matches the loan. A payment without a preview carries only
   `balloonId`.

No borrower-consent gate is added. Routine staff cannot choose a client, currency
or GL inside the transformation; all are resolved from the scoped loan and
approved product configuration. Loan/client identity, currency and the read-only
GL are displayed. Client details aggregate only individually accessible loans;
amounts are never pooled across currencies. The UI shows original review,
remaining components, actual repayments, journal links, a persistent restructuring
label and a filtered CSV export. English and Spanish strings are supplied.

Preparers may cancel their unexecuted submissions; validators may reject them.
Existing loan read, repayment, account restriction and office/staff scope controls
continue to apply. Existing `ADJUST_LOAN` authorizes controlled operation reversal
with a required reason and a separate review/confirmation in the UI.

## Repayment and accounting

Creation debits the saved CxC asset and credits the actual carrying receivables
for the transferred components. Same-account lines net to zero in both preview
and posting. One native voucher identifies the noncash event as
`BALLOON_RESTRUCTURE`; the journal transaction is `BLN<operationId>`.

Actual cash collection uses the existing native repayment/accounting bridge.
Only the amounts allocated to the balloon are routed to its saved CxC GL. The
actual cash/bank debit remains native and occurs once. There is no new income
credit for carried earned interest, fees or penalties. Native loan journal filters
include the noncash event as well as cash-linked journals.

Normal receipts retain the product's allocation strategy and can settle due
balloons. They do not silently prepay a future balloon. Explicit target allocation
is penalty, fee, interest, principal, limited to that balloon's balance. Early
voluntary targeting is rejected while regular arrears remain. At/after balloon
maturity, targeting is permitted and the preview shows any remaining delinquency.

Operation reversal restores the source rows and original maturity, releases the
original charge deferrals, recalculates current classification and posts exact
counterentries to the original accounts/dimensions. It is blocked while later
unreversed payments, accruals or executed restructuring events depend on it.
Native payment undo restores the CxC balance and original charge allocations.
Reversal never deletes the audit record or rewrites an old payment as new cash.

## Interest, delinquency and reports

Daily earned-interest segments split at execution. Balloon principal is excluded
from the bearing balance from its effective date, adjusted for actual balloon
principal repayments so those repayments do not reduce regular bearing principal
twice. Previously earned/materialized interest remains recognized. Fresh accrual
processing excludes balloon rows and transferred charge portions. Daily mora
excludes carried principal; historical assessed penalties remain actual debt.

Operational DPD and the configured delinquency classification are recalculated
from the remaining schedule and existing native grace/pause rules. Every due
component counts. Paying/moving only principal cannot clear a row with residual
interest or charges. The original DPD/category and recognized debt are retained
in the reviewed snapshot; restructuring history stays visible. This workflow does
not itself reset NPA, provision holds or independently governed impairment rules.

The PostgreSQL report projection recognizes carried earned interest immediately,
ages deferred insurance/penalties on the balloon date, and avoids duplicate
regular/balloon charge balances. Its existing current-state availability boundary
is retained: it refuses to present a later mutated state as an earlier historical
snapshot. The immutable operation review supplies original before/after evidence.

## Explicit limits and activation

- Posting date alone does not define the earning period. Reconciled Credesal daily
  opening-baseline interest posted on the effective date is preserved when its
  cumulative recognition, materialized schedule and native calculation all agree
  through the exclusive effective-date boundary. No journal is reversed or
  reposted. Future accrual, same-date fees/penalties/adjustments, unsupported
  earning conventions or any recognition mismatch block preparation/preview as
  well as execution and require native accounting review. Execution rechecks the
  same boundary under the existing loan lock; stale review and idempotency checks
  remain in force.
- Executed balloon history blocks unsupported schedule, charge, write-off,
  refinancing and history-changing commands. Repayment/undo and supported account
  controls remain available. Backdated new transactions preceding an executed
  event, and adjustments to transactions preceding it, are blocked. Positive cash
  replacement requires undo followed by a newly reviewed receipt.
- No executed-balloon amendment, installment spreading, future debt transfer,
  cash-basis accounting, progressive schedule or arbitrary mapping exception is
  included. Product enablement is explicit and defaults off.
- The implementation conserves recognized nominal debt; it does not calculate or
  book a separate fair-value/modification loss or provide a lifetime-cost/NPV forecast. Finance's existing impairment and
  NPA/provision policies remain independent. A better current bucket is not a
  recovery or an automatic release of a provision.

Before activation, finance must select the actual products, CxC accounts and
extension limits, and administrators must assign the two permissions to distinct
staff. Existing journal/accounting close boundaries still apply. The synthetic
account IDs in QA evidence are test fixtures, never suggested production mappings.

## Verification

Repeatable isolated API/COB verification:

```sh
JAVA_HOME=/path/to/jdk21 python3 scripts/verify-balloon-api-lifecycle.py \
  --postgres-bin /path/to/postgresql/bin --output /tmp/balloon-evidence.json
```

This builds the runtime, starts a new private PostgreSQL cluster and loopback-only
Fineract, seeds synthetic data, runs the lifecycle and stops/removes its test data.
It accepts no configured tenant or running-application target. Its private test
profile also exposes the test-only internal rebuild endpoint to verify the
generic schedule-regeneration guard. Quartz automatic
startup is disabled; only the explicitly requested synthetic inline COB runs.
An existing compiled classpath can be supplied with `--classpath-file`.

```sh
BALLOON_POSTGRES_BIN=/path/to/postgresql/bin python3 scripts/verify-balloon-report-metrics.py
```

The SQL check uses a new Unix-socket-only PostgreSQL cluster and removes it on
exit. Native domain/service/routing tests and rendered Angular interaction tests
are versioned beside their implementation. The project-global delivery note
links the recorded results. No deployment or live tenant activation is performed
by this implementation work.

### Validation authority (updated user decision)

`VALIDATE_LOAN_BALLOON`, including existing `ALL_FUNCTIONS` authority, permits final
validation of an in-scope submitted proposal even when the validator prepared it.
A second staff identity is not required. Creation permission alone cannot execute
the restructuring. Submission and final review remain separate actions; the exact
quote, scope, idempotency and financial-state checks still apply. Both preparer and
validator identities remain recorded and may be equal.

### Arrears projection after apply/reversal

Balloon apply and reversal refresh native `m_loan_arrears_aging` through
`LoanArrearsAgingService` in the same transaction as the schedule change. Updating
loan totals or classification alone does not refresh this projection. Previously
executed operations from before this correction may retain stale summary values
until the native arrears ageing refresh runs; do not replay the restructuring or
journal to refresh a derived summary. A future balloon is excluded from current
arrears, while residual overdue components remain included.

## Reconciled opening-interest eligibility

For a migration baseline with an established forecast boundary, `interestCharged
- postDueInterestCharged` is the source-owned opening gross interest. Its native
`interestAccrued` counter records only recognition after handoff. Balloon
eligibility combines that opening with recognized post-handoff interest, capped
by materialized post-due interest, then deducts paid/waived/written-off portions
once. Ordinary installments retain the native recognition gate.

Relocation consumes recognized native interest first, then opening interest.
Only the native portion reduces the source accrual/post-due counters. The
balloon carries the entire selected recognized amount; snapshots preserve the
original counters for reversal. Subsequent baseline accrual excludes carried
native interest from both cumulative target and previously recognized amount,
so COB neither reverses it nor recognizes it again. No accrual journal is
created to recognize the source opening a second time.

Regression: opening gross 59.92 + native accrual 189.38 - paid 108.62 = unpaid
eligible interest 140.68. With principal 273.86, moving 414.54 clears the original
overdue obligations. Their dates and historical cash payments remain intact.
This does not change delinquency dates based on accrual posting dates.
