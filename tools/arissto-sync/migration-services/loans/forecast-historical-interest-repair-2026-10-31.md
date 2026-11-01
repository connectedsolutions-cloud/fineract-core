# Historical interest leaking into the continuation forecast

## Failure pattern

A source-exact early repayment can materialize derived historical interest on a
future installment while preserving its original allocation. The native schedule
tracks that addition separately as `postDueInterestCharged`.

Final metric alignment previously cleared that counter before capturing
`interestCharged` as `migrationInterestForecast`. It therefore retained derived
historical interest as future forecast interest. All eight current metrics could
match while the strict continuation forecast check correctly rejected the loan.
This mechanism does not establish source drift between planning and writing.

Secondary row-count and row-by-row schedule differences can follow a failed
continuation proof because the original schedule is then compared with its
transformed handoff view. These messages do not by themselves prove missing
contractual rows. The read-only exact-policy active-loan cohort check found one
forecast mismatch; reviewed reference policies were evaluated separately.

## Prevention

`FinalLoanMetrics.apply` now captures contractual forecast interest as native
charged interest minus separately tracked historical derived interest, before
clearing that derived counter. A negative result fails rather than being
silently clamped. Existing forecasts remain stable on normal repeated alignment.
Paid/accrued targets remain on the additional migration baseline. No due date,
source allocation, payment, cash event or journal entry is created or changed.

The regression reproduces the inflated forecast before the fix and requires the
original contractual forecast afterward, alongside existing high/low/zero metric
and unchanged-transaction checks. No sampled financial values are recorded here.

## Scoped recovery

The permission-controlled migration-metrics POST accepts an optional
`forecastRepair` object with exactly `fromDate`, `dueDate`, `expected` and
`target`. All ordinary request fields remain required. This is migration-only
recovery; it adds no ordinary Mifos input or schema change.

Recovery requires an active, already-aligned imported Arissto loan, the exact
active accounting boundary, matching expected metrics and identical metric
targets. The future nonadditional contractual period must be unique and its
stored forecast must equal the expected value. A positive reduction must leave
a nonnegative currency amount and equal the nonreversed source-exact historical
interest strictly within that period and through the source day. Existing
post-boundary native disbursement/repayment guards remain mandatory.

Only the forecast property is set. Metric vectors, linked journals and transaction
rows must remain unchanged. The existing alignment audit binds the repair
descriptor in its payload hash; its before/target/after metric vectors remain
equal. Its changed flag represents forecast metadata repair, not a financial
event. Identical request identity and descriptor recover without another write;
changed payload, state or historical coverage fails. Review and retain private
local manifests/results under `.arissto-sync/forecast-repairs/`; do not copy
sampled financial records into documentation.

## Validation

Five domain alignment/continuation tests, seven provider service tests,
28 Python metric/continuation checks and three Mifos final-metric readback tests
pass. Recovery tests cover idempotency, stale forecasts, incorrect historical
coverage and attempted metric-target changes; ordinary permission, cutoff and
journal guards remain covered by the service suite.

The scoped sandbox recovery preserved all eight metrics and an independently
captured checksum of transaction, journal and financial schedule fields. The
identical request replay was a no-op. Workflow resume/reset remains a separate
operation. Source/target identities and evidence references belong in the durable
change tracker and private repair manifest, not in this narrative.

See the [final metric contract](loan-metric-final-alignment.md),
[continuation verifier](../../arissto_sync/loan_continuation_schedule.py) and
[project-global alignment decision](../../../../../docs/ARISSTO_LOAN_ALIGNMENT.md).

The subsequent official reconciliation of the preserved full loan run passed
with zero mismatches. All imported loans and active continuation schedules
reconciled; the existing quarantined population remained excluded. This clears
the forecast blocker without changing the immutable plan or advancing its
accounting dates. The full workflow remains stopped until separately resumed.
