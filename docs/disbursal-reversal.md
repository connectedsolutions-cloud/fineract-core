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

## Optional proof and real loan-linked recovery receipts

The follow-up receipt API adds `GET/POST /loans/{id}/recovery-receipts` and
`GET /loans/{id}/recovery-proof-transactions?transactionDate=YYYY-MM-DD&lastTranche=true|false`.
POST enters the command log as `RECORDRECOVERYRECEIPT_LOAN`. It requires amount,
CASH/CHEQUE/BANK_TRANSFER instrument, date, reference (max100), note, stable
externalId and custodyConfirmed. CASH/CHEQUE uses the actor's active cashier and
current business date; BANK_TRANSFER requires an allowed receiving bank account.
The loan is mandatory and server validated as an active ordinary native loan;
refinance uses its existing recovery owner. This receipt permission intentionally
has no maker-checker support because cashier custody is bound to its actual actor.

`recoveryProofId` is optional on native undo. Candidate proof is a received,
unconsumed, earlier dedicated receipt for the same loan/native attempt; it is not
an arbitrary repayment, outgoing disbursal or vault allocation. The chosen ID is
retained in command changes and notes. Pending cheques, stale/changed financial
sources, foreign-loan receipts and old-attempt receipts are not valid proof.

CASH/BANK receipt records real GL immediately: Dr actual receiving asset /
Cr institution-configured financial activity `LOAN_DISBURSAL_RECOVERY_CLEARING`
(203, enabled detail liability). There is no default GLcode. Cash also records a
loan-linked cashier inward transaction; bank reuses the native Treasury book
without another GLposting and retains its actual bank reference. CHEQUE custody
is PENDING_CLEARANCE and produces no cleared cash/GL. Cheque clearance and receipt
cancellation/void are controlled manual-review exceptions in this increment.

Financial receipt allocation is independent from optional proof metadata. Preview
and execution reconcile known posted receipts automatically, capped by selected
native original net fund-source restoration, even with no proof selected. Native
exact original inverses remain; receipt allocation adds Dr captured original
clearing / Cr original native fund source to prevent counting the received asset
twice. Receipt version/source GLstate joins the manifest hash, records are locked,
and each consumption has exact debit/credit IDs. Amounts can be consumed partially
across same-attempt last-tranche and later full undo; a new attempt cannot reuse
an older receipt. Unallocated amounts remain explicit clearing balances. Pending
or unconsumed receipts block additional native payout until resolved.

For manual assertion amounts with no recorded receipt, the original native
fund-source assumption remains; free text does not determine an actual receiving
bank/cash account. A receipt is internal evidence, not external bank-statement
verification. The definitive PostgreSQL schema is migration0452, linked alongside
0451. No mapping, permission grant, tenant migration or bank/cash event was executed
by implementing these files. Runtime receipt/proof requirements72–75 remain open.

## Operational cashier custody correction

See [committee-cashier-custody.md](committee-cashier-custody.md) for migration0455, actual receiving-session ownership, loan-specific allocation/return movements, withheld-fee filtering, net payout projection, and pending runtime acceptance. Existing completed committee sessions are not backfilled.
