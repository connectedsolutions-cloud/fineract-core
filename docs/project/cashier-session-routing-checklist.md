# Cashier session routing — flow contract and validation

Updated December 4, 2026. This is the acceptance source for the focused savings, fixed-deposit (FD) and recurring-deposit (RD) work. Each flow below identifies the mechanism touched and its required checks. A checked row means every named check passed against this contract; code presence or an earlier prototype pass is not sufficient.

Fees already captured at loan disbursal are accounting-only here. Recording or waiving those fees must not collect money again through a cashier or bank. The existing disbursal/net-payout owner remains authoritative. Generic client fund-source mapping 103 is not assigned to CAJA by this work.

## Shared rules

- Reuse Fineract's product/payment-channel fund-source mapping and Treasury's bank catalog/GL link. No second bank catalog or universal route dropdown is introduced.
- For an external savings-family transaction, persist the resolved fund-source GL and matched bank. A matched bank owns the bank-book movement and excludes cashier custody, even if a payment method's cash flag is inconsistent.
- For cashier instruments, prefer the operator's eligible own session; otherwise require explicit selection of an eligible office session. Store confirmer separately from session employee. Cheques are custody, not physical cash.
- With no eligible session, allow the native action and freeze its unlinked decision. A stale explicit selection is rejected, not silently bypassed. Payouts cannot overdraw physical till cash.
- Internal transfers and reinvestment retain their native accounting owner and do not become fresh external handovers. Renewed accounts retain their source-account identity through later activation.
- Corrections retain the original session/bank and resolved GL source. Closed-session corrections and ambiguous legacy inferred custody are rejected for reconciliation instead of being reassigned.
- Cashier snapshots and native bank-book links do not post a second GL journal. Source-exact historical imports do not invent cashier or treasury custody. No historical blank-method backfill is included.

## Previously covered flows reused here

These have separate baseline evidence; they are not counted as new passes in the matrix below.

| Flow | Mechanism already covered | Evidence / current boundary |
|---|---|---|
| Loan cash disbursal | `LoanCashierMovementService.prepare/capture`; native net disbursal amount; session lock and custody snapshot | Native-loan sandbox baseline passed; committee-funded integration remains a separate check |
| Native repayment and recovery through the same command | Native repayment handler plus cashier snapshot; cheque custody excluded from physical cash | Native-loan baseline passed; dedicated recovery-form coverage remains outside this focused work |
| Refinancing origination and actual payout | Origination suppresses custody; existing refinancing delivery command owns once-only cash outflow | Baseline proved no origination double debit, once-only delivery and retained-proceeds exclusion |
| Loan reversal/replay and no-session decisions | Original movement snapshot; evaluated-unlinked flag; source-exact suppression | Baseline preserves confirmer, instrument and original custody |
| Payment defaults and configuration screens | Migration 0458; tenant defaults, savings-family product overrides, transaction factories and shared selector | Prior payment-default acceptance retained; current routing adds explicit custody/source ownership |
| Vault, committee, certificate and other existing explicit owners | Existing dedicated movement services | Reused without adding another native cash posting; wider audit requirements remain separate |

## Flow acceptance matrix

The final column is maintained by the document validator. Required check names are executable contract identifiers, not suggestions.

| ID | Flow | Mechanism touched | Required outcome | Required checks | Validation |
|---|---|---|---|---|---|
| SAV-DEP | Savings external deposit | Payment defaults; `ProductCashierMovementService.savings`; existing product/channel GL resolver; `TreasuryProductLinkService.recordSavings` | Cashier or mapped bank is updated once; native GL balanced; both confirmation identities visible for delegated cash | `live.savings_cash_deposit`, `live.savings_bank_deposit` | [x] Verified |
| SAV-WDR | Savings external withdrawal | Same source resolver; shared session lock and available-cash guard; bank withdrawal coverage added | Selected source alone pays out; bank payout does not spend till cash | `live.savings_cash_withdrawal`, `live.savings_bank_withdrawal` | [x] Verified |
| SAV-ACT | Savings opening funding | Activation payment-detail fallback and existing post-activation deposit path; activation preview/method selector | Explicit method survives; opening collection resolves to one source; zero funding creates no movement | `live.savings_activation_cash`, `live.savings_activation_bank`, `live.zero_activation` | [x] Verified |
| SAV-CLOSE | Savings close with balance payout | Existing withdrawal owner; method default and session/bank notice | Only delivered balance changes custody; empty close has no movement | `live.savings_close_cash`, `live.savings_close_bank`, `live.empty_close` | [x] Verified |
| SAV-GSIM | Grouped/GSIM child deposits | Existing batch command plus scoped child/common cashier selection | Each actual child receipt appears once; failed child rolls the batch back | `live.gsim_batch`, `live.gsim_rollback` | [x] Verified |
| FD-ACT | FD external or linked opening funding | Activation method details; existing linked-savings transfer; bank funding coverage added | Cash/bank funding uses its selected source; linked funding is internal | `live.fd_activation_cash`, `live.fd_activation_bank`, `live.fd_linked_funding` | [x] Verified |
| FD-MAT | FD maturity payout | Existing per-account maturity processing and native closure withdrawal; source snapshot | Net delivered amount affects only cashier or bank | `live.fd_maturity_cash`, `live.fd_maturity_bank` | [x] Verified |
| FD-PRE | FD premature payout | Existing premature-close calculation/withdrawal; shared routing | Native net payout, one custody owner and balanced GL | `live.fd_premature_cash`, `live.fd_premature_bank` | [x] Verified |
| RD-DEP | RD activation and contributions | Existing contribution owner; source snapshot; bank contribution coverage added | Zero opening funding stays zero; cash/bank contributions route once | `live.rd_activation`, `live.rd_contribution_cash`, `live.rd_contribution_bank` | [x] Verified |
| RD-WDR | RD permitted withdrawal | Existing withdrawal owner and available-cash guard; bank withdrawal coverage added | Correct selected source; no duplicate movement | `live.rd_withdraw_cash`, `live.rd_withdraw_bank` | [x] Verified |
| RD-MAT | RD normal maturity payout | Date-qualified existing native maturity transition for the selected account before closure; existing withdrawal owner | Eligible matured account closes without a global job; net payout has one source | `live.rd_maturity_cash`, `live.rd_maturity_bank` | [x] Verified |
| RD-PRE | RD premature payout | Existing premature-close calculation/withdrawal; bank payout coverage added | Net payout changes only selected custody | `live.rd_premature_cash`, `live.rd_premature_bank` | [x] Verified |
| INT-XFER | Linked/internal account transfers | Existing transfer service plus persisted `internal_settlement` marker | Account/GL transfer only, even when the method or base fund source resembles cash/bank | `live.internal_transfer` | [x] Verified |
| INT-REINV | Manual/automatic term reinvestment and renewed activation | Internal settlement scope; `reinvestment_source_account_id`; reinvestment method and original fund-source inheritance | Reinvested principal is not a fresh external handover; later activation retains ownership | `live.manual_reinvestment`, `live.automatic_reinvestment`, `live.principal_reinvestment`, `live.rd_reinvestment` | [x] Verified |
| GEN-BOOK | Generated interest, fees, charges and waivers | Existing configurable payment defaults and generated transaction factories | Default book events persist noncash details and leave custody unchanged; deliberate method classifications remain configurable | `live.generated_noncash`, `unit.generated_methods` | [x] Verified |
| FEE-BOOK | Fees already collected at disbursal; client fee accounting/waiver | Client bridge marks new fee records evaluated and unlinked; client forms identify accounting-only purpose | No second cashier/bank handover; no forced activity-103 mapping | `live.accounting_fee_no_duplicate`, `unit.accounting_fee_owner` | [x] Verified |
| COR-EDIT | Savings/RD adjustment | Native reversal/replacement; original-source snapshot and payment metadata preservation | Original session/bank and confirmer retained; only amount difference changes custody, including after mapping changes | `live.adjust_cash`, `live.adjust_bank_mapping`, `live.rd_adjust` | [x] Verified |
| COR-UNDO | Undo and legacy correction guards | Native reversal owner; original session closure lock; existing bank-link reversal | Reverse original custody once; reject closed or ambiguous legacy reassignment atomically | `live.undo_cash`, `live.undo_bank`, `live.closed_original_session`, `unit.legacy_correction_guard` | [x] Verified |
| GUARD-SCOPE | Delegation, office/session state, funds and concurrency | Existing loan session eligibility/selection policy reused; lock shared with closure | Own-session preference, explicit delegation, frozen no-session, wrong-office/stale/insufficient-cash rejection and atomic close race | `live.no_session_then_open`, `live.delegation_required`, `live.own_preference`, `live.other_office_rejected`, `live.insufficient_cash`, `live.close_race`, `live.cheque_custody` | [x] Verified |
| HIST-EXACT | Source-exact history and replay | Existing scoped migration suppression extended to treasury links | Supplied historical details retained; no invented custody or second bank movement | `unit.source_exact_snapshot`, `unit.source_exact_bank` | [x] Verified |
| UI-FORMS | Savings/FD/RD routing and accounting-only fee screens | Existing shared method field/session notice; mapped-bank hint; translated labels; cashier refresh observers | Correct source notice and delegated picker; bank route removes cashier picker; fees show no collection picker | `ui.savings_cash_bank`, `ui.fixed_cash_bank`, `ui.recurring_cash_bank`, `ui.accounting_fee`, `ui.activation_funding` | [x] Verified |
| DB-TENANT | Registered local tenant upgrades and source integrity | Tenant migrations 0459/0460; native source FKs and once-only snapshots | Both registered tenants upgraded once; valid native links, source snapshots and no duplicate ownership | `db.registered_tenants`, `db.source_fk_consistency` | [x] Verified |

## Mechanism/source map

- Backend routing and options: `fineract-provider/.../organisation/teller/service/ProductCashierMovementService.java`, `LoanCashierMovementService.java`, and `.../api/ProductCashierMovementApiResource.java`.
- Native transaction/source state: `fineract-savings/.../savings/domain/SavingsAccountTransaction.java`, `SavingsAccount.java`; provider `FixedDepositAccount.java` / `RecurringDepositAccount.java` retain rollover source identity.
- Command/lifecycle integration: `CommandSourceService`, `CashierRoutingContext`, savings/deposit write/domain services, and the existing savings/client journal bridge. Native GL remains owned by `JournalEntryWritePlatformServiceJpaRepositoryImpl` and `AccountingProcessorHelper`.
- Bank integration: existing `TreasuryProductLinkService`, `TreasuryMovementService`, native bank links and product/channel mappings.
- Journal/closing projections: `TellerManagementReadPlatformServiceImpl`, `ProductCashMovementSql`, `CashierCashAuditServiceImpl`. New evaluated source decisions replace creator inference; untouched historical rows retain legacy handling.
- Mifos: shared `payment-defaults/payment-method-field.component.ts`, existing `teller/loan-cashier-notice.component.ts`, activation/closure/adjustment/fee forms and configured-operation dialogs. Existing bank hint/picker infrastructure is reused.
- Definitive schema: [0459](../../fineract-provider/src/main/resources/db/changelog/tenant/parts/0459_product_cashier_movement.xml), [0460](../../fineract-provider/src/main/resources/db/changelog/tenant/parts/0460_savings_funding_source_snapshot.xml).

## Run validation against this document

From `fineract-core`, with the owned local backend and Mifos development server running, use the existing sync-engine Python environment. The native driver requires an explicit local-sandbox flag, rejects nonlocal targets and creates only synthetic fixtures. It uses no sync, reset or COB commands.

```sh
./tools/arissto-sync/.venv/bin/python scripts/cashier-routing/native_acceptance.py --confirm-local-sandbox --output-dir /tmp/cashier-routing-final
python3 scripts/cashier-routing/review_forms.py --output-dir /tmp/cashier-routing-final
./gradlew :fineract-provider:test --tests '*ProductCashierMovementServiceTest' --tests '*LoanCashierMovementServiceTest' --tests '*CashierCashAuditServiceImplTest' --tests '*PaymentDefaultsTest' --tests '*TreasuryProductRoutingTest' :fineract-core:spotlessJavaCheck :fineract-savings:spotlessJavaCheck :fineract-provider:spotlessJavaCheck -I scripts/cashier-routing/focused-format.gradle
./tools/arissto-sync/.venv/bin/python scripts/cashier-routing/collect_results.py --output-dir /tmp/cashier-routing-final
python3 scripts/cashier-routing/validate_document.py --results /tmp/cashier-routing-final/results.json --update-status
```

From `mifos-core`, run the frontend regression gate:

```sh
node node_modules/jest/bin/jest.js --config jest.config.ts --runInBand --coverage=false --runTestsByPath src/app/shared/payment-defaults/payment-method-field.component.spec.ts src/app/teller/loan-cashier-notice.component.spec.ts src/app/treasury/treasury.component.spec.ts
node node_modules/@angular/compiler-cli/bundles/src/bin/ngc.js -p src/tsconfig.app.json --noEmit
```

Use the supported installed Node runtime. Scoped ESLint and Prettier checks are additional gates. `scripts/cashier-routing/scope.json` lists the files in this effort. Preserve the results, JUnit XML, logs, screenshots and source identities in the project tracker evidence directory before cleaning temporary files.

The validator reads this matrix, checks its contract hash and every required result, marks each row and exits unsuccessfully if a required check is missing or failed. The native and rendered results must use the same synthetic cohort. Results must identify the tested code, local tenant context and evidence; expected behavior is not proof of a pass. API, unit and rendered checks remain separately named.

## Evidence and boundaries

The earlier instrument-only prototype passed 27 synthetic cases and 46 backend tests. Its client cash-collection cases are superseded by the accounting-only disbursal-fee rule above; its pass is not final acceptance of this document. Preserve those records as investigation history.

Final local acceptance passed all **22 flow rows / 60 required checks** in fresh synthetic cohort `CFR-125c43da`: 48 named native financial cases, five selected unit checks, five rendered check groups and two database checks. The full focused regression runs passed **46 backend tests and 26 frontend tests**. Angular compilation, scoped lint/format and diff checks passed; Angular retains one existing unrelated unused-import warning in the loan screen.

The bank checks reconcile every running balance and each final bank balance to the native linked amounts. Cash assertions compare the physical summary, cashier journal and close audit; delegated snapshots compare confirmer and employee separately. Payout assertions use the native saved net amount. They do not reimplement or exhaustively re-test native interest, tax or penalty calculations; those wider accounting regression expectations remain separately tracked.

Durable evidence: [results](../../tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/focused-CFR-125c43da/results.json), [document validation](../../tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/focused-CFR-125c43da/document-validation.json), [native run](../../tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/focused-CFR-125c43da/native.json), [rendered review](../../tools/arissto-sync/.arissto-sync/project-evidence/cashier-money-movement-coverage-audit/focused-CFR-125c43da/ui.json). JUnit XML, logs, screenshots, runtime/source identities and rejected earlier attempts are retained beside them or in the prior cohort directory. The document gate was also checked to reject a missing result, a stale contract and a missing observation context. Tracker context **88**, focused requirement **144**, attempts **150–152**; broader requirements retain their own status. Commit and PR delivery are tracked separately from these local acceptance results. Production, Arissto, tenant resets, sync and COB are outside these checks. Synthetic local financial fixtures are retained as evidence; temporary users/configuration are restored or disabled.

Previously covered native-loan disbursal/repayment routing and existing vault/committee/refinancing/recovery/certificate owners are reused, not duplicated. The separate committee-funded integration, remaining loan refund variants and share redemption remain outside this focused document.

Sources: [payment defaults](payment-method-defaults.md), [broader audit](cashier-money-movement-coverage-audit.md), [native-loan baseline](loan-cashier-session-link.md). Tracker: `cashier-money-movement-coverage-audit` (work 30).
