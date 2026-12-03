# Native reschedule versus re-aging: Credesal investigation

Reviewed 2026-12-01. Requirement: [loan restructuring/refinancing parity PRD](../../docs/LOAN_RESTRUCTURING_REFINANCING_PARITY_PRD.md), especially RST-01/03/04/10 and NFR-04. Source semantics and initial action map remain in [Arissto research](../../../credesal-db-space/docs/learnings/loan-actions-native-fineract-map.md).

## Finding

**Native rescheduling is an executable starting point on the current Credesal configuration; native re-aging is not eligible. Neither is proved equivalent to Arissto's complete remaining-principal replacement.** Rescheduling conserved original principal and paid principal in a synthetic early-principal-payment case. It changed due dates and extended the schedule through two separately approved same-day revisions. It did not accept an arbitrary principal basis, repayment count or frequency. Re-aging rejected the same configuration at preview.

This is an investigation, not an implementation or prospective financial-policy approval. No configured local tenant, production tenant, Arissto database, sync workflow, or existing business clock was changed.

## Configuration checked

The migration product builder in `tools/arissto-sync/arissto_sync/loans.py` sets `loanScheduleType=CUMULATIVE`, horizontal processing, `isInterestRecalculationEnabled=false`, and the reviewed strategy `credesal-accrued-interest-first-strategy`. The test used those settings with simplified synthetic product terms. This verifies the configured code path, not the actual deployed configuration of every migrated loan.

Re-aging's validator requires Progressive schedule **and** Advanced Payment Allocation. Its Cumulative path also rejects invocation before maturity. Both the read-only preview and execution call this validator. Re-amortization has the same schedule/strategy eligibility restriction and was not exercised in this run.

Reschedule requests take the Cumulative validation/generation path without that Advanced Payment Allocation requirement. Supported inputs include adjusted due date, extra terms, ordinary rate, grace and bounded EMI changes. They do not include `principal`, `numberOfRepayments` or `repaymentFrequencyType`.

## Private runtime experiment

Built the local backend successfully and launched it against a new private PostgreSQL 14 cluster and fresh tenant using the existing `scripts/balloon-qa/runtime.py` isolation harness. Random loopback ports, independent tenant registry/database and no configured target credentials were used. The harness's historical `balloon_test` tenant name is a fixture name; no balloon operation was performed. Application and private PostgreSQL stopped after execution.

Backend HEAD: `76454eba5116a91fdfb28537773f579bb35e48f8`. The checkout included pre-existing uncommitted balloon changes, which were compiled as present; this is not a clean-commit certification. Selected source hashes and the observed dirty paths are retained in the evidence manifest. Frontend was inspected statically, not run.

Two loans each disbursed $1,000 on January 1, 2026, in four monthly installments starting February 1. One was zero-interest; one charged 1% per month, daily calculation, actual/365, periodic accrual accounting. Both had no fees, insurance, mora, pauses or prior restructuring.

On February 1, the zero-interest loan received $300. The interest-bearing loan received $310.19: $300 principal and $10.19 interest. Both therefore had $700 principal outstanding, including advance principal already allocated into the next installment. This is a synthetic conservation fixture, not a reconstruction of source loan 2254's formula.

For each loan:

1. Request shifting the March 1 installment to April 1; inspect preview; approve on February 1.
2. Request two extra installments from April 1; inspect preview; approve on the same February 1 business date.
3. Attempt an arbitrary principal/count/frequency replacement through the reschedule API.
4. Inspect re-aging preview before maturity, and again after advancing **only the private test instance** to December 1.

| Check | Observed result |
| --- | --- |
| Original disbursement and identity | $1,000, same loan and same actual disbursement date after both approvals |
| Paid/outstanding principal | $300 paid / $700 outstanding after each revision; no double subtraction |
| Existing transactions | Identical IDs, amounts, component allocations and reversal state after revisions |
| Schedule representation | Full contractual principal still totals $1,000; unpaid installment principal totals $700 |
| First preview | Persisted loan snapshot unchanged |
| Preview versus execution | Financial installment rows matched for both revisions on both loans |
| First date change | Due dates became February 1, April 1, May 1, June 1 |
| Second same-day revision | Six total installments: February 1, then April 1 through August 1 |
| Arbitrary replacement inputs | HTTP 400: principal, numberOfRepayments and repaymentFrequencyType unsupported |
| Re-aging before maturity | HTTP 403: `error.msg.loan.reage.cannot.be.submitted.before.maturity` |
| Re-aging after maturity | HTTP 403: `error.msg.loan.reage.supported.only.for.progressive.loan.schedule.type` |
| Journal inspection | Only original disbursement/repayment transaction links; journals balanced per transaction |

**71 independent assertions passed, zero failed in the corrected final checker.** These cover conservation, transaction preservation, expected dates, preview consistency, supported requests and expected rejection results. They do not certify all PRD requirements.

Interest-bearing forecast changed: total scheduled interest $24.77 → $32.53 → $40.33; paid interest stayed $10.19. Accordingly, projected unpaid interest became $14.58 → $22.34 → $30.14. These are observed schedule results, not an independently validated Arissto interest formula or proof of earned interest after COB. The change must be explicit in a financial preview.

The journal fixture used synthetic mappings selected from fresh-template account options. Balanced journals and original transaction links do not prove Credesal's production account routing or the source term-driven reclassification policy. No journal snapshot was taken before the revisions, so no broader unchanged-GL claim is made.

An initial attempt stopped at an empty reschedule-reason catalog before creating loans. The rerun seeded one synthetic reason and completed. The first checker compared decimal renderings as strings (`1000.0` versus `1000`); this caused 20 false mismatches. The corrected checker compares Decimal values numerically. Both earlier artifacts are retained; neither was a financial-product failure.

## Interpretation of remaining principal

Fineract can preserve a full-life $1,000 schedule while representing $300 as paid and $700 as unpaid. Arissto may store a replacement plan totaling only $700 while preserving prior payment history elsewhere. Raw plan-principal totals therefore are not a sufficient equivalence test. Compare the unpaid obligation, retained historical allocations, revised future installment dates/components and future behavior.

The tested reschedule handled the advance payment without losing or deducting it twice. That improves the earlier static candidate assessment: a remaining balance does not itself require re-aging. However, date-shifting and adding terms do not prove arbitrary replacement of the remaining plan with a new count/frequency/manual amount. No exact source schedule oracle was asserted here.

Two same-day reschedule requests were accepted and executed. This does not prove complete before/after schedule archives, all audit metadata, reconstruction as of an intermediate time, or Arissto's revisions with unchanged financial rows. Re-aging's separate once-per-day restriction remains a gap if it is considered as a future foundation.

## Mifos inspection

- Active-loan options include **Reschedule** with `CREATE_RESCHEDULELOAN` in `loan-accounts-button-config.ts`.
- The reschedule form sends date, reason, grace, extra terms and rate fields. It has no principal-basis/frequency/replacement-count or EMI/end-date controls. Submission navigates to loan detail; the reviewed form did not call financial preview.
- The reschedule tab supports approval/rejection with business date. Code inspection found no preview call there.
- Re-Age has count, frequency, start date and interest-handling inputs plus a preview dialog. The reviewed active-loan button addition checks prior re-aging state, not the Progressive/Advanced strategy eligibility. Therefore a visible action is not proof of backend support.
- English/Spanish reschedule labels exist. No browser rendering, permissions, search, export, accessibility or error recovery was verified. No new field or UI change was implemented.

## Next bounded proof

Keep the existing Credesal product strategy while evaluating whether a supported extension to cumulative rescheduling can express the missing remaining-plan controls. Do not switch to Progressive/Advanced merely to enable re-aging without comparing interest, allocation, charges and accounting.

Before selecting that design:

1. Prepare a fully synthetic but source-derived before/after oracle for an evidenced remaining-principal revision, using the [source revision/rebase evidence](../../../credesal-db-space/docs/learnings/loan-historical-adjustment-events.md#revision-records-and-schedule-versions). Specify original principal, paid-before basis, carried interest, revised count/frequency and each financial row.
2. Assess arbitrary frequency/count/manual installment and partial past-due installment handling against that oracle. Separately assess repeated unchanged-plan revisions and audit/archive requirements.
3. Prove loan-scoped next-close interest, subsequent early/late payment allocation and allowed undo on an isolated instance. Advancing a test business date alone is not COB evidence. COB and later repayments were **not** executed after restructuring in this experiment.
4. Verify the corresponding Mifos preview/review/execute/history flow in a browser before calling the capability usable.

## Durable evidence

The project tracker reference is `LOAN-NATIVE-RESTRUCTURE-001`. Evidence lives under `tools/arissto-sync/.arissto-sync/project-evidence/LOAN-NATIVE-RESTRUCTURE-001/2026-12-01/`: executed probe, final results, independent checker/assertions, source manifest, synthetic API log, earlier attempt and corrected-checker history. This ignored local evidence is separate from disposable sync cycles. Checks awaiting a full source oracle, post-revision COB/later repayments and browser acceptance remain open.

## Combined rescheduling investigation — 2026-12-02

The user selected **Cumulative rescheduling for effects 1 and 2**. Native re-aging is excluded from the active implementation map; its eligibility restrictions are historical findings, not blockers for this design. The December 1 experiment above remains historical evidence. This section records a later code investigation, not another runtime test.

Inspected backend HEAD: `262a0f8f0f95ad1b4d7ca5fd7b829a7032baebf2`, with unrelated pre-existing balloon/log changes. The shared [combined blocker register](../../docs/loan-management-flows/01-reschedule.html#blockers) owns the current planning discussion; [source snippets and hashes](../../docs/loan-management-flows/evidence/combined-reschedule-review-2026-12-02.json) identify this inspection.

Confirmed implementation boundaries:

- `LoanRescheduleRequestDataValidatorImpl` rejects arbitrary replacement frequency/count fields. `extraTerms` is positive-only. `LoanRescheduleRequestWritePlatformServiceImpl.createLoanTermVariationsForRegularLoans` creates date/rate/grace/extension and bounded EMI variations, with no frequency replacement variation. `LoanTermVariationType` has none either. `LoanApplicationTerms.assembleFrom` and `DefaultScheduledDateGenerator.generateNextRepaymentDate` take cadence from existing loan terms. Remaining-plan frequency/count needs a persisted, effective-dated specification and generator integration within rescheduling, not just new form fields or a retroactive global frequency mutation.
- `AbstractCumulativeLoanScheduleGenerator.rescheduleNextInstallments` uses actual payment transactions and retained installments. Its retention/restart behavior includes interest-dependent branches. Preserve the existing full-life loan and transaction basis; prove partial/advance/zero-interest and overdue cases rather than replacing the original principal with an entered outstanding amount. Segment boundaries and remaining count must be explicit.
- `recalculateInterest` is persisted in `LoanRescheduleRequest`, but a search of current `fineract-*/src/**/*.java` found only the two `getRecalculateInterest()` declarations, no invocations. The inspected preview/approval path does not branch on that flag. The legacy API's described keep-interest behavior therefore is not established by this local implementation. Resolve RST-06/DG-03 before exposing that mode; do not confuse schedule recalculation with product-level daily interest recalculation.
- Approval archives the schedule, regenerates it, calls `reprocessExistingAccruals`, `recalculateAllCharges` and transaction replay, then updates lifecycle/accrual state. Preview generates a schedule but does not run that complete sequence. `ReprocessLoanTransactionsServiceImpl.handleChangedDetail` can post journals for replacement and reversed transactions. The earlier simple fixture's unchanged IDs do not establish invariance on all loans, particularly migrated/protected history.
- The inspected request/preview/approval contract does not bind execution to a reviewed financial-state fingerprint. Generic transactional/locking behavior is not a substitute for that product guarantee. Extend stale-preview protection and test concurrent changes and retry behavior.
- Native schedule archives already increment versions and link to the request. The inspected archive reader returns `MAX(version)` only. It does not expose all intermediate versions through that method, nor archive every contractual term or historical allocation. Add revision access/specification snapshots as needed. The request endpoint supports approve/reject, not undo of approval; define correction/reversal separately.
- Rate changes are positive-only, reject zero-to-positive, and feed annual nominal rate variations. Bounded EMI requires an existing end installment. Exact rate units, grace/ordinal rules, amount components, feasible payment/count modes, cost/TEA reporting and residuals need explicit supported-profile rules. These are policy/calculation gates; source recovery alone does not approve them.
- Mifos request/approval components lack the combined replacement controls and a financial preview call. Extend one Reschedule journey, including English/Spanish labels, permissions, before/after review and revision access. No browser acceptance was performed here.

**Conclusion:** retain the selected reschedule method and extend it. No separate business method or re-aging adaptation is indicated by this trace. This is not an out-of-the-box capability claim: API/persistence/calculation changes and source-derived financial acceptance remain necessary. No backend implementation, source query, tenant operation or new financial runtime test was performed. The original next-proof list is superseded by the combined register's plan; outstanding oracle, migrated-baseline, preview/execution, replay/journal, next-close/later-payment, concurrency and operator checks remain pending.
