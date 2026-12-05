# Cashier check 130 — configuration-based routing investigation

Status: **in progress; supported configuration matrix under validation**. Updated December 5, 2026. Tracker work30, requirement130 (`cashier-money-movement-coverage-audit/classification`). Latest native subset:19/19 passed after a narrowly confirmed/fixed overdraft bank-book omission. This is distinct from the original cash-flagged bank probe interpretation; parent130 has not passed full acceptance.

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

## Latest native validation —19 scenarios passed

Cohort **CFR-0f26491c**, local sandbox: **19/19 native scenarios passed** after the narrowly confirmed fix, plus **33 relevant backend regression tests**. No blanket event exclusion or new routing setting was added.

The tests configure generated interest/fees as bookkeeping, then use native savings withdrawals for actual cash/cheque/bank delivery. Noncash overdraft interest uses a configured receivable mapping for its applicable reference role; cheque delivery uses a separate clearing GL. Correct parametrization is part of the acceptance, not replaced by a hard-coded assumption.

| Scenario | Observed result |
|---|---|
| Generated interest | Passed — Noncash savings credit; balanced native GL, no bank/till custody. |
| Bank-labelled method on book interest | Passed — Native role is savings bookkeeping: no bank payout and no cashier transaction. |
| Actual bank delivery | Passed — Applicable bank mapping updates bank/GL once; no cashier custody. |
| Cash delivery · own session | Passed — Physical cash and configured cash GL reduce once; own-session snapshot. |
| Cash delivery · delegated | Passed — Selected session delivers once; confirmer and employee remain distinct. |
| Cheque delivery via clearing | Passed — Cheque custody recorded; clearing GL used; physical cash unchanged. |
| Cash delivery undo | Passed — Original session and custody are reversed once. |
| Internal savings transfer | Passed — Both native legs internal, no extra bank/till movement. |
| Repeat interest command | Passed — No extra transaction or custody acquired. |
| Paid account charge · book method | Passed — Native account/GL effect only; no second collection. |
| Unpaid charge waiver · cash-based | Passed — No native cash-based journal required; no account-balance/custody change. |
| Annual fee · book method | Passed — Native deduction/GL only, no cashier or bank handover. |
| Withdrawal fee · book method | Passed — Only the actual cash withdrawal changes physical cash; fee is an account deduction. |
| Overdraft interest · receivable mapping | Passed — Valid noncash method maps the relevant role to receivable; no cashier/bank settlement for the interest. |
| Bank undo after mapping change | Passed — Original bank/GL retained; newly mapped bank unchanged. |
| Default/actor change and interest repost | Passed — Native retained original posting in this case; original method/ownership stays, no new custody. Amount-changing replacement not claimed. |
| Bank receipt reducing overdraft + undo | Passed — Bank book/native GL increase once, undo restores original bank; no cashier. |
| Bank payout extending overdraft + undo | Passed — Bank book/native GL reduce once, undo restores original bank; no cashier. |
| Full bank reconciliation | Passed — Every running balance and both final bank balances equal native GL balances. |

### Confirmed issue with valid configuration, then one-condition fix

Pre-fix native proof enabled savings overdraft with limit1000, used a noncash bank method with matching product funding mapping and saved bank/GL, and accepted a withdrawal100. Native GL credited bank100 and debited overdraft receivable100. There was correctly no cashier transaction, but no bank-book link either: `recordSavings` skipped every `isOverdraftTransaction`, including actual external deposits/withdrawals. The bank book differed from native GL by100.

Only after that proof, the change removed that blanket overdraft exclusion in `TreasuryProductLinkService.recordSavings`. Existing native transaction kind, saved bank source, transfer/internal/reversal and source-exact controls remain authoritative. No new accounting journal or configuration rule was added. Regression reproduces bank-overdraft deposit/withdrawal/undo before the fix and passes afterward. Native post-fix checks validate those paths and every bank running/final balance against native GL.

Mifos Treasury already handles the existing receipt/payout movement kinds and API fields, so this fix adds no UI field, label or selector. Broader generated-form/permission/refresh acceptance remains separate.

### Test assumptions corrected without changing application behavior

- Run01 used the wrong GL column; run02 assumed the wrong credit/debit enum. Native `JournalEntryType` is CREDIT1/DEBIT2. Those are harness errors.
- Run03 omitted a mandatory annual-fee definition setting and required a journal for cash-based waiver of an unpaid fee. A valid unpaid-fee waiver can have no journal; both expectations were corrected.
- Run04 correctly found the bank omission; its other assertion wrongly assumed a default/actor change must force interest replacement. Native retained the original posting, which preserves its method/ownership. The final test accepts that supported behavior and does not claim to have covered an amount-changing replacement.
- Run05 did not reach the API during local restart and created no fixture. The service was subsequently started in a persistent local development terminal; no tenant reset occurred.

### Remaining parent130 scope

The requested representative native scenarios pass. Parent130 stays open for applicable accrual-mode counterparts, generated-form/permission/refresh coverage, and a legitimate amount-changing interest recalculation case. The original25-row/82-check cohort remains historical focused evidence; it is not relabeled as a full new run after this patch. The earlier six cash-flagged bank assertion failures still do not establish six generated-event defects.

Reproduce in a new evidence directory:

```sh
./tools/arissto-sync/.venv/bin/python scripts/cashier-routing/check130_native.py --confirm-local-sandbox --output-dir /tmp/check130-native-new
```

Raw native reports, before-fix confirmation, failed harness iterations, executed runner, source hashes and cleanup are retained under `check-130-native-20261205/`; final evidence is `run-06/`, regression red/green evidence is `overdraft-fix/`. Temporary users were disabled, owned product operation overrides cleared and any temporary shared opening mapping restored. Synthetic financial fixtures remain as evidence. There was no production action, reset, sync, COB or historical financial backfill.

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

The new six passing bank-method controls, revised diagnostic source, JUnit XML and explicit reassessment are retained in sibling `configuration-review-02/`. Those earlier probe rounds changed no application code or financial state. The later native phase created authorized synthetic fixtures and made only the confirmed bank-overdraft integration fix described above; shared configuration was restored and production was untouched. The original25-row/82-check cohort remains separate historical focused acceptance; neither the original probe failures nor the new controls automatically close130.
