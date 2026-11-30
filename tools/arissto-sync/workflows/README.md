# Workflow orchestration

This directory owns the machine-readable definitions for dependency-driven
Arissto-to-Fineract sync workflows. See `migration-services/orchestration.md` for
the operating and safety contract.

The workflow files select services and policies. They do not duplicate dependency
edges: the runner derives those from `migration-services/registry.json` and uses
the listed service order only to break ties between independent nodes.

Financial workflows select `accounting_cutoff_policy: activate-frozen-plan`.
Before their first service step, the runner idempotently configures and activates
the cutoff frozen in the parent plan. It reuses an exact active match and rejects
a mismatched active or sealed cutoff before financial writes.

For fresh/clean, checkpointed full re-sync, and their resumed workflows that include
accounting-journal-entries, the runner seeds Fineract's monthly GL counter
immediately after that service reconciles and before accepting its checkpoint
or starting downstream services. The restricted Fineract endpoint reads only
successfully imported Arissto journal provenance for the frozen cutoff and
the highest assigned Arissto number per YYYYMM prefix frozen in the immutable
workflow plan. The source highwater includes numbers consumed by unposted
headers. The plan also freezes a hash of all assigned numbers; the runner
re-reads it before seeding and fails on drift. To include the complete source
calendar day, plan after Arissto day close or use an approved source watermark.
This timing guidance is not a carry-forward eligibility gate; the planned
carry-forward mode permits an operator-selected source date regardless of
Arissto close-of-business status and records the source observation time.
Fineract
raises each counter to the highest of that source value, its current value,
and valid numbers already posted in Fineract; it never lowers a counter.
The source number's prefix controls the month, including reviewed back-period
exceptions. Full re-sync inherits the original accounting cutoff and does not
post newer Arissto GL over Fineract-owned accounting.

Workflow definitions may also declare reviewed target prerequisites. Workflows
first verify the two reviewed Credesal delinquency buckets and their mapped
ranges on the selected tenant. The definitions in
`arissto_sync/delinquency_prerequisite.py` were captured from the local
`default` tenant on 2026-10-07: `Mora Estandar` (A1 through E) and
`mora-diaria` (diaria-1 through diaria-7). The unused `diaria-8` range in
`default` is not part of either bucket. The runner creates missing definitions
through Fineract's API, verifies them, leaves matching ones unchanged, and
stops on conflicting classifications or bucket memberships. This prerequisite
runs before any child service on every composed workflow and target.
When a workflow selects `loans`, the prerequisite also checks the reviewed
Arissto loan-product external IDs `ARISSTO:CRD-LINE:00001` and
`ARISSTO:CRD-LINE:00010`. Existing products without `Mora Estandar` are linked
through the Loan Products API and read back. Fresh products are linked and
verified after creation or recovery, before their crosswalk and dependent loans
proceed. Unrelated products are untouched. This does not recalculate historical
Arissto risk classifications.
Workflows
that select loans require Fineract financial activity `100` (`ASSET_TRANSFER`)
to map to active detail asset account `1510`. Workflows that select
`savings-deposits` require activity `200` (`LIABILITY_TRANSFER`) to map to active
detail liability account `2130050101`. Workflows selecting
`native-share-yield` require activity `201` (`PAYABLE_DIVIDENDS`) to map to
enabled detail liability `222099910101`, matching the preferred-share yield
payable used for accrual and settlement. Workflows selecting
`accounting-journal-entries` also require posting details `222005050199` beneath
`2220050501` and `3140020000` beneath `314002`. The runner verifies each
parent and creates only a missing reviewed detail through the Fineract GL API.
It rejects a conflicting code, parent, classification, or usage, verifies the
created account, and records the action before any service step begins. The
financial activity mappings are then created or verified through the API.
The runner does not replay journals or change existing GL account categories.

Local financial workflows also require the three reviewed treasury bank masters
from Arissto operational account IDs `1`, `3`, and `4` (Atlántida, Cuscatlán,
and AMC). Before any child service runs, the runner verifies their active asset
GL accounts, office `1`, USD currency, and source account references. It creates
missing entries through the Fineract treasury API, verifies the result, and
rejects conflicting target records. Account numbers are read from Arissto at
run time and are never written to the workflow plan or event log. Source account
`2` remains excluded because its institution conflicts with the COA label and
its number is a placeholder. This prerequisite runs only for the local
`sandbox` tenant and does not migrate bank-book movements or balances.

Version 1 is sequential, full-block, and fail-closed. Local definitions may
support fresh/clean, resumed migration, checkpointed `full-resync`, or the
guarded `carry-forward` rebuild of a verified local seed. A
production definition may support only `full-resync`. Every service selected
by either local or production full re-sync must explicitly declare a reviewed
full re-sync contract.
By default, services whose registry status is not `available`, or whose dependencies
were not selected, prevent a workflow plan from being created. A reviewed local
acceptance workflow may use `unavailable_services: allow-executable` to exercise its
actual dependency graph while a selected service remains registry-blocked. The plan
surfaces that condition as a warning, and a non-executable service is never allowed.

## State cycles

A workflow never uses the legacy shared `state.sqlite3` directly. Before planning,
create a named cycle tied to the exact disposable-tenant baseline:

```bash
./arissto-sync workflow cycle create \
  --cycle sandbox-2026-09-02-a \
  --baseline-ref sandbox-clean-baseline-2026-09-02 \
  --target local
```

For a disposable local tenant with a captured baseline, cycle creation can
optionally restore the baseline first:

```bash
./arissto-sync workflow cycle create \
  --cycle sandbox-2026-09-02-b \
  --baseline-ref sandbox-restored-baseline-2026-09-02 \
  --target local \
  --reset-tenant sandbox \
  --reset-confirm sandbox:fineract_sandbox
```

The reset refuses the default tenant, remote targets, or any queued/running
workflow. It stops Fineract, restores the whole tenant snapshot, restarts the
service, verifies readiness, and creates the cycle only after success.

The base `ARISSTO_SYNC_STATE` setting determines the parent directory. Cycle
state is stored at `.arissto-sync/cycles/<cycle-id>/state.sqlite3`, while
`.arissto-sync/cycles.sqlite3` catalogs every cycle, its baseline reference,
target fingerprint, status, timestamps, and state path.

Use the same cycle ID to continue the same target lifetime. After restoring or
recreating the Fineract test tenant, create a new cycle. Never copy mappings or
active statuses forward: the old cycle remains available for failure comparison.
Closing a cycle prevents new workflow plans or runs without deleting its SQLite
file.

A new downstream selection in the same target lifetime must name its completed,
failed, or interrupted parent with
`workflow plan --resume-from-workflow-run WORKFLOW_RUN_ID`. The
resulting resumed plan freezes parent child-run identities. At execution time it
reruns reconciliation for those services and skips their plan/apply phases only
when reconciliation still passes; all newly selected services continue normally.

Inspect local state and runner-log growth without loading source or target
credentials:

```bash
./arissto-sync health
```

The health report measures total, SQLite, and workflow-log bytes; highlights
large logs and inactive cycles left open; and reports repeated local TLS warning
output. It is read-only and never deletes rows or files. Local retention keeps
the newest cycle complete and protects its immediate input cycle when needed
for carry-forward rollback. It removes other older cycle databases and retains
at most the two newest terminal workflow logs across those cycles. Completed
logs are compressed; failed or interrupted logs remain appendable for resume.
Starting a local detached workflow applies this log-only policy before launch.
The clean tenant baseline, recovery captures, and PostgreSQL staging or rollback
databases are outside this policy.

Apply that policy only after reviewing its exact actions:

```bash
./arissto-sync retention plan --scope local
./arissto-sync retention apply --scope local --confirm APPLY-RETENTION
```

The creation of a new cycle applies local retention automatically after the new
baseline cycle is established. Retention leaves plan, run, item, mapping, and
failure rows in retained cycles intact. Active workflow logs are kept while a
run is queued or running; replacement is refused during that period.

The durable `.arissto-sync/change-tracker.sqlite3` database is outside this
cycle-retention boundary. Commit/change records, impacted loan IDs, and decisions
remain available across fresh/clean runs; only operational cycle state is removed.

## Definitions

- `prod-party-resync`: production-only, checkpointed source-hash delta sync for
  Clients, Employees, current client-staff assignments, PEP, and accepted family
  references. It does not reset the target, perform deletes, or include financial
  services. Each service requires an accepted production reconciliation
  checkpoint before planning.
- `prod-full-resync`: production-only, checkpointed delta sync for all 16
  registry-available services, including `native-share-yield`, in the same
  dependency order as
  `local-full-resync`. It preserves the production target, freezes the accepted
  accounting cutoff shared by every checkpoint, skips unchanged source hashes,
  and requires exact fingerprint confirmation plus a versioned release. Its
  existence does not enable the production timer; deployment promotion remains
  a separate reviewed operation.

- `local-full-sync`: 18 default registry services plus opt-in savings passbooks in one dependency-complete local
  fresh/clean workflow, including historical delinquency transitions after loans
  and testing-stage cheque history after accounting and product transactions.
  Accounting journal entries run immediately before native share yield.
  Dashboard runs default to the complete ledger through the inclusive
  source-through date; the engine derives the first Fineract-owned date as the
  following day. Operators may supply a source period to narrow a test. This is
  the dashboard default for a fresh run.
- `local-full-resync`: 16 default services plus opt-in testing-stage savings passbooks
  in one checkpointed local delta workflow. It requires the current open cycle and one accepted
  reconciliation checkpoint per selected service, preserves the sandbox target,
  skips unchanged source hashes, and does not infer deletions.
- `carry-forward-rebuild`: 18 default services plus opt-in savings passbooks in a new sandbox cycle, including
  historical delinquency transitions after reconciled loans and testing-stage
  cheque history after accounting and product transactions;
  the historical risk service retains its separate CLI and is not part of
  checkpointed full re-sync
  created from a verified staged seed. It uses the newly selected Arissto
  through date and preserves only proven closed loan lifecycles and their
  mapped client/product dependencies. Its guarded replacement and end-to-end
  reconciliation remain under local acceptance testing. Its accounting step
  includes every structurally valid pre-cutoff journal regardless of Arissto
  status; the source status is retained as provenance. The proposed extension
  for proven unchanged DTE and journal history is specified in
  [carry-forward retained history](../migration-services/carry-forward-retained-history.md);
  the current seed still rebuilds both domains.
- `local-party-profile`: clients, employees, current client-level promoter,
  account-executive and collections-manager assignments, PEP, and family
  references.
- `local-membership-financial`: clients, membership records, savings/deposits,
  and native shares.
- `local-credit-collections`: clients, employees, client-level staff assignments,
  savings, loans (including the separate loan-level staff assignment), and Mobile
  Collections plus fiscal DTE history. All selected services are registry-available;
  runtime inspection and reconciliation gates still apply.

## Failure identity and privacy

Workflow diagnostics store the service ID, execution phase, item status, error
code, and the existing opaque Arissto `source_key`. A deterministic failure
fingerprint makes the same failure comparable across runs. Names, documents,
addresses, source rows, destination payloads, and credentials must not be copied
into orchestration state.

When an upstream failure prevents a dependent service from starting, the runner
creates a service-level `blocked` failure and links it to the upstream failure.
The schema supports more detailed links later, but version 1 does not guess that
two differently shaped source keys identify the same business entity.

## Durable state

Each cycle SQLite database contains state identity plus five orchestration tables
in addition to the block-level plan/run state:

- `workflow_plans`: immutable definition, ordering, preflight, and target identity;
- `workflow_runs`: parent lifecycle, PID, heartbeat, current phase, and summary;
- `workflow_steps`: one row per service attempt with child plan and run IDs;
- `workflow_failures`: comparable service/phase/source-key failure facts; and
- `workflow_failure_links`: `blocked-by` and exact `same-source-key` relationships.

`workflow history` groups the deterministic fingerprints across runs and, when
no cycle is supplied, across preserved cycle databases. This makes it
possible to distinguish newly introduced, recurring, and no-longer-observed
failures without retaining source payloads.

## Testing-stage savings passbooks

The local full fresh/clean, membership, carry-forward and full re-sync templates
include `savings-passbooks` after `savings-deposits`. It remains `testing` and is
explicitly enabled as executable by the user for controlled local testing before
canary acceptance. `opt_in_services` exposes it without selecting it in a default
full-block run. The dashboard entry is selectable; explicit CLI selection carries
the local `allow-executable` testing warning. Selecting it adds clients and savings,
without adding loans. Live readiness and reviewed-plan approval still apply.
Full re-sync requires its accepted initial checkpoint and supports only new
booklet identities or unchanged import facts; conflicting changes quarantine.
Production templates exclude it. See the [service contract](../migration-services/savings-passbooks/contract.md).
