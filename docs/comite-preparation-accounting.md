# Comité preparation fee accounting

Comité approval recognizes the principal against net disbursements payable, fee income and charge tax before the separate custody-funding workflow. The principal debit supplies the counterpart of all three credits. An available-at-cashier charge therefore contributes **only its configured credit account** to this aggregate preparation entry, regardless of its standalone debit mapping.

For USD500 principal, USD17.50 fee and USD2.28 tax:

| Role | Debit | Credit |
| --- | ---: | ---: |
| Configured loan portfolio | 500.00 | |
| Configured charge credit account | | 17.50 |
| Disbursements payable, activity202 | | 480.22 |
| Configured tax component credit account | | 2.28 |

`ProcessComiteOtorgamientoLoansServiceImpl` retains the charge transaction and groups the fee credit under the original COMTE transaction, preserving office, date, currency, dimensions and reversal trace ownership. It does not invoke the generic standalone charge debit/credit pair. Missing credit configuration rejects preparation through the existing atomic Apply failure path; no product fallback is inferred. The Mifos Apply error is translated in English and Spanish.

The charge definition and its debit mapping are unchanged. Other charge contexts continue to use their existing accounting. Fee posting respects the accounting ownership boundary along with the other preparation lines. This change does not mark the charge as collected or alter subsequent native disbursement, custody movements, interest or schedules.

Historical preparation journals are not repaired by this code. Applied sessions are not replayed. Acceptance requires fresh disposable C01 fixtures after the updated backend is running, followed by balanced preparation journals and exact trace ownership before any funding or payout.

Regression coverage: observed500/700 examples with identical charge debit/credit mapping, aggregate balance, original COMTE ownership/dimensions, missing credit rejection and source-owned accounting-date suppression; existing eligibility and funding reversal suites remain applicable.

Project context: [disbursal reversal alignment plan](../../docs/DISBURSAL_REVERSAL_ALIGNMENT_PLAN.md).

## Funding trigger boundary

After preparation, `TransferenciaEfectivoComiteBuilder.onStepCompleted` posts the selected-bank withdrawal at `transferencia_cheque_boveda` completion. At `recepcion_caja_cierre_cuentas_por_cobrar` completion it calls tx-2 (Dr cashier / Cr vault), tx-3 (Dr disbursements payable per loan / Cr cashier batch total), then `captureReady`. Tx-3 is payable clearing on completion of cashier reception; native disbursement remains a later action. It is not posted again merely because that native action occurs. The combined tx-2/tx-3 cashier GL effect is zero; physical custody and native loan status must be interpreted separately. Full native-disbursement accounting remains subject to fresh C01 verification.
