from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .config import ROOT
from .service_registry import load_registry


WORKFLOWS_PATH = ROOT / "workflows"
WORKFLOW_ID = re.compile(r"^[a-z0-9][a-z0-9-]*$")


@dataclass(frozen=True)
class WorkflowDefinition:
    identifier: str
    version: int
    description: str
    services: tuple[str, ...]
    scope_mode: str
    stop_policy: str
    retry_policy: str
    unavailable_services: str
    accounting_cutoff_policy: str
    targets: tuple[str, ...]
    run_modes: tuple[str, ...]
    document: dict[str, Any]
    definition_hash: str


def _canonical_hash(value: dict[str, Any]) -> str:
    encoded = json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(encoded).hexdigest()


def workflow_path(identifier: str, root: Path = WORKFLOWS_PATH) -> Path:
    if not WORKFLOW_ID.fullmatch(identifier):
        raise ValueError(f"Invalid workflow ID: {identifier!r}")
    return root / f"{identifier}.json"


def load_workflow(identifier: str, root: Path = WORKFLOWS_PATH) -> WorkflowDefinition:
    path = workflow_path(identifier, root)
    if not path.is_file():
        raise ValueError(f"Unknown workflow: {identifier}")
    value = json.loads(path.read_text(encoding="utf-8"))
    if value.get("id") != identifier:
        raise ValueError(f"Workflow file ID does not match {identifier!r}")
    if value.get("version") != 1:
        raise ValueError(f"Unsupported workflow version: {value.get('version')!r}")
    services = value.get("services")
    if not isinstance(services, list) or not services or not all(isinstance(item, str) for item in services):
        raise ValueError("Workflow services must be a non-empty list of service IDs")
    if len(services) != len(set(services)):
        raise ValueError("Workflow services must be unique")
    opt_in = value.get("opt_in_services", [])
    if (not isinstance(opt_in, list) or not all(isinstance(item, str) for item in opt_in)
            or len(opt_in) != len(set(opt_in)) or not set(opt_in) <= set(services)
            or set(opt_in) == set(services)):
        raise ValueError("Workflow opt-in services must be a unique proper subset of offered services")
    targets = value.get("targets", ["local"])
    if (
        not isinstance(targets, list) or not targets
        or not all(target in {"local", "prod"} for target in targets)
        or len(targets) != len(set(targets))
    ):
        raise ValueError("Workflow targets must contain unique local/prod values")
    run_modes = value.get("run_modes", ["fresh-clean", "resumed"])
    allowed_run_modes = {"fresh-clean", "full-resync", "resumed", "carry-forward"}
    if (
        not isinstance(run_modes, list) or not run_modes
        or not all(mode in allowed_run_modes for mode in run_modes)
        or len(run_modes) != len(set(run_modes))
    ):
        raise ValueError("Workflow run_modes contain an unsupported or duplicate value")
    if "prod" in targets and set(run_modes) != {"full-resync"}:
        raise ValueError("Production workflows must support only full-resync")
    scope_mode = value.get("scope", {}).get("mode")
    if scope_mode != "full-block":
        raise ValueError("Local workflow version 1 supports only full-block scope")
    if value.get("ordering") != "registry-topological":
        raise ValueError("Workflow ordering must be registry-topological")
    if value.get("stop_policy") != "dependency-gated":
        raise ValueError("Workflow stop_policy must be dependency-gated")
    if value.get("retry_policy") != "resume-failed-step":
        raise ValueError("Workflow retry_policy must be resume-failed-step")
    if value.get("unavailable_services") not in {"reject", "allow-executable"}:
        raise ValueError("Workflow unavailable_services must be reject or allow-executable")
    if value.get("accounting_cutoff_policy", "snapshot-only") not in {
        "snapshot-only", "activate-frozen-plan",
    }:
        raise ValueError(
            "Workflow accounting_cutoff_policy must be snapshot-only or activate-frozen-plan"
        )
    prerequisites = value.get("target_prerequisites", {})
    if not isinstance(prerequisites, dict):
        raise ValueError("Workflow target_prerequisites must be an object")
    account_details = prerequisites.get("gl_account_details", [])
    if not isinstance(account_details, list):
        raise ValueError("Workflow gl_account_details must be a list")
    seen_gl_codes: set[str] = set()
    for detail in account_details:
        if not isinstance(detail, dict):
            raise ValueError("Workflow GL account detail must be an object")
        code = detail.get("gl_code")
        parent_code = detail.get("parent_gl_code")
        if (not isinstance(code, str) or not code.isdigit() or code in seen_gl_codes
                or not isinstance(parent_code, str) or not parent_code.isdigit() or code == parent_code):
            raise ValueError("Workflow GL account detail requires unique numeric child and parent codes")
        seen_gl_codes.add(code)
        if not isinstance(detail.get("name"), str) or not detail["name"].strip():
            raise ValueError("Workflow GL account detail name must be nonblank")
        if not isinstance(detail.get("description"), str) or not detail["description"].strip():
            raise ValueError("Workflow GL account detail description must be nonblank")
        if (not isinstance(detail.get("gl_classification"), int)
                or detail["gl_classification"] not in {1, 2, 3, 4, 5, 6}
                or not isinstance(detail.get("acc_level"), int) or detail["acc_level"] <= 1):
            raise ValueError("Workflow GL account detail classification and level are invalid")
        required_by = detail.get("required_by_services")
        if (not isinstance(required_by, list) or not required_by
                or not all(isinstance(service_id, str) and service_id in services for service_id in required_by)):
            raise ValueError("Workflow GL account detail required_by_services must name selected services")
    mappings = prerequisites.get("financial_activity_mappings", [])
    if not isinstance(mappings, list):
        raise ValueError("Workflow financial_activity_mappings must be a list")
    seen_activity_ids: set[int] = set()
    for mapping in mappings:
        if not isinstance(mapping, dict):
            raise ValueError("Workflow financial activity mapping must be an object")
        activity_id = mapping.get("financial_activity_id")
        gl_code = mapping.get("gl_code")
        required_by = mapping.get("required_by_services")
        if not isinstance(activity_id, int) or activity_id <= 0:
            raise ValueError("Workflow financial_activity_id must be a positive integer")
        if activity_id in seen_activity_ids:
            raise ValueError("Workflow financial activity IDs must be unique")
        seen_activity_ids.add(activity_id)
        if not isinstance(gl_code, str) or not gl_code.strip():
            raise ValueError("Workflow financial activity gl_code must be nonblank")
        if (
            not isinstance(required_by, list) or not required_by
            or not all(isinstance(service_id, str) and service_id in services for service_id in required_by)
        ):
            raise ValueError(
                "Workflow financial activity required_by_services must name selected services"
            )
        for field in ("gl_classification", "gl_usage"):
            if not isinstance(mapping.get(field), int) or mapping[field] <= 0:
                raise ValueError(f"Workflow financial activity {field} must be a positive integer")
    treasury = prerequisites.get("treasury_bank_accounts")
    if treasury is not None:
        if not isinstance(treasury, dict):
            raise ValueError("Workflow treasury_bank_accounts must be an object")
        required_by = treasury.get("required_by_services")
        if (
            not isinstance(required_by, list) or not required_by
            or not all(isinstance(service_id, str) and service_id in services for service_id in required_by)
        ):
            raise ValueError("Workflow treasury bank required_by_services must name selected services")
        source_ids = treasury.get("source_account_ids")
        if source_ids != [1, 3, 4] or "prod" in targets:
            raise ValueError("Reviewed treasury bank bootstrap is local-only for source accounts 1, 3, and 4")
    return WorkflowDefinition(
        identifier=identifier,
        version=value["version"],
        description=str(value.get("description", "")),
        services=tuple(service for service in services if service not in opt_in),
        scope_mode=scope_mode,
        stop_policy=value["stop_policy"],
        retry_policy=value["retry_policy"],
        unavailable_services=value["unavailable_services"],
        accounting_cutoff_policy=value.get("accounting_cutoff_policy", "snapshot-only"),
        targets=tuple(targets),
        run_modes=tuple(run_modes),
        document=value,
        definition_hash=_canonical_hash(value),
    )


def inspect_workflow(
    definition: WorkflowDefinition, registry: dict[str, Any] | None = None,
    target: str | None = None, run_mode: str | None = None,
) -> dict[str, Any]:
    registry = registry or load_registry()
    catalog = {service["id"]: service for service in registry["services"]}
    selected = set(definition.services)
    blockers: list[dict[str, Any]] = []
    warnings: list[dict[str, Any]] = []
    if target is not None and target not in definition.targets:
        blockers.append({"service_id": None, "code": "target-not-supported", "target": target})
    if run_mode is not None and run_mode not in definition.run_modes:
        blockers.append({"service_id": None, "code": "run-mode-not-supported", "run_mode": run_mode})
    for service_id in definition.services:
        service = catalog.get(service_id)
        if service is None:
            blockers.append({"service_id": service_id, "code": "unknown-service"})
            continue
        if not service["executable"]:
            blockers.append({"service_id": service_id, "code": "not-executable"})
        if service["status"] != "available":
            issue = {"service_id": service_id, "code": "service-unavailable", "status": service["status"]}
            if definition.unavailable_services == "allow-executable" and service["executable"]:
                warnings.append({**issue, "allowed_by": "allow-executable"})
            else:
                blockers.append(issue)
        if run_mode == "full-resync":
            capability = service.get("full_resync", {})
            if capability.get("status") != "supported":
                blockers.append({
                    "service_id": service_id,
                    "code": "full-resync-unsupported",
                    "status": capability.get("status", "undeclared"),
                })
        missing = [dependency for dependency in service.get("depends_on", []) if dependency not in selected]
        if missing:
            blockers.append({
                "service_id": service_id, "code": "missing-selected-dependencies", "dependencies": missing
            })

    ordered: list[str] = []
    if not any(item["code"] in {"unknown-service", "missing-selected-dependencies"} for item in blockers):
        remaining = list(definition.services)
        while remaining:
            ready = [
                service_id for service_id in remaining
                if all(dependency in ordered for dependency in catalog[service_id].get("depends_on", []))
            ]
            if not ready:
                blockers.append({"service_id": None, "code": "dependency-cycle"})
                break
            service_id = ready[0]
            ordered.append(service_id)
            remaining.remove(service_id)

    return {
        "workflow_id": definition.identifier,
        "workflow_version": definition.version,
        "definition_hash": definition.definition_hash,
        "services": list(definition.services),
        "ordered_services": ordered,
        "ready": not blockers,
        "blockers": blockers,
        "warnings": warnings,
        "targets": list(definition.targets),
        "run_modes": list(definition.run_modes),
    }


def require_workflow_ready(
    definition: WorkflowDefinition, target: str | None = None, run_mode: str | None = None,
) -> dict[str, Any]:
    report = inspect_workflow(definition, target=target, run_mode=run_mode)
    if not report["ready"]:
        codes = ", ".join(
            f"{item.get('service_id') or 'workflow'}:{item['code']}" for item in report["blockers"]
        )
        raise ValueError(f"Workflow {definition.identifier!r} is not ready: {codes}")
    return report


def select_workflow_services(
    definition: WorkflowDefinition, requested_services: list[str] | tuple[str, ...],
    registry: dict[str, Any] | None = None,
) -> WorkflowDefinition:
    """Return a frozen workflow subset containing every requested service dependency."""
    requested = tuple(dict.fromkeys(requested_services))
    if not requested:
        raise ValueError("Select at least one workflow service")
    offered = tuple(definition.document.get("services", definition.services))
    unknown = set(requested) - set(offered)
    if unknown:
        raise ValueError(
            f"Services are not part of workflow {definition.identifier!r}: {sorted(unknown)}"
        )

    registry = registry or load_registry()
    catalog = {service["id"]: service for service in registry["services"]}
    selected: set[str] = set()

    def include(service_id: str) -> None:
        if service_id in selected:
            return
        if service_id not in offered:
            raise ValueError(
                f"Workflow {definition.identifier!r} does not contain dependency {service_id!r}"
            )
        for dependency in catalog[service_id].get("depends_on", []):
            include(dependency)
        selected.add(service_id)

    for service_id in requested:
        include(service_id)

    included = [service_id for service_id in offered if service_id in selected]
    document = json.loads(json.dumps(definition.document))
    document["services"] = included
    document.pop("opt_in_services", None)
    document["selection"] = {
        "mode": "dependency-closure",
        "requested_services": list(requested),
        "included_services": included,
    }
    return WorkflowDefinition(
        identifier=definition.identifier,
        version=definition.version,
        description=definition.description,
        services=tuple(included),
        scope_mode=definition.scope_mode,
        stop_policy=definition.stop_policy,
        retry_policy=definition.retry_policy,
        unavailable_services=definition.unavailable_services,
        accounting_cutoff_policy=definition.accounting_cutoff_policy,
        targets=definition.targets,
        run_modes=definition.run_modes,
        document=document,
        definition_hash=_canonical_hash(document),
    )


def list_workflows(root: Path = WORKFLOWS_PATH) -> dict[str, Any]:
    workflows = []
    for path in sorted(root.glob("*.json")):
        definition = load_workflow(path.stem, root)
        report = inspect_workflow(definition)
        workflows.append({
            "id": definition.identifier,
            "description": definition.description,
            "ready": report["ready"],
            "ordered_services": report["ordered_services"],
            "opt_in_services": definition.document.get("opt_in_services", []),
            "blockers": report["blockers"],
            "warnings": report["warnings"],
            "targets": list(definition.targets),
            "run_modes": list(definition.run_modes),
        })
    return {"version": 1, "workflows": workflows}
