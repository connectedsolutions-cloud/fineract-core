# Fresh/clean loan failure repairs — October 31, 2026

The October 30 source-through run reached loan apply but failed for source loans
2779 and 2613. This repair preserves **Arissto through 2026-10-30** and
**Fineract starts 2026-10-31**, source-exact repayment allocations, historical
recalculation off, source hashes and the final correction barrier.

## Zero-value variable installments

Loan 2779 has two terminal source periods with zero principal and interest.
The pending variable-installment preview rejects a zero `installmentAmount`.
The planner now detects that unsupported variation before calling the API.
Only plans already eligible for `initial-zero-servicing-v1` may use the existing
source-exact initial schedule replacement. The replacement still requires an
active disbursed loan, zero servicing transactions, exact schedule hashes and
complete readback. It retains the zero source periods; it creates no payment.

## Revised remaining principal with a terminal interest offset

Loan 2613's revisions preserve a remaining-principal schedule whose terminal
row is backdated to another installment date and carries a negative interest
offset. The former unordered reference policy retained a native staging
schedule without enough capacity for the actual source payments.

`same-day-terminal-interest-offset-v1` nets only the terminal row into its exact
same-day predecessor. All preceding dates must be strictly ordered, all their
components nonnegative, the terminal principal positive, its other component
zero, and the resulting interest nonnegative. No amount is moved between dates.
Raw source rows and hashes remain frozen provenance.

The netted plan is admitted only if the existing dated remaining-principal
classifier proves the archive and historical/later payment split. The October
15 revision proves an 82.15 principal / 23.85 interest historical bridge, plus
the exact netted current schedule. An absent dated proof quarantines the loan;
unknown negative or ambiguous signatures do not receive a generic bypass.

Source evidence belongs in
[the Arissto loan note](../../../../../../credesal-db-space/docs/learnings/prestamos.md).
The existing [remaining-principal contract](dated-principal-revision-chain.md)
and final metric/continuation checks remain mandatory.

## Validation

300 focused Python tests passed, including conservation and near-match rejection
for terminal offsets and API rejection avoidance for zero variations. An isolated
sandbox plan `88f25e79de424d43850457095f999706` selected the two source loans and
refinance dependencies 2026, 2141 and 2346 under namespace
`oct31-failure-proof`. Run `97b7b55aa07f4060be11dabb15bddcfb` imported all five.
Official reconciliation passed with zero mismatches, no failed/quarantined
loans, both active loans' final metrics, and both continuation schedules.

Mifos' loan summary and schedule display/export readback were inspected and its
existing final-metric and passbook tests passed (six tests across two suites).
No user-editable amount field, API allocation rule or GL ownership changed.
This scoped proof does not establish completion of the replacement full workflow.

Unchanged same-plan replay `6f750ba501cf4874b8b962f100569b21` recovered all
five loans, applied zero metric changes, and again reconciled with zero
mismatches. The selector excludes reviewed manual/reference-only policies and
requires a strict partial-principal schedule before attempting terminal netting.
