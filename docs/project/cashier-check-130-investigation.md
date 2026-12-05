# Cashier check 130 — configuration-based routing investigation

Status: **in progress; supported configuration matrix under validation**. Updated December 5, 2026. Tracker work30, requirement130 (`cashier-money-movement-coverage-audit/classification`). No routing defect has been established for the correctly configured generated-event path; requirement130 has not passed full acceptance.

## Agreed outcome and assessment correction

**An actual bank-routed operation must not create a cashier transaction.** It is acceptable for Fineract to achieve this through the correct payment method, inherited settings, product accounting mappings and stored configuration. Deliberately configured genuine cash operations remain supported. Event names alone must not become unconditional cash/noncash exclusions.

The initial investigation called six failed bank-precedence probes a “routing gap.” That conclusion was too strong. Those probes used methods both marked cash and mocked as bank-mapped, then asserted that bank precedence must apply to every generated event. They did not establish which mapping role the native operation uses or the supported outcome for that conflicting configuration.

The original execution is retained:38 tests,32 assertions passed and6 failed. These are **assertion failures under the probe’s assumptions**, not six confirmed application defects. The tracker preserves the failed attempt and appends this reassessment rather than erasing it.

New control run: **six tests passed, zero failed**. For every generated type, a noncash, non-cheque BANK_TRANSFER method created no cashier custody in the service-level probe. The configured method can already achieve the expected custody exclusion. This does not yet establish native GL/bank-book or full session acceptance.

## Configuration chain to evaluate before writing expectations

| Input / setting | What the source currently does | What the scenario must establish |
|---|---|---|
| Operation and saved/explicit payment detail | Existing details are retained; missing generated details resolve the operation’s product default. | Which method actually belongs to this transaction, including correction/replay. |
| Product override / tenant profile | Product operation override wins; otherwise inherit the tenant/profile operation method. | Effective configured method, not merely a UI label or an unrelated default. |
| Method cash flag and cheque classification | Generated events consult `isCashPayment`; supported cheque code/name identifies cheque custody. | Noncash bank methods must not be mistaken for cash/cheque. Genuine cash settings may correctly create till custody. |
| Native accounting mode and GL role | Cash/accrual processors choose accounting roles for the actual operation. | Whether this is external settlement, savings bookkeeping or an internal transfer. |
| Payment-channel mapping | `getLinkedGLAccountForSavingsProduct` applies a channel-specific override for SAVINGS_REFERENCE. | A bank mapping’s presence alone does not prove it is applicable to every generated event. Trace the role used. |
| Resolved GL and bank association | The existing bank catalog identifies a bank from the applicable resolved GL. | An operation truly routed through that bank must not also create a cashier transaction. |
| Internal/transfer/source-exact provenance | Native owner/context can prevent a fresh external custody event. | Do not mistake internal or historical replay for a new handover merely because a method looks like cash. |
| Office/session/instrument rules | Own/delegated/no-session and closure/funds policy applies to an actual cashier action. | Source and session expectations follow the effective configuration and intended settlement. |

The bank-exclusive outcome is fixed: an actual bank route must not also create cashier custody. Whether this operation is actually bank-routed must be established from its effective configuration; the presence of an unrelated catalog mapping is insufficient. Correctly configured behavior is acceptable without a code change.

## Current evidence

| Generated event | Noncash exclusion probe | Cash/idempotency probe | Internal override probe | New correctly classified bank-method custody control | Earlier cash-flagged bank probe |
|---|---|---|---|---|---|
| Interest posting | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |
| Withdrawal fee | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |
| Annual fee | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |
| Charge waiver | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |
| Paid charge | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |
| Overdraft interest | Passed | Passed | Passed | Passed | Assertion failed; expected conflicting-config behavior unresolved |

All cells above are service-level probes. New bank controls mock the product/bank association; the generated code need not consult that mapping to exclude a noncash method. They prove custody exclusion for the configured method, not native bank delivery.

Existing defaults/inheritance tests cover nonblank factories and deliberately cash-configured interest. The original CFR-23279128/context104 cohort covers default noncash interest, transfers, renewal and shared controls; it does not close every configuration combination. SELECT-only current enum expressions agree across journal and summary for all six generated directions; the old withdrawal-fee mismatch is already corrected.

## Remaining investigation — derive outcomes from configuration

| Item | Current assessment | Next check |
|---|---|---|
| 130-A · Effective method and applicable bank route | **Correct-method custody controls pass; native configuration coverage pending.** Earlier conflicting cash-flag bank assertions do not establish a supported-path defect. | Build representative valid method/default/product-mapping scenarios. Trace which mapping role applies; assert no cashier transaction for a genuinely bank-routed operation. Assess contradictory settings separately as supported behavior, invalid configuration or a required guard. |
| 130-B · Intended settlement and native accounting | **Configuration/settlement analysis pending, not a confirmed defect.** Native interest, fees and overdraft events use different accounting roles. | For each intended cash, bank or book-only scenario, identify its effective GL mappings and native account effect, then compare actual bank/till custody. Do not infer physical delivery from the event name or from a generic balanced journal alone. |
| 130-C · Recalculation and configuration changes | **Expected ownership and native reproduction pending.** The reviewed path rebuilds interest via a default-resolving factory. | Establish the intended original-source versus current-default behavior, then test method/source/confirmer changes and closed-session cases. A source trace alone is not proof of a bug. |
| 130-D · Native instrument/session combinations | **Integration evidence pending.** Service-level classification controls are partial evidence. | Validate representative configured cash/cheque/bank/book scenarios with own/delegated/no-session, funds/closure and correction behavior. Compare journal, availability and close audit. |
| 130-E · Generated forms and refresh | **Applicable preview/action coverage pending.** Current bank hints are returned for deposit/withdrawal. | Determine whether each generated configuration needs a bank preview, then verify notices, payload, retry, permissions, refresh and EN/ES in the actual flow. Do not extend preview options based only on an assumed universal route. |
| 130-F · Internal/replay provenance | **Partial unit coverage; native configuration combinations pending.** | Verify internal/transfer/reinvestment/source-exact and repeated/recalculated events under the effective configured methods. Preserve one actual settlement owner. |

Next: define the supported configuration matrix for130-A/B and validate its intended outcomes before proposing code changes. Correct configuration is an acceptable solution when it produces the required native accounting and custody behavior.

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

The original diagnostic source, failed log, JUnit XML, source hashes and read-only directions remain in `tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/check-130-investigation-20261205/initial-01/`.

The new six passing bank-method controls, revised diagnostic source, JUnit XML and explicit reassessment are retained in sibling `configuration-review-02/`. No application code, payment settings, customer financial state, production, tenant lifetime, sync or COB was changed. The original25-row/82-check cohort remains separate historical focused acceptance; neither the original probe failures nor the new controls automatically close130.
