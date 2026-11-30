# Arissto Sync Runs dashboard

A lightweight local interface for the workflow state preserved under
`.arissto-sync/cycles/`. Its reporting queries open SQLite files with `mode=ro`
and enable SQLite `query_only`.

From `tools/arissto-sync/`:

```bash
.venv/bin/python sync-dashboard/server.py
```

Then open <http://127.0.0.1:8787>. Use `--port` or `--state-dir` to override the
defaults.

The dashboard shows preserved cycles and workflow runs, the latest attempt for
each service, run-level metrics, and a paginated/filterable failure ledger. The
"All attempts" filter reveals the complete retry history.

Each service card keeps its frozen planned total and shows succeeded and failed
item counts for the latest service execution on every dashboard refresh. Counts
come directly from committed item results, including while apply is running.
Recovered items count as succeeded; unchanged items appear separately. Blocked,
quarantined, and planning/reconciliation failures remain in the failure ledger
and are not counted as failed writes. Retry counts describe the latest execution,
not a sum of earlier executions.

The failure ledger distinguishes retryable system failures from structural
data, validation, configuration, and target-state failures. Unknown signatures
that recur unchanged are marked persistent rather than automatically declared
structural. Service attempt numbers are workflow executions created by resume or
automatic recovery; they do not imply that every entity was blindly retried.

## Planning a fresh/clean run or full re-sync

The dashboard supports **Fresh/clean run** and local **Full re-sync** modes. A fresh run creates a
fresh cycle after the whole disposable tenant has been restored from its
captured baseline. The operator names the
restored baseline and either confirms that local Fineract was already restored,
or enables **Reset local Fineract first**. The optional reset requires a
disposable tenant plus the exact `TENANT:DATABASE` confirmation. It stops
Fineract, invokes the whole-tenant baseline restore, starts Fineract for
Liquibase, restores protected user, employee, saved-report, and reviewed financial
activity mapping settings, and then restarts Fineract and verifies readiness before
creating the cycle. Without that option, cycle creation
only records tracking state and does not reset Fineract.

Full re-sync selects an existing open cycle and never restores or resets the
tenant. Every selected service must have an accepted checkpoint in that cycle;
the saved plan freezes those checkpoints and applies only new or changed source
hashes. Missing checkpoints, undeclared contracts, and unsupported drift fail
closed. Resumed sync remains a CLI recovery operation for an incomplete run.
The mode contracts are documented in
[`ARISSTO_SYNC_RUN_MODES.md`](../../../../docs/ARISSTO_SYNC_RUN_MODES.md).
Next, select the desired services and prepare the immutable plan. Approving the
reviewed plan immediately launches the sync. Required dependencies are selected
and locked automatically. For example, selecting `loans` produces
`clients → employees → loans` without adding savings or mobile collections.
The dashboard hard-codes `--target local`, refuses to create a fresh cycle while
any local workflow is queued/running, and never offers production.
Planning can read Arissto and local Fineract during preflight; launching starts
the existing detached orchestrator and can write synchronized records to local
Fineract. Cross-origin requests are rejected and every POST requires the
per-process launch token.

## Active-loan metric reporting

Loan-run detail prioritizes the eight active-loan handover metrics. Expected
schedule/calendar differences remain in collapsed reference details and do not
increase metric mismatch counts. Other integrity failures retain their original
reconciliation behavior. New reconciliations record identified insurance owed at
the source-through date separately from future scheduled insurance. An older run
without that evidence displays an unknown split, never an inferred zero.

The dashboard reads the stored reconciliation only; it does not refresh live
loan balances. After handover, the native Balance Cartera and Detalle de Saldos
reports use Fineract operational data. See the project-global
[active reporting contract](../../../../docs/ACTIVE_LOAN_REPORTING.md).

The plan service selector includes testing-stage `savings-passbooks` in local
fresh/clean and full re-sync templates. Selecting it locks its savings/client
prerequisites. Full re-sync still requires accepted checkpoints; the template's
presence does not bypass initial local acceptance. The user explicitly enabled
its executable flag to allow local testing; the checkbox is selectable while
registry status remains `testing`. The opt-in entry does not alter ordinary
fresh/clean or full re-sync defaults. See the
[passbook service](../migration-services/savings-passbooks/README.md).
