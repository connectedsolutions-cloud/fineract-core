# Savings passbooks (libretas de ahorro)

Status: **testing — ready for controlled local sandbox testing**, not production
promoted. The service implements inspect, immutable plan, API apply, failed-only
retry, full-plan reconciliation, unchanged recovery and checkpointed append-only
deltas. No live target acceptance run has been performed by this implementation.
`executable: true` is explicitly authorized by the user to enable controlled
local testing before canary acceptance. This is a scoped exception to the
project's usual pre-execution acceptance gate, not a claim that acceptance has
passed. Registry status remains `testing`; production is not promoted.

## Why a separate downstream service

`clients → savings-deposits → savings-passbooks` keeps optional physical-document
metadata independent of financial account/transaction replay. It allows its own
scope, failures, reconciliation, testing status and checkpoint without demoting
the existing savings service. This supersedes the earlier implementation-plan
recommendation to embed the 27 books in the savings financial phase. The user's
implementation request explicitly delegated this architecture choice.

Source research: [Arissto passbooks](../../../../../../credesal-db-space/docs/learnings/libretas-ahorro-vista.md).
Global requirement: [passbook implementation plan](../../../../../docs/SAVINGS_PASSBOOK_IMPLEMENTATION_PLAN.md).
Mapping, delta ownership and testing gates: [contract](contract.md).

## Commands and templates

From `tools/arissto-sync`, select one explicit target. The writer currently
refuses every target except local `sandbox`:

```bash
./arissto-sync services --service savings-passbooks
./arissto-sync inspect --block savings-passbooks --target local
./arissto-sync plan --block savings-passbooks --target local --source-through-date YYYY-MM-DD
./arissto-sync apply --plan PLAN_ID --target local
./arissto-sync retry --run RUN_ID --failed-only --target local
./arissto-sync reconcile --run RUN_ID --target local
./arissto-sync status --block savings-passbooks --target local
```

Use `--source-key 'AHO_LIBRETA|COMPANY|BOOK_BRANCH|BOOK_ID'` for a reviewed canary.
Always review the immutable plan and both **Arissto through** (`S`) and
**Fineract starts** (`T = S + 1 day`) before execution.

The local fresh/clean `local-full-sync`, `local-membership-financial`,
`carry-forward-rebuild` and checkpointed `local-full-resync` templates include
this service. `--include-service savings-passbooks` adds and locks only its
registry prerequisites. Existing immutable workflow plans do not change; create
a reviewed selection in the appropriate existing target lifetime. Production
templates remain unchanged.

Fresh/clean testing requires the dashboard/orchestrator's guarded whole-tenant
baseline flow. Cycle creation alone does not clean a tenant. A full re-sync
preserves the target, inherits the accounting boundary and requires an accepted
initial checkpoint for this service and its prerequisites. It cannot be the
first passbook import. The local templates offer it through `opt_in_services`, so existing default
runs retain their service order and readiness. The dashboard entry is selectable
for local testing, and explicit CLI selection carries a testing-readiness warning.
Live readiness checks and reviewed-plan approval still apply. No reset or sync execution is authorized by
these instructions themselves.

## Validation and remaining acceptance

Run the synthetic service tests, workflow/template checks and Fineract import
unit tests. The separate contract lists controlled sandbox acceptance gates.
Retain testing status until those gates pass. Do not infer current source counts
from the 2026-10-30 research snapshot.

The API import needs the code containing `importPolicy` and the existing tenant
[migration 0443](../../../../fineract-provider/src/main/resources/db/changelog/tenant/parts/0443_add_savings_passbooks.xml),
applied through normal startup. The
sync never creates schema. Newly created approved `4V1` Vista products receive
the same passbook configuration as the migration's existing-product bootstrap.

## Offline implementation verification (2026-10-31)

The focused Python passbook tests cover composite-key mapping, status/cursor
preservation, immutable conflicts, redacted failure/retry, source and account-map
drift, full-plan reconciliation and bulk query counts. Workflow tests verify
selection and dependency order for fresh/clean and full re-sync. Fineract import
unit tests cover exact import, nullable status, raw line 29 and native-state
preserving recovery. Existing Mifos print/number tests pass; its list/detail,
exact lookup, active-only actions and English/Spanish labels were inspected.
A broader pre-existing savings proof test still expects a 50.00 interest minimum
while the unchanged proof implementation supplies 0; this is unrelated to the
passbook import and remains a separate failure. No live source/target or physical
printer acceptance was attempted. Status remains testing.

## API routing repair (2026-10-31)

The first composed sandbox inspection reached the target schema and permissions
but its template request returned HTTP 404. The generic Jersey root `/v1` was
shadowed by the existing savings-account resource. Passbook operations now use
the specific `/v1/savingsaccounts/{accountId}/passbooks` resource; global number
lookup and movement slips have their own specific resources. Public URLs and
the Mifos savings service calls are unchanged. Reload the backend through the
guarded workflow lifecycle before checking readiness.

The focused Python service/selection suite passed 25 tests, and the Fineract
passbook import suite passed six tests. After the guarded backend reload, sandbox requests to the passbook template,
global lookup and movement-slip URLs reached their corresponding domain
handlers instead of the generic router 404. Full import acceptance remains a
separate check; registry status stays testing.

## Import and reconciliation repairs (2026-10-31)

The first live import used an 81-character idempotency key, exceeding the
command pipeline's 50-character storage limit. The writer now supplies a
50-character deterministic SHA-256-derived key in both the header and body.
With that fix, all 27 reviewed books imported through the API. Reconciliation
then correctly detected JSON null provenance being converted to empty strings
by the ordinary JsonCommand string accessor. The import reader now uses raw
JSON elements so null and blank remain distinct in source status/type/close ID.
Existing immutable conflicting imports are not overwritten; the requested
fresh/clean replacement is the supported recovery for that disposable tenant.

Seven Fineract import tests pass, including explicit null/blank preservation;
Python tests cover the pipeline key limit. The current imported records from
the old reader are not accepted as reconciled. Complete live import/reconcile
acceptance with the new reader remains a gate for the replacement workflow.
