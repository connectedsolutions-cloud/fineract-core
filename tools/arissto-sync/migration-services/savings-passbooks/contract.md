# Savings passbook sync contract

Policy: `savings-passbooks-append-only-v1`. Local sandbox acceptance pending.

## Identities and exact mapping

Read only `dbo.AHO_LIBRETA` with its declared account join: company,
**ID_SUCURSAL_CUENTA**, account ID; the booklet's own branch is part of the
booklet primary key and must not replace that account-branch column. Require
the joined savings line type `001`. Resolve the target through the existing
`credesal_savings_migration_account` Arissto map in APPLIED/RECONCILED state,
not by parsing account numbers or client IDs. The prerequisite savings service
owns client resolution through `AHO_PROPIETARIOS → AFI_SOCIO`; this service
creates no new customer identity.

| Source | Target / rule |
|---|---|
| `(ID_EMPRESA, ID_SUCURSAL, ID_LIBRETA)` | `source_external_id = AHO_LIBRETA|company|book_branch|book_id` |
| account composite FK | already mapped `savings_account_id`, individual savings deposit, approved `4V1` product |
| `NUMERO_LIBRETA` | exact trimmed string, including leading zeroes; current native contract requires three digits |
| `FECHA_ASIGNACION` | nullable `assigned_date`, never substituted with import time |
| `VIGENTE='1'` | initial ACTIVE 100, requiring active account and no other active booklet |
| `VIGENTE='0'` | initial INACTIVE 200; no invented cancellation date or reason |
| `VIGENTE IS NULL` or blank | initial MIGRATED_UNKNOWN 0; preserve NULL versus blank in `source_status_raw` |
| `TIPO_LIBRETA` | `source_type_raw`, uninterpreted |
| `LINEA_IMPRESION` | exact numeric `source_print_line`, including 29; never clamp, modulo or initialize a native cursor |
| `ID_CIERRE_DIARIO` | nullable `source_daily_close_id`, not chronology inferred from an empty value |

`DESCRIPCION` has no populated values in the reviewed source evidence and no
native destination field; it is outside this version. AFI_LIBRETA and
OFL_ACTUALIZA_LIBRETA are not alternative populated sources. Movement IMPRESO /
IMPRIMIR do not prove booklet ownership or physical printed lines.

No native transaction, GL posting, synthetic printed line, profile pin, cursor,
replacement relationship, source issuer, source office or terminal timestamp is
created. One immutable IMPORT event records the authenticated importer and
imported initial status. Its effective date is the source assignment date when
known; if absent, only the event uses Fineract's business date. The booklet's
assignment stays NULL. Event timestamp distinguishes actual import time.

## API writer and recovery

Use `POST savingsaccounts/{id}/passbooks?command=import`, through the existing
command pipeline with `IMPORT_SAVINGSPASSBOOK`, existing source uniqueness and
number uniqueness constraints. `READ_SAVINGSPASSBOOK` is needed for readiness.
Import asserts office visibility and explicit approved Vista/product eligibility.
A deterministic composite-source idempotency key, exact immutable facts and the
unique source identity recover a response-lost commit without issuing another
book or event. A conflicting number, active booklet, source identity or imported
fact fails closed. Global native three-digit numbers are operator supplied in
the current implementation; import does not consume an allocator. Native
issuance checks the same passbook-number unique index, so imported gaps do not
permit duplicate numbers. Do not claim that a new sequence allocator was added.

## Fresh/clean and incremental ownership

Fresh/clean plans include assignment dates through frozen `S` (inclusive) and
undated records. The plan carries both S and accounting start T via normal
state. Full re-sync preserves S/T but reads the currently observed operational
metadata, including newly assigned booklets after S. It never posts accounting.
This is a current-state source read, not a temporal snapshot; subsequent source
commits are outside that read. Apply and reconciliation re-read and compare the
planned hashes. Plan scope freezes the chosen date policy.

New source identities can append instruments. Exact existing source facts are
unchanged; later native printing, cursor correction, status changes, replacement
and account closure remain Fineract-owned. Reconciliation checks all immutable
source fields, original IMPORT status/event and target account, not today's
native cursor/status. Changed source facts on an already imported identity
(including status, number, account or raw cursor) are **unsupported conflicting
deltas** and quarantine, requiring a separately reviewed resolution. No source
absence authorizes deletion or deactivation. A full re-sync therefore supports
append-only metadata deltas, not arbitrary source mutation or history replay.
Accepted checkpoints are required by the existing workflow control plane.

Plans contain opaque source keys, hashes, target IDs and safe reason codes;
no customer payloads or passbook-number fields. Apply rechecks source hash,
source/target fingerprint, contract, schema and account mapping, including
unchanged actions. Errors are redacted. Retry selects failed keys only;
reconciliation examines every action and its latest durable result across the
plan's retry chain, preventing an empty retry from concealing unfinished work.
Quarantines remain blocking; none are silently accepted.

## Access pattern

Source extraction uses one ordered read-only SELECT and one source connection
per phase. Two bulk target reads load account mappings and booklet/import-event
facts, independent of booklet count. Readiness additionally checks required
schema and effective permissions and probes one account template for the API
policy marker. One HTTP session is reused for sequential import writes; only new
booklets require per-book requests. Initial creates and response-lost recovery
use the same deterministic identity. No unmeasured write concurrency is added.
Synthetic tests bound bulk query counts and cover partial failure/recovery.

## Controlled sandbox acceptance gates

1. Build/start the backend through the normal guarded lifecycle so migration
   0443 and the import handler are present. Inspect readiness and ensure new
   Vista products are explicitly passbook-enabled.
2. Review a canary plan in the disposable local sandbox with both S and T.
   Compare source counts at that observation time; the research snapshot had
   27 books (six active, one inactive, 20 unknown), not a permanent count rule.
3. Apply/reconcile a canary and full selection. Confirm the exact composite
   account branch, leading zeroes, nullable raw fields, import event and raw 29.
   Confirm accounts without books remain without them and DPFs get no books.
4. Compare account balances, transactions and GL rows before/after: zero changes.
   Confirm native cursor/profile/printed-line history remain uninitialized.
5. An unchanged second plan/apply must write zero booklets/events. Exercise
   response-lost retry and source/target conflicts, including duplicate active
   assignments and number collisions.
6. Inspect Mifos list/detail and exact three-digit lookup: imported number and
   status are separate from account number; UNKNOWN/INACTIVE cannot print.
   Existing raw flags and print line remain provenance. No import form is added
   to Mifos; backend permission owns migration. Existing tab is ordered by ID,
   offers exact lookup (partial lookup, sorting/export are outside this flow),
   and issuance keeps its existing form. Verify English/Spanish labels and
   display of MIGRATED_UNKNOWN in acceptance; existing statuses currently render
   enum text. Existing passbook rendering tests remain applicable.
7. Accept initial reconciliation checkpoints, then verify local full re-sync:
   unchanged imports preserve native printed/corrected/replaced state; new
   reviewed identities append; changed imports quarantine; missing source rows
   do not delete. Production remains disabled pending promotion.

The backend has no generic source-status update API in this contract. No live
source connection, tenant reset, apply or workflow launch is part of the offline
implementation validation.
