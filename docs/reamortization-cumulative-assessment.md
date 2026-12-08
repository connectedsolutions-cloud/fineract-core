# Re-amortization alternatives for the Credesal Cumulative setup

Reviewed December 7, 2026 against local backend HEAD `5e474004f20b16277609dae190e7a8b512d92b2a`. This is a code investigation, not a financial runtime test or a product-adoption decision. The shared [decision page](../../docs/loan-management-flows/03-reamortization.html) retains the open choice and the existing effective-cost requirement. The [inspection manifest](../../docs/loan-management-flows/evidence/reamortization-alternatives-2026-12-07.json) contains exact paths, lines, snippets and hashes. Arissto evidence remains in its owning research repository.

## Finding

No unchanged native alternative was established in the inspected paths for moving due unpaid principal into existing future installments while preserving their dates and count. If Credesal adopts this capability, the recommended starting point is a **fixed-date redistribution mode within the planned Cumulative reschedule flow**, implemented by a dedicated calculation and durable revision specification. Existing reschedule inputs alone do not implement the operation.

This recommendation reuses the selected request/preview/approval/history journey for effects 1 and 2. It does not change the selection already made for those effects or add a separately observed Arissto effect. The exact re-amortization capability still needs source evidence or an explicit destination-product decision.

## Alternatives traced

| Candidate | Current boundary | Consequence |
| --- | --- | --- |
| Native `reAmortize` | `LoanReAmortizationValidator` requires Progressive + Advanced allocation. The service dispatches to the loan processor. The principal-redistribution implementation is in `AdvancedPaymentScheduleTransactionProcessor`; the Cumulative base/Credesal hierarchy lacks matching dispatch. | Guard removal is not an implementation. Add a supported Cumulative branch/replay if choosing this command, keeping Progressive behavior separate. |
| Cumulative `rescheduleloans` | The request writer creates date, rate, grace, extra-term and bounded EMI variations. Principal grace also adds periods. It does not expose the due-principal transfer into protected future rows. | Best shared lifecycle foundation if extended with an explicit fixed-date mode and calculator. An EMI override or arbitrary recalculation is not established as equivalent. |
| Variable schedule `/loans/{id}/schedule` | `VariableLoanScheduleFromApiJsonValidator` requires submitted-and-pending-approval status and variable installments. Both the calculation and write paths call the same assembler/validator. | Not an active-loan servicing alternative unchanged; do not bypass its state rule to obtain this effect. |
| Early-payment reduce-EMI/term strategies | `AbstractCumulativeLoanScheduleGenerator.applyEarlyPaymentStrategy` acts on early-paid principal. | No substitute for a non-cash redistribution; do not manufacture a payment. |
| Fork source-exact resync/metric alignment | Resync requires matching Arissto identity and its import contract. Metric alignment has source-ownership/cutoff/migration requirements. | Not a prospective operator method or stock native alternative. Reuse services only through a separately designed supported operation, not by relabeling import endpoints. |

## Calculation and lifecycle boundaries

The native principal handler selects prior installments with due date **on or before** the business date. It sets their principal to the completed principal and distributes the removed unpaid principal equally as **additions** to each eligible future row. Future rows exclude additional, down-payment and re-aged installments. The last future row absorbs the residual. The existing nominal rate is not changed by that handler.

The equal-addition behavior differs from splitting the entire remaining balance into equal payments. A principal-only illustration has 200 due unpaid principal and future unpaid principal 150/150/200. Equal additions of 66.67/66.67/66.66 produce 216.67/216.67/266.66, totaling the same 700. Future dates/count stay fixed. This arithmetic is illustrative; no Fineract execution or approved allocation policy is implied.

The current handler assumes a future row exists, whereas maturity-date equality is allowed by the validator. A Cumulative implementation must reject an empty eligible future set and deliberately define due-today versus strictly-overdue scope, positive movable balance, rounding, protected migration/balloon/custom rows and same-day revisions. Do not transplant that edge case.

The native service stores its interest-handling parameter after direct processing; the inspected principal handler does not use it. Do not claim waiver or interest-splitting behavior based on the option names. Define carried ordinary interest, future interest, mora, fees/insurance and future aging separately. Clearing principal arrears does not establish that overdue interest/charges, delinquency classification or the whole loan's arrears are cleared. Preserve the nominal/effective-rate and original-disclosure requirements already recorded on the decision page.

`LoanTransactionService` includes non-reversed re-amortization in reprocessing. Therefore a transaction-based Cumulative implementation needs both initial dispatch and replay support; a schedule patch that disappears or repeats on regeneration is not sufficient. A revision-based reschedule mode needs durable equivalent reconstruction. Credesal's repayment/accrual code has explicit imported-baseline handling and must be tested as such.

Native undo validation chooses the earliest transaction of the type, including reversed records, whereas undo execution selects the latest non-reversed re-amortization. Later repayments can prohibit undo. A selected design needs deliberate correction/dependency rules; do not assume this existing path supplies Cumulative recovery. There is no proof of a runtime defect or supported correction policy from this static observation alone.

Mifos currently submits `reAmortize` directly and navigates to transactions. It does not provide the shared reschedule proposal/approval/cost-review journey. Prefer one operator flow if adopting the reschedule mode; retain ordinary permissions, freshness checks and audited history. The proposed reschedule-specific dual-review exception does not automatically apply to a separate command.

## Recommended change plan

1. Record adoption or a source case, then freeze the principal-selection, allocation, protected-row and interest/charge rules. Dates/count and unpaid principal are invariants; rate/cost consequences must be visible.
2. Add a pure Cumulative redistribution calculator and a persisted mode/specification in the shared reschedule lifecycle. Retain the existing Progressive command. If a distinct transaction identity/lifecycle is required instead, extend `reAmortize` with a real Cumulative handler and replay support rather than creating an unrelated ledger implementation.
3. Reuse and extend proposal preview, approval with reviewed-state binding, schedule archives, revision history and correction guards. Make preview include the relevant execution financial consequences. No separate endpoint is justified by the code review alone; persistence/service representation remains implementation design.
4. Verify independent principal and interest/charge expectations on clean and migrated loans: partial/advance payments, due-today boundary, nonuniform future principal, precision/residual, empty future schedules, repeated revisions, stale previews, transaction replay/regeneration, later payments, COB and allowed correction. Show before/after nominal rate and cash-flow-based TEA/TIE on a consistent basis, preserving original disclosure and history.

No implementation, permission grant, remote/source query, tenant write, COB or new financial test was performed. No capability marker/registry entry was added because this investigation has not established adoption or an owning Cumulative implementation. The registry currently has no matching registered re-amortization capability; marker coverage is not claimed.
