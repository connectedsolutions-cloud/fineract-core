# Arissto → Fineract sync

One-way migration and synchronization tooling. Local fresh/clean, resumed, and
checkpointed full re-sync workflows can run in a detached process. Reviewed
production full re-sync workflows run as synchronous one-shot jobs suitable for
an external scheduler.
The tool is not a Fineract runtime component and never writes to Arissto.

For the verified client mapping, operator workflow, expected output, and current
limitations, see the
[`clients` service contract](migration-services/clients/contract.md).

## Migration service registry

For the registry of available and planned migration services, run:

```bash
./arissto-sync services
./arissto-sync services --service clients
./arissto-sync services --service client-pep
./arissto-sync services --service employees
```

Service operating guides and the reusable service template live in
[`migration-services/`](migration-services/README.md).
The proposed dependency-driven daily workflow is defined separately in
[`migration-services/orchestration.md`](migration-services/orchestration.md);
machine-readable local workflow definitions live under [`workflows/`](workflows/).

### Documentation ownership

`migration-services/` is the canonical home for the service registry, service
contracts, readiness/lifecycle status, operating commands, quarantine policy,
reconciliation, and implementation status. Source-table meanings, relationship
evidence, business-domain narratives, hypotheses, and read-only catalog exports
remain in `credesal-db-space/docs/`. Link to that evidence instead of copying it
into service documents. Versioned Fineract schema changes remain authoritative
in their Liquibase files; service documents explain prerequisites and link to
the implementation.

## Safety model

- Arissto is opened read-only and only a single `SELECT`/`WITH` statement is accepted.
- Every command selects exactly one target: `local` or `prod`.
- Readiness and plan applicability are evaluated only against the explicitly selected target; local and production schema signatures are not compared.
- Production apply requires the target fingerprint printed by `preflight`.
- Plans store source keys and normalized hashes, not names, documents, addresses, or payloads.
- Runtime state is local SQLite under `.arissto-sync/` and is separated by target fingerprint.
- No deletes exist. Only explicitly mapped legacy statuses can request deactivation.
- API writes are the default. The ordinary `clients` block has no direct-SQL
  writes. The separately reviewed `client-current-office` step has a guarded
  `m_client.office_id`-only exception; see the
  [client contract](migration-services/clients/contract.md#current-borrower-office-from-the-latest-loan).
- The engine never creates or alters Fineract schema.

## Setup

```bash
cd tools/arissto-sync
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
cp .env.example .env
```

Use a SQL Server login with database-level read-only permissions. Set distinct local
and production profiles. `EXPECTED_HOST` is mandatory and must equal the API URL host.

The Arissto connection is implemented entirely inside this tool and does not import
the exploration repository or require its local HTTP service. Test the source by
itself before configuring either Fineract target:

```bash
./arissto-sync source-check
```

This command needs only the `ARISSTO_*` variables. It reports a non-secret source
fingerprint, SQL Server version, ODBC driver, and whether the login belongs to common
write-capable roles. Passwords containing `$` are preserved literally; quote them in
`.env` when they contain leading/trailing spaces.

### Local COB snapshots

For a short-lived, manually operated study of Arissto close-of-business timing,
capture append-only snapshots in the configured local SQLite state:

```bash
./arissto-sync cob snapshot
./arissto-sync cob snapshot --operation-date 2026-09-17
./arissto-sync cob timeline --operation-date 2026-09-17
./arissto-sync cob snapshots --operation-date 2026-09-17
```

`snapshot` uses only the read-only `ARISSTO_*` profile. Each invocation is
recorded even when the source cannot be reached. Successful snapshots preserve
the global gate, module gates, all configured process timestamps, mayorization,
and loan/share accrual timing. Later invocations backfill exact start and finish
events from `PROCESOS_BITACORA` and distinguish local observation gaps, confirmed
connection outages, and remote execution gaps. All persisted timestamps are UTC;
operator output also renders `America/El_Salvador` time.

This command is observational only. It does not start a workflow or write to
Arissto or Fineract. `ready_to_sync=true` means the recorded close passed the
monitor's composite process/module/global-gate/mayorization check; it does not
automatically authorize or launch a sync workflow.

## Workflow

```bash
./arissto-sync preflight --target local
./arissto-sync inspect --block clients --target local
./arissto-sync plan --block clients --target local
./arissto-sync apply --plan PLAN_ID --target local
./arissto-sync reconcile --run RUN_ID --target local
./arissto-sync status --block clients --target local
```

### Dependency-driven local workflows

Inspect a workflow definition without connecting to either database:

```bash
./arissto-sync workflow list
./arissto-sync workflow inspect --workflow local-party-profile
```

## Sync run modes

Use one explicit run mode when discussing or planning a workflow:

- **Fresh/clean run** restores the entire disposable tenant from the approved
  baseline, creates a new cycle, verifies the target is clean, and performs the
  initial migration from one frozen cutoff.
- **Full re-sync** keeps an already reconciled database and applies only source
  deltas after the last accepted checkpoints. It never cleans the target or
  replays already mapped history. This mode must remain unavailable for any
  service that does not yet implement a reviewed incremental contract.
- **Resumed sync** continues an incomplete migration in the same cycle and
  target lifetime. It skips already completed and still-valid service groups
  and continues pending, failed, blocked, or newly selected downstream groups.
- **Carry-forward rebuild** is a guarded, repeatable local mode under acceptance testing. The operator
  selects a later `--source-through-date` for each run; the new Fineract start
  date is the next calendar day. Arissto close-of-business status is reported
  for context but does not block the mode. Its guarded replacement path
  completed a 16-service local sandbox run. The workflow now includes native
  historical risk transitions as a seventeenth step after loans; this expanded
  workflow has not yet had a controlled local acceptance run. The
  remaining release gates are tracked in
  [`carry-forward-implementation-sequence.md`](../../../docs/carry-forward-implementation-sequence.md).

The read-only loan classifier is available while the executable mode is under
construction:

```bash
./arissto-sync carry-forward classify --target local \
  --state-file .arissto-sync/cycles/OLD_CYCLE/state.sqlite3 \
  --source-through-date YYYY-MM-DD \
  --output .arissto-sync/carry-forward/classifications/YYYY-MM-DD.json
```

It reports provisional retention candidates and unresolved seed proofs. A
candidate has no effect on Fineract until the staged seed and workflow exist.
The dedicated `carry-forward-rebuild` workflow requires a new cycle whose
baseline reference is the verified staged-seed SHA-256 and whose retained
mappings have been imported. The immutable replacement plan must be reviewed
before invoking `arissto_sync.carry_forward_replace`; the old populated
database is preserved under a rollback name. See the implementation sequence
for the completed acceptance run and remaining release gates.

The definitive cross-project contract is
[`ARISSTO_SYNC_RUN_MODES.md`](../../../docs/ARISSTO_SYNC_RUN_MODES.md). Avoid the
ambiguous terms **new run**, **full sync**, and **rerun** without naming one of
these modes.

Local full re-sync is defined by `local-full-resync`. It preserves the current
sandbox target, reuses the open cycle's mappings, scans source hashes, and
applies only reviewed deltas across the 16 registry-available services plus
local testing-stage [savings passbooks](migration-services/savings-passbooks/README.md).
Passbooks support new identities and unchanged recovery; changed imported facts
quarantine without overwriting native lifecycle/print state.
Every selected service requires an accepted reconciliation checkpoint in that
cycle. Source absence never authorizes deletion, and unsupported target drift
fails closed.

Production has two explicitly guarded full re-sync definitions. The narrower
`prod-party-resync` remains available for Clients, Employees, current
client-staff assignments, PEP, and accepted family references.
`prod-full-resync` exposes the separately promoted 16-service production delta
graph. Both require a versioned release, the exact
production fingerprint, and one accepted production reconciliation checkpoint
per selected service. The production deployment stays on the smaller workflow
until the full graph passes the production-like acceptance gates in
[`deploy/README.md`](deploy/README.md).

Bootstrap a local checkpoint from a successful child run in the current open
cycle, then plan and start the delta workflow without resetting Fineract:

```bash
./arissto-sync workflow checkpoint bootstrap \
  --workflow local-full-resync \
  --service clients \
  --run ACCEPTED_CHILD_RUN_ID \
  --cycle CURRENT_CYCLE \
  --target local

./arissto-sync workflow plan \
  --workflow local-full-resync \
  --cycle CURRENT_CYCLE \
  --target local \
  --run-mode full-resync

./arissto-sync workflow start \
  --workflow-plan WORKFLOW_PLAN_ID \
  --cycle CURRENT_CYCLE \
  --target local
```

Repeat checkpoint bootstrap for every selected service. A service without a
successful initial reconciliation is not eligible for full re-sync; complete
its initial migration in the same target lifetime first.

The commands below describe the fresh/clean workflow.
Create an immutable local workflow plan after target preflight, then start it in
a detached process:

```bash
./arissto-sync workflow cycle create \
  --cycle sandbox-2026-09-02-a \
  --baseline-ref sandbox-clean-baseline-2026-09-02 \
  --target local

./arissto-sync workflow plan \
  --workflow local-party-profile \
  --cycle sandbox-2026-09-02-a \
  --target local

./arissto-sync workflow start \
  --workflow-plan WORKFLOW_PLAN_ID \
  --cycle sandbox-2026-09-02-a \
  --target local
```

To run only selected services, repeat `--include-service`. The planner adds and
freezes every registry prerequisite. For example, this selection runs Clients,
Employees, and Loans, but not Savings Deposits or Mobile Collections:

```bash
./arissto-sync workflow plan \
  --workflow local-credit-collections \
  --include-service loans \
  --cycle sandbox-2026-09-02-a \
  --target local
```

To continue the same target lifetime without replaying already reconciled
prerequisites, create a resumed plan from a completed, failed, or interrupted
workflow run. The runner
reconciles those parent services again and skips their plan/apply phases only
when that validation remains successful:

```bash
./arissto-sync workflow plan \
  --workflow local-full-sync \
  --include-service accounting-journal-entries \
  --resume-from-workflow-run WORKFLOW_RUN_ID \
  --cycle CYCLE_ID \
  --target local
```

The workflow plan freezes an inclusive Arissto source-through date equal to its
creation date in `America/El_Salvador` and derives the first Fineract-owned
accounting date as the following day. Add
`--source-through-date YYYY-MM-DD` when an explicit source boundary is required;
child plans, apply, retry, and reconciliation retain both values.

`start` returns a workflow run ID immediately. The process continues after the
terminal command returns. Progress, child plan/run IDs, item failures, dependency
failure links, and crash state remain queryable:

```bash
./arissto-sync workflow status --workflow-run WORKFLOW_RUN_ID --cycle sandbox-2026-09-02-a --target local
./arissto-sync workflow history --workflow local-party-profile --target local
./arissto-sync workflow resume --workflow-run WORKFLOW_RUN_ID --cycle sandbox-2026-09-02-a --target local
./arissto-sync workflow stop --workflow-run WORKFLOW_RUN_ID --cycle sandbox-2026-09-02-a --target local
```

After a local Fineract backend fix, add `--reload-local-fineract` to `workflow
resume`. The guarded option accepts only the local target and the restart
command frozen in the original plan. It restarts the owned local process,
pauses and verifies the sandbox scheduler, then queues the same workflow run
without resetting the tenant or creating a new cycle.

Pass `--cycle sandbox-2026-09-02-a` to `status`, `resume`, and `stop`. Omitting
`--cycle` from `history` compares the workflow across every preserved cycle;
supplying it limits the report to one cycle.

For a visual view of preserved workflow runs and their failure records, start
the local dashboard:

```bash
.venv/bin/python sync-dashboard/server.py
```

Open <http://127.0.0.1:8787>. The dashboard reads the same per-cycle SQLite
state, defaults to the latest service attempts, and can also show the full retry
history. Reporting is read-only. Its guarded **Fresh/clean run** flow creates a
fresh cycle after the operator confirms local Fineract was reset or restored. An
optional guarded step can stop local Fineract, restore a captured disposable
tenant baseline, restart it, and verify readiness first. The flow then lets the
operator check desired services, visibly adds and locks their prerequisites,
and prepares an immutable plan. Approving the reviewed plan immediately starts
the existing orchestrator against local Fineract. The cycle record itself only
tracks state; the optional pre-step is what performs the reset. The dashboard
never offers a production target and Arissto remains read-only.

Every tenant reset or recreation must be followed by a new `workflow cycle
create`. Each cycle gets a separate SQLite file under `.arissto-sync/cycles/`,
so mappings and run statuses from an older target lifetime cannot be reused.
Close a finished cycle without deleting its evidence:

```bash
./arissto-sync workflow cycle close --cycle sandbox-2026-09-02-a
```

Inspect disk consumption and retention risks without loading source or target
credentials:

```bash
./arissto-sync health
```

The command is read-only. It reports SQLite and runner-log bytes, unusually
large logs, repeated local TLS warnings, and inactive cycles that may have been
left open. It exits with status `2` when it finds a warning so it can serve as a
local or CI health gate. Use `--max-total-mb`, `--max-run-log-mb`, and
`--stale-open-days` to adjust its local thresholds.

Preview and then explicitly apply the retention policy without loading database
credentials:

```bash
./arissto-sync retention plan --scope all
./arissto-sync retention apply --scope all --confirm APPLY-RETENTION
```

For local workflows, the newest cycle stays complete. A carry-forward cycle also
protects its immediate input cycle for rollback. Creating a new cycle
automatically runs local retention after the replacement baseline is established:
other older cycle databases and catalog entries are removed. Across retained
cycles, at most the two newest terminal workflow logs are kept. Completed logs
are compressed; failed or interrupted logs remain appendable for resume.
Starting a local detached workflow applies this log-only policy before launch;
active logs are preserved. Plans, runs, items, mappings, and failure records in
the retained cycles remain complete. The clean sandbox baseline under
`.tenant-baselines/`, carry-forward recovery captures, and live or rollback
PostgreSQL databases are outside this retention policy. Cycle replacement is
refused while any cataloged workflow is queued or running. Legacy local rows in
the shared pre-cycle state database are
also removed once no legacy run is marked active; production rows are isolated by
their recorded target fingerprint and remain untouched.

Project-wide work and loan-sync implementation history are stored separately in
`.arissto-sync/change-tracker.sqlite3`. It contains changes/commits, impacted loan
IDs, implementation decisions, work items, PRs, commits, verification
requirements/attempts, and general events, and is never a retention target.
All 16 application tables have an indexed row-level `domain` (`sync` for legacy
rows, `code_updates` by default for new project records). Read
[project tracking](../../../docs/PROJECT_CHANGE_TRACKING.md) for the schema,
CLI, backup/export, and checks spanning multiple days. Start with
`.venv/bin/python -m arissto_sync.project_tracker list pending_verifications`. Before cycle
replacement, legacy tracker rows found in surviving cycle or shared state
databases are copied there idempotently.

Production uses the shared state database. Retention preserves production plan,
run, checkpoint, reconciliation, and failure identities so runs remain comparable
per plan. It may compact successful historical plan payloads and superseded
successful item rows; mappings, links, failed/quarantined items, and workflow
summaries remain durable. Use `--scope prod` to preview or apply that policy.

Workflow orchestration accepts local fresh/clean, resumed, and checkpointed
full re-sync plans plus reviewed production full re-sync plans. Individual
block commands retain their existing explicit local/production behavior. A per-target file lock
prevents overlapping workflow writers, and a missing runner process converts a
queued/running workflow into `interrupted` when status is inspected. Resume keeps
completed steps and creates a new attempt only for failed, blocked, or interrupted
steps.

To run the reviewed clients plan and then automatically scope PEP to the
successfully reconciled parent clients:

```bash
./arissto-sync apply --plan PLAN_ID --target local --with-pep
```

This synchronous chain stops before PEP if client apply or reconciliation does
not complete successfully.

For controlled test batches, scope the plan to explicit source identities. Repeat
`--source-key` to include more than one client:

```bash
./arissto-sync plan --block clients --target local \
  --source-key AFFILIATION_NUMBER \
  --source-key AFFILIATION_NUMBER
```

The resulting plan contains only those identities; `apply` cannot expand its scope.

For production, inspect first and then type the fingerprint explicitly:

```bash
./arissto-sync apply --plan PLAN_ID --target prod --confirm-production FINGERPRINT
```

Failed entities do not stop the run:

```bash
./arissto-sync retry --run RUN_ID --failed-only --target local
```

### Performance behavior

The client workflow reuses one HTTP session for Fineract requests and one
read-only Arissto connection for the full apply loop. Planning resolves target
client identities, statuses, and tags with a bulk PostgreSQL query.
Reconciliation bulk-loads the source rows and required target fields, then
compares them in memory instead of issuing requests and SQL queries per client.

For a newly created client, identifiers, addresses, and datatable rows are
created directly because they cannot already exist. If an interrupted create is
recovered, the engine deliberately returns to lookup-and-upsert behavior so a
retry remains idempotent.

Client writes are still sequential. This preserves deterministic failure
isolation and avoids overwhelming Fineract or the production database. Add
bounded write concurrency only after measuring API and database capacity in a
controlled environment.

An existing Fineract client can be linked only through an explicit operator action:

```bash
./arissto-sync link --block clients --source-key AFFILIATION_NUMBER \
  --target-id FINERACT_CLIENT_ID --target local
```

## Client block status

`config/clients.json` establishes `dbo.AFI_SOCIO` as the identity spine and
defines the reviewed natural-person identity and KYC/profile mapping. It writes
standard Fineract client fields, identifiers, and sparse rows in seven non-PEP
Credesal client datatables. Home/work addresses stay as plain text in those
datatables. It does not migrate loans,
deposits, balances, schedules, or other product data.

Direct PEP screening is a separate registered `client-pep` service. It depends
on `clients`, owns only `credesal_client_pep`, and can run independently after
the parent clients exist or through the guarded `--with-pep` chain.

The `employees` block implements the reviewed `PERSONAS_EMPRESA` to Fineract
staff-profile contract. It writes core contact data and the complete legacy HR
profile to `credesal_staff_profile`, while excluding application-user creation,
credentials, permissions, and client/loan assignments. It is registered as
`available` after its controlled local API create/update/reconcile acceptance.
See
[`migration-services/employees/README.md`](migration-services/employees/README.md).

The canonical client key is the exact `AFI_SOCIO.NUMERO_AFILIACION`, stored
without a prefix in Fineract `externalId` and local current mappings. The
company/branch/socio composite remains the Arissto relational join: services
that originate from child tables must join to `AFI_SOCIO` first and then use
the matched affiliation number to resolve the Fineract client.

Before expanded client writes are enabled:

1. Apply tenant migration `0274_add_arissto_client_identifier_types.xml`.
2. Apply tenant migration `0275_allow_duplicate_client_identifier_keys.xml`.
3. Run `inspect` and require an empty global `blockers` list.
4. Add a valid Fineract closure reason under `deactivation.closure_reason_id` before
   applying legacy deactivations.
5. Review plan-level quarantines before every apply.

`inspect` reports fields as core, datatable, missing, derived, or excluded. Plans may
still be generated for review, but are marked non-applicable until readiness gaps are
resolved; missing required source columns block extraction entirely. Supplying
`FINERACT_*_PG_URL` enables physical PostgreSQL
column checks; without it, database existence is reported as unknown rather than
assumed.

Catalog-backed fields are resolved through the target database crosswalk created
by migration `0272`; generated target IDs are never copied between environments.
Plans quarantine unresolved nonzero catalog keys and duplicate passport, NIT,
or residency identifiers without storing their values. Economic-activity key
`0` is treated as null. Duplicate phone/DUI values are allowed, and malformed
emails are omitted rather than quarantining the client.

## Adding a block

Implement a contract, extraction, readiness inspection, planner, and writer. Every field
must be classified as `migrate`, `derived`, or `excluded`, and migrated fields must be
`legacy-owned` or `new-system-owned`. Direct SQL requires a named allowlist entry and
tests covering transaction rollback and post-write verification. Follow the
[`batch-first sync design`](migration-services/README.md#batch-first-sync-design):
bulk-load or chunk source and target reads, reuse connections/sessions, and test
that multi-entity workflows do not regress into unnecessary N+1 database or API
calls.
