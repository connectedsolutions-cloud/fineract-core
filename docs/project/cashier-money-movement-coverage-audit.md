# Cashier money movement coverage audit

Focused routing update: savings/GSIM, FD/RD funding and settlement, explicit source snapshots, delegated confirmation, no-session freezing, corrections, bank-book integration and accounting-only disbursal fees are now governed by the [flow contract and executable validation](cashier-session-routing-checklist.md). Its matrix is the current status source for that scope; the original gap table below is historical. Loan refunds (`LOAN-REF`), dedicated recovery repayment (`LOAN-REC`) and share settlement (`SHARE-RED`) are now explicit pending rows in that same checklist, with a source-backed alignment review; their new acceptance remains pending.

Current implementation update, December 4, 2026: [configurable payment defaults](payment-method-defaults.md) now resolve and persist methods for the mapped generated events and operator forms, with editable tenant defaults and savings/FD/RD product overrides. This supersedes the earlier recommendation below to exclude event categories: deliberately configured cash interest/fees/waivers/reinvestment remain supported. Missing selectors/defaults in the original coverage matrix have been addressed; its additional session-routing, attribution, custody and reversal gaps remain under work 30. The original investigation below is historical evidence, not the current implementation status.

Code review on December 4, 2026. This extends the [native loan cashier requirement](loan-cashier-session-link.md). It identifies coverage gaps; it does not claim these additional flows are implemented or financially accepted. No financial commands were submitted for this audit.

## Controlling rule

Record the actual handover of money once. Physical cash changes available cash; received or issued cheques require separate custody treatment and must not change physical cash. Bank payments and internal account transfers do not change a till. An account balance debit or credit alone is insufficient evidence of physical movement.

Reuse the confirmed loan policy: prefer the confirmer's eligible own session; otherwise allow explicit selection of an eligible office session. Save the confirmer separately from the session employee. With no eligible session, allow the underlying operation without a cashier movement and persist that routing decision. Recheck selected sessions at confirmation under the closure lock; preserve original attribution on reversal/replay. Apply existing custody ownership rules to already funded committee operations.

## Coverage matrix

| Action | Physical movement when applicable | Current coverage and gap |
|---|---|---|
| Savings deposit, withdrawal; grouped/GSIM child transactions | Cash in / cash out | Legacy journal inference exists. No shared eligible-session routing, frozen no-session decision or delegated-confirmer audit. Withdrawals do not set the explicit cashier ID in the reviewed native handler. A savings balance check is not a till cash-availability check. |
| Savings initial funding on activation | Cash in if actually collected | Activation can create a deposit without payment details. Distinguish external cash funding from transfer funding and bookkeeping initialization. |
| Fixed/recurring deposit opening, later contributions and withdrawals | Cash in / cash out | These use savings transactions and can enter the legacy journal; they are not wholly absent. They lack the new loan routing and audit contract. Opening funding via linked savings is an internal transfer. |
| Savings close with withdrawal of balance | Cash out for the amount actually handed over | Native close invokes a withdrawal when `withdrawBalance` is true. UI offers a payment method but no session notice/picker. Closing an empty account has no movement. |
| Fixed/recurring deposit maturity and premature closure | Cash out for the final amount delivered | Withdrawal, transfer-to-savings and reinvestment must be distinguished. The plain fixed-deposit close form lacks a payment-method field. Tax, penalties and posted interest affect the net settlement, not separate physical movements. |
| Deposit renewal/reinvestment | None for the reinvested amount | Reinvestment creates an ordinary withdrawal without the account-transfer relationship used by transfer-to-savings. It can therefore be inferred as cash out by the legacy projection. Principal-only renewal needs an explicit settlement decision for residual interest; do not treat reinvested principal as cash. |
| Loan cash refund / credit-balance refund | Cash out for money returned | Native refund handlers exist, but the current loan cashier SQL eligibility list omits refund types and the reviewed credit-balance refund handler has no new routing. Refund to savings/bank must stay excluded. Other refund/chargeback command names require settlement-channel tracing before classification. |
| Client fee collection | Cash in when independently collected | Client-charge service accepts an optional raw cashier ID; UI lacks the new routing. Client fee waiver is incorrectly mapped as cash out in the legacy projection. |
| Recovery repayment of a written-off loan | Cash in | Backend native recovery repayment shares the new repayment guard, but its dedicated Mifos form lacks the notice/session selector. Review this separately from the custom recovery-receipt flow, which already owns a cashier receipt. |
| Share/certificate collection and redemption settlement | Cash in / cash out only for actual counter settlement | Certificate cash collection and its undo already create explicit cashier transactions: do not duplicate them. Their handler checks office ownership but needs the shared session eligibility/audit review. Native redeem creates share transactions and GL; the reviewed handler does not establish a cash handover or cashier payout. Trace settlement ownership before adding one. |
| Undo, adjustment, refund, replay across all products | Inverse/difference only when original custody is corrected | Preserve original movement, instrument, session and confirmer. Never infer a new session from the person doing the correction; define handling when the original session is closed. Account-only replay must not create another cash receipt/payment. |

## Existing projection defects to address first

The savings journal and balance summary hard-code annual fees and paid account charges as cash in, and interest postings, overdraft interest and charge waivers as cash out. Their cash-in list also contains lowercase `withdrawal fee`; the actual PostgreSQL catalog uses `Withdrawal Fee`, which falls through to type 107 instead. The investigation below corrects the earlier broad statement that withdrawal fees currently contribute cash in. Those events normally change the savings account or accounting without an independent counter handover. The client projection similarly classifies charge waivers as cash out. A null payment detail is accepted as cash by the projection. These are code-confirmed classification risks; this audit did not reproduce their effect on a live balance.

Both savings and client projections join the creator's staff member to cashier sessions. A journal row can display `COALESCE(transaction.cashier_id, inferred_cashier.id)` while filtering through the inferred session, and the summary uses the inferred session. Explicit selection of somebody else's till is therefore not consistently honored. Date-range inference also lacks an immutable evaluated-no-session decision.

The physical-cash audit uses explicit transaction cashier IDs and a narrower classification: savings deposit/withdrawal, client charge receipt; other types are unverified. Journal, balance summary and close audit therefore have different ownership and eligibility rules. They must agree on one authoritative movement source before extending the forms. Savings/deposit/client noncash methods are filtered from the physical-cash projection; that is not a complete cheque-custody journal.

## Existing owners to preserve

These already create explicit cashier transactions and need consistency checks, not a second transaction producer:

- Cashier allocation and settlement; actual vault-to-cashier receipt and cashier-to-vault return.
- Committee-funded cash receipt and return.
- Actual refinancing proceeds payout and its return. Native refinancing origination leaves an undelivered entitlement and must not also reduce cash.
- Custom loan recovery cash receipt.
- Share/certificate cashier collection and undo.

Session opening supplies the physical baseline and closing records reconciliation. Neither is an additional customer receipt/payment. Bank-to-vault alone does not change a cashier session.

## Events that must leave physical cash unchanged

Savings-to-savings, savings-to-loan and savings-to-term-deposit transfers; loan disbursement to savings; reinvested deposits; dividends credited to savings; interest/accrual/tax postings; account-deducted fees; loan charges withheld from proceeds; waivers, writeoffs, holds and releases; application approval/rejection/withdrawal; retained refinancing proceeds. An independently executed cash settlement of an entitlement is a separate movement owner.

The reviewed dedicated loan-charge payment handler requires a linked savings account and transfers from it. Do not add a counter cash receipt to that handler simply because its command is called a payment. Similarly, "withdraw by client" for an application must not be confused with an account cash withdrawal.

## Implementation order and acceptance

1. Correct phantom movements and make journal, available cash and close audit use consistent explicit attribution. Cover null-method interest/waiver/fee/reinvestment events and internal transfers with zero-cash assertions.
2. Extend shared routing to savings and term-deposit funding/withdrawals, including activation and closure settlement. Cover own/delegated/no-session cash, cheque custody, office/currency/date eligibility, insufficient till cash, stale-session races and atomic rollback.
3. Add actual cash loan refunds and client fee collections, plus the dedicated recovery-repayment form. Trace share redemption settlement and remaining refund variants before implementing them.
4. Harmonize existing explicit movement producers, reversal/adjustment and session closure. Compare the source transaction, cashier journal, cash summary, close audit and native GL; require exactly one custody movement and no duplicate accounting.

For every affected Mifos action, inspect form method/amount/session notice, English and Spanish labels, source links, list/detail audit fields, search/filter, sorting and applicable exports. Use disposable synthetic local fixtures for financial acceptance. Static review does not establish runtime correctness.

## Source evidence

Paths are relative to the project root. Line numbers describe the uncommitted workspace reviewed on December 4 and can move with later edits.

| Source | Relevant locations |
|---|---|
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/TellerManagementReadPlatformServiceImpl.java` | Savings journal mapper 460–498; savings summary 637–675; client journal/summary methods. Legacy creator/staff joins and cash type mapping. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/CashierCashAuditServiceImpl.java` | `classifyProduct` around 191; explicit cashier selection and unattributed candidates. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/organisation/teller/service/LoanCashMovementSql.java` | `cashOnly` 30–35: repayment, recovery repayment, disbursement and charge payment, without refunds. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/savings/service/SavingsAccountWritePlatformServiceJpaRepositoryImpl.java` | Deposit 307–366, withdrawal 384–430, close-withdrawal 1097–1137; activation and charge payment handlers. |
| `fineract-core/fineract-savings/src/main/java/org/apache/fineract/portfolio/savings/data/SavingsAccountConstant.java` | Request allowlist 49–54 does not include `cashierId`, despite the deposit handler's optional setter. Shared validator rejects unsupported parameters. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/savings/service/DepositAccountWritePlatformServiceJpaRepositoryImpl.java` | FD/RD activation 150–190 / 277–316, deposit/withdrawal 378–504, close/premature close from 823. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/savings/domain/DepositAccountDomainServiceJpa.java` | FD closure 218–256; maturity instructions 283–332; RD closure and premature-closure counterparts. Reinvestment withdrawal versus explicit savings transfer. |
| `fineract-core/fineract-savings/src/main/java/org/apache/fineract/portfolio/savings/domain/SavingsAccount.java` | `handlePayChargeTransactions` around 3276: charge/fee events are savings account transactions. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/loanaccount/service/LoanWritePlatformServiceJpaRepositoryImpl.java` | `creditBalanceRefund` 3481–3518. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/loanaccount/service/LoanChargeWritePlatformServiceImpl.java` | `payLoanCharge` 663–737: linked-savings transfer. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/client/service/ClientChargeWritePlatformServiceImpl.java` | Optional raw cashier assignment around 155. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/shareaccounts/service/ShareAccountPaymentService.java` | Cashier collection 97–120 and undo from 122. |
| `fineract-core/fineract-provider/src/main/java/org/apache/fineract/portfolio/shareaccounts/service/ShareAccountWritePlatformServiceJpaRepositoryImpl.java` | Redemption 440–469; share transaction and GL, without an explicit cashier settlement in this handler. |
| `mifos-core/src/app/savings/saving-account-actions/` | Deposit/withdrawal and `close-savings-account`; close form conditional payment method around 92–111. No shared cashier notice/picker in reviewed savings flows. |
| `mifos-core/src/app/deposits/` | Fixed/recurring cash transaction, close and premature-close forms. Fixed close form around 84–140 has closure destination but no payment method/session selector. |
| `mifos-core/src/app/loans/loans-view/loan-account-actions/recovery-repayment/recovery-repayment.component.ts` | Dedicated recovery command/form lacks cashier notice/session selection. |
| `mifos-core/src/app/teller/share-certificate-collection-dialog/` | Existing explicit cashier collection UI. |

Tracker reference: `cashier-money-movement-coverage-audit`, related to `native-loan-cashier-session-link` (#29). Implementation and runtime checks for the newly identified gaps remain pending. The separate committee-funded delegated-payout acceptance requirement 128 remains under work 29.


## Configuration versus code investigation — December 4, 2026

**Historical conclusion, superseded by the configured-default implementation:** The payment-method cash flag changes inclusion for transactions with payment details, but cannot fix the invalid event classification or the null-payment-detail fallback. No global switch, product accounting mode or transaction-category mapping setting is consulted by the savings summary branch. Its SQL directly maps event-name strings to cash-in 103 / cash-out 104. `r_enum_value` is an internal enum catalog, not a supported operator cash-routing configuration; `enum_type` is not used by this query.

There is a real setting in **Organization → Payment Types → Cash Payment** (`isCashPayment` / `m_payment_type.is_cash_payment`). The summary includes a record when its payment detail is absent **OR** its method has that flag. Interest, annual-fee, charge and waiver factories create account transactions without a payment detail. Therefore changing payment-method settings does not affect those records. Relabeling genuine cash methods as noncash would also hide real handovers and is not a valid fix. Interest-period or annual-fee product settings govern when/how the account event occurs, not whether it represents cashier cash.

### Reproduction and limits

Ran 15 SELECT-only cases against local PostgreSQL `fineract_sandbox`, with server-confirmed `transaction_read_only=on`. The savings summary SQL was extracted directly from the workspace Java source. Synthetic CTE rows shadowed every transactional table used by the branch; only the real enum catalog was read. No account transaction, payment-method setting, code, tenant or financial state was changed. The executed SQL, script, source hash and results are retained in the project tracker. This is a database-query reproduction, not a new full API financial acceptance test, and does not establish affected customer history.

All examples below use a $10 synthetic event, a creator mapped to the cashier's staff, matching currency/date, no reversal, no transfer relationship and no payment detail:

| Event | Current computed physical cash delta | Correct physical delta |
|---|---:|---:|
| Interest credited to account | -10 | 0 |
| Overdraft interest posted to account | -10 | 0 |
| Savings charge waiver | -10 | 0 |
| Annual fee deducted from account | +10 | 0 |
| Other charge paid from account balance | +10 | 0 |
| Withdrawal fee | 0 (falls through to type 107 due to case mismatch) | 0 |
| Ordinary external cash deposit / withdrawal | +10 / -10 | +10 / -10 |
| Withdrawal-shaped reinvestment without transfer link | -10 | 0 for the reinvested portion |

Control cases confirmed: explicitly noncash payment excludes the record; explicitly cash payment retains it; a reversed record, creator without the matching cashier staff, or a withdrawal with an account-transfer relationship is excluded. These are inclusion conditions, not evidence that the underlying classification is sound. A null method alone does not pull every event into every till: creator/staff, currency, date and reversal/transfer predicates must also match. The query does not require a separate explicit physical handover or current-open-session snapshot.

Reinvestment remains a lifecycle integration finding: the domain reinvestment branch creates an ordinary withdrawal without the explicit account-transfer link used by transfer-to-savings. The synthetic row shape confirms its cash-out classification if the remaining predicates match; no complete reinvestment API workflow was executed in this investigation.

### Why this matters beyond the journal

- `CashierTransactionsWithSummaryData.instance`, line 61, computes allocations + cash in - cash out - settlements.
- `LoanCashierMovementService.availableCash`, lines 119–125, adds opening cash to that same summary when checking available funds for a loan cash payout.
- Mifos `src/app/teller/operaciones/operaciones.component.ts`, lines 289–302, calculates displayed `efectivoEnCaja` from these totals plus opening cash.
- `CashierCashAuditServiceImpl`, lines 85–90, exposes both its stricter physical expectation and this legacy expectation. Its product classifier around 191–217 marks the account-only events unverified rather than physical cash, so the two calculations can disagree.

The earlier proposed blanket eligibility correction was superseded by the user's decision to configure and persist the actual method. Work 31 implements those defaults; genuine cash-configured events remain possible. Movement attribution and agreement between journal, availability and close audit still require the broader work-30 routing acceptance. Existing requirement 130 remains visible for that remaining integration scope.

Additional settings evidence: `mifos-core/src/app/organization/payment-types/edit-payment-type/edit-payment-type.component.ts:66`; `fineract-core/fineract-core/src/main/java/org/apache/fineract/portfolio/paymenttype/service/PaymentTypeWriteServiceImpl.java:50`; savings transaction factories at `fineract-core/fineract-savings/src/main/java/org/apache/fineract/portfolio/savings/domain/SavingsAccountTransaction.java:215`; charge payment/waiver generation at `SavingsAccount.java:3278`.

## Additional-flow implementation follow-up — December 4

See the canonical [routing checklist](cashier-session-routing-checklist.md), rows LOAN-REF, LOAN-REC and SHARE-RED, for live acceptance status. Refund/recovery changes now share the native journal boundary, original source snapshots and existing cashier/Treasury owners. Customer payouts are OUT; merchant-issued/payout returns and recovery receipts are IN. New refunds require explicit custody snapshots, with no historical staff-inference backfill. Tenant migrations 0461/0462/0463 add source fields and missing refund projection enum entries. Dedicated recovery and credit-balance-refund forms show source-aware custody and refresh after success. These are implementation statements; the checklist stays unchecked until its named acceptance checks pass.

Share settlement is awaiting the business choice of immediate external payout, linked-savings credit, or a separate payout action. Current redemption GL and certificate collection do not establish that a physical payout occurred. Do not infer a second cashier transaction from redemption alone or duplicate the certificate collection owner.

Final combined cohort CFR-ca4e172a accepts the customer-refund and dedicated-recovery rows plus the original22:75/81 checks,24/25 rows,58 backend and29 frontend tests. Share settlement remains a business decision. Chargeback remains a distinct source/default/custody follow-up: native accounting credits FUND_SOURCE, while the adjustment handler can create no payment detail. It is not silently included in the accepted customer-refund scope. See the canonical checklist for evidence and the explicit boundary.

## December5 policy and accepted bridge follow-up

The user confirmed that share/FD client payouts first credit savings; later savings cash withdrawal or bank transfer through the existing vault/savings methods owns delivery. Purchases and FD funding stay direct and do not consume linked savings. Recurring behavior is unchanged. The [canonical checklist](cashier-session-routing-checklist.md) now describes all mechanisms and passes25/25 rows and82 current-policy checks in CFR-23279128 (64 backend/31 frontend tests, actual native postings, API metadata, browser links/forms, both registered tenant migrations0459–0464 and source/accounting integrity). Prior direct-FD payout/linked-funding expectations are historical, not current acceptance. Work30/context104 contains the evidence and completion of the focused bridge requirements135/148. Broader130/132/147 and committee128 remain separately scoped.
