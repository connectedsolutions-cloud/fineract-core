# Comité disbursal funds in the operational cashier journal

Global feature: [disbursal reversal alignment](../../docs/DISBURSAL_REVERSAL_ALIGNMENT_PLAN.md).

C01 exposed a gap: existing tx2 and tx3 GL were balanced, while the receiving cashier had no operational allocation. Generated withheld handling-fee transactions were also projected as physical Cash In. Correct GL alone did not establish cashier custody.

## Implemented correction

Tenant migration 0455 adds nullable cashier-session, receipt and return IDs to the existing per-loan funding operation, foreign keys, unique receipt/return ownership and a partial unique index for COMITE_FUNDING cashier movements. It deliberately does not backfill historical cash.

On committee cashier-reception completion, the existing tx2/tx3 run unchanged. Within the same command transaction, captureReady locks each operation in loan-ID order and records one ALLOCATE (101) per loan, equal to its exact net allocation. The actor must have exactly one open, active, current-date cashier session in the committee office. The cashier movement carries COMITE_FUNDING/operationId and a note containing committee and loan IDs. Readiness becomes READY_AT_CASHIER after the receipt is persisted. No additional GL is posted by the custody service.

The committee-funding API exposes cashierId, cashierReceiptId and cashierReturnId. Missing or modified custody receipts block native payout and funding return; historical READY records are not automatically repaired. Do not repeat a completed pending item to obtain a receipt.

The receipt-backed payout projection supports the original full single-disbursement allocation. Changed net amounts, partial requests and multi-tranche committee payouts require review and are blocked rather than reusing a full allocation for each tranche. Ordinary native loans without a committee operation retain their existing forward path.

Native committee cash payout requires the receiving session and a cash payment type. Its loan transaction receives the explicit cashier ID. Cash availability validation and teller projection use the net funded amount, including withheld tax, rather than gross principal. Native lifecycle remains unchanged. The prospective cash-payout ownership correction below prevents duplicate origination journals after proved comité funding.

Selected-loan funding return requires its original receiving session to remain open, the original receipt to match, and sufficient available cash. It adds one SETTLE (102) for that loan's net share in the same transaction as the existing inverse GL. Return accounting can retain the eligible chosen accounting date; the physical cashier settlement records current business date. A duplicate reversal key reuses the existing result; the movement uniqueness constraint is additional duplicate protection. Moving custody between sessions requires a separate reviewed transfer; this implementation does not infer it.

## Cash reporting

Journal and summary share LoanCashMovementSql. Exact committee preparation transaction ownership excludes generated withheld charge payments from physical cash; separately received cash charge payments remain Cash In. Repayment-at-disbursement deductions, charge waivers and write-offs do not produce physical loan cash movements. Explicit cashier identity takes precedence over the historical creator/staff fallback. The close audit marks owned preparation events non-cash and uses net funded amounts for explicit committee cash payouts.

No historical deduction is inferred merely from loan/date/amount. Historical preparations without transaction provenance require review.

## Acceptance still required

For the C01 amounts already observed, a fresh supported pair should generate allocations A480.22 + B672.32 =1152.54, with no17.50/24.50 fee inflows. Native payout should subtract480.22/672.32. Returning only A before payout should instead settle480.22, preserving B672.32. Compare before/after journal, summary, close audit and unchanged GL, not a single display total polluted by other fixtures.

The already completed C01-R4 session has no receipt; it remains evidence of the failure and is not repaired by migration. Deploy/start normally with migration0455 and run a new fixture, or use a separately reviewed explicit recovery procedure. Do not replay tx2/tx3.

Unit/query tests and Mifos compilation are code evidence, not tenant acceptance. Validate pending-command rollback, concurrent/retried completion, closed/wrong cashier, selected return, native payout, full/last undo with and without separately recorded recovery receipts, and office/currency scope at runtime. In particular, verify no duplicate operational cash when a recovery receipt is consumed by native undo; the existing recovery-accounting bridge alone does not prove the cashier projection.

### Delivered correction · payment method and exact cash-payout ownership

Cash disbursal now records the native transaction ID against its proved comité funding allocation before the journal poster runs. Migration0456 creates the prospective-only ownership relation, with unique transaction ownership and foreign keys. No historical rows or GL are backfilled. Cash payment, original full principal/net allocation, completed preparation/custody/clearing, funding movement, receiving cashier and receipt are required; a mismatch fails atomically.

The native journal poster suppresses repeated origination accounting only for an explicitly linked cash disbursal. It still posts ordinary cash loans, bank-transfer loans (including comité-approved transfers without cashier funding), repayments and accruals normally. Payment methods marked noncash do not acquire this ownership. Exact IDs survive native undo/re-disbursal history rather than being replaced. The native loan lifecycle and principal remain native; the funded net amount is retained after payout. Existing comité journals remain unchanged and operational cash out is still the net allocation once.

Native undo can recognize intentional absence of native payout GL only for explicit cash-payout ownership; ordinary missing accounting remains blocked. Real derived interest entries are still included normally. Recovery receipt reconciliation and operational recovery/native-undo cash counting retain their independent runtime requirements; this forward correction does not establish those passes.

UI: loan history displays the exact native cash disbursal IDs covered by comité accounting, with English/Spanish labels. The disbursal form remains read-only for principal/net amounts and continues submitting approved principal.

Acceptance remains pending deployment/startup with0456 and fresh accounting evidence. Loan544's original duplicate journal is preserved and is not silently repaired. Loan545 may be used for a first post-fix payout only after the new backend/migration is verified; a clean full two-loan C01 must still be proven before completion. Bank-transfer bank/office/payment GL mappings and actual native bank postings require a separate case; delegation to the normal native poster is code regression evidence only.
