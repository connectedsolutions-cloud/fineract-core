# Controlled disbursal and comité funding reversals

Global scope, approved user decisions, delivered UI flows and acceptance cases:
[DISBURSAL_REVERSAL_ALIGNMENT_PLAN.md](../../docs/DISBURSAL_REVERSAL_ALIGNMENT_PLAN.md).
This file describes the backend implementation. Existing comité preprocessing,
bank/vault/cashier tx2/tx3 and native forward disbursement posting logic remain
in place; trace capture adds ownership metadata.

## Independent commands

- `GET /loans/{id}/disbursal-undo-preview?lastTranche=false&transactionDate=YYYY-MM-DD`
  reviews native transactions and actual original GL, preserved committee IDs,
  later-activity blockers, date eligibility and `manifestHash`.
- Existing `undodisbursal` and `undolastdisbursal` commands keep native lifecycle
  and schedule processing. Ordinary requests require the current preview hash,
  a reason, `fundsRecovered=true` and a bounded `recoveryReference`. Date defaults
  to business date; the UI sends an explicit date. Bare legacy note-only ordinary
  undo callers must adopt this review contract. This changes undo, not forward
  disbursement commands.
- `GET /loans/{id}/committee-funding` reads prospective operation provenance,
  readiness, allocated original/counter journal IDs and reversal history.
- `POST /loans/{id}?command=reverseCommitteeFunding` requires
  `REVERSECOMMITTEEFUNDING_LOAN` and enters the existing command/maker-checker
  pipeline. Required payload: reason `note`, stable `externalId`, destination
  `VAULT` or `BANK`, `custodyConfirmed=true`, `receiptReference`, and an eligible
  `transactionDate` (or default business date). BANK additionally requires
  `bankAccountId` and `bankReference`. It requires native Approved/not-disbursed
  state and prospective Ready-at-cashier provenance. It never calls native undo.

`committeeFundingReadiness` is a read-only property on the normal loan
list/detail projection. `GET /loans?committeeFundingReadiness=READY_AT_CASHIER`
filters exact server-owned readiness under the existing office/data scope and
pagination. Accepted values are PREPARED, READY_AT_CASHIER and REVERSED. Native
status remains independent; historical loans without provenance have no inferred
readiness. Client/group account-summary projections are separate contracts.

## Accounting ownership

`LoanDisbursalReversalService` locks/reviews the selected native transactions
and journals. `LoanDisbursalReversalContext` scopes exact journal inverses to the
chosen date and excludes proven comité transactions. Generic undo counters
actual original GL accounts, offices, currencies, payment details and dimensions;
original/counter links and vouchers remain traceable. Original accounting dates
are retained. Refunding cash separately and then also using a native contra to
increase cash would double count; the recovery reference is evidence metadata,
not a second cash posting. Existing tracked refinance retains its owned recovery
and settlement path.

A last-tranche undo retains earlier disbursals and native schedule recalculation.
Generated replacement derived accrual/income GL for the remaining schedule is
routed to the selected reversal accounting date while transaction effective dates
remain native. Unreviewed non-derived generated accounting is rejected. Later
user repayments, ambiguous ownership, unsupported transfers and closed/boundary
violations are blockers rather than blanket reversals.

`LoanCommitteeFundingService` captures exact prep transaction IDs and journal
ownership in the forward transaction. At cashier reception it records each
loan's share of existing tx2 and tx3 without replacing those postings. Reversal
counters selected clearing, preparation and custody shares; full loan-owned
originals are marked reversed, while shared originals remain available for the
other loans. Every allocated inverse has its own saved counter-journal ID. Vault
return reverses the captured custody share; bank return additionally reuses the
Treasury-owned vault-to-bank movement once, with its bank reference. It never
reverses the entire original shared withdrawal. Installment accrual snapshots
restore the exact pre-preparation values only when current state is recognized.

Date checks cover approval/preparation/funding and actual affected GL dates,
current business date, the accounting ownership boundary and branch closures.
Receipt/custody confirmation is an operator assertion and reference: it is not
independent proof that physical funds moved. Reconcile the actual custody/bank
records during acceptance.

## Schema and rollout

The definitive PostgreSQL migration is
[`0451_committee_funding_reversal.xml`](../fineract-provider/src/main/resources/db/changelog/tenant/parts/0451_committee_funding_reversal.xml).
It adds prospective operations, exact transaction/journal allocations,
installment snapshots, readiness and independent-command permission. It does
not backfill historical preparations or grant the permission to existing roles.
Apply through the normal versioned tenant startup/migration path and configure
appropriate roles/maker-checker settings in the release procedure. No tenant
migration, role change, deployment or COB is implied by committing this feature.

Historical preparations stay manual-first. Unknown ownership is not inferred
from amount/date, JSON membership or the first loan attached to a batch entry.
A preserved forward stage that does not balance or cannot be attributed safely
requires review. Do not silently repair its accounting under this feature.

## Development checks and runtime evidence

Focused unit suites:
`LoanDisbursalReversalServiceTest`, `LoanDisbursalReversalAccountingTest`,
`LoanCommitteeFundingServiceTest`, and existing
`LoanRefinancingOperationServiceTest`. Actual results and tested identities are
recorded in the global HTML guide and work item
`loan-disbursal-gl-trace-alignment` (14). Unit results do not satisfy the pending
tenant/office/custody/concurrency/maker-checker/COB acceptance requirements 55–63.
