"""Append-only physical passbook import. Financial and native print state are never replayed."""
from __future__ import annotations

import hashlib
import json
import re
from collections import Counter
from dataclasses import dataclass
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path
from typing import Any

from .arissto import select_rows, source_connection, source_fingerprint
from .config import Settings
from .connections import FineractApi, postgres_connection, postgres_schema
from .state import State

BLOCK = "savings-passbooks"
POLICY = "savings-passbooks-append-only-v1"
BOOK_FIELDS = ("source_external_id", "savings_account_id", "passbook_number", "assigned_date",
               "source_status_raw", "source_type_raw", "source_print_line", "source_daily_close_id")
TARGET_COLUMNS = {
    "credesal_savings_passbook": {"id", *BOOK_FIELDS, "status_enum", "active_savings_account_id",
                                  "next_page_number", "next_line_in_page", "version"},
    "credesal_savings_passbook_event": {"id", "passbook_id", "event_type_enum", "new_status_enum", "idempotency_key"},
    "credesal_savings_migration_account": {"source_key", "source_system", "savings_account_id", "migration_status"},
    "m_savings_product": {"id", "passbook_enabled", "numbering_code"},
}
SOURCE_SQL = """
SELECT RTRIM(b.ID_EMPRESA) AS company_id, RTRIM(b.ID_SUCURSAL) AS branch_id,
       RTRIM(b.ID_LIBRETA) AS passbook_id, RTRIM(b.ID_SUCURSAL_CUENTA) AS account_branch_id,
       RTRIM(b.ID_CUENTA_AHORRO) AS account_id, RTRIM(b.NUMERO_LIBRETA) AS number,
       b.FECHA_ASIGNACION AS assigned_date, RTRIM(b.VIGENTE) AS status_raw,
       RTRIM(b.TIPO_LIBRETA) AS type_raw, b.LINEA_IMPRESION AS print_line,
       RTRIM(b.ID_CIERRE_DIARIO) AS daily_close_id, RTRIM(l.ID_TIPO_CUENTA_AHORRO) AS account_type
FROM dbo.AHO_LIBRETA b
LEFT JOIN dbo.AHO_CUENTA_AHORRO a ON a.ID_EMPRESA=b.ID_EMPRESA
 AND a.ID_SUCURSAL=b.ID_SUCURSAL_CUENTA AND a.ID_CUENTA_AHORRO=b.ID_CUENTA_AHORRO
LEFT JOIN dbo.AHO_LINEA_AHORRO l ON l.ID_EMPRESA=a.ID_EMPRESA AND l.ID_LINEA_AHORRO=a.ID_LINEA_AHORRO
ORDER BY b.ID_EMPRESA,b.ID_SUCURSAL,b.ID_LIBRETA
"""


def digest(value: Any) -> str:
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":"), default=str).encode()).hexdigest()


def text_value(value: Any) -> str | None:
    return None if value is None else str(value).strip()


def iso_date(value: Any) -> str | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        return value.date().isoformat()
    if isinstance(value, date):
        return value.isoformat()
    return date.fromisoformat(str(value)).isoformat()


@dataclass(frozen=True)
class SavingsPassbookContract:
    raw: dict[str, Any]
    contract_hash: str

    @classmethod
    def load(cls, path: Path) -> SavingsPassbookContract:
        raw = json.loads(path.read_text())
        if raw.get("policy") != POLICY:
            raise ValueError("Unsupported savings-passbook contract")
        return cls(raw, digest(raw))


def extract(settings: Settings) -> list[dict[str, Any]]:
    with source_connection(settings.source) as conn:
        return select_rows(conn, SOURCE_SQL)


def source_records(settings: Settings, through: str | None) -> dict[str, dict[str, Any]]:
    records = {}
    for row in extract(settings):
        identity = [text_value(row.get(name)) for name in ("company_id", "branch_id", "passbook_id")]
        if not all(identity):
            raise RuntimeError("missing_source_passbook_identity")
        key = "AHO_LIBRETA|" + "|".join(identity)
        if key in records:
            raise RuntimeError("duplicate_source_passbook_identity")
        assigned = iso_date(row.get("assigned_date"))
        if through and assigned and assigned > through:
            continue
        raw = text_value(row.get("status_raw"))
        line = row.get("print_line")
        value = {
            "sourceExternalId": key,
            "accountKey": "AHO_CUENTA_AHORRO|" + "|".join(text_value(row.get(name)) or "" for name in
                                                           ("company_id", "account_branch_id", "account_id")),
            "passbookNumber": text_value(row.get("number")), "assignedDate": assigned,
            "sourceStatusRaw": raw, "sourceTypeRaw": text_value(row.get("type_raw")),
            "sourcePrintLine": None if line is None else format(Decimal(str(line)), "f"),
            "sourceDailyCloseId": text_value(row.get("daily_close_id")),
            "accountType": text_value(row.get("account_type")),
        }
        value["issue"] = (
            "non_vista_or_missing_source_account" if value["accountType"] != "001" else
            "invalid_passbook_number" if not re.fullmatch(r"[0-9]{3}", value["passbookNumber"] or "") else
            "unknown_source_status" if raw not in (None, "", "0", "1") else None
        )
        if line is not None and (Decimal(str(line)) != Decimal(str(line)).to_integral_value()
                                 or abs(Decimal(str(line))) >= Decimal("1e18")):
            value["issue"] = "invalid_source_print_line"
        value["sourceHash"] = digest({k: v for k, v in value.items() if k != "issue"})
        records[key] = value
    numbers = Counter(v["passbookNumber"] for v in records.values())
    active = Counter(v["accountKey"] for v in records.values() if v["sourceStatusRaw"] == "1")
    for value in records.values():
        if numbers[value["passbookNumber"]] > 1:
            value["issue"] = "duplicate_source_passbook_number"
        if value["sourceStatusRaw"] == "1" and active[value["accountKey"]] > 1:
            value["issue"] = "multiple_active_source_passbooks"
    return records


def target_snapshot(settings: Settings) -> dict[str, Any]:
    """Two bulk reads, independent of the number of passbooks; no customer payloads."""
    if not settings.target.pg_url:
        raise RuntimeError("postgres_inspection_required")
    with postgres_connection(settings.target.pg_url) as conn:
        account_rows = conn.execute(
            "SELECT m.source_key,a.id,a.status_enum,a.deposit_type_enum,p.passbook_enabled,p.numbering_code "
            "FROM credesal_savings_migration_account m JOIN m_savings_account a ON a.id=m.savings_account_id "
            "JOIN m_savings_product p ON p.id=a.product_id "
            "WHERE m.source_system='arissto' AND m.migration_status IN ('APPLIED','RECONCILED')"
        ).fetchall()
        columns = ("id", *BOOK_FIELDS, "status_enum", "active_savings_account_id", "import_status", "import_count")
        book_rows = conn.execute(
            "SELECT b.id," + ",".join("b." + f for f in BOOK_FIELDS) + ",b.status_enum,b.active_savings_account_id,"
            "(SELECT min(e.new_status_enum) FROM credesal_savings_passbook_event e "
            "WHERE e.passbook_id=b.id AND e.event_type_enum=1),"
            "(SELECT count(*) FROM credesal_savings_passbook_event e WHERE e.passbook_id=b.id AND e.event_type_enum=1) "
            "FROM credesal_savings_passbook b"
        ).fetchall()
    accounts = {}
    for key, aid, status, deposit_type, enabled, code in account_rows:
        if key in accounts:
            raise RuntimeError("ambiguous_target_account_mapping")
        accounts[str(key)] = {"id": int(aid), "status": int(status), "deposit_type": int(deposit_type),
                              "enabled": bool(enabled), "numbering_code": code}
    return {"accounts": accounts, "books": [dict(zip(columns, row)) for row in book_rows]}


def expected(value: dict[str, Any], account_id: int) -> dict[str, Any]:
    return dict(zip(BOOK_FIELDS, (value["sourceExternalId"], account_id, value["passbookNumber"],
        value["assignedDate"], value["sourceStatusRaw"], value["sourceTypeRaw"],
        None if value["sourcePrintLine"] is None else format(Decimal(value["sourcePrintLine"]), ".0f"),
        value["sourceDailyCloseId"])))


def matches(book: dict[str, Any], value: dict[str, Any], account_id: int) -> bool:
    actual = {name: book.get(name) for name in BOOK_FIELDS}
    actual["assigned_date"] = iso_date(actual["assigned_date"])
    actual["source_print_line"] = (None if actual["source_print_line"] is None else
                                   format(Decimal(str(actual["source_print_line"])), ".0f"))
    status = 100 if value["sourceStatusRaw"] == "1" else 200 if value["sourceStatusRaw"] == "0" else 0
    # Later native printing/replacement is Fineract-owned; check original import status, not today's status/cursor.
    return actual == expected(value, account_id) and book.get("import_count") == 1 and book.get("import_status") == status


def disposition(value: dict[str, Any], snapshot: dict[str, Any]) -> tuple[str, int | None, str | None]:
    account = snapshot["accounts"].get(value["accountKey"])
    account_id = account["id"] if account else None
    if value["issue"]:
        return "quarantine", None, value["issue"]
    if account is None:
        return "quarantine", None, "missing_reconciled_savings_account"
    if account["deposit_type"] != 100 or account["numbering_code"] != "4V1":
        return "quarantine", None, "ineligible_target_account"
    existing = [b for b in snapshot["books"] if b["source_external_id"] == value["sourceExternalId"]]
    if existing:
        book = existing[0]
        if len(existing) == 1 and matches(book, value, account_id):
            return "unchanged", int(book["id"]), None
        return "quarantine", None, "immutable_import_conflict"
    if not account["enabled"]:
        return "quarantine", None, "passbook_product_disabled"
    if value["sourceStatusRaw"] == "1" and account["status"] != 300:
        return "quarantine", None, "active_passbook_on_inactive_account"
    if any(b["passbook_number"] == value["passbookNumber"] for b in snapshot["books"]):
        return "quarantine", None, "target_passbook_number_conflict"
    if value["sourceStatusRaw"] == "1" and any(b["active_savings_account_id"] == account_id for b in snapshot["books"]):
        return "quarantine", None, "target_active_passbook_conflict"
    return "import", None, None


def inspect_savings_passbooks(settings: Settings, contract: SavingsPassbookContract) -> dict[str, Any]:
    blockers = []
    schema = {}
    try:
        rows = source_records(settings, None)
        source_count = len(rows)
    except Exception:
        source_count = None
        blockers.append("source_extraction_failed")
    try:
        with postgres_connection(settings.target.pg_url) as conn:
            schema = postgres_schema(conn, list(TARGET_COLUMNS))
            for table, columns in TARGET_COLUMNS.items():
                if columns - set(schema.get(table, {})):
                    blockers.append("missing_schema:" + table)
            permissions = {r[0] for r in conn.execute(
                "SELECT p.code FROM m_appuser u JOIN m_appuser_role ur ON ur.appuser_id=u.id "
                "JOIN m_role_permission rp ON rp.role_id=ur.role_id JOIN m_permission p ON p.id=rp.permission_id "
                "WHERE u.username=%s", (settings.target.api_user,)).fetchall()}
            if "ALL_FUNCTIONS" not in permissions and not {"READ_SAVINGSPASSBOOK", "IMPORT_SAVINGSPASSBOOK"} <= permissions:
                blockers.append("missing_passbook_permissions")
        if not blockers:
            snapshot = target_snapshot(settings)
            candidate = next((a for a in snapshot["accounts"].values() if a["deposit_type"] == 100), None)
            if candidate:
                template = FineractApi(settings.target).request("GET", f"savingsaccounts/{candidate['id']}/passbooks/template")
                if template.get("importPolicy") != POLICY:
                    blockers.append("passbook_import_api_not_ready")
    except Exception:
        blockers.append("target_inspection_failed")
    return {"block": BLOCK, "ready": not blockers, "blockers": blockers, "source_count": source_count,
            "target_fingerprint": settings.target.fingerprint, "contract_hash": contract.contract_hash,
            "schema_signature": digest(schema), "depends_on": ["savings-deposits"]}


def build_savings_passbook_plan(settings: Settings, state: State, contract: SavingsPassbookContract,
                               source_keys: list[str] | None = None, *, source_boundary: bool = True) -> tuple[str, dict[str, Any]]:
    report = inspect_savings_passbooks(settings, contract)
    if not report["ready"]:
        raise RuntimeError("Savings-passbook prerequisites are not ready")
    through = state.accounting_cutoff.get("source_through_date") if source_boundary else None
    source = source_records(settings, through)
    observed_at = datetime.now(timezone.utc).isoformat()
    if source_keys and set(source_keys) - source.keys():
        raise ValueError("Unknown or out-of-bound savings-passbook source key")
    snapshot = target_snapshot(settings)
    actions = []
    for key, value in sorted(source.items()):
        if source_keys and key not in source_keys:
            continue
        action, target_id, reason = disposition(value, snapshot)
        account = snapshot["accounts"].get(value["accountKey"])
        actions.append({"source_key": key, "source_hash": value["sourceHash"], "action": action,
                        "target_id": str(target_id) if target_id else None,
                        "account_id": account["id"] if account else None, "reason": reason})
    document = {"version": 1, "block": BLOCK, "target_fingerprint": settings.target.fingerprint,
                "source_fingerprint": source_fingerprint(settings.source), "contract_hash": contract.contract_hash,
                "schema_signature": report["schema_signature"], "applicable": True,
                "scope": {"mode": "explicit-source-keys" if source_keys else "full-block", "source_through_date": through,
                          "source_observed_at": observed_at},
                "counts": dict(Counter(a["action"] for a in actions)), "actions": actions}
    plan_id = state.save_plan(settings.target.fingerprint, BLOCK, document["source_fingerprint"], contract.contract_hash, document)
    return plan_id, document


def apply_savings_passbook_plan(settings: Settings, state: State, contract: SavingsPassbookContract,
                               plan_id: str, production_confirmation: str | None = None,
                               only_keys: set[str] | None = None) -> tuple[str, dict[str, int]]:
    plan = state.plan(plan_id)
    if (plan["block"] != BLOCK or plan["target_fingerprint"] != settings.target.fingerprint
            or plan["source_fingerprint"] != source_fingerprint(settings.source)
            or plan["contract_hash"] != contract.contract_hash):
        raise RuntimeError("Wrong target/block or stale savings-passbook plan")
    if settings.target.name != "local" or settings.target.tenant != "sandbox":
        # This testing-stage service has not been promoted to production.
        raise RuntimeError("Testing-stage savings-passbooks requires the disposable local sandbox tenant")
    document = plan["document"]
    report = inspect_savings_passbooks(settings, contract)
    if not report["ready"] or document["schema_signature"] != report["schema_signature"]:
        raise RuntimeError("Savings-passbook readiness changed")
    through = document["scope"]["source_through_date"]
    source = source_records(settings, through)
    snapshot = target_snapshot(settings)
    api = FineractApi(settings.target)
    run_id = state.start_run(plan)
    counts = Counter()
    for action in document["actions"]:
        key = action["source_key"]
        if only_keys is not None and key not in only_keys:
            continue
        target_id = action["target_id"]
        try:
            value = source.get(key)
            if value is None or value["sourceHash"] != action["source_hash"]:
                raise RuntimeError("source_changed_after_plan")
            kind, recovered_id, reason = disposition(value, snapshot)
            account = snapshot["accounts"].get(value["accountKey"])
            if (account["id"] if account else None) != action["account_id"]:
                raise RuntimeError("target_account_mapping_changed")
            if action["action"] == "quarantine":
                state.record_item(run_id, key, "quarantine", action["source_hash"], "quarantined", target_id, action["reason"])
                counts["quarantined"] += 1
                continue
            if kind == "quarantine":
                raise RuntimeError("target_conflict_after_plan")
            if action["action"] == "unchanged" and kind != "unchanged":
                raise RuntimeError("target_changed_after_plan")
            if kind == "unchanged":
                target_id = str(recovered_id)
                status = "unchanged" if action["action"] == "unchanged" else "recovered"
            else:
                payload = {k: value[k] for k in ("sourceExternalId", "passbookNumber", "assignedDate", "sourceStatusRaw",
                                                "sourceTypeRaw", "sourcePrintLine", "sourceDailyCloseId")}
                payload.update(dateFormat="yyyy-MM-dd", locale="en", idempotencyKey="apb:" + digest(key)[:46])
                response = api.request("POST", f"savingsaccounts/{action['account_id']}/passbooks", payload,
                                       query={"command": "import"}, idempotency_key=payload["idempotencyKey"])
                target_id = str(response["resourceId"])
                status = "succeeded"
            state.save_mapping(settings.target.fingerprint, BLOCK, key, target_id, action["source_hash"])
            state.record_item(run_id, key, action["action"], action["source_hash"], status, target_id)
            counts[status] += 1
        except Exception as exc:
            state.record_item(run_id, key, action["action"], action["source_hash"], "failed", target_id,
                              type(exc).__name__ + ":passbook_import_failed")
            counts["failed"] += 1
    state.finish_run(run_id, "completed_with_errors" if counts["failed"] or counts["quarantined"] else "completed", dict(counts))
    return run_id, dict(counts)


def reconcile_savings_passbooks(settings: Settings, state: State, contract: SavingsPassbookContract,
                                run_id: str) -> dict[str, Any]:
    run = state.run(run_id)
    if run["block"] != BLOCK or run["target_fingerprint"] != settings.target.fingerprint:
        raise RuntimeError("Wrong savings-passbook run target or block")
    plan = state.plan(run["plan_id"])
    if plan["contract_hash"] != contract.contract_hash or plan["source_fingerprint"] != source_fingerprint(settings.source):
        raise RuntimeError("Stale savings-passbook run contract or source")
    source = source_records(settings, plan["document"]["scope"]["source_through_date"])
    snapshot = target_snapshot(settings)
    items = {i["source_key"]: i for i in state.latest_plan_run_items(run["plan_id"])}
    counts = Counter()
    for action in plan["document"]["actions"]:
        key = action["source_key"]
        item = items.get(key)
        value = source.get(key)
        if item is None or item["status"] not in {"succeeded", "recovered", "unchanged"}:
            counts["unresolved"] += 1
        elif value is None or value["sourceHash"] != action["source_hash"]:
            counts["source_changed"] += 1
        else:
            kind, target_id, _ = disposition(value, snapshot)
            if kind == "unchanged" and str(target_id) == item["target_id"]:
                counts["matched"] += 1
            else:
                counts["mismatched"] += 1
    return {"run_id": run_id, "status": run["status"], "counts": dict(counts),
            "ok": not any(counts[k] for k in ("unresolved", "source_changed", "mismatched"))}
