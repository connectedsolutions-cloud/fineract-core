# Cashier check 130 — generated-event classification investigation

Status: **in progress; reproduced routing gap**. Investigation started December 5, 2026. Tracker work **30**, requirement **130** (`cashier-money-movement-coverage-audit/classification`). This requirement has not passed acceptance.

The investigation covers interest posting, withdrawal fee, annual fee, charge waiver, paid account charge and overdraft interest. It preserves the agreed configuration policy: inherit nonblank payment details, allow deliberately configured genuine cash operations, and keep internal settlement provenance distinct. It does not introduce a blanket event-name exclusion.

## What is already covered

- Tenant/product defaults, overrides/reset, explicit method preservation and generated transaction factories are implemented. Existing `PaymentDefaultsTest` exercises all six noncash generated factories and deliberate cash interest.
- Original cohort `CFR-23279128` / context104 accepts the default noncash interest API case, explicit internal transfers, reinvestment and shared custody guards. Its GEN-BOOK row does not establish every generated-event combination.
- Current Java journal/summary CASE expressions were executed with **SELECT-only** local enum data for all six generated event types. Journal and summary agree with the current capture-direction map for all six. The historical `Withdrawal Fee` case mismatch is already corrected.
- New isolated code probes passed **18 generated-event matrix cases**: six noncash exclusions, six cash capture/idempotency cases, and six internal-transfer overrides. Another **14 inherited baseline tests** passed.

These results do not establish native GL/custody reconciliation, generated-event bank delivery or actual delegated generated-event acceptance.

## Reproduced gap: generated bank methods can reach cashier capture

The diagnostic run executed **38 tests: 32 passed and 6 failed**. Each failure is a different generated event with a cash-flagged method mapped to a bank. The expected bank-precedence rule says it must not acquire till custody; the current code still calls the cashier session preparation/capture path.

`ProductCashierMovementService.savings` resolves the saved bank/GL source only for deposits and withdrawals. For the six generated events, it goes directly to method/instrument classification. A bank-mapped method marked cash therefore reaches cashier capture. `options` likewise returns bank routes only for DEPOSIT/WITHDRAWAL. `TreasuryProductLinkService.recordSavings` assigns native bank movement kinds only for deposit/withdrawal; new evaluated generated rows have no saved bank snapshot.

This is a reproduced **code-level routing gap**, rather than missing tenant defaults. It does not prove that a real customer transaction was affected. A noncash-flagged generated method also has no supported generated bank settlement path in this code, but that observation is from source tracing rather than an additional live bank-posting test.

| Event / operation | Current custody direction when configured cash | Noncash code probe | Cash/idempotency code probe | Internal override code probe | Bank-precedence code probe |
|---|---|---|---|---|---|
| Interest / INTEREST_POSTING | OUT | Passed | Passed | Passed | Failed |
| Withdrawal fee / WITHDRAWAL_FEE | IN | Passed | Passed | Passed | Failed |
| Annual fee / ANNUAL_FEE | IN | Passed | Passed | Passed | Failed |
| Waiver / WAIVE_CHARGES | OUT | Passed | Passed | Passed | Failed |
| Paid charge / PAY_CHARGE | IN | Passed | Passed | Passed | Failed |
| Overdraft interest / OVERDRAFT_INTEREST | OUT | Passed | Passed | Passed | Failed |

“Passed” above refers to the isolated service probes, not full native financial acceptance. The observed directions describe current code; they are not a new assertion that every native accounting event represents that physical handover.

## What still needs investigation or implementation

| Item | Finding and evidence level | Next smallest check |
|---|---|---|
| 130-A · Generated bank ownership | **Reproduced code gap** for six cash-flagged bank methods. Generated bank preview/source snapshots and Treasury kinds are absent. | Trace the intended native accounting leg for each event before extending source resolution. Reproduce native bank/cash cases on synthetic accounts and enforce one owner consistently in preview, capture and bank book. |
| 130-B · Native GL versus physical handover | **Source-confirmed risk, not native acceptance.** Ordinary interest still posts INTEREST_ON_SAVINGS→SAVINGS_CONTROL; fee deduction still posts SAVINGS_CONTROL→fee/penalty income. Changing the payment method alone does not change those mapping roles. Overdraft interest uses SAVINGS_REFERENCE→interest income, while current custody direction is OUT. A balanced journal alone does not prove the selected physical source was updated correctly. | Compare exact native GL accounts, savings balance change, cashier cash delta and bank link for each deliberately cash/bank-configured event. Determine which native settlement leg must implement a genuine external handover, preserving configurable methods and one accounting owner. Include accrual accounting where applicable. |
| 130-C · Recalculated interest ownership | **Source-confirmed gap/risk; native reproduction pending.** `SavingsAccount.postInterest` reverses an old posting and creates a fresh posting through the default-resolving factory. The reviewed path does not copy original payment/cashier/bank/confirmer metadata or establish the original correction link. | Change default/source/confirmer between posting and recalculation; verify original ownership, no newly acquired session, once-only difference and closed-original-session rejection. Check both pivot and ordinary interest paths. |
| 130-D · Native cash/cheque/session matrix | **Missing integration evidence.** New service probes cover classification, not actual financial postings/session lifecycle. | For all six events, exercise own/delegated/no-session, cash availability on outflows, cheque physical exclusion, stale/closed session and reversal/replay. Compare journal, availability and close audit, not only saved method IDs. |
| 130-E · Generated forms and notices | **Source-confirmed preview gap; browser/action validation pending.** Generated operations do not receive the bank routes returned for deposits/withdrawals. The savings post-interest form redirects on success without an explicit cashier observer refresh in that handler. | Render configured cash/cheque/bank generated forms, verify notice and selected-session payload, lookup failure, permission scope, success refresh and EN/ES. Check for any existing shared refresh before changing handlers. |
| 130-F · Internal/replay provenance | **Partial code/unit coverage; wider native combinations pending.** The common service suppresses transfer/internal context and skips evaluated transactions. Fresh interest recalculation is distinct from reprocessing the same evaluated ID. | Re-run native transfer/reinvestment/replay with deliberately cash-looking generated defaults; ensure journal, availability/audit and bank links agree. Source-exact imports must not invent custody. |

The bank and accounting checks must be resolved together. Merely enabling a generated Treasury link could introduce a bank movement without a matching native funding-account leg. The configuration decision remains intact; the missing work is to make all layers honor the resolved method and actual settlement consistently.

## Source map

Paths are relative to `fineract-core` unless prefixed with `mifos-core`.

- [Default resolution/factories](../../fineract-savings/src/main/java/org/apache/fineract/portfolio/savings/domain/SavingsAccountTransaction.java): constructor and six generated factories.
- [Custody routing and options](../../fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/ProductCashierMovementService.java): `options`, `savings`, `resolveSource`, `savingsDirection`.
- [Native Treasury linking](../../fineract-provider/src/main/java/org/apache/fineract/portfolio/treasury/service/TreasuryProductLinkService.java): `recordSavings`.
- [Cash-based native accounting](../../fineract-provider/src/main/java/org/apache/fineract/accounting/journalentry/service/CashBasedAccountingProcessorForSavings.java): interest, fee deduction and overdraft branches.
- [Interest recalculation](../../fineract-savings/src/main/java/org/apache/fineract/portfolio/savings/domain/SavingsAccount.java): `postInterest`, especially reversal/replacement factories.
- [Journal/summary projections](../../fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/TellerManagementReadPlatformServiceImpl.java) and [close audit](../../fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/CashierCashAuditServiceImpl.java).
- [Existing service tests](../../fineract-provider/src/test/java/org/apache/fineract/organisation/teller/service/ProductCashierMovementServiceTest.java) and [defaults tests](../../fineract-provider/src/test/java/org/apache/fineract/portfolio/savings/domain/PaymentDefaultsTest.java).
- Mifos `src/app/shared/payment-defaults/payment-method-field.component.ts`, configured-operation dialog, and savings post-interest form/submit handler.

## Evidence and scope

New evidence is retained under `tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/check-130-investigation-20261205/initial-01/`: diagnostic Java source/init script, raw failed Gradle log, JUnit XML, source hashes, extracted read-only SQL and enum-direction results. Tests were injected from a temporary source directory; no application code was changed. The failed probe is preserved and must not be reported as a successful regression run.

No new native financial postings, configuration changes, production operations, service restart, tenant reset, sync or COB occurred. No customer transaction history was inspected. The original **25 rows/82 checks** remain the accepted earlier focused contract; these new diagnostic expectations are additional investigation scope and do not silently expand or pass that contract.

Next: address **130-A and 130-B together**, then close recalculation/session/UI/internal matrix gaps with source-qualified evidence. Requirement 130 remains active and pending until that acceptance is complete. Requirements 132/147 and separate committee128 retain their own scope.
