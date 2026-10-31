import copy
import json
import tempfile
import threading
import time
import unittest
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, call, patch

import requests

from arissto_sync.loans import (
    ACCOUNTING_RESPONSE_KEYS,
    CLOSED_REFINANCE_HISTORICAL_SCHEDULE_LOANS,
    REQUIRED_COLUMNS,
    LoanApplyControls,
    LoanContract,
    _FineractCircuitBreaker,
    _apply_loan_lifecycle,
    _attempt_idempotency_key,
    _build_loan_lifecycle_action,
    _classify_voided_refinance_attempts,
    _collateral_runtime_contract,
    _ensure_loan_collaterals,
    _find_collateral_product,
    _ensure_existing_loan_collateral_attachments,
    _ensure_recurring_insurance_charge,
    _ensure_source_exact_guarantors,
    _ensure_source_exact_pending_schedule,
    _ensure_source_exact_active_schedule,
    _ensure_source_exact_initial_manual_schedule,
    _ensure_pending_native_creation_override,
    _ensure_source_exact_accrual_catchup,
    _ensure_source_exact_freeze_history,
    _ensure_cutover_interest_balance,
    _assert_active_cutover_components,
    _validate_existing_loan,
    _ensure_source_exact_resync_schedule,
    _ensure_source_insurance_charges,
    _ensure_source_mora_opening_charge,
    _verify_historical_insurance_charge_settlement,
    _ensure_source_penalty_charge,
    _ensure_refinance_prepayment_ready,
    _ensure_refinance_settlement_charges,
    _loan_outstanding_allocation,
    _terminal_adjustment_allocation,
    _loan_legacy_timeline_differences,
    _loan_apply_guard,
    _loan_source_hash_view,
    _stable_hash,
    _mark_unchanged_mapped_loans,
    _freeze_full_resync_schedule_guards,
    _guard_unmapped_loan_events,
    _proof_namespace_lifecycle,
    _refinance_component_bridge,
    _refinance_components,
    _replay_refinance_component,
    _partial_refinance_status_matches,
    _refinance_fee_charge_external_id,
    _loan_schedule_differences,
    _propagate_intrinsic_refinance_quarantines,
    _resolve_or_create_loan_product,
    _source_exact_schedule_variations,
    _source_exact_schedule_hash,
    _with_fineract_recovery,
    _selected_loan_actions,
    _successful_full_close_predecessors,
    _target_reversal_date_matches,
    _verify_loan_term_account_contract,
    apply_loan_plan,
    build_loan_plan,
    build_loan_product_payload,
    canonical_source_key,
    classify_source_exact_component_reallocations,
    compact_loan_reconciliation_report,
    compose_loan_plan,
    extract_loan_lifecycle_rows,
    inspect_loans,
    loan_action_key,
    loan_retry_keys,
    loan_product_conflicts,
    pair_loan_reversals,
    product_action_key,
    reconcile_loans,
)
from arissto_sync.loans import _full_resync_cutover_insurance_events
from arissto_sync.loans import _rebase_full_resync_cutover_insurance
from arissto_sync.connections import FineractError
from arissto_sync.engine import datatable_api_payload
from arissto_sync.state import State


CONFIG = Path(__file__).resolve().parents[1] / "config" / "loans.json"


class LoanFullResyncTests(unittest.TestCase):
    def test_reversal_date_uses_source_movement_date(self):
        event = {"date": "2026-09-17"}
        self.assertTrue(_target_reversal_date_matches({"reversedOnDate": [2026, 9, 17]}, event))
        self.assertFalse(_target_reversal_date_matches({"reversedOnDate": [2026, 10, 8]}, event))
        self.assertFalse(_target_reversal_date_matches({}, event))

    def test_full_resync_freezes_schedule_and_transaction_guards(self):
        document = {"actions": [{
            "entity_type": "loan", "action": "recover-loan", "external_id": "ARISSTO:CRD:42",
            "lifecycle": {
                "events": [{"role": "disbursement", "date": "2026-01-01"}],
                "schedule": [
                    {"number": 1, "due_date": "2026-01-08", "principal": "10.00", "interest": "1.00"},
                ],
            },
        }]}
        target = {"loans": {"ARISSTO:CRD:42": {
            "status": 300,
            "schedule": [{
                "installmentNumber": 1, "fromDate": "2026-01-01", "dueDate": "2026-01-07",
                "principal": "10", "interest": "0.90",
            }],
            "non_disbursement_transaction_count": 3,
        }}}

        _freeze_full_resync_schedule_guards(document, target)

        guard = document["actions"][0]["full_resync_schedule_guard"]
        self.assertEqual(guard["policy"], "replace-and-reprocess-v1")
        self.assertNotEqual(guard["expected_target_schedule_hash"], guard["replacement_schedule_hash"])
        self.assertEqual(guard["expected_non_disbursement_transaction_count"], 3)

    def test_full_resync_schedule_writer_uses_guarded_command(self):
        rows = [{
            "installmentNumber": 1, "fromDate": "2026-01-01", "dueDate": "2026-01-08",
            "principal": "10.00", "interest": "1.00",
        }]
        replacement_hash = _source_exact_schedule_hash(rows)
        action = {
            "external_id": "ARISSTO:CRD:42",
            "lifecycle": {
                "events": [{"role": "disbursement", "date": "2026-01-01"}],
                "schedule": [
                    {"number": 1, "due_date": "2026-01-08", "principal": "10.00", "interest": "1.00"},
                ],
            },
            "full_resync_schedule_guard": {
                "policy": "replace-and-reprocess-v1",
                "expected_target_schedule_hash": "old-hash",
                "replacement_schedule_hash": replacement_hash,
                "expected_non_disbursement_transaction_count": 3,
            },
        }
        refreshed = {"id": 9, "repaymentSchedule": {}}
        api = MagicMock()
        with (
            patch("arissto_sync.loans._find_loan", return_value=refreshed),
            patch("arissto_sync.loans._loan_schedule_differences", return_value=[]),
        ):
            result = _ensure_source_exact_resync_schedule(api, {"id": 9}, action, "attempt")

        self.assertIs(result, refreshed)
        request = api.request.call_args
        self.assertEqual(request.args[:2], ("POST", "loans/9"))
        self.assertEqual(request.kwargs["query"], {"command": "sourceExactResyncSchedule"})
        self.assertEqual(request.args[2]["expectedCurrentScheduleHash"], "old-hash")
        self.assertEqual(request.args[2]["expectedNonDisbursementTransactionCount"], 3)

    def test_exact_mapped_loan_becomes_zero_write_action(self):
        with tempfile.TemporaryDirectory() as directory:
            state = State(Path(directory) / "state.sqlite3")
            try:
                state.save_mapping("local-fingerprint", "loans", "loan:42", "900", "hash-42")
                document = {
                    "actions": [
                        {
                            "entity_type": "loan", "source_key": "loan:42",
                            "action": "recover-loan", "source_hash": "hash-42", "target_id": 900,
                        },
                        {
                            "entity_type": "loan", "source_key": "loan:43",
                            "action": "recover-loan", "source_hash": "changed", "target_id": 901,
                        },
                    ],
                    "counts": {"recover-loan": 2},
                }

                _mark_unchanged_mapped_loans(document, state, "local-fingerprint")

                self.assertEqual(document["actions"][0]["action"], "unchanged-loan")
                self.assertEqual(document["actions"][1]["action"], "recover-loan")
                self.assertEqual(document["counts"], {"unchanged-loan": 1, "recover-loan": 1})
            finally:
                state.conn.close()


class LoanFullResyncInsuranceTests(unittest.TestCase):
    @staticmethod
    def cutover_action() -> dict:
        return {
            "action": "recover-loan",
            "full_resync_insurance_guard": {
                "policy": "source-snapshot-rebase-v1",
                "charge_external_id": "ARISSTO:CRD-INS-CUTOVER:2100",
            },
            "lifecycle": {
                "migration_cutover_date": "2026-09-20",
                "cutover_insurance_charge": {
                    "external_id": "ARISSTO:CRD-INS-CUTOVER:2100",
                    "amount": "0.54",
                },
                "events": [{
                    "external_id": "ARISSTO:CRD-MOV:0000031021",
                    "role": "repayment",
                    "date": "2026-09-21",
                    "source_reversed": False,
                    "allocation": {"fee": "0.72"},
                }],
            },
        }

    def test_full_resync_new_repayment_keeps_its_historical_charge(self):
        loan = {"charges": [{
            "id": 10,
            "externalId": "ARISSTO:CRD-INS-CUTOVER:2100",
            "amount": "1.26",
            "amountOutstanding": "1.26",
        }], "transactions": []}

        routed = _full_resync_cutover_insurance_events(loan, self.cutover_action())

        self.assertEqual(routed, set())

    def test_full_resync_accepts_replayed_repayment_owned_by_cutover_charge(self):
        loan = {
            "charges": [{
                "id": 10,
                "externalId": "ARISSTO:CRD-INS-CUTOVER:2100",
                "amount": "1.26",
                "amountOutstanding": "0.54",
            }],
            "transactions": [{
                "externalId": "ARISSTO:CRD-MOV:0000031021",
                "loanChargePaidByList": [{"chargeId": 10, "amount": "0.72"}],
            }],
        }

        routed = _full_resync_cutover_insurance_events(loan, self.cutover_action())

        self.assertEqual(routed, {"ARISSTO:CRD-MOV:0000031021"})

    def test_full_resync_preserves_already_posted_repayment_owned_by_historical_charge(self):
        loan = {
            "charges": [
                {
                    "id": 10,
                    "externalId": "ARISSTO:CRD-INS-CUTOVER:2100",
                    "amount": "1.26",
                    "amountOutstanding": "1.26",
                },
                {
                    "id": 11,
                    "externalId": "ARISSTO:CRD-INS:203068:0000031021:0011",
                    "amount": "0.72",
                    "amountOutstanding": "0.00",
                },
            ],
            "transactions": [{
                "externalId": "ARISSTO:CRD-MOV:0000031021",
                "loanChargePaidByList": [{"chargeId": 11, "amount": "0.72"}],
            }],
        }

        self.assertEqual(_full_resync_cutover_insurance_events(loan, self.cutover_action()), set())

    def test_missing_cutover_charge_is_created_then_rebased_to_source(self):
        action = self.cutover_action()
        action["lifecycle"]["expected"] = {"fee_balance": "1.53"}
        action["lifecycle"]["cutover_insurance_charge"].update({
            "amount": "1.53", "charge_id": 2, "due_date": "2026-09-20",
        })
        loan = {"id": 55, "charges": []}
        created = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "1.00",
        }]}
        rebased = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "1.53",
        }]}
        api = MagicMock()
        api.request.side_effect = [{}, created, {}, rebased]

        result = _rebase_full_resync_cutover_insurance(api, loan, action, "run-1")

        self.assertEqual(result, rebased)
        self.assertEqual(api.request.call_args_list[0].kwargs["query"], {"command": "sourceExactAddCharge"})
        self.assertEqual(api.request.call_args_list[2].kwargs["query"], {"command": "sourceExactRebaseInsurance"})
        self.assertEqual(api.request.call_args_list[2].args[2]["sourceOutstanding"], "1.53")

    def test_cutover_charge_rebases_both_up_and_down_without_replaying_payment(self):
        action = self.cutover_action()
        action["lifecycle"]["expected"] = {"fee_balance": "1.53"}
        loan = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "1.02",
        }]}
        rebased = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "1.53",
        }]}
        api = MagicMock()
        api.request.side_effect = [{}, rebased]
        self.assertEqual(_rebase_full_resync_cutover_insurance(api, loan, action, "run-1"), rebased)
        self.assertEqual(api.request.call_args_list[0].args[0:2], ("POST", "loans/55/charges/99"))

        action["lifecycle"]["expected"]["fee_balance"] = "0.37"
        lower = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "0.37",
        }]}
        api.request.reset_mock()
        api.request.side_effect = [{}, lower]
        self.assertEqual(_rebase_full_resync_cutover_insurance(api, rebased, action, "run-2"), lower)

    def test_rebased_snapshot_is_no_write_on_replay(self):
        action = self.cutover_action()
        action["lifecycle"]["expected"] = {"fee_balance": "0.54"}
        loan = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "0.54",
        }]}
        api = MagicMock()
        self.assertIs(_rebase_full_resync_cutover_insurance(api, loan, action, "run-2"), loan)
        api.request.assert_not_called()

    def test_zero_source_balance_clears_existing_cutover_charge(self):
        action = self.cutover_action()
        action["lifecycle"]["cutover_insurance_charge"] = None
        action["lifecycle"]["expected"] = {"fee_balance": "0.00"}
        loan = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "0.39",
        }]}
        cleared = {"id": 55, "charges": [{
            "id": 99, "externalId": "ARISSTO:CRD-INS-CUTOVER:2100", "amountOutstanding": "0.00",
        }]}
        api = MagicMock()
        api.request.side_effect = [{}, cleared]
        self.assertEqual(_rebase_full_resync_cutover_insurance(api, loan, action, "run-3"), cleared)
        self.assertEqual(api.request.call_args_list[0].args[2]["sourceOutstanding"], "0.00")

    def test_zero_source_balance_and_no_charge_is_no_write(self):
        action = self.cutover_action()
        action["lifecycle"]["cutover_insurance_charge"] = None
        action["lifecycle"]["expected"] = {"fee_balance": "0.00"}
        loan = {"id": 55, "charges": []}
        api = MagicMock()
        self.assertIs(_rebase_full_resync_cutover_insurance(api, loan, action, "run-3"), loan)
        api.request.assert_not_called()


class LoanInspectionTests(unittest.TestCase):
    def test_refinance_fee_requires_and_returns_exact_historical_charge_identity(self):
        settlement = {
            "payoff_external_id": "ARISSTO:CRD-MOV:42",
            "payoff_allocation": {"fee": "0.21"},
            "historical_insurance_charges": [{
                "amount": "0.21", "external_id": "ARISSTO:CRD-INS:7:42:1",
            }],
        }

        self.assertEqual(
            _refinance_fee_charge_external_id(settlement),
            "ARISSTO:CRD-INS:7:42:1",
        )

        settlement["historical_insurance_charges"][0]["amount"] = "0.20"
        with self.assertRaisesRegex(RuntimeError, "refinance_fee_charge_amount_mismatch"):
            _refinance_fee_charge_external_id(settlement)

    def test_historical_insurance_settlement_requires_the_declared_charge_to_close(self):
        lifecycle = {"events": [{"role": "repayment", "source_reversed": False, "historical_insurance_charges": [{
            "external_id": "ARISSTO:CRD-INS:7:101:1", "amount": "0.72",
        }]}]}
        settled = {"charges": [{
            "externalId": "ARISSTO:CRD-INS:7:101:1", "amount": "0.72", "amountOutstanding": "0.00",
        }]}
        _verify_historical_insurance_charge_settlement(settled, lifecycle)

        wrong_charge = {"charges": [{
            "externalId": "ARISSTO:CRD-INS-CUTOVER:7", "amount": "0.72", "amountOutstanding": "0.00",
        }]}
        with self.assertRaisesRegex(RuntimeError, "historical_insurance_charge_missing"):
            _verify_historical_insurance_charge_settlement(wrong_charge, lifecycle)

    def test_historical_insurance_settlement_reads_inactive_charge_by_exact_identity(self):
        external_id = "ARISSTO:CRD-INS:7:101:1"
        lifecycle = {"events": [{"role": "repayment", "historical_insurance_charges": [{
            "external_id": external_id, "amount": "0.72",
        }]}]}
        loan = {"id": 55, "charges": []}
        api = MagicMock()
        api.request.return_value = {"externalId": external_id, "amount": "0.72", "amountOutstanding": "0.00"}
        _verify_historical_insurance_charge_settlement(loan, lifecycle, api=api)
        api.request.assert_called_once_with("GET", f"loans/55/charges/external-id/{external_id}")
        api.request.return_value["amountOutstanding"] = "0.01"
        with self.assertRaisesRegex(RuntimeError, "historical_insurance_charge_not_settled"):
            _verify_historical_insurance_charge_settlement(loan, lifecycle, api=api)
        api.request.return_value["externalId"] = "wrong-charge"
        with self.assertRaisesRegex(RuntimeError, "historical_insurance_charge_identity_mismatch"):
            _verify_historical_insurance_charge_settlement(loan, lifecycle, api=api)
        from arissto_sync.connections import FineractError
        api.request.side_effect = FineractError("not found", 404)
        with self.assertRaisesRegex(RuntimeError, "historical_insurance_charge_missing"):
            _verify_historical_insurance_charge_settlement(loan, lifecycle, api=api)
        api.request.side_effect = FineractError("unavailable", 503)
        with self.assertRaisesRegex(FineractError, "unavailable"):
            _verify_historical_insurance_charge_settlement(loan, lifecycle, api=api)

    def test_historical_insurance_settlement_ignores_reversal_event_charge_metadata(self):
        lifecycle = {"events": [{
            "role": "repayment-reversal",
            "source_reversed": False,
            "historical_insurance_charges": [{
                "external_id": "ARISSTO:CRD-INS:7:102:2", "amount": "0.72",
            }],
        }]}

        _verify_historical_insurance_charge_settlement({"charges": []}, lifecycle)

    def test_transient_fineract_failure_pauses_and_retries(self):
        operation = MagicMock(side_effect=[requests.ConnectionError("offline"), "recovered"])
        started = time.monotonic()

        result = _with_fineract_recovery(operation, _FineractCircuitBreaker(0.01), 2)

        self.assertEqual(result, "recovered")
        self.assertEqual(operation.call_count, 2)
        self.assertGreaterEqual(time.monotonic() - started, 0.008)

    def test_transient_fineract_http_status_retries_but_validation_does_not(self):
        transient = MagicMock(side_effect=[FineractError("unavailable", 503), "recovered"])
        self.assertEqual(
            _with_fineract_recovery(transient, _FineractCircuitBreaker(0), 2),
            "recovered",
        )
        validation = MagicMock(side_effect=FineractError("bad request", 400))
        with self.assertRaises(FineractError):
            _with_fineract_recovery(validation, _FineractCircuitBreaker(0), 3)
        self.assertEqual(validation.call_count, 1)

    def test_loan_worker_controls_are_bounded(self):
        self.assertEqual(LoanApplyControls().workers, 2)
        for value in (0, 5):
            with self.subTest(workers=value), self.assertRaises(ValueError):
                LoanApplyControls(workers=value)
        with self.assertRaises(ValueError):
            LoanApplyControls(pause_seconds=-1)
        with self.assertRaises(ValueError):
            LoanApplyControls(recovery_attempts=0)

    def test_loan_worker_controls_can_use_environment_defaults_and_cli_overrides(self):
        with patch.dict("os.environ", {
            "ARISSTO_SYNC_LOAN_WORKERS": "3",
            "ARISSTO_SYNC_FINERACT_PAUSE_SECONDS": "45",
            "ARISSTO_SYNC_FINERACT_RECOVERY_ATTEMPTS": "5",
        }):
            self.assertEqual(LoanApplyControls.configured(), LoanApplyControls(3, 45, 5))
            self.assertEqual(LoanApplyControls.configured(workers=4), LoanApplyControls(4, 45, 5))

    def test_refinance_bridge_credits_only_target_component_excess(self):
        bridge = _refinance_component_bridge({
            "principalPortion": "35.71", "interestPortion": "4.75",
            "feeChargesPortion": "0.60", "penaltyChargesPortion": "0.00",
        }, {
            "principal": "35.71", "interest": "0.00", "fee": "0.00", "penalty": "0.00",
        })

        self.assertEqual(bridge, {
            "principal": Decimal("0.00"), "interest": Decimal("4.75"),
            "fee": Decimal("0.60"), "penalty": Decimal("0.00"),
        })

    def test_refinance_bridge_rejects_target_component_shortfall(self):
        with self.assertRaisesRegex(RuntimeError, "refinance_target_components_below_source"):
            _refinance_component_bridge({
                "principalPortion": "49.18", "interestPortion": "0.20",
                "feeChargesPortion": "0.00", "penaltyChargesPortion": "0.00",
            }, {
                "principal": "49.18", "interest": "0.24", "fee": "0.00", "penalty": "0.00",
            })

    def test_refinance_bridge_allows_source_interest_to_be_materialized(self):
        bridge = _refinance_component_bridge({
            "principalPortion": "48.94", "interestPortion": "0.00",
            "feeChargesPortion": "0.00", "penaltyChargesPortion": "0.00",
        }, {
            "principal": "48.94", "interest": "1.34", "fee": "0.00", "penalty": "0.00",
        }, allow_interest_shortfall=True)

        self.assertEqual(bridge, {
            "principal": Decimal("0.00"), "interest": Decimal("0.00"),
            "fee": Decimal("0.00"), "penalty": Decimal("0.00"),
        })

    def test_refinance_bridge_still_rejects_principal_shortfall(self):
        with self.assertRaisesRegex(RuntimeError, "refinance_target_components_below_source"):
            _refinance_component_bridge({
                "principalPortion": "48.92", "interestPortion": "0.00",
                "feeChargesPortion": "0.00", "penaltyChargesPortion": "0.00",
            }, {
                "principal": "48.94", "interest": "1.34", "fee": "0.00", "penalty": "0.00",
            }, allow_interest_shortfall=True)

    def test_refinance_residual_bridge_uses_exact_outstanding_components(self):
        allocation = _loan_outstanding_allocation({"summary": {
            "principalOutstanding": "0.00", "interestOutstanding": "0.24",
            "feeChargesOutstanding": "0.00", "penaltyChargesOutstanding": "0.00",
            "totalOutstanding": "0.24",
        }})

        self.assertEqual(allocation, {
            "principal": Decimal("0.00"), "interest": Decimal("0.24"),
            "fee": Decimal("0.00"), "penalty": Decimal("0.00"),
        })

    def test_refinance_residual_bridge_rejects_inconsistent_summary(self):
        with self.assertRaisesRegex(RuntimeError, "refinance_residual_components_mismatch"):
            _loan_outstanding_allocation({"summary": {
                "principalOutstanding": "0.00", "interestOutstanding": "0.24",
                "feeChargesOutstanding": "0.00", "penaltyChargesOutstanding": "0.00",
                "totalOutstanding": "0.26",
            }})

    def test_terminal_adjustment_uses_component_delta_to_source_end_state(self):
        allocation = _terminal_adjustment_allocation({"summary": {
            "principalOutstanding": "0.00", "interestOutstanding": "4524.83",
            "feeChargesOutstanding": "0.00", "penaltyChargesOutstanding": "0.00",
            "totalOutstanding": "4524.83",
        }}, {
            "principal_balance": "0.00", "interest_balance": "0.00",
            "fee_balance": "0.00", "penalty_balance": "0.00",
        })

        self.assertEqual(allocation, {
            "principal": Decimal("0.00"), "interest": Decimal("4524.83"),
            "fee": Decimal("0.00"), "penalty": Decimal("0.00"),
        })

    def test_terminal_adjustment_rejects_target_component_below_source_end_state(self):
        with self.assertRaisesRegex(RuntimeError, "loan_cutover_target_components_below_source"):
            _terminal_adjustment_allocation({"summary": {
                "principalOutstanding": "0.00", "interestOutstanding": "0.00",
                "feeChargesOutstanding": "0.00", "penaltyChargesOutstanding": "0.00",
                "totalOutstanding": "0.00",
            }}, {
                "principal_balance": "1.00", "interest_balance": "0.00",
                "fee_balance": "0.00", "penalty_balance": "0.00",
            })

    def test_refinance_component_bridge_converges_before_successor_creation(self):
        api = MagicMock()
        predecessor = {"id": 342}
        refinance = {
            "predecessor_external_id": "ARISSTO:CRD:1965",
            "payoff_date": "2026-06-08", "payoff_amount": "815.17",
            "payoff_allocation": {
                "principal": "804.15", "interest": "11.02",
                "fee": "0.00", "penalty": "0.00",
            },
            "adjustment_external_id": "ARISSTO:CRD-REFI-CUTOVER:1965:2049",
        }
        initial_quote = {
            "amount": "1063.17", "principalPortion": "804.15",
            "interestPortion": "228.94", "feeChargesPortion": "30.08",
            "penaltyChargesPortion": "0.00",
        }
        exact_quote = {
            "amount": "815.17", "principalPortion": "804.15",
            "interestPortion": "11.02", "feeChargesPortion": "0.00",
            "penaltyChargesPortion": "0.00",
        }
        bridge_transaction = {
            "amount": "248.00", "principalPortion": "0.00",
            "interestPortion": "217.92", "feeChargesPortion": "30.08",
            "penaltyChargesPortion": "0.00",
        }
        api.request.side_effect = [initial_quote, {}, exact_quote]

        with (
            patch("arissto_sync.loans._find_loan_transaction", side_effect=[None, bridge_transaction]),
            patch("arissto_sync.loans._find_loan", return_value=predecessor),
        ):
            result = _ensure_refinance_prepayment_ready(api, predecessor, refinance, "run-1")

        self.assertIs(result, predecessor)
        bridge_call = api.request.call_args_list[1]
        self.assertEqual(bridge_call.kwargs["query"], {"command": "sourceExactGoodwillCredit"})
        self.assertEqual(bridge_call.args[2]["transactionAmount"], "248.00")
        self.assertEqual(bridge_call.args[2]["interestPortion"], "217.92")
        self.assertEqual(bridge_call.args[2]["feeChargesPortion"], "30.08")

    def test_refinance_penalty_is_assessed_before_prepayment_quote(self):
        api = MagicMock()
        predecessor = {"id": 415}
        refinance = {
            "predecessor_external_id": "ARISSTO:CRD:2096",
            "payoff_date": "2026-07-10", "payoff_amount": "785.60",
            "payoff_allocation": {
                "principal": "754.50", "interest": "31.01",
                "fee": "0.00", "penalty": "0.09",
            },
            "payoff_external_id": "ARISSTO:CRD-MOV:0000024133",
            "penalty_charge_external_id": "ARISSTO:CRD-MOV:0000024133:PENALTY",
            "penalty_charge_id": 9,
            "adjustment_external_id": "ARISSTO:CRD-REFI-CUTOVER:2096:2243",
        }
        api.request.return_value = {
            "amount": "785.60", "principalPortion": "754.50",
            "interestPortion": "31.01", "feeChargesPortion": "0.00",
            "penaltyChargesPortion": "0.09",
        }

        with (
            patch("arissto_sync.loans._ensure_source_penalty_charge", return_value=predecessor) as ensure_penalty,
            patch("arissto_sync.loans._find_loan_transaction", return_value=None),
        ):
            result = _ensure_refinance_prepayment_ready(api, predecessor, refinance, "run-1")

        self.assertIs(result, predecessor)
        ensure_penalty.assert_called_once()
        self.assertEqual(ensure_penalty.call_args.args[2]["allocation"]["penalty"], "0.09")
        self.assertEqual(ensure_penalty.call_args.args[2]["date"], "2026-07-10")

    def test_partial_refinance_assesses_penalty_without_requesting_prepayment_quote(self):
        api = MagicMock()
        predecessor = {"id": 415}
        settlement = {
            "payoff_date": "2026-08-07",
            "payoff_allocation": {
                "principal": "360.31", "interest": "33.38",
                "fee": "0.00", "penalty": "0.11",
            },
            "penalty_charge_external_id": "ARISSTO:CRD-MOV:0000026753:PENALTY",
            "penalty_charge_id": 9,
        }

        with patch(
            "arissto_sync.loans._ensure_source_penalty_charge", return_value=predecessor
        ) as ensure_penalty:
            result = _ensure_refinance_settlement_charges(
                api, predecessor, settlement, "run-1"
            )

        self.assertIs(result, predecessor)
        ensure_penalty.assert_called_once()
        api.request.assert_not_called()

    def test_refinance_insurance_is_assessed_before_prepayment_quote(self):
        api = MagicMock()
        predecessor = {"id": 489}
        charge = {
            "external_id": "ARISSTO:CRD-INS:198241:0000006750:0046",
            "charge_id": 12,
            "amount": "0.44",
            "due_date": "2024-12-21",
        }
        refinance = {
            "predecessor_external_id": "ARISSTO:CRD:83",
            "payoff_date": "2024-12-21", "payoff_amount": "405.67",
            "payoff_allocation": {
                "principal": "367.30", "interest": "37.93",
                "fee": "0.44", "penalty": "0.00",
            },
            "historical_insurance_charges": [charge],
            "adjustment_external_id": "ARISSTO:CRD-REFI-CUTOVER:83:934",
        }
        api.request.return_value = {
            "amount": "405.67", "principalPortion": "367.30",
            "interestPortion": "37.93", "feeChargesPortion": "0.44",
            "penaltyChargesPortion": "0.00",
        }

        with (
            patch("arissto_sync.loans._ensure_source_insurance_charges", return_value=predecessor) as ensure_insurance,
            patch("arissto_sync.loans._find_loan_transaction", return_value=None),
        ):
            result = _ensure_refinance_prepayment_ready(api, predecessor, refinance, "run-1")

        self.assertIs(result, predecessor)
        ensure_insurance.assert_called_once_with(
            api, predecessor, {"historical_insurance_charges": [charge]}, "run-1"
        )

    def test_existing_refinance_bridge_must_have_converged(self):
        api = MagicMock()
        api.request.return_value = {
            "amount": "1063.17", "principalPortion": "804.15",
            "interestPortion": "228.94", "feeChargesPortion": "30.08",
            "penaltyChargesPortion": "0.00",
        }
        refinance = {
            "payoff_date": "2026-06-08", "payoff_amount": "815.17",
            "payoff_allocation": {
                "principal": "804.15", "interest": "11.02",
                "fee": "0.00", "penalty": "0.00",
            },
            "adjustment_external_id": "ARISSTO:CRD-REFI-CUTOVER:1965:2049",
        }

        with (
            patch("arissto_sync.loans._find_loan_transaction", return_value={"id": 1}),
            self.assertRaisesRegex(RuntimeError, "existing_component_bridge_did_not_converge"),
        ):
            _ensure_refinance_prepayment_ready(api, {"id": 342}, refinance, "run-1")

    def test_penalty_charge_is_created_with_deterministic_identity_and_exact_amount(self):
        api = MagicMock()
        event = {
            "date": "2026-05-20",
            "allocation": {"penalty": "0.08"},
            "penalty_charge_id": 9,
            "penalty_charge_external_id": "PROOF:p:ARISSTO:CRD-MOV:1:PENALTY",
        }
        api.request.side_effect = [
            {"resourceId": 77},
            {"id": 5, "charges": [{
                "id": 77, "externalId": event["penalty_charge_external_id"], "amount": 0.08,
            }]},
        ]

        loan = _ensure_source_penalty_charge(api, {"id": 5, "charges": []}, event, "retry-1")

        self.assertEqual(loan["charges"][0]["amount"], 0.08)
        payload = api.request.call_args_list[0].args[2]
        self.assertEqual(payload, {
            "chargeId": 9, "amount": "0.08", "dueDate": "2026-05-20",
            "externalId": event["penalty_charge_external_id"],
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        })
        self.assertEqual(api.request.call_args_list[0].kwargs["query"], {"command": "sourceExactAddCharge"})

    def test_insurance_charge_is_created_with_deterministic_identity_and_exact_amount(self):
        api = MagicMock()
        event = {"historical_insurance_charges": [{
            "external_id": "ARISSTO:CRD-INS:7:101:1", "charge_id": 10,
            "amount": "0.10", "due_date": "2026-06-20",
        }]}
        api.request.side_effect = [
            {"resourceId": 77},
            {"id": 5, "charges": [{
                "id": 77, "externalId": "ARISSTO:CRD-INS:7:101:1", "amount": 0.10,
            }]},
        ]

        loan = _ensure_source_insurance_charges(api, {"id": 5, "charges": []}, event, "retry-1")

        self.assertEqual(loan["charges"][0]["amount"], 0.10)
        self.assertEqual(api.request.call_args_list[0].args[2], {
            "chargeId": 10, "amount": "0.10", "dueDate": "2026-06-20",
            "externalId": "ARISSTO:CRD-INS:7:101:1",
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        })
        self.assertEqual(api.request.call_args_list[0].kwargs["query"], {"command": "sourceExactAddCharge"})

    def test_existing_cutover_insurance_converges_on_outstanding_not_original_amount(self):
        api = MagicMock()
        event = {"historical_insurance_charges": [{
            "external_id": "ARISSTO:CRD-INS-CUTOVER:1663", "charge_id": 2,
            "amount": "0.40", "due_date": "2026-09-05",
            "classification": "source_insurance_cutover_outstanding",
        }]}
        loan = {"id": 1573, "charges": [{
            "id": 10416, "externalId": "ARISSTO:CRD-INS-CUTOVER:1663",
            "amount": 0.64, "amountOutstanding": 0.40,
        }]}

        result = _ensure_source_insurance_charges(api, loan, event, "retry-1")

        self.assertIs(result, loan)
        api.request.assert_not_called()

    def test_existing_cutover_insurance_accepts_serviced_fresh_charge_on_replay(self):
        api = MagicMock()
        event = {"historical_insurance_charges": [{
            "external_id": "ARISSTO:CRD-INS-CUTOVER:280", "charge_id": 2,
            "amount": "0.40", "due_date": "2026-09-09",
            "classification": "source_insurance_cutover_outstanding",
        }]}
        loan = {"id": 1573, "charges": [{
            "id": 10416, "externalId": "ARISSTO:CRD-INS-CUTOVER:280",
            "amount": 0.40, "amountOutstanding": 0.10,
        }]}

        result = _ensure_source_insurance_charges(api, loan, event, "retry-1")

        self.assertIs(result, loan)
        api.request.assert_not_called()

    def test_existing_historical_insurance_still_requires_original_amount(self):
        api = MagicMock()
        event = {"historical_insurance_charges": [{
            "external_id": "ARISSTO:CRD-INS:7:101:1", "charge_id": 10,
            "amount": "0.10", "due_date": "2026-06-20",
        }]}
        loan = {"id": 5, "charges": [{
            "id": 77, "externalId": "ARISSTO:CRD-INS:7:101:1",
            "amount": 0.20, "amountOutstanding": 0.10,
        }]}

        with self.assertRaisesRegex(RuntimeError, "existing_insurance_charge_amount_mismatch"):
            _ensure_source_insurance_charges(api, loan, event, "retry-1")

    def test_recurring_insurance_charge_is_opt_in_and_starts_at_cutover(self):
        api = MagicMock()
        charge = {
            "external_id": "ARISSTO:CRD-INS-FUTURE:2068",
            "charge_id": 8,
            "amount": "0.06",
            "submitted_on_date": "2026-08-31",
        }
        api.request.side_effect = [
            {"resourceId": 78},
            {"id": 5, "charges": [{
                "id": 78,
                "externalId": charge["external_id"],
                "amountOrPercentage": 0.06,
                "submittedOnDate": [2026, 8, 31],
            }]},
        ]

        loan = _ensure_recurring_insurance_charge(api, {"id": 5, "charges": []}, charge, "retry-1")

        self.assertEqual(loan["charges"][0]["amountOrPercentage"], 0.06)
        self.assertEqual(api.request.call_args_list[0].args[2], {
            "chargeId": 8,
            "amount": "0.06",
            "submittedOnDate": "2026-08-31",
            "externalId": "ARISSTO:CRD-INS-FUTURE:2068",
            "dateFormat": "yyyy-MM-dd",
            "locale": "en",
        })
        self.assertEqual(api.request.call_args_list[0].kwargs["query"], {"command": "sourceExactAddCharge"})

    def test_schedule_reconciliation_uses_original_contract_amounts_after_accrual(self):
        source = [{"number": 1, "due_date": "2026-05-14", "principal": "10.09", "interest": "1.01"}]
        target = {
            "periods": [{
                "period": 1, "dueDate": [2026, 5, 14],
                "principalOriginalDue": 10.09, "principalDue": 10.09,
                "interestOriginalDue": 1.01, "interestDue": 3.35,
            }],
            "totalPrincipalExpected": 10.09, "totalInterestCharged": 3.35,
        }

        self.assertEqual(_loan_schedule_differences(source, target), [])

    def test_schedule_reconciliation_ignores_post_maturity_penalty_only_period(self):
        source = [{"number": 1, "due_date": "2026-05-14", "principal": "10.09", "interest": "1.01"}]
        target = {
            "periods": [
                {
                    "period": 1, "dueDate": [2026, 5, 14],
                    "principalOriginalDue": 10.09, "interestOriginalDue": 1.01,
                    "penaltyChargesDue": 0,
                },
                {
                    "period": 2, "dueDate": [2026, 5, 20],
                    "principalOriginalDue": 0, "interestOriginalDue": 0,
                    "penaltyChargesDue": 0.08,
                },
            ],
        }

        self.assertEqual(_loan_schedule_differences(source, target), [])

    def test_attempt_idempotency_keys_remain_unique_for_long_proof_ids(self):
        first = "PROOF:alloc1254-20260830:ARISSTO:CRD-MOV:0000010987"
        second = "PROOF:alloc1254-20260830:ARISSTO:CRD-MOV:0000011203"

        first_key = _attempt_idempotency_key(first, "run-1")
        second_key = _attempt_idempotency_key(second, "run-1")

        self.assertNotEqual(first_key, second_key)
        self.assertLessEqual(len(first_key), 50)
        self.assertEqual(first_key, _attempt_idempotency_key(first, "run-1"))
        self.assertLessEqual(len(_attempt_idempotency_key(first, None)), 50)

    def setUp(self):
        self.contract = LoanContract.load(CONFIG)
        # Existing lifecycle-writer fixtures omit Fineract's term-selection
        # response fields. The date and GL proof has dedicated tests below.
        term_guard = patch("arissto_sync.loans._verify_loan_term_account_contract")
        self.term_guard = term_guard.start()
        self.addCleanup(term_guard.stop)
        for name in ("_align_loan_expected_maturity", "_ensure_loan_term_account_selection"):
            guard = patch("arissto_sync.loans." + name, side_effect=lambda api, loan, *_: loan)
            guard.start()
            self.addCleanup(guard.stop)

    def test_contract_and_source_key_are_strict(self):
        self.assertEqual(canonical_source_key(" 123 "), 123)
        self.assertIsNone(canonical_source_key(None))
        for invalid in ("0", "-1", "1:2", "abc", ""):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                canonical_source_key(invalid)

        raw = json.loads(CONFIG.read_text(encoding="utf-8"))
        raw["source"]["loan_table"] = "CRD_CARTERA; DELETE"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "loans.json"
            path.write_text(json.dumps(raw), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Unsafe loans source table"):
                LoanContract.load(path)

        raw = json.loads(CONFIG.read_text(encoding="utf-8"))
        raw["identity"]["product_key"] = ["ID_EMPRESA", "ID_LINEA_CREDITO"]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "loans.json"
            path.write_text(json.dumps(raw), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "only ID_LINEA_CREDITO"):
                LoanContract.load(path)

    def target_resources(self):
        product = self.contract.raw["product_contract"]
        codes = set(product["accounting_gl_codes"].values())
        codes.update(product["portfolio_account_policy"]["reviewed_primary_gl_by_line"].values())
        codes.update(product["portfolio_account_policy"]["reviewed_long_gl_by_line"].values())
        codes.update(product["portfolio_account_policy"]["reviewed_short_interest_receivable_gl_by_line"].values())
        codes.update(product["portfolio_account_policy"]["reviewed_long_interest_receivable_gl_by_line"].values())
        codes.add(product["target_resources"]["debt_insurance_charge"]["income_or_liability_gl"])
        codes.add(product["target_resources"]["daily_mora_charge"]["income_or_liability_gl"])
        codes.add(product["target_resources"]["historical_debt_insurance_charge"]["income_or_liability_gl"])
        codes.add(product["target_resources"]["mobile_collection_fund_source_gl"])
        return {
            "gl_ids": {code: index + 100 for index, code in enumerate(sorted(codes))},
            "debt_insurance_charge_id": 8,
            "daily_mora_charge_id": 12,
            "historical_debt_insurance_charge_id": 10,
            "historical_penalty_charge_id": 11,
            "mobile_collection_payment_type_id": 9,
        }

    @staticmethod
    def product(line_id, line_type, name):
        return {
            "company_id": "001", "line_id": line_id, "line_type": line_type,
            "line_code": line_id, "line_name": name,
        }

    @staticmethod
    def loan(loan_id, line_id):
        return {"ID_CREDITO": loan_id, "line_id": line_id, "company_id": "001"}

    @staticmethod
    def api_product(payload, identifier=90):
        response = dict(payload)
        response["id"] = identifier
        response["currency"] = {
            "code": payload["currencyCode"], "decimalPlaces": payload["digitsAfterDecimal"],
            "inMultiplesOf": payload["inMultiplesOf"],
        }
        for field in (
            "repaymentFrequencyType", "interestRateFrequencyType", "amortizationType", "interestType",
            "interestCalculationPeriodType", "accountingRule", "daysInMonthType", "daysInYearType",
        ):
            response[field] = {"id": payload[field]}
        if payload["isInterestRecalculationEnabled"]:
            response["interestRecalculationData"] = {
                "interestRecalculationCompoundingType": {"id": payload["interestRecalculationCompoundingMethod"]},
                "rescheduleStrategyType": {"id": payload["rescheduleStrategyMethod"]},
                "recalculationRestFrequencyType": {"id": payload["recalculationRestFrequencyType"]},
                "recalculationRestFrequencyInterval": payload["recalculationRestFrequencyInterval"],
                "preClosureInterestCalculationStrategy": {"id": payload["preClosureInterestCalculationStrategy"]},
                "isArrearsBasedOnOriginalSchedule": payload["isArrearsBasedOnOriginalSchedule"],
            }
        response["loanScheduleType"] = {"code": payload["loanScheduleType"]}
        response["loanScheduleProcessingType"] = {"code": payload["loanScheduleProcessingType"]}
        response["accountingMappings"] = {
            response_key: {"id": payload[parameter]}
            for parameter, response_key in ACCOUNTING_RESPONSE_KEYS.items()
        }
        response["paymentChannelToFundSourceMappings"] = [{
            "paymentType": {"id": item["paymentTypeId"]},
            "fundSourceAccount": {"id": item["fundSourceAccountId"]},
        } for item in payload["paymentChannelToFundSourceMappings"]]
        response["feeToIncomeAccountMappings"] = [{
            "charge": {"id": item["chargeId"]}, "incomeAccount": {"id": item["incomeAccountId"]},
        } for item in payload["feeToIncomeAccountMappings"]]
        response["penaltyToIncomeAccountMappings"] = [{
            "charge": {"id": item["chargeId"]}, "incomeAccount": {"id": item["incomeAccountId"]},
        } for item in payload["penaltyToIncomeAccountMappings"]]
        return response

    def lifecycle_fixture(self):
        loan = {
            "ID_CREDITO": 2068, "company_id": "001", "line_id": "00010",
            "client_source_key": "0000000832", "source_state": "1", "loan_type": "001",
            "slu_id": 5, "application_id": "42", "account_executive_id": "00012",
            "promoter_id": "00037", "collections_manager_id": None,
            "MONTO_APROBADO": "350.00", "MONTO_DESEMBOLSADO": "350.00",
            "PORC_INTERES_APROBADO": "84.00", "NO_CUOTAS_APROBADO": 2,
            "ID_FRECUENCIA": 15, "FECHA_OTORGAMIENTO": "2026-06-11",
            "FECHA_VENCIMIENTO": "2026-07-11",
            "ULTIMO_SALDO": "342.00", "SALDO_INTERES": "1.90",
            "SALDO_INTERES_PENDIENTE": "0", "SALDO_MORA": "0",
            "SALDO_SEGURO": "0.10", "SALDO_RECARGOS": "0", "SALDO_TOTAL": "344.00",
        }
        lifecycle = {
            "application": {
                "FECHA_SOLICITUD": "2026-06-10", "FECHA_APROBADO": "2026-06-11",
                "FECHA_RESOLUCION": None, "FECHA_DESEMBOLSO": "2026-06-11",
                "FECHA_PACTADA": None, "FECHA_FIRMA": None,
            },
            "schedule": [
                {"NO_CUOTA": 1, "FECHA_PAGO": "2026-06-26", "MONTO_CAPITAL": "175",
                 "MONTO_INTERES": "12", "MONTO_OTROS": "0.10", "MONTO_APORTACION": 0,
                 "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
                {"NO_CUOTA": 2, "FECHA_PAGO": "2026-07-11", "MONTO_CAPITAL": "175",
                 "MONTO_INTERES": "6", "MONTO_OTROS": "0.10", "MONTO_APORTACION": 0,
                 "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            ],
            "movements": [
                {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "100", "CODIGO_SISTEMA": 4,
                 "ID_TRANSACCION": "00002", "REVERSION": "", "FECHA_OPERACION": "2026-06-11",
                 "MONTO": "350", "MONTO_CAPITAL": "350"},
                {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "101", "CODIGO_SISTEMA": 14,
                 "ID_TRANSACCION": "00011", "REVERSION": "", "FECHA_OPERACION": "2026-06-20",
                 "MONTO": "10", "MONTO_CAPITAL": "8", "MONTO_INTERES": "1.90",
                "MONTO_SEGURO": "0.10"},
            ],
            "charge_details": [{
                "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "101",
                "ID_RECARGO_CARTERA": 7001, "ID_PAGOS": "0001",
                "MONTO_COBRADO": "0.10", "NOMBRE_CARGO": "SEGURO DE DEUDA",
                "ID_TIPO_CARGO": 2,
            }],
        }
        product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, product, self.target_resources())
        target = {
            "resources": self.target_resources(),
            "clients": {"0000000832": {"id": 900, "status": 300, "office_id": 1}},
            "staff": {"001:00037": {
                "id": 40, "active": True, "loan_officer": True, "office_id": 1,
            }, "001:00012": {
                "id": 41, "active": True, "loan_officer": False, "office_id": 1,
            }},
        }
        return loan, lifecycle, target, payload

    @staticmethod
    def property_collateral():
        return {
            "ID_SOLICITUD_GARANTIA": 77,
            "type_id": "002", "subtype_id": "002",
            "DESCRIPCION": "Casa de habitación",
            "PROPIEDAD_SOLICITANTE": "1", "RELACION_PROPIETARIO": None,
            "DESCRIPCION_INMUEBLE": "Vivienda de concreto",
            "DIRECCION": "Sensitive source address",
            "MATRICULA_INMUEBLE": "M-123", "NATURALEZA": "URBANA",
            "AREA": "120.50", "DERECHO_PROPIEDAD": "PLENO",
            "GRAVAMENES": "0", "EMBARGO_JUDICIAL": "0",
            "SOLVENCIA_MUNICIPAL": "SOLVENTE",
            "FECHA_VALUO": "2026-08-12", "VALUO_TOTAL": "500.00",
            "VALUO_TERRENO": "200.00", "VALUO_CONSTRUCCION": "300.00",
            "PERITO_VALUADOR": "Migration appraiser",
        }

    @staticmethod
    def calculated_schedule(lifecycle):
        schedule = lifecycle["schedule"]
        return {
            "totalPrincipalExpected": sum(Decimal(row["principal"]) for row in schedule),
            "totalInterestCharged": sum(Decimal(row["interest"]) for row in schedule),
            "periods": [
                {
                    "period": row["number"],
                    "dueDate": [int(value) for value in row["due_date"].split("-")],
                    "principalDue": row["principal"],
                    "interestDue": row["interest"],
                }
                for row in schedule
            ],
        }

    def test_lifecycle_plan_freezes_source_maturity_and_366_day_account_boundary(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["FECHA_VENCIMIENTO"] = "2027-06-12"
        short = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        selected = short["lifecycle"]["term_account_contract"]
        self.assertEqual(selected["term_days"], 366)
        self.assertEqual(selected["classification"], "short")
        self.assertEqual(selected["portfolio_account_id"], payload["loanPortfolioAccountId"])
        self.assertEqual(selected["interest_receivable_account_id"], payload["receivableInterestAccountId"])

        loan["FECHA_VENCIMIENTO"] = "2027-06-13"
        long = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        selected = long["lifecycle"]["term_account_contract"]
        self.assertEqual(selected["term_days"], 367)
        self.assertEqual(selected["classification"], "long")
        self.assertEqual(selected["portfolio_account_id"], payload["longTermLoanPortfolioAccountId"])
        self.assertEqual(selected["interest_receivable_account_id"], payload["longTermInterestReceivableAccountId"])

        loan.pop("FECHA_VENCIMIENTO")
        missing = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertIn("missing_source_contractual_maturity", missing["quarantine_reasons"])

    def test_undisbursed_approved_loan_defers_maturity_proof_until_it_has_a_contract(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["source_state"] = "2"
        loan.pop("FECHA_VENCIMIENTO")
        lifecycle["movements"] = []
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertNotIn("missing_source_contractual_maturity", built["quarantine_reasons"])
        self.assertTrue(built["lifecycle"]["source_maturity_pending"])
        self.assertIsNone(built["lifecycle"]["term_account_contract"])

    def test_header_schedule_maturity_variance_must_not_cross_account_boundary(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["FECHA_VENCIMIENTO"] = "2027-06-12"
        lifecycle["schedule"][-1]["FECHA_PAGO"] = "2027-06-10"
        same_class = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(
            same_class["lifecycle"]["term_account_contract"]["maturity_date_policy"],
            "class-equivalent-source-schedule-variance",
        )
        self.assertNotIn("source_schedule_maturity_crosses_account_boundary", same_class["quarantine_reasons"])
        lifecycle["schedule"][-1]["FECHA_PAGO"] = "2027-06-13"
        crosses = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertIn("source_schedule_maturity_crosses_account_boundary", crosses["quarantine_reasons"])

    def test_lifecycle_plan_freezes_ordered_events_and_outstanding_balances(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        result = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload, migration_cutover_date="2026-08-31"
        )

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual([event["role"] for event in frozen["events"]],
                         ["disbursement", "mobile-collection-repayment"])
        self.assertEqual(frozen["events"][1]["payment_type_id"], 9)
        self.assertEqual(frozen["events"][1]["allocation"], {
            "principal": "8.00", "interest": "1.90", "penalty": "0.00", "fee": "0.10",
        })
        self.assertEqual(frozen["application_payload"]["charges"], [])
        self.assertEqual(frozen["events"][1]["historical_insurance_charges"], [{
            "source_charge_id": "7001", "source_payment_id": "0001",
            "external_id": "ARISSTO:CRD-INS:7001:101:0001", "charge_id": 10,
            "amount": "0.10", "due_date": "2026-06-20",
        }])
        self.assertEqual(frozen["cutover_insurance_charge"], {
            "external_id": "ARISSTO:CRD-INS-CUTOVER:2068", "charge_id": 10,
            "amount": "0.10", "due_date": "2026-06-20",
            "classification": "source_insurance_cutover_outstanding",
        })
        self.assertEqual(frozen["recurring_insurance_charge"], {
            "external_id": "ARISSTO:CRD-INS-FUTURE:2068", "charge_id": 8,
            "amount": "0.06", "submitted_on_date": "2026-08-31",
            "classification": "post_migration_recurring_debt_insurance",
        })
        self.assertEqual(frozen["expected"]["principal_balance"], "342.00")
        self.assertEqual(frozen["expected"]["total_outstanding"], "344.00")
        self.assertIsNone(frozen["legacy_timeline"])
        self.assertEqual(len(result["lifecycle_hash"]), 64)

    def test_collateral_contract_freezes_safe_summary_and_runtime_payload(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["collaterals"] = [self.property_collateral()]

        summaries, runtime, quarantines = _collateral_runtime_contract(
            self.contract, loan, lifecycle,
        )

        self.assertEqual(quarantines, [])
        self.assertEqual(summaries[0]["asset_external_id"], "ARISSTO:CRD-GUAR:77")
        self.assertEqual(summaries[0]["valuation_external_id"], "ARISSTO:CRD-VAL:77")
        self.assertNotIn("Sensitive source address", json.dumps(summaries))
        self.assertEqual(runtime[0]["asset"]["property"]["address"], "Sensitive source address")
        self.assertEqual(runtime[0]["valuation"]["status"], "FINAL")

    def test_collateral_missing_date_and_undercoverage_are_allowed(self):
        loan, lifecycle, _target, _payload = self.lifecycle_fixture()
        collateral = self.property_collateral()
        collateral["FECHA_VALUO"] = None
        collateral["VALUO_TOTAL"] = "100.00"
        lifecycle["collaterals"] = [collateral]

        summaries, runtime, quarantines = _collateral_runtime_contract(
            self.contract, loan, lifecycle,
        )

        self.assertEqual(quarantines, [])
        self.assertIsNone(summaries[0]["valuation_date"])
        self.assertIsNone(runtime[0]["valuation"]["valuationDate"])

    def test_collateral_non_positive_value_is_allowed(self):
        loan, lifecycle, _target, _payload = self.lifecycle_fixture()
        collateral = self.property_collateral()
        collateral["VALUO_TOTAL"] = "0.00"
        lifecycle["collaterals"] = [collateral]

        summaries, runtime, quarantines = _collateral_runtime_contract(
            self.contract, loan, lifecycle,
        )

        self.assertEqual(quarantines, [])
        self.assertEqual(summaries[0]["total_value"], "0.00")
        self.assertEqual(runtime[0]["valuation"]["totalValue"], "0.00")

    def test_collateral_plan_adds_internal_product_dependency_without_sensitive_payload(self):
        loan, lifecycle, target, _payload = self.lifecycle_fixture()
        lifecycle["collaterals"] = [self.property_collateral()]
        product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        target.update({
            "products": {"00010": None}, "crosswalks": {}, "loans": {},
            "collateral_product": None,
        })
        settings = SimpleNamespace(
            source=SimpleNamespace(), target=SimpleNamespace(fingerprint="target"),
        )

        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [loan], [product], target,
                source_lifecycles={2068: lifecycle}, migration_cutover_date="2026-08-31",
            )

        self.assertEqual(plan["actions"][0]["source_key"], "collateral-product:arissto")
        self.assertEqual(plan["actions"][0]["payload"]["name"], "Credesal Garantía de Crédito")
        loan_action = next(row for row in plan["actions"] if row["source_key"] == "loan:2068")
        self.assertIn("collateral-product:arissto", loan_action["depends_on"])
        self.assertNotIn("Sensitive source address", json.dumps(plan))

    def test_legacy_collateral_product_is_detected_before_creating_a_duplicate(self):
        api = MagicMock()
        api.request.return_value = [{"id": 12, "name": "ARISSTO-COLLATERAL"}]
        product = _find_collateral_product(api, self.contract)
        self.assertEqual(product["id"], 12)

    def test_client_collateral_creation_is_recoverable_by_asset_external_id(self):
        loan, lifecycle, _target, _payload = self.lifecycle_fixture()
        lifecycle["collaterals"] = [self.property_collateral()]
        _summaries, runtime, _quarantines = _collateral_runtime_contract(
            self.contract, loan, lifecycle,
        )
        action = {
            "external_id": "ARISSTO:CRD:2068",
            "lifecycle": {"application_payload": {"clientId": 900}},
            "_runtime_collaterals": runtime,
        }
        api = MagicMock()
        created = False

        def request(method, path, payload=None, **_kwargs):
            nonlocal created
            if method == "POST":
                created = True
                return {"resourceId": 55}
            if path == "clients/900/collaterals":
                return [{"id": 55}] if created else []
            if path.endswith("/asset"):
                return {"id": 70, "clientCollateralId": 55, **runtime[0]["asset"]}
            if path.endswith("/valuations"):
                return [{"id": 80, "assetId": 70, **runtime[0]["valuation"]}]
            raise AssertionError((method, path, payload))

        api.request.side_effect = request
        first = _ensure_loan_collaterals(api, action, 12, "run-1")
        second = _ensure_loan_collaterals(api, action, 12, "run-2")

        self.assertEqual(first, second)
        self.assertEqual(first, [{"clientCollateralId": 55, "quantity": "1.00", "valuationId": 80}])
        post_calls = [call for call in api.request.call_args_list if call.args[0] == "POST"]
        self.assertEqual(len(post_calls), 1)
        self.assertEqual(post_calls[0].args[2]["collateralId"], 12)

    def test_existing_loan_collateral_backfill_only_fills_empty_set(self):
        expected = [
            {"clientCollateralId": 55, "quantity": "1.00", "valuationId": 80},
            {"clientCollateralId": 56, "quantity": "1.00", "valuationId": 81},
        ]
        loan = {"id": 522, "collateral": []}
        refreshed = {"id": 522, "collateral": expected}
        api = MagicMock()
        api.request.side_effect = [{"resourceId": 90}, {"resourceId": 91}, refreshed]

        result = _ensure_existing_loan_collateral_attachments(
            api, loan, expected, "ARISSTO:CRD:901", "run-1",
        )

        self.assertEqual(result, refreshed)
        posts = [row for row in api.request.call_args_list if row.args[0] == "POST"]
        self.assertEqual(len(posts), 2)
        self.assertEqual(posts[0].args[1], "loan-collateral-management/522")
        self.assertEqual(posts[0].kwargs["query"], {"command": "sourceExactAttach"})

    def test_existing_loan_collateral_backfill_refuses_nonempty_mismatch(self):
        expected = [{"clientCollateralId": 55, "quantity": "1.00", "valuationId": 80}]
        loan = {
            "id": 522,
            "collateral": [{"clientCollateralId": 99, "quantity": "1.00", "valuationId": 98}],
        }
        api = MagicMock()

        with self.assertRaisesRegex(RuntimeError, "existing_loan_collateral_contract_conflict"):
            _ensure_existing_loan_collateral_attachments(
                api, loan, expected, "ARISSTO:CRD:901", "run-1",
            )

        api.request.assert_not_called()

    def test_lifecycle_plan_does_not_create_insurance_charge_for_reversal(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        original = lifecycle["movements"][-1]
        original.update({
            "CODIGO_SISTEMA": 4, "ID_TRANSACCION": "00001", "REVERSION": "1",
        })
        lifecycle["movements"].append({
            **original,
            "ID_MOVIMIENTO_CARTERA": "102",
            "ID_TRANSACCION": "00004",
            "REVERSION": "",
        })
        lifecycle["charge_details"].append({
            **lifecycle["charge_details"][0],
            "ID_MOVIMIENTO_CARTERA": "102",
            "ID_RECARGO_CARTERA": 7002,
            "ID_PAGOS": "0002",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        reversal = next(event for event in result["lifecycle"]["events"] if event["role"] == "repayment-reversal")
        self.assertNotIn("historical_insurance_charges", reversal)

    def test_legacy_insurance_uses_typed_detail_when_monto_seguro_is_empty(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["movements"][-1]["MONTO_SEGURO"] = "0.00"
        lifecycle["movements"][-1]["MONTO_OTROS"] = "0.10"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(result["lifecycle"]["events"][-1]["allocation"]["fee"], "0.10")

    def test_insurance_component_without_typed_detail_is_quarantined(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["charge_details"] = []

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("insurance_detail_missing:101", result["quarantine_reasons"])

    def test_refunded_cash_uses_applied_amount_without_changing_components(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        movement = lifecycle["movements"][-1]
        movement.update({"MONTO": "10.50", "MONTO_PAGADO": "10.00", "REINTEGRO_MONTO": "0.50"})

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        event = result["lifecycle"]["events"][-1]
        self.assertEqual(event["amount"], "10.00")
        self.assertEqual(event["source_gross_amount"], "10.50")
        self.assertEqual(event["source_refund_amount"], "0.50")
        self.assertEqual(event["amount_classification"], "source-applied-amount-after-refund")

    def test_fully_refunded_collection_is_not_posted_as_a_loan_payment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        movement = lifecycle["movements"][-1]
        movement.update({
            "MONTO": "20.00", "MONTO_PAGADO": "0.00", "REINTEGRO_MONTO": "20.00",
            "MONTO_CAPITAL": "0.00", "MONTO_INTERES": "0.00", "MONTO_SEGURO": "0.00",
        })
        lifecycle["charge_details"] = []

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual([event["role"] for event in result["lifecycle"]["events"]], ["disbursement"])
        self.assertEqual(result["lifecycle"]["refunded_unapplied_movements"], [{
            "source_movement_id": "101", "source_transaction": "14:00011",
            "gross_amount": "20.00", "refund_amount": "20.00",
            "classification": "fully-refunded-unapplied-collection",
        }])

    def test_verified_legacy_other_balance_becomes_historical_insurance_fee(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        movement = lifecycle["movements"][-1]
        movement.update({
            "MONTO_SEGURO": "0.00", "MONTO_OTROS": "0.10",
            "LEGACY_OTHER_PRE_BALANCE": "0.10", "LEGACY_OTHER_POST_BALANCE": "0.00",
            "LEGACY_OTHER_PRE_PAID": "0.00", "LEGACY_OTHER_POST_PAID": "0.10",
            "LEGACY_OTHER_INSURANCE_LEDGER_COUNT": 1,
        })
        lifecycle["charge_details"] = []

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        event = result["lifecycle"]["events"][-1]
        self.assertEqual(event["allocation"]["fee"], "0.10")
        self.assertEqual(event["historical_insurance_charges"], [{
            "source_charge_id": None, "source_payment_id": None,
            "external_id": "ARISSTO:CRD-INS-LEGACY:101", "charge_id": 10,
            "amount": "0.10", "due_date": "2026-06-20",
            "classification": "legacy-other-balance-confirmed-as-debt-insurance",
        }])

    def test_unproved_legacy_other_is_not_silently_mapped(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        movement = lifecycle["movements"][-1]
        movement.update({"MONTO_SEGURO": "0.00", "MONTO_OTROS": "0.10"})
        lifecycle["charge_details"] = []

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("component_residual:101", result["quarantine_reasons"])
        self.assertEqual(result["lifecycle"]["events"][-1]["allocation"]["fee"], "0.00")

    def test_reversed_manual_adjusted_payment_pair_is_discarded(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["charge_details"] = []
        lifecycle["movements"] = [lifecycle["movements"][0], {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "101", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00013", "REVERSION": "1", "FECHA_OPERACION": "2026-06-20",
            "MONTO": "1.00", "MONTO_CAPITAL": "1.00", "MONTO_INTERES": "1.00",
        }, {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00004", "REVERSION": "", "FECHA_OPERACION": "2026-06-21",
            "MONTO": "1.00", "MONTO_CAPITAL": "1.00", "MONTO_INTERES": "1.00",
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual([event["role"] for event in result["lifecycle"]["events"]], ["disbursement"])
        self.assertEqual(result["lifecycle"]["discarded_manual_adjustments"], [{
            "original_movement_id": "101", "reversal_movement_id": "102",
            "classification": "paired-reversed-manual-adjusted-payment",
        }])

    def test_late_approval_uses_general_compatibility_rule_and_preserves_provenance(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 9999
        lifecycle["application"]["FECHA_APROBADO"] = "2026-07-01"
        lifecycle["application"]["FECHA_RESOLUCION"] = "2026-07-02"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["approval_payload"]["approvedOnDate"], "2026-06-11")
        self.assertEqual(frozen["legacy_timeline"], {
            "source_submitted_on": "2026-06-10",
            "source_approved_on": "2026-07-01",
            "source_resolution_on": "2026-07-02",
            "source_disbursed_on": "2026-06-11",
            "effective_approved_on": "2026-06-11",
            "classification": "legacy-late-approval-stamp",
        })

    def test_pre_client_activation_application_stamp_uses_activation_and_preserves_provenance(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        target["clients"]["0000000832"]["activation_date"] = "2026-06-11"
        lifecycle["application"]["FECHA_APROBADO"] = "2026-06-10"
        lifecycle["application"]["FECHA_RESOLUCION"] = "2026-06-10"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["submittedOnDate"], "2026-06-11")
        self.assertEqual(frozen["approval_payload"]["approvedOnDate"], "2026-06-11")
        self.assertEqual(frozen["legacy_timeline"], {
            "source_submitted_on": "2026-06-10",
            "source_approved_on": "2026-06-10",
            "source_resolution_on": "2026-06-10",
            "source_disbursed_on": "2026-06-11",
            "effective_approved_on": "2026-06-11",
            "classification": "legacy-pre-client-activation-application-stamp",
        })

    def test_client_activation_after_disbursement_is_an_explicit_upstream_prerequisite(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        target["clients"]["0000000832"]["activation_date"] = "2026-06-12"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "target_client_activation_after_effective_disbursement",
            result["quarantine_reasons"],
        )
        self.assertIsNone(result["lifecycle"]["legacy_timeline"])

    def test_pre_client_activation_compatibility_rejects_prior_financial_movement(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        target["clients"]["0000000832"]["activation_date"] = "2026-06-11"
        lifecycle["application"]["FECHA_APROBADO"] = "2026-06-10"
        lifecycle["movements"].insert(0, {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "99", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00001", "REVERSION": "", "FECHA_OPERACION": "2026-06-10",
            "MONTO": "1", "MONTO_CAPITAL": "1",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "invalid_target_client_activation_date_order",
            result["quarantine_reasons"],
        )
        self.assertIsNone(result["lifecycle"]["legacy_timeline"])

    def test_late_approval_with_prior_financial_movement_stays_quarantined(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["application"]["FECHA_APROBADO"] = "2026-07-01"
        lifecycle["movements"].insert(0, {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "99", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00001", "REVERSION": "", "FECHA_OPERACION": "2026-06-10",
            "MONTO": "1", "MONTO_CAPITAL": "1",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("invalid_source_application_date_order", result["quarantine_reasons"])
        self.assertIsNone(result["lifecycle"]["legacy_timeline"])

    def test_late_approval_without_post_disbursement_first_due_stays_quarantined(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["application"]["FECHA_APROBADO"] = "2026-07-01"
        lifecycle["schedule"][0]["FECHA_PAGO"] = "2026-06-11"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("invalid_source_application_date_order", result["quarantine_reasons"])
        self.assertIsNone(result["lifecycle"]["legacy_timeline"])

    def test_legacy_timeline_reconciliation_accepts_fineract_date_arrays(self):
        expected = {
            "source_submitted_on": "2023-03-21",
            "source_approved_on": "2023-05-25",
            "source_resolution_on": "2023-05-25",
            "source_disbursed_on": "2023-03-30",
            "effective_approved_on": "2023-03-30",
            "classification": "legacy-late-approval-stamp",
        }
        actual = {
            "source_submitted_on": [2023, 3, 21],
            "source_approved_on": [2023, 5, 25],
            "source_resolution_on": [2023, 5, 25],
            "source_disbursed_on": [2023, 3, 30],
            "effective_approved_on": [2023, 3, 30],
            "classification": "legacy-late-approval-stamp",
        }

        self.assertEqual(_loan_legacy_timeline_differences(expected, actual), [])
        actual["effective_approved_on"] = [2023, 3, 31]
        self.assertEqual(
            _loan_legacy_timeline_differences(expected, actual),
            ["effective_approved_on"],
        )

    def test_inclusive_first_accrual_day_is_derived_from_schedule_signature(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 9999
        loan["ID_FRECUENCIA"] = 30
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2026-07-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "24.97", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2026-08-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "12.48", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["interestChargedFromDate"], "2026-06-10")
        self.assertEqual(frozen["application_payload"]["daysInYearType"], 365)
        self.assertEqual(frozen["first_accrual_day_policy"], {
            "classification": "legacy-inclusive-first-accrual-day",
            "interest_charged_from_date": "2026-06-10",
            "days_in_year_type": 365,
            "source_origin_date": "2026-06-11",
            "first_due_date": "2026-07-11",
            "first_interest": "24.97",
        })

    def test_line_00010_inclusive_accrual_preserves_earlier_financial_disbursement(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 28, "ID_FRECUENCIA": 30,
            "MONTO_APROBADO": "500.00", "MONTO_DESEMBOLSADO": "500.00",
            "PORC_INTERES_APROBADO": "60.00", "FECHA_OTORGAMIENTO": "2023-04-29",
        })
        lifecycle["application"].update({
            "FECHA_SOLICITUD": "2023-04-28", "FECHA_APROBADO": "2023-04-28",
            "FECHA_DESEMBOLSO": "2023-04-28",
        })
        lifecycle["movements"] = [{
            **lifecycle["movements"][0], "ID_CREDITO": 28,
            "FECHA_OPERACION": "2023-04-28", "MONTO": "500.00", "MONTO_CAPITAL": "500.00",
        }]
        lifecycle["charge_details"] = []
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2023-05-29", "MONTO_CAPITAL": "73.03",
             "MONTO_INTERES": "25.48", "MONTO_OTROS": "0.31", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2023-06-29", "MONTO_CAPITAL": "76.75",
             "MONTO_INTERES": "21.76", "MONTO_OTROS": "0.31", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("ambiguous_first_accrual_day_signature", result["quarantine_reasons"])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["expectedDisbursementDate"], "2023-04-29")
        self.assertEqual(frozen["approval_payload"]["expectedDisbursementDate"], "2023-04-29")
        self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["application_payload"])
        self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["approval_payload"])
        self.assertEqual(next(event["date"] for event in frozen["events"] if event["role"] == "disbursement"), "2023-04-28")
        self.assertEqual(frozen["application_payload"]["interestChargedFromDate"], "2023-04-28")
        self.assertEqual(frozen["application_payload"]["daysInYearType"], 365)
        self.assertEqual(
            frozen["first_accrual_day_policy"]["classification"],
            "legacy-inclusive-first-accrual-day",
        )

    def test_line_00010_inclusive_accrual_keeps_three_day_early_disbursement(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 39, "ID_FRECUENCIA": 30,
            "MONTO_APROBADO": "500.00", "MONTO_DESEMBOLSADO": "500.00",
            "PORC_INTERES_APROBADO": "60.00", "FECHA_OTORGAMIENTO": "2023-05-15",
        })
        lifecycle["application"].update({
            "FECHA_SOLICITUD": "2023-05-05", "FECHA_APROBADO": "2023-05-12",
            "FECHA_DESEMBOLSO": "2023-05-12",
        })
        lifecycle["movements"] = [{
            **lifecycle["movements"][0], "ID_CREDITO": 39,
            "FECHA_OPERACION": "2023-05-12", "MONTO": "500.00", "MONTO_CAPITAL": "500.00",
        }]
        lifecycle["charge_details"] = []
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2023-06-15", "MONTO_CAPITAL": "42.70",
             "MONTO_INTERES": "26.30", "MONTO_OTROS": "0.31", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2023-07-15", "MONTO_CAPITAL": "46.61",
             "MONTO_INTERES": "22.55", "MONTO_OTROS": "0.31", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("ambiguous_first_accrual_day_signature", result["quarantine_reasons"])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["expectedDisbursementDate"], "2023-05-15")
        self.assertEqual(frozen["approval_payload"]["expectedDisbursementDate"], "2023-05-15")
        self.assertEqual(next(event["date"] for event in frozen["events"] if event["role"] == "disbursement"), "2023-05-12")
        self.assertEqual(frozen["application_payload"]["interestChargedFromDate"], "2023-05-14")
        self.assertEqual(frozen["application_payload"]["daysInYearType"], 365)

    def test_line_00001_one_day_early_disbursement_anchors_first_accrual(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 3,
            "line_id": "00001",
            "ID_FRECUENCIA": 30,
            "MONTO_APROBADO": "500.00",
            "MONTO_DESEMBOLSADO": "500.00",
            "PORC_INTERES_APROBADO": "60.00",
            "FECHA_OTORGAMIENTO": "2023-03-23",
            "FECHA_VENCIMIENTO": "2023-05-23",
        })
        lifecycle["application"].update({
            "FECHA_SOLICITUD": "2023-03-21",
            "FECHA_APROBADO": "2023-03-22",
            "FECHA_DESEMBOLSO": "2023-03-22",
        })
        lifecycle["movements"][0].update({
            "ID_CREDITO": 3,
            "FECHA_OPERACION": "2023-03-22",
            "MONTO": "500.00",
            "MONTO_CAPITAL": "500.00",
        })
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2023-04-23", "MONTO_CAPITAL": "30.11",
             "MONTO_INTERES": "26.30", "MONTO_OTROS": "0.29", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2023-05-23", "MONTO_CAPITAL": "33.24",
             "MONTO_INTERES": "23.17", "MONTO_OTROS": "0.29", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        frozen = result["lifecycle"]
        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(frozen["application_payload"]["interestChargedFromDate"], "2023-03-22")
        self.assertEqual(frozen["application_payload"]["daysInYearType"], 365)
        self.assertEqual(frozen["first_accrual_day_policy"], {
            "classification": "effective-disbursement-first-accrual-day",
            "interest_charged_from_date": "2023-03-22",
            "days_in_year_type": 365,
            "source_origin_date": "2023-03-23",
            "effective_disbursement_date": "2023-03-22",
            "first_due_date": "2023-04-23",
            "first_interest": "26.30",
        })

    def test_line_00001_accrual_near_match_fails_closed(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "line_id": "00001",
            "ID_FRECUENCIA": 30,
            "MONTO_APROBADO": "500.00",
            "PORC_INTERES_APROBADO": "60.00",
            "FECHA_OTORGAMIENTO": "2023-03-23",
        })
        lifecycle["application"]["FECHA_DESEMBOLSO"] = "2023-03-22"
        lifecycle["movements"][0]["FECHA_OPERACION"] = "2023-03-22"
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2023-04-23", "MONTO_CAPITAL": "30.11",
             "MONTO_INTERES": "26.30", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2023-05-23", "MONTO_CAPITAL": "33.24",
             "MONTO_INTERES": "23.16", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("ambiguous_first_accrual_day_signature", result["quarantine_reasons"])
        self.assertNotIn("interestChargedFromDate", result["lifecycle"]["application_payload"])

    def test_ordinary_line_00001_schedule_does_not_enter_early_disbursement_classifier(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({"line_id": "00001", "ID_FRECUENCIA": 30})

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("ambiguous_first_accrual_day_signature", result["quarantine_reasons"])
        self.assertIsNone(result["lifecycle"]["first_accrual_day_policy"])
        self.assertNotIn("interestChargedFromDate", result["lifecycle"]["application_payload"])

    def test_exclusive_first_accrual_day_is_retained_as_normal_control(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_FRECUENCIA"] = 30
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2026-07-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "24.16", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2026-08-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "12.48", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertNotIn("interestChargedFromDate", frozen["application_payload"])
        self.assertEqual(frozen["first_accrual_day_policy"], {
            "classification": "normal-exclusive-first-accrual-day",
        })

    def test_contractual_origin_anchor_selects_active_source_exact_writer(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2026-07-01", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "16.11", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2026-07-16", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "6.04", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        frozen = result["lifecycle"]
        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(frozen["schedule_writer"], "fineract-source-exact-active-schedule-v1")
        self.assertEqual(frozen["contractual_schedule_anchor_policy"], {
            "classification": "source-exact-contractual-origin-anchor",
            "contractual_schedule_start_date": "2026-06-11",
            "native_nominal_schedule_start_date": "2026-06-16",
        })

    def test_adjustment_history_excludes_contractual_anchor_rule(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["schedule_adjustment_summary"] = {"adjustment_count": 1}
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2026-07-01", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "16.11", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2026-07-16", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "6.04", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        frozen = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )["lifecycle"]

        self.assertIsNone(frozen["contractual_schedule_anchor_policy"])
        self.assertEqual(frozen["schedule_writer"], "fineract-variable-installments-v1")

    def test_reviewed_active_manual_schedule_selects_source_exact_import(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 479,
            "ID_FRECUENCIA": 30,
            "NO_CUOTAS_APROBADO": 5,
            "FECHA_OTORGAMIENTO": "2026-06-11",
        })
        lifecycle["schedule_adjustment_summary"] = {"adjustment_count": 2}
        lifecycle["schedule"] = [
            {
                "NO_CUOTA": number,
                "FECHA_PAGO": f"2026-{6 + number:02d}-11",
                "MONTO_CAPITAL": "70.00",
                "MONTO_INTERES": format(Decimal("12.00") - number, "f"),
                "MONTO_OTROS": "0.10",
                "MONTO_APORTACION": 0,
                "ID_REESTRUCTURACION": None,
                "CUOTA_DIFERIDA": 0,
            }
            for number in range(1, 6)
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["schedule_writer"], "fineract-source-exact-active-schedule-v1")
        self.assertEqual(
            frozen["active_manual_schedule_import_policy"],
            {
                "classification": "reviewed-active-manual-schedule-import",
                "expected_line_id": "00010",
                "expected_source_state": "1",
                "expected_adjustment_count": 2,
                "expected_schedule_rows": 5,
                "schedule_writer": "fineract-source-exact-active-schedule-v1",
                "contractual_schedule_start_date": "2026-06-11",
            },
        )

    def test_reviewed_active_manual_schedule_signature_drift_fails_closed(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 479,
            "ID_FRECUENCIA": 30,
            "NO_CUOTAS_APROBADO": 5,
            "FECHA_OTORGAMIENTO": "2026-06-11",
        })
        lifecycle["schedule_adjustment_summary"] = {"adjustment_count": 1}
        lifecycle["schedule"] = [
            {
                "NO_CUOTA": number,
                "FECHA_PAGO": f"2026-{6 + number:02d}-11",
                "MONTO_CAPITAL": "70.00",
                "MONTO_INTERES": "1.00",
                "MONTO_OTROS": "0.10",
                "MONTO_APORTACION": 0,
                "ID_REESTRUCTURACION": None,
                "CUOTA_DIFERIDA": 0,
            }
            for number in range(1, 6)
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "active_manual_schedule_import_signature_mismatch",
            result["quarantine_reasons"],
        )
        self.assertIsNone(result["lifecycle"]["active_manual_schedule_import_policy"])
        self.assertEqual(result["lifecycle"]["schedule_writer"], "fineract-variable-installments-v1")

    def test_reviewed_active_manual_terminal_charge_row_is_provenance_not_installment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 1738,
            "ID_FRECUENCIA": 30,
            "NO_CUOTAS_APROBADO": 19,
            "MONTO_APROBADO": "350.00",
            "MONTO_DESEMBOLSADO": "350.00",
            "FECHA_OTORGAMIENTO": "2026-01-11",
            "FECHA_VENCIMIENTO": "2027-07-11",
        })
        lifecycle["schedule_adjustment_summary"] = {"adjustment_count": 2}
        lifecycle["schedule"] = [
            {
                "NO_CUOTA": number,
                "FECHA_PAGO": (
                    f"2026-{number + 1:02d}-11" if number <= 11
                    else f"2027-{number - 11:02d}-11"
                ),
                "MONTO_CAPITAL": "19.44" if number < 18 else "19.52",
                "MONTO_INTERES": "1.00",
                "MONTO_OTROS": "0.10",
                "MONTO_APORTACION": 0,
                "ID_REESTRUCTURACION": None,
                "CUOTA_DIFERIDA": 0,
            }
            for number in range(1, 19)
        ] + [{
            "NO_CUOTA": 19,
            "FECHA_PAGO": "2027-09-11",
            "MONTO_CAPITAL": "0.00",
            "MONTO_INTERES": "0.00",
            "MONTO_OTROS": "0.10",
            "MONTO_APORTACION": 0,
            "ID_REESTRUCTURACION": None,
            "CUOTA_DIFERIDA": 0,
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(len(frozen["source_schedule_provenance"]), 19)
        self.assertEqual(len(frozen["schedule"]), 18)
        self.assertEqual(frozen["source_schedule_provenance"][-1]["other"], "0.10")
        self.assertEqual(frozen["schedule"][-1]["number"], 18)
        self.assertEqual(frozen["application_payload"]["numberOfRepayments"], 18)
        self.assertEqual(frozen["application_payload"]["loanTermFrequency"], 18)

    def test_active_source_exact_writer_uses_contractual_origin_as_first_from_date(self):
        source_schedule = [
            {"number": 1, "due_date": "2026-07-01", "principal": "175.00", "interest": "16.11"},
            {"number": 2, "due_date": "2026-07-16", "principal": "175.00", "interest": "6.04"},
        ]
        target_schedule = self.calculated_schedule({"schedule": source_schedule})
        api = MagicMock()
        api.request.return_value = {
            "id": 77, "status": {"id": 300}, "repaymentSchedule": target_schedule,
        }
        action = {
            "external_id": "ARISSTO:CRD:2068",
            "lifecycle": {
                "schedule": source_schedule,
                "events": [{"role": "disbursement", "date": "2026-06-10"}],
                "contractual_schedule_anchor_policy": {
                    "contractual_schedule_start_date": "2026-06-11",
                },
            },
        }
        loan = {"id": 77, "status": {"id": 300}, "repaymentSchedule": {"periods": []}}

        _ensure_source_exact_active_schedule(api, loan, action, None)

        payload = api.request.call_args_list[0].args[2]
        self.assertEqual(payload["installments"][0]["fromDate"], "2026-06-11")
        self.assertEqual(payload["installments"][1]["fromDate"], "2026-07-01")
        self.assertFalse(payload["allowTerminalInstallmentAggregation"])

    def test_active_source_exact_writer_marks_reviewed_terminal_aggregation(self):
        source_schedule = [
            {"number": 1, "due_date": "2026-07-01", "principal": "350.00", "interest": "16.11"},
        ]
        target_schedule = self.calculated_schedule({"schedule": source_schedule})
        api = MagicMock()
        api.request.return_value = {
            "id": 77, "status": {"id": 300}, "repaymentSchedule": target_schedule,
        }
        action = {
            "external_id": "ARISSTO:CRD:2374",
            "lifecycle": {
                "schedule": source_schedule,
                "events": [{"role": "disbursement", "date": "2026-06-10"}],
                "same_day_terminal_aggregation": {
                    "classification": "source-exact-same-day-terminal-aggregation",
                },
            },
        }
        loan = {"id": 77, "status": {"id": 300}, "repaymentSchedule": {"periods": []}}

        _ensure_source_exact_active_schedule(api, loan, action, None)

        payload = api.request.call_args_list[0].args[2]
        self.assertTrue(payload["allowTerminalInstallmentAggregation"])

    def test_active_manual_source_exact_writer_uses_contractual_origin_as_first_from_date(self):
        source_schedule = [
            {"number": 1, "due_date": "2026-07-11", "principal": "175.00", "interest": "16.11"},
            {"number": 2, "due_date": "2026-08-11", "principal": "175.00", "interest": "6.04"},
        ]
        target_schedule = self.calculated_schedule({"schedule": source_schedule})
        api = MagicMock()
        api.request.return_value = {
            "id": 77, "status": {"id": 300}, "repaymentSchedule": target_schedule,
        }
        action = {
            "external_id": "ARISSTO:CRD:479",
            "lifecycle": {
                "schedule": source_schedule,
                "events": [{"role": "disbursement", "date": "2026-06-10"}],
                "contractual_schedule_anchor_policy": None,
                "active_manual_schedule_import_policy": {
                    "contractual_schedule_start_date": "2026-06-11",
                },
            },
        }
        loan = {"id": 77, "status": {"id": 300}, "repaymentSchedule": {"periods": []}}

        _ensure_source_exact_active_schedule(api, loan, action, None)

        payload = api.request.call_args_list[0].args[2]
        self.assertEqual(payload["installments"][0]["fromDate"], "2026-06-11")
        self.assertEqual(payload["installments"][1]["fromDate"], "2026-07-11")

    def test_partial_inclusive_first_accrual_signature_fails_closed(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_FRECUENCIA"] = 30
        lifecycle["schedule"] = [
            {"NO_CUOTA": 1, "FECHA_PAGO": "2026-07-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "24.97", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
            {"NO_CUOTA": 2, "FECHA_PAGO": "2026-08-11", "MONTO_CAPITAL": "175.00",
             "MONTO_INTERES": "12.47", "MONTO_OTROS": "0", "MONTO_APORTACION": 0,
             "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("ambiguous_first_accrual_day_signature", result["quarantine_reasons"])
        self.assertNotIn("interestChargedFromDate", result["lifecycle"]["application_payload"])
        self.assertEqual(
            result["lifecycle"]["first_accrual_day_policy"]["classification"],
            "ambiguous-first-accrual-day-signature",
        )

    def test_loan_1484_uses_reviewed_manual_schedule_policy(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 1484

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            result["lifecycle"]["schedule_reconciliation_policy"],
            "reviewed-manual-adjustment",
        )
        self.assertIsNone(result["lifecycle"]["schedule_writer"])

    def test_loan_24_uses_approved_header_to_create_native_schedule(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 24,
            "line_id": "00001",
            "NO_CUOTAS_APROBADO": 6,
            "ID_FRECUENCIA": 30,
        })
        lifecycle["schedule"] = [
            {
                "NO_CUOTA": number,
                "FECHA_PAGO": f"2026-{month:02d}-30",
                "MONTO_CAPITAL": "70" if number < 5 else "220",
                "MONTO_INTERES": "10",
                "MONTO_OTROS": "0",
                "MONTO_APORTACION": 0,
                "ID_REESTRUCTURACION": None,
                "CUOTA_DIFERIDA": 0,
            }
            for number, month in enumerate(range(7, 12), start=1)
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["numberOfRepayments"], 6)
        self.assertEqual(frozen["application_payload"]["loanTermFrequency"], 6)
        self.assertEqual(frozen["schedule_reconciliation_policy"], "reviewed-manual-adjustment")
        self.assertIsNone(frozen["schedule_writer"])
        self.assertEqual(
            frozen["native_creation_override"]["classification"],
            "reviewed-manual-adjustment-header-installment-count",
        )

    def test_loan_24_native_creation_override_fails_closed_on_source_drift(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({"ID_CREDITO": 24, "line_id": "00001", "NO_CUOTAS_APROBADO": 7})

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "native_creation_override_header_repayments_changed",
            result["quarantine_reasons"],
        )

    def test_adjusted_emi_failures_use_portfolio_rate_for_native_creation(self):
        for loan_id, header_rate, portfolio_rate, expected_periodic_rate in (
            (301, "360", "60", "5"),
            (1117, "60", "30", "2.5"),
            (1182, "60", "30", "2.5"),
        ):
            with self.subTest(loan_id=loan_id):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = loan_id
                loan["PORC_INTERES_APROBADO"] = header_rate
                loan["INTERES_MONTO_APROBADO"] = portfolio_rate

                result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

                self.assertEqual(result["quarantine_reasons"], [])
                frozen = result["lifecycle"]
                self.assertEqual(frozen["application_payload"]["interestRatePerPeriod"], expected_periodic_rate)
                self.assertEqual(frozen["schedule_reconciliation_policy"], "reviewed-manual-adjustment")
                self.assertIsNone(frozen["schedule_writer"])
                self.assertEqual(
                    frozen["native_creation_override"]["interest_rate_source"],
                    "portfolio-approved",
                )

    def test_non_allowlisted_loan_keeps_existing_header_rate_path(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 302
        loan["PORC_INTERES_APROBADO"] = "84"
        loan["INTERES_MONTO_APROBADO"] = "30"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["interestRatePerPeriod"], "7")
        self.assertIsNone(frozen["native_creation_override"])

    def test_closed_loan_1182_bounds_terminal_bridge_by_frozen_schedule_total(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 1182,
            "source_state": "3",
            "PORC_INTERES_APROBADO": "60",
            "INTERES_MONTO_APROBADO": "30",
            "SALDO_TOTAL": "0",
            "SALDO_SEGURO": "0",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(
            result["lifecycle"]["terminal_adjustment"]["maximum_amount"],
            "368.20",
        )

    def test_closed_loan_805_bounds_future_interest_bridge_by_frozen_schedule_total(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 805,
            "source_state": "3",
            "SALDO_TOTAL": "0",
            "SALDO_SEGURO": "0",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        frozen = result["lifecycle"]
        self.assertEqual(frozen["terminal_adjustment"]["maximum_amount"], "368.20")
        self.assertEqual(
            frozen["native_creation_override"]["classification"],
            "reviewed-early-payoff-future-interest-cutover",
        )
        self.assertEqual(frozen["application_payload"]["interestRatePerPeriod"], "7")

    def test_closed_loan_1638_bounds_future_interest_bridge_by_frozen_schedule_total(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 1638,
            "source_state": "3",
            "MONTO_APROBADO": "3500.00",
            "SALDO_TOTAL": "0",
            "SALDO_SEGURO": "0",
        })
        lifecycle["schedule"][0].update({
            "MONTO_CAPITAL": "1750.00", "MONTO_INTERES": "2892.57", "MONTO_OTROS": "50.64",
        })
        lifecycle["schedule"][1].update({
            "MONTO_CAPITAL": "1750.00", "MONTO_INTERES": "2892.57", "MONTO_OTROS": "50.64",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        frozen = result["lifecycle"]
        self.assertEqual(frozen["terminal_adjustment"]["maximum_amount"], "9386.42")
        self.assertEqual(
            frozen["native_creation_override"]["classification"],
            "reviewed-early-payoff-future-interest-cutover",
        )

    def test_loan_1441_uses_reviewed_active_import_cardinality_creation_emi(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 1441
        lifecycle["schedule"][0]["MONTO_CAPITAL"] = "1.45"
        lifecycle["schedule"][0]["MONTO_INTERES"] = "203.84"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["fixedEmiAmount"], "205.31")
        self.assertEqual(frozen["schedule_reconciliation_policy"], "exact-source-schedule")
        self.assertEqual(frozen["schedule_writer"], "fineract-source-exact-active-schedule-v1")
        self.assertEqual(
            frozen["native_creation_override"]["fixed_emi_source"],
            "reviewed-active-import-cardinality-amount",
        )

    def test_variable_schedule_writer_rejects_one_extra_source_installment(self):
        source = [
            {"number": 1, "due_date": "2031-10-30", "principal": "185.80", "interest": "19.49"},
            {"number": 2, "due_date": "2031-11-30", "principal": "209.51", "interest": "10.68"},
        ]
        native = {"periods": [
            {"period": 0},
            {"period": 1, "dueDate": [2031, 10, 30]},
        ]}

        with self.assertRaisesRegex(
            RuntimeError, "loan_source_exact_schedule_installment_count_unsupported:2:1"
        ):
            _source_exact_schedule_variations(source, native)

    def test_loan_1441_fails_closed_if_source_first_installment_changes(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 1441
        lifecycle["schedule"][0]["MONTO_CAPITAL"] = "1.46"
        lifecycle["schedule"][0]["MONTO_INTERES"] = "203.84"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "native_creation_override_first_source_installment_changed",
            result["quarantine_reasons"],
        )
        self.assertNotIn("fixedEmiAmount", result["lifecycle"]["application_payload"])

    def test_loan_83_keeps_incomplete_schedule_as_reference_only(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 83

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            result["lifecycle"]["schedule_reconciliation_policy"],
            "historical-reference-only",
        )
        self.assertIsNone(result["lifecycle"]["schedule_writer"])

    def test_closed_refinance_predecessor_cohort_keeps_schedule_as_reference_only(self):
        for loan_id in CLOSED_REFINANCE_HISTORICAL_SCHEDULE_LOANS:
            with self.subTest(loan_id=loan_id):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan.update({
                    "ID_CREDITO": loan_id,
                    "source_state": "3",
                    "ULTIMO_SALDO": "0.00",
                    "SALDO_INTERES": "0.00",
                    "SALDO_INTERES_PENDIENTE": "0.00",
                    "SALDO_MORA": "0.00",
                    "SALDO_SEGURO": "0.00",
                    "SALDO_RECARGOS": "0.00",
                    "SALDO_TOTAL": "0.00",
                })
                for movement in lifecycle["movements"]:
                    movement["ID_CREDITO"] = loan_id
                payoff = dict(lifecycle["movements"][-1])
                payoff.update({
                    "ID_MOVIMIENTO_CARTERA": "102",
                    "CODIGO_SISTEMA": 4,
                    "ID_TRANSACCION": "00019",
                    "REVERSION": "",
                    "FECHA_OPERACION": "2026-06-26",
                    "MONTO": "342.00",
                    "MONTO_PAGADO": "342.00",
                    "MONTO_CAPITAL": "342.00",
                    "MONTO_INTERES": "0.00",
                    "MONTO_SEGURO": "0.00",
                })
                lifecycle["movements"].append(payoff)
                lifecycle["refinance_outgoing"] = [{
                    "old_credit_id": loan_id,
                    "new_credit_id": loan_id + 10000,
                    "payoff_movement_id": "102",
                    "disbursement_movement_id": "103",
                    "payoff_date": "2026-06-26",
                    "payoff_amount": "342.00",
                    "payoff_principal": "342.00",
                    "payoff_interest": "0.00",
                    "payoff_fee": "0.00",
                    "payoff_penalty": "0.00",
                    "payoff_reversed": 0,
                }]

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertEqual(result["quarantine_reasons"], [])
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "historical-reference-only",
                )
                self.assertIsNone(result["lifecycle"]["schedule_writer"])

        loan["source_state"] = "1"
        active_near_match = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertIn(
            "historical_reference_schedule_signature_mismatch:"
            "closed-refinance-predecessor-historical-schedule",
            active_near_match["quarantine_reasons"],
        )

    def test_loan_26_keeps_zero_principal_schedule_as_reference_only_only_for_exact_closed_lifecycle(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 26
        loan["source_state"] = "3"
        loan["MONTO_APROBADO"] = "350.00"
        lifecycle["schedule"] = [
            {
                "NO_CUOTA": 1, "FECHA_PAGO": "2026-06-26",
                "MONTO_CAPITAL": "0.00", "MONTO_INTERES": "17.26",
                "MONTO_OTROS": "0.00", "MONTO_APORTACION": 0,
                "ID_REESTRUCTURACION": None, "CUOTA_DIFERIDA": 0,
            },
        ]
        lifecycle["movements"] = [
            {
                "ID_CREDITO": 26, "ID_MOVIMIENTO_CARTERA": "0001", "ID_CRD_MOVIMIENTO": 1,
                "CODIGO_SISTEMA": 4, "ID_TRANSACCION": "00002", "REVERSION": 0,
                "FECHA_OPERACION": "2026-06-11", "FECHA_VALOR": "2026-06-11",
                "FECHA_PAGO": None, "DT_MOVIMIENTO": "2026-06-11", "DT_CREO": "2026-06-11",
                "ID_CIERRE_DIARIO": "1", "ID_USUARIO": "1", "ID_USR_CREO": "1",
                "ID_CAJA": None, "ID_PARTIDA": None, "ID_TIPO_PAGO": None,
                "MONTO": "350.00", "MONTO_PAGADO": "350.00", "REINTEGRO_MONTO": "0.00",
                "MONTO_CAPITAL": "350.00", "MONTO_INTERES": "0.00",
                "MONTO_INT_PENDIENTES": "0.00", "MONTO_MORA": "0.00",
                "MONTO_OTROS": "0.00", "MONTO_SEGURO": "0.00", "MONTO_RECARGOS": "0.00",
                "MONTO_CXC": "0.00", "MONTO_AHORRO": "0.00", "MONTO_APORTACION": "0.00",
                "MONTO_IVA": "0.00", "MONTO_IVA_INTERES": "0.00", "MONTO_IVA_MORA": "0.00",
                "MONTO_IVA_INTERES_PEND": "0.00", "MONTO_IVA_OTROS": "0.00",
            },
            {
                "ID_CREDITO": 26, "ID_MOVIMIENTO_CARTERA": "0002", "ID_CRD_MOVIMIENTO": 2,
                "CODIGO_SISTEMA": 4, "ID_TRANSACCION": "00019", "REVERSION": 0,
                "FECHA_OPERACION": "2026-06-26", "FECHA_VALOR": "2026-06-26",
                "FECHA_PAGO": None, "DT_MOVIMIENTO": "2026-06-26", "DT_CREO": "2026-06-26",
                "ID_CIERRE_DIARIO": "2", "ID_USUARIO": "1", "ID_USR_CREO": "1",
                "ID_CAJA": None, "ID_PARTIDA": None, "ID_TIPO_PAGO": None,
                "MONTO": "350.00", "MONTO_PAGADO": "350.00", "REINTEGRO_MONTO": "0.00",
                "MONTO_CAPITAL": "350.00", "MONTO_INTERES": "0.00",
                "MONTO_INT_PENDIENTES": "0.00", "MONTO_MORA": "0.00",
                "MONTO_OTROS": "0.00", "MONTO_SEGURO": "0.00", "MONTO_RECARGOS": "0.00",
                "MONTO_CXC": "0.00", "MONTO_AHORRO": "0.00", "MONTO_APORTACION": "0.00",
                "MONTO_IVA": "0.00", "MONTO_IVA_INTERES": "0.00", "MONTO_IVA_MORA": "0.00",
                "MONTO_IVA_INTERES_PEND": "0.00", "MONTO_IVA_OTROS": "0.00",
            },
        ]
        lifecycle["refinance_outgoing"] = [{
            "old_credit_id": 26, "new_credit_id": 108,
            "payoff_movement_id": "0002", "disbursement_movement_id": "0003",
            "payoff_date": "2026-06-26", "payoff_amount": "350.00",
            "payoff_principal": "350.00", "payoff_interest": "0.00",
            "payoff_fee": "0.00", "payoff_penalty": "0.00", "payoff_reversed": 0,
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            result["lifecycle"]["schedule_reconciliation_policy"],
            "historical-reference-only",
        )
        self.assertIsNone(result["lifecycle"]["schedule_writer"])

        lifecycle["schedule"][0]["MONTO_CAPITAL"] = "1.00"
        near_match = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertIn(
            "historical_reference_schedule_signature_mismatch:"
            "closed-zero-principal-schedule-with-exact-lifecycle",
            near_match["quarantine_reasons"],
        )
        self.assertEqual(
            near_match["lifecycle"]["schedule_reconciliation_policy"],
            "exact-source-schedule",
        )

        lifecycle["schedule"][0]["MONTO_CAPITAL"] = "0.00"
        loan["source_state"] = "1"
        active_near_match = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertIn(
            "historical_reference_schedule_signature_mismatch:"
            "closed-zero-principal-schedule-with-exact-lifecycle",
            active_near_match["quarantine_reasons"],
        )

    def test_trailing_zero_core_schedule_loans_are_reference_only(self):
        for loan_id in (8, 1739, 1795, 1893, 2063, 2111, 2482):
            with self.subTest(loan_id=loan_id):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = loan_id
                lifecycle["schedule"].append({
                    "NO_CUOTA": 3,
                    "FECHA_PAGO": "2026-07-26",
                    "MONTO_CAPITAL": "0.00",
                    "MONTO_INTERES": "0.00",
                    "MONTO_OTROS": "1.00",
                    "MONTO_APORTACION": 0,
                    "ID_REESTRUCTURACION": None,
                    "CUOTA_DIFERIDA": 0,
                })

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertEqual(result["quarantine_reasons"], [])
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "historical-reference-only",
                )
                self.assertIsNone(result["lifecycle"]["schedule_writer"])
                self.assertEqual(result["lifecycle"]["discarded_manual_adjustments"], [])

    def test_terminal_charge_only_schedule_loans_are_reference_only_for_exact_signature(self):
        for loan_id in (381, 1775, 1871, 1926, 2006):
            with self.subTest(loan_id=loan_id):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = loan_id
                lifecycle["schedule"].append({
                    "NO_CUOTA": 3,
                    "FECHA_PAGO": "2026-07-26",
                    "MONTO_CAPITAL": "0.00",
                    "MONTO_INTERES": "0.00",
                    "MONTO_OTROS": "0.10",
                    "MONTO_APORTACION": 0,
                    "ID_REESTRUCTURACION": None,
                    "CUOTA_DIFERIDA": 0,
                })

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertEqual(result["quarantine_reasons"], [])
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "historical-reference-only",
                )
                self.assertIsNone(result["lifecycle"]["schedule_writer"])

    def test_terminal_charge_only_schedule_near_matches_fail_closed(self):
        mutations = {
            "terminal-principal": lambda rows: rows[-1].update(MONTO_CAPITAL="0.01"),
            "terminal-interest": lambda rows: rows[-1].update(MONTO_INTERES="0.01"),
            "missing-other": lambda rows: rows[-1].update(MONTO_OTROS="0.00"),
            "contribution": lambda rows: rows[-1].update(MONTO_APORTACION="0.01"),
            "restructured": lambda rows: rows[-1].update(ID_REESTRUCTURACION=1),
            "deferred": lambda rows: rows[-1].update(CUOTA_DIFERIDA=1),
            "principal-not-settled": lambda rows: rows[0].update(MONTO_CAPITAL="174.99"),
            "duplicate-number": lambda rows: rows[-1].update(NO_CUOTA=2),
            "non-monotonic": lambda rows: rows[-1].update(FECHA_PAGO="2026-07-11"),
        }
        for name, mutate in mutations.items():
            with self.subTest(name=name):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = 381
                lifecycle["schedule"].append({
                    "NO_CUOTA": 3,
                    "FECHA_PAGO": "2026-07-26",
                    "MONTO_CAPITAL": "0.00",
                    "MONTO_INTERES": "0.00",
                    "MONTO_OTROS": "0.10",
                    "MONTO_APORTACION": 0,
                    "ID_REESTRUCTURACION": None,
                    "CUOTA_DIFERIDA": 0,
                })
                mutate(lifecycle["schedule"])

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertIn(
                    "historical_reference_schedule_signature_mismatch:"
                    "terminal-zero-core-charge-only-row",
                    result["quarantine_reasons"],
                )
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "unordered-source-schedule-dates"
                    if name == "non-monotonic" else "exact-source-schedule",
                )

    def test_non_monotonic_source_schedule_uses_native_schedule(self):
        for due_date in ("2026-06-25", "2026-06-26"):
            with self.subTest(due_date=due_date):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = 1728
                lifecycle["schedule"][1]["FECHA_PAGO"] = due_date

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertNotIn("non_monotonic_source_schedule_dates", result["quarantine_reasons"])
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "unordered-source-schedule-dates",
                )
                self.assertIsNone(result["lifecycle"]["schedule_writer"])
                self.assertEqual(
                    result["lifecycle"]["source_schedule_provenance"],
                    result["lifecycle"]["schedule"],
                )

    def test_active_terminal_same_day_principal_is_aggregated_without_financial_loss(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 2374
        loan["source_state"] = "1"
        lifecycle["schedule"].append({
            "NO_CUOTA": 3,
            "FECHA_PAGO": lifecycle["schedule"][-1]["FECHA_PAGO"],
            "MONTO_CAPITAL": "19.18",
            "MONTO_INTERES": "0.00",
            "MONTO_OTROS": "0.00",
            "MONTO_APORTACION": 0,
            "ID_REESTRUCTURACION": None,
            "CUOTA_DIFERIDA": 0,
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("non_monotonic_source_schedule_dates", result["quarantine_reasons"])
        self.assertEqual(len(result["lifecycle"]["schedule"]), 2)
        self.assertEqual(result["lifecycle"]["schedule"][-1]["principal"], "194.18")
        self.assertEqual(result["lifecycle"]["application_payload"]["numberOfRepayments"], 3)
        self.assertEqual(
            result["lifecycle"]["schedule_writer"],
            "fineract-source-exact-active-schedule-v1",
        )
        self.assertEqual(
            result["lifecycle"]["same_day_terminal_aggregation"]["classification"],
            "source-exact-same-day-terminal-aggregation",
        )
        self.assertEqual(len(result["lifecycle"]["source_schedule_provenance"]), 3)

    def test_closed_refinance_terminal_same_day_principal_is_aggregated(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "ID_CREDITO": 2374,
            "source_state": "3",
            "ULTIMO_SALDO": "0.00",
            "SALDO_INTERES": "0.00",
            "SALDO_INTERES_PENDIENTE": "0.00",
            "SALDO_MORA": "0.00",
            "SALDO_SEGURO": "0.00",
            "SALDO_RECARGOS": "0.00",
            "SALDO_CXC": "0.00",
            "SALDO_TOTAL": "0.00",
        })
        lifecycle["schedule"].append({
            "NO_CUOTA": 3,
            "FECHA_PAGO": lifecycle["schedule"][-1]["FECHA_PAGO"],
            "MONTO_CAPITAL": "19.18",
            "MONTO_INTERES": "0.00",
            "MONTO_OTROS": "0.00",
            "MONTO_APORTACION": 0,
            "ID_REESTRUCTURACION": None,
            "CUOTA_DIFERIDA": 0,
        })
        lifecycle["movements"].append({
            "ID_CREDITO": 2374,
            "ID_MOVIMIENTO_CARTERA": "102",
            "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00019",
            "REVERSION": "",
            "FECHA_OPERACION": "2026-06-21",
            "MONTO": "342.00",
            "MONTO_CAPITAL": "342.00",
            "MONTO_INTERES": "0.00",
            "MONTO_SEGURO": "0.00",
            "MONTO_MORA": "0.00",
            "MONTO_RECARGOS": "0.00",
        })
        lifecycle["refinance_outgoing"] = [{
            "old_credit_id": 2374,
            "new_credit_id": 2536,
            "payoff_movement_id": "102",
            "payoff_amount": "342.00",
            "payoff_principal": "342.00",
            "payoff_interest": "0.00",
            "payoff_fee": "0.00",
            "payoff_penalty": "0.00",
            "payoff_date": "2026-06-21",
            "disbursement_movement_id": "200",
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("non_monotonic_source_schedule_dates", result["quarantine_reasons"])
        self.assertEqual(len(result["lifecycle"]["schedule"]), 2)
        self.assertEqual(result["lifecycle"]["schedule"][-1]["principal"], "194.18")
        self.assertEqual(
            result["lifecycle"]["same_day_terminal_aggregation"],
            {
                "classification": "source-exact-same-day-terminal-aggregation",
                "source_state": "3",
                "closed_refinance_signature": True,
                "source_installments": [2, 3],
                "target_installment": 2,
                "due_date": "2026-07-11",
            },
        )

    def test_closed_terminal_same_day_without_exact_refinance_uses_native_schedule(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({"ID_CREDITO": 2374, "source_state": "3"})
        lifecycle["schedule"].append({
            "NO_CUOTA": 3,
            "FECHA_PAGO": lifecycle["schedule"][-1]["FECHA_PAGO"],
            "MONTO_CAPITAL": "19.18",
            "MONTO_INTERES": "0.00",
            "MONTO_OTROS": "0.00",
            "MONTO_APORTACION": 0,
            "ID_REESTRUCTURACION": None,
            "CUOTA_DIFERIDA": 0,
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("non_monotonic_source_schedule_dates", result["quarantine_reasons"])
        self.assertIsNone(result["lifecycle"]["same_day_terminal_aggregation"])
        self.assertEqual(
            result["lifecycle"]["schedule_reconciliation_policy"],
            "unordered-source-schedule-dates",
        )

    def test_reviewed_manual_schedule_exception_can_keep_non_monotonic_dates(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 945
        loan["line_id"] = "00001"
        lifecycle["schedule"][1]["FECHA_PAGO"] = "2026-06-26"

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn(
            "non_monotonic_source_schedule_dates",
            result["quarantine_reasons"],
        )
        self.assertEqual(
            result["lifecycle"]["schedule_reconciliation_policy"],
            "reviewed-manual-adjustment",
        )

    def test_reviewed_line_00010_manual_adjustments_can_keep_non_monotonic_dates(self):
        for loan_id in (23, 90, 301, 317, 340, 359, 1117, 1182, 1484, 1743, 1748, 2069, 2241, 2254, 2355):
            with self.subTest(loan_id=loan_id):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan["ID_CREDITO"] = loan_id
                lifecycle["schedule"][1]["FECHA_PAGO"] = "2026-06-26"

                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )

                self.assertNotIn(
                    "non_monotonic_source_schedule_dates",
                    result["quarantine_reasons"],
                )
                self.assertEqual(
                    result["lifecycle"]["schedule_reconciliation_policy"],
                    "reviewed-manual-adjustment",
                )

    def test_loan_2120_is_quarantined_as_superseded_undisbursed_source_shell(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 2120

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(
            result["quarantine_reasons"],
            ["reviewed_source_error:superseded-undisbursed-shell:replacement-loan-2121"],
        )

    def test_local_proof_namespace_isolates_loan_and_every_transaction_identity(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["_mora_cutover_snapshot"] = {"SALDO_PAGADO_CAPITAL": "8.00", "SALDO_PAGADO_INTERES": "1.90",
            "SALDO_PAGADO_SEGURO": "0.10", "SALDO_VENCIDO_CAPITAL": "0", "SALDO_MORA": "0", "SALDO_RECARGOS": "0",
            "MONTO_DESEMBOLSADO": "350", "SALDO_INTERES": "1.90", "SALDO_SEGURO": "0.10"}
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        target.update({
            "products": {"00010": self.api_product(payload)},
            "crosswalks": {},
            "loans": {"ARISSTO:CRD:2068": {"id": 55}},
        })

        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace()),
                self.contract, [loan], [source_product], target, source_keys=["2068"],
                source_lifecycles={2068: lifecycle}, proof_namespace="allocation-1",
            )

        action = plan["actions"][1]
        self.assertEqual(action["action"], "create-loan")
        self.assertEqual(action["external_id"], "PROOF:allocation-1:ARISSTO:CRD:2068")
        self.assertEqual(action["lifecycle"]["application_payload"]["externalId"], action["external_id"])
        self.assertTrue(all(
            event["external_id"].startswith("PROOF:allocation-1:")
            for event in action["lifecycle"]["events"]
        ))
        self.assertEqual(plan["scope"]["proof_namespace"], "allocation-1")

        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            canonical_plan = compose_loan_plan(
                SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace()),
                self.contract, [loan], [source_product], target, source_keys=["2068"],
                source_lifecycles={2068: lifecycle},
            )
        self.assertEqual(action["source_hash"], canonical_plan["actions"][1]["source_hash"])
        self.assertEqual(canonical_plan["actions"][1]["action"], "recover-loan")
        self.assertEqual(canonical_plan["actions"][1]["lifecycle"]["interest_recalculation_policy"], "source-exact-off-v1")

    def test_proof_namespace_covers_reversal_and_refinance_identifiers(self):
        lifecycle = {
            "application_payload": {"externalId": "ARISSTO:CRD:1"},
            "collaterals": [{
                "asset_external_id": "ARISSTO:CRD-GUAR:7",
                "valuation_external_id": "ARISSTO:CRD-VAL:7",
            }],
            "events": [{
                "external_id": "ARISSTO:CRD-MOV:2",
                "original_external_id": "ARISSTO:CRD-MOV:1",
                "successor_disbursement_external_id": "ARISSTO:CRD-MOV:3",
            }],
            "refinance": {
                "predecessor_external_id": "ARISSTO:CRD:0",
                "payoff_external_id": "ARISSTO:CRD-MOV:4",
                "disbursement_external_id": "ARISSTO:CRD-MOV:5",
                "topup_transfer_external_id": "ARISSTO:CRD-MOV:5:TOPUP",
                "adjustment_external_id": "ARISSTO:CRD-REFI:0:1",
                "final_adjustment_external_id": "ARISSTO:CRD-REFI-FINAL:0:1",
                "penalty_charge_external_id": "ARISSTO:CRD-MOV:4:PENALTY",
            },
            "terminal_adjustment": {"external_id": "ARISSTO:CRD-CUTOVER:1"},
        }

        result = _proof_namespace_lifecycle(lifecycle, "allocation-1")
        self.assertEqual(
            result["mora_opening_charge_external_id"],
            "PROOF:allocation-1:ARISSTO:CRD-MORA-CUTOVER:1",
        )

        identifiers = [result["application_payload"]["externalId"]]
        identifiers.extend(value for key, value in result["events"][0].items() if key.endswith("external_id"))
        identifiers.extend(value for key, value in result["refinance"].items() if key.endswith("external_id"))
        identifiers.extend(value for key, value in result["collaterals"][0].items() if key.endswith("external_id"))
        identifiers.append(result["terminal_adjustment"]["external_id"])
        self.assertTrue(all(value.startswith("PROOF:allocation-1:") for value in identifiers))

    def test_lifecycle_plan_freezes_native_refinance_relationship(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["movements"].append({
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00019", "REVERSION": "", "FECHA_OPERACION": "2026-06-21",
            "MONTO": "0",
        })
        lifecycle["refinance_outgoing"] = [{
            "old_credit_id": 2068, "new_credit_id": 3000,
            "payoff_movement_id": "102", "payoff_amount": "0",
            "payoff_date": "2026-06-21", "disbursement_movement_id": "200",
        }]
        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(result["quarantine_reasons"], [])
        event = result["lifecycle"]["events"][-1]
        self.assertEqual(event["role"], "native-refinance-payoff")
        self.assertEqual(event["successor_source_key"], "3000")
        self.assertIsNone(result["lifecycle"]["terminal_adjustment"])

    def test_closed_partial_refinance_predecessor_gets_later_terminal_adjustment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3", "ULTIMO_SALDO": "0", "SALDO_INTERES": "0",
            "SALDO_SEGURO": "0", "SALDO_TOTAL": "0",
        })
        lifecycle["movements"].append({
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00019", "REVERSION": "", "FECHA_OPERACION": "2026-06-21",
            "MONTO": "40", "MONTO_CAPITAL": "40",
        })
        lifecycle["refinance_outgoing"] = [{
            "old_credit_id": 2068, "new_credit_id": 3000,
            "payoff_movement_id": "102", "payoff_amount": "40",
            "payoff_date": "2026-06-21", "disbursement_movement_id": "200",
        }]
        before_later_payment = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertEqual(before_later_payment["lifecycle"]["terminal_adjustment"]["date"], "2026-06-21")

        lifecycle["movements"].append({
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "103", "CODIGO_SISTEMA": 14,
            "ID_TRANSACCION": "00011", "REVERSION": "", "FECHA_OPERACION": "2026-06-25",
            "MONTO": "10", "MONTO_CAPITAL": "10",
        })
        after_later_payment = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        adjustment = after_later_payment["lifecycle"]["terminal_adjustment"]
        self.assertEqual(adjustment["date"], "2026-06-25")
        self.assertEqual(adjustment["external_id"], "ARISSTO:CRD-CUTOVER:2068")
        self.assertEqual(adjustment["amount_policy"], "exact_target_component_delta_to_source_terminal_balances")

        lifecycle["movements"][-1]["FECHA_OPERACION"] = "2026-06-21"
        same_day_close = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertEqual(same_day_close["lifecycle"]["terminal_adjustment"]["date"], "2026-06-21")

    def test_reviewed_refinance_quote_dates_use_source_payoff_day_and_fail_closed(self):
        reviewed = (
            (2357, 2267, "2026-07-30", "2026-09-28", "433.00", "432.95"),
            (2427, 2334, "2026-08-12", "2026-09-29", "493.00", "492.18"),
            (2498, 2294, "2026-08-28", "2026-09-28", "165.00", "164.88"),
            (2499, 2354, "2026-08-28", "2026-09-28", "172.00", "171.71"),
        )
        for successor, predecessor, payoff_date, contractual_date, principal, payoff in reviewed:
            with self.subTest(successor=successor):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan.update({
                    "ID_CREDITO": successor, "MONTO_APROBADO": principal,
                    "MONTO_DESEMBOLSADO": principal,
                    "FECHA_OTORGAMIENTO": contractual_date,
                })
                lifecycle["application"].update({
                    "FECHA_SOLICITUD": payoff_date,
                    "FECHA_APROBADO": payoff_date,
                    "FECHA_DESEMBOLSO": payoff_date,
                })
                lifecycle["movements"][0].update({
                    "ID_CREDITO": successor, "FECHA_OPERACION": payoff_date,
                    "MONTO": principal, "MONTO_CAPITAL": principal,
                })
                lifecycle["movements"] = lifecycle["movements"][:1]
                lifecycle["charge_details"] = []
                lifecycle["refinance_incoming"] = [{
                    "old_credit_id": predecessor, "new_credit_id": successor,
                    "payoff_movement_id": "99", "payoff_amount": payoff,
                    "payoff_principal": payoff, "payoff_interest": "0.00",
                    "payoff_fee": "0.00", "payoff_penalty": "0.00",
                    "payoff_date": payoff_date, "disbursement_movement_id": "100",
                }]
                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )
                self.assertNotIn(
                    "reviewed_refinance_application_date_signature_changed",
                    result["quarantine_reasons"],
                )
                frozen = result["lifecycle"]
                self.assertEqual(
                    frozen["application_payload"]["expectedDisbursementDate"], contractual_date,
                )
                self.assertEqual(
                    frozen["approval_payload"]["expectedDisbursementDate"], contractual_date,
                )
                self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["application_payload"])
                self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["approval_payload"])
                self.assertEqual(
                    frozen["native_creation_override"]["expected_contractual_origin_date"],
                    contractual_date,
                )
                lifecycle["refinance_incoming"][0]["payoff_amount"] = "1.00"
                changed = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )
                self.assertIn(
                    "reviewed_refinance_application_date_signature_changed",
                    changed["quarantine_reasons"],
                )

    def test_source_proven_refinance_quote_date_generalizes_without_loan_id(self):
        for successor in (2494, 9876):
            with self.subTest(successor=successor):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan.update({
                    "ID_CREDITO": successor, "MONTO_APROBADO": "272.00",
                    "MONTO_DESEMBOLSADO": "272.00",
                    "FECHA_OTORGAMIENTO": "2026-10-08",
                })
                lifecycle["application"].update({
                    "FECHA_SOLICITUD": "2026-08-28",
                    "FECHA_APROBADO": "2026-08-28",
                    "FECHA_DESEMBOLSO": "2026-08-28",
                })
                lifecycle["movements"][0].update({
                    "ID_CREDITO": successor, "FECHA_OPERACION": "2026-08-28",
                    "MONTO": "272.00", "MONTO_CAPITAL": "272.00",
                })
                lifecycle["movements"] = lifecycle["movements"][:1]
                lifecycle["charge_details"] = []
                lifecycle["refinance_incoming"] = [{
                    "old_credit_id": 2294, "new_credit_id": successor,
                    "payoff_movement_id": "99", "payoff_amount": "271.70",
                    "payoff_principal": "271.70", "payoff_interest": "0.00",
                    "payoff_fee": "0.00", "payoff_penalty": "0.00",
                    "payoff_date": "2026-08-28", "disbursement_movement_id": "100",
                    "later_posted_payment_count": 0,
                }]
                result = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )
                frozen = result["lifecycle"]
                self.assertEqual(frozen["application_payload"]["expectedDisbursementDate"],
                                 "2026-10-08")
                self.assertEqual(frozen["approval_payload"]["expectedDisbursementDate"],
                                 "2026-10-08")
                self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["application_payload"])
                self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["approval_payload"])
                self.assertEqual(frozen["refinance_quote_date_policy"]["classification"],
                                 "source-proven-refinance-quote-date")
                lifecycle["refinance_incoming"][0]["later_posted_payment_count"] = 1
                changed = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )
                self.assertIn("refinance_application_quote_date_unproven",
                              changed["quarantine_reasons"])

    def test_consolidation_quote_date_requires_every_same_day_payoff(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["FECHA_OTORGAMIENTO"] = "2026-06-12"
        lifecycle["application"].update({
            "FECHA_SOLICITUD": "2026-06-11",
            "FECHA_APROBADO": "2026-06-11",
            "FECHA_DESEMBOLSO": "2026-06-11",
        })
        lifecycle["movements"] = lifecycle["movements"][:1]
        lifecycle["charge_details"] = []
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "later_posted_payment_count": 0,
            },
            {
                "old_credit_id": 2, "new_credit_id": 2068,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "later_posted_payment_count": 0,
            },
        ]
        accepted = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertNotIn("refinance_application_quote_date_unproven",
                         accepted["quarantine_reasons"])
        frozen = accepted["lifecycle"]
        self.assertEqual(frozen["application_payload"]["expectedDisbursementDate"],
                         "2026-06-12")
        self.assertEqual(frozen["approval_payload"]["expectedDisbursementDate"],
                         "2026-06-12")
        self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["application_payload"])
        self.assertNotIn("sourceExactRefinancingQuoteDate", frozen["approval_payload"])
        self.assertEqual(frozen["refinance_quote_date_policy"]["payoff_movement_ids"],
                         ["91", "92"])
        self.assertEqual(frozen["refinance_quote_date_policy"]["payoff_amount_total"],
                         "72.50")

        second = lifecycle["refinance_incoming"][1]
        for field, changed_value in (
            ("later_posted_payment_count", 1),
            ("payoff_date", "2026-06-12"),
            ("disbursement_movement_id", "999"),
            ("payoff_amount", "400.00"),
        ):
            with self.subTest(field=field):
                original = second[field]
                second[field] = changed_value
                changed = _build_loan_lifecycle_action(
                    self.contract, loan, lifecycle, target, payload,
                )
                self.assertIn("refinance_application_quote_date_unproven",
                              changed["quarantine_reasons"])
                second[field] = original

        # One predecessor can remain active at payoff and close through later
        # payments; the source pre/post state proves this is a partial paydown.
        second.update({
            "later_posted_payment_count": 6,
            "predecessor_post_payoff_state": 1,
            "predecessor_current_state": 3,
        })
        partial = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertNotIn("refinance_application_quote_date_unproven",
                         partial["quarantine_reasons"])
        self.assertEqual(partial["lifecycle"]["refinance"]["settlements"][1]["settlement_type"],
                         "PARTIAL_PAYDOWN")
        second["predecessor_post_payoff_state"] = 3
        unproven = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertIn("refinance_application_quote_date_unproven",
                      unproven["quarantine_reasons"])

    def test_lifecycle_plan_freezes_source_exact_incoming_refinance_payoff(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [{
            "old_credit_id": 1000, "new_credit_id": 2068,
            "payoff_movement_id": "99", "payoff_amount": "42.50",
            "payoff_principal": "40.00", "payoff_interest": "2.00",
            "payoff_fee": "0.50", "payoff_penalty": "0.00",
            "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            "payoff_insurance_details": [{
                "ID_RECARGO_CARTERA": "200362", "ID_PAGOS": "0046",
                "MONTO_COBRADO": "0.50",
            }],
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["lifecycle"]["application_payload"]["expectedDisbursementDate"], "2026-06-11")
        self.assertNotIn("sourceExactRefinancingQuoteDate", result["lifecycle"]["application_payload"])
        self.assertNotIn("sourceExactRefinancingQuoteDate", result["lifecycle"]["approval_payload"])
        refinance = result["lifecycle"]["refinance"]
        self.assertEqual(refinance["payoff_allocation"], {
            "principal": "40.00", "interest": "2.00", "fee": "0.50", "penalty": "0.00",
        })
        self.assertEqual(refinance["operation_type"], "SINGLE_REFINANCE")
        self.assertEqual(refinance["topup_transfer_external_id"], "ARISSTO:CRD-MOV:100:REFINANCE:1000")
        self.assertEqual(refinance["historical_insurance_charges"], [{
            "source_charge_id": "200362",
            "source_payment_id": "0046",
            "external_id": "ARISSTO:CRD-INS:200362:99:0046",
            "charge_id": target["resources"]["historical_debt_insurance_charge_id"],
            "amount": "0.50",
            "due_date": "2026-06-11",
        }])

    def test_lifecycle_plan_builds_multi_predecessor_consolidation(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            },
            {
                "old_credit_id": 2, "new_credit_id": 2068,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            },
        ]
        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        refinance = result["lifecycle"]["refinance"]
        self.assertEqual(refinance["operation_type"], "CONSOLIDATION")
        self.assertEqual([item["predecessor_source_key"] for item in refinance["settlements"]], ["1", "2"])
        self.assertEqual(
            [item["transfer_external_id"] for item in refinance["settlements"]],
            ["ARISSTO:CRD-MOV:100:REFINANCE:1", "ARISSTO:CRD-MOV:100:REFINANCE:2"],
        )

    def test_lifecycle_plan_classifies_active_predecessor_with_later_payment_as_partial(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "predecessor_current_state": 3, "predecessor_current_balance": "0.00",
                "predecessor_post_payoff_state": 3,
                "later_posted_payment_count": 0,
            },
            {
                "old_credit_id": 2, "new_credit_id": 2068,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "predecessor_current_state": 1, "predecessor_current_balance": "12.00",
                "predecessor_post_payoff_state": 1,
                "later_posted_payment_count": 1,
            },
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        settlements = result["lifecycle"]["refinance"]["settlements"]
        self.assertEqual(
            [item["settlement_type"] for item in settlements],
            ["FULL_CLOSE", "PARTIAL_PAYDOWN"],
        )

    def test_refunded_later_collection_does_not_turn_full_payoff_into_partial(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [{
            "old_credit_id": 2107, "new_credit_id": 2068,
            "payoff_movement_id": "91", "payoff_amount": "146.67",
            "payoff_principal": "146.67", "payoff_interest": "0.00",
            "payoff_fee": "0.00", "payoff_penalty": "0.00",
            "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            "predecessor_current_state": 3, "predecessor_current_balance": "0.00",
            "predecessor_post_payoff_state": 1,
            "later_posted_payment_count": 0,
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            result["lifecycle"]["refinance"]["settlements"][0]["settlement_type"],
            "FULL_CLOSE",
        )

        lifecycle["refinance_incoming"][0]["later_posted_payment_count"] = 1
        genuine_partial = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload,
        )
        self.assertIn(
            "refinance_without_full_close_settlement",
            genuine_partial["quarantine_reasons"],
        )

    def test_lifecycle_plan_keeps_historical_partial_paydown_when_predecessor_closes_later(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "predecessor_current_state": 3, "predecessor_current_balance": "0.00",
                "predecessor_post_payoff_state": 3,
                "later_posted_payment_count": 0,
            },
            {
                "old_credit_id": 2, "new_credit_id": 2068,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "predecessor_current_state": 3, "predecessor_current_balance": "0.00",
                "predecessor_post_payoff_state": 1,
                "later_posted_payment_count": 6,
            },
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            [item["settlement_type"] for item in result["lifecycle"]["refinance"]["settlements"]],
            ["FULL_CLOSE", "PARTIAL_PAYDOWN"],
        )

        target["loans"] = {"ARISSTO:CRD:2": {"status": 600}}
        existing_result = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload
        )
        self.assertIn(
            "historical_partial_paydown_closed_later_requires_chain_replay:2",
            existing_result["quarantine_reasons"],
        )

        target["loans"]["ARISSTO:CRD:2068"] = {"status": 300}
        source_settlements = result["lifecycle"]["refinance"]["settlements"]
        target["refinancing_settlements"] = {"ARISSTO:CRD:2068": {
            settlement["predecessor_external_id"]: {
                "settlement_type": settlement["settlement_type"],
                "amount": settlement["payoff_amount"],
                "allocation": settlement["payoff_allocation"],
                "repayment_external_id": settlement["payoff_external_id"],
            }
            for settlement in source_settlements
        }}
        matched_result = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload
        )
        self.assertEqual(matched_result["quarantine_reasons"], [])

        target["refinancing_settlements"]["ARISSTO:CRD:2068"]["ARISSTO:CRD:2"]["amount"] = "29.50"
        changed_result = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload
        )
        self.assertIn(
            "historical_refinance_chain_rebuild_required:2",
            changed_result["quarantine_reasons"],
        )

        target["loans"].pop("ARISSTO:CRD:2068")
        target["loans"]["ARISSTO:CRD:2"] = {
            "status": 300, "latest_source_transaction_date": "2026-09-21",
            "native_transactions": [{
                "loanId": 22, "externalId": "ARISSTO:CRD-MOV:later",
                "date": "2026-09-21", "amount": "5.00", "principal": "5.00",
                "interest": "0.00", "fee": "0.00", "penalty": "0.00",
            }],
        }
        target["refinancing_settlements"] = {}
        ahead_result = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload
        )
        self.assertEqual(ahead_result["quarantine_reasons"], [])
        self.assertTrue(ahead_result["lifecycle"]["refinance"]["historical_insert_repair"])
        self.assertEqual(ahead_result["lifecycle_hash"], result["lifecycle_hash"])
        self.assertEqual(
            ahead_result["lifecycle"]["refinance"]["settlements"][1]["expected_later_transactions"],
            target["loans"]["ARISSTO:CRD:2"]["native_transactions"],
        )

        target["loans"]["ARISSTO:CRD:2"]["native_transactions"] = []
        missing_history = _build_loan_lifecycle_action(
            self.contract, loan, lifecycle, target, payload
        )
        self.assertIn(
            "historical_refinance_target_history_missing:2",
            missing_history["quarantine_reasons"],
        )

    def test_lifecycle_plan_quarantines_payment_after_historical_closed_payoff(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
                "predecessor_current_state": 3, "predecessor_current_balance": "0.00",
                "predecessor_post_payoff_state": 3,
                "later_posted_payment_count": 1,
            },
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "refinance_payment_after_closed_payoff:1", result["quarantine_reasons"]
        )

    def test_partial_refinance_component_posts_successor_before_later_predecessor_payments(self):
        predecessor = {
            "source_key": "loan:2", "depends_on": [],
            "lifecycle": {"events": [
                {"external_id": "disburse-2", "date": "2026-07-01"},
                {"external_id": "payoff-2", "date": "2026-08-07"},
                {"external_id": "payment-2", "date": "2026-09-21"},
            ]},
        }
        successor = {
            "source_key": "loan:3", "depends_on": ["loan:2"],
            "lifecycle": {
                "events": [
                    {"external_id": "disburse-3", "date": "2026-08-07"},
                    {"external_id": "payment-3", "date": "2026-09-11"},
                ],
                "refinance": {
                    "disbursement_external_id": "disburse-3",
                    "settlements": [{
                        "predecessor_source_key": "2",
                        "payoff_external_id": "payoff-2",
                        "settlement_type": "PARTIAL_PAYDOWN",
                    }],
                },
            },
        }
        calls = []

        def apply_phase(action, events, finalize):
            calls.append((action["source_key"], [event["external_id"] for event in events], finalize))
            return int(action["source_key"].split(":")[1]), False

        component = _refinance_components([successor, predecessor])[0]
        result = _replay_refinance_component(component, apply_phase)

        self.assertEqual(set(result), {"loan:2", "loan:3"})
        self.assertEqual(calls, [
            ("loan:2", ["disburse-2"], False),
            ("loan:3", ["disburse-3"], False),
            ("loan:2", ["disburse-2", "payoff-2", "payment-2"], True),
            ("loan:3", ["disburse-3", "payment-3"], True),
        ])

    def test_partial_refinance_allows_later_native_closure_only_on_existing_disbursement(self):
        settlement = {
            "predecessor_source_terminal_state": 3,
            "later_posted_payment_count": 6,
        }
        self.assertTrue(_partial_refinance_status_matches(
            settlement, 300, Decimal("134.68"), disbursement_already_posted=False,
        ))
        self.assertTrue(_partial_refinance_status_matches(
            settlement, 600, Decimal("0.00"), disbursement_already_posted=True,
        ))
        self.assertFalse(_partial_refinance_status_matches(
            settlement, 600, Decimal("0.00"), disbursement_already_posted=False,
        ))
        self.assertFalse(_partial_refinance_status_matches(
            settlement, 600, Decimal("1.00"), disbursement_already_posted=True,
        ))

    def test_mixed_component_stages_both_predecessors_before_successor(self):
        full = {
            "source_key": "loan:1784", "depends_on": [],
            "lifecycle": {"events": [
                {"external_id": "disburse-1784", "date": "2026-07-01"},
                {"external_id": "payoff-1784", "date": "2026-08-07"},
            ]},
        }
        partial = {
            "source_key": "loan:2265", "depends_on": [],
            "lifecycle": {"events": [
                {"external_id": "disburse-2265", "date": "2026-07-01"},
                {"external_id": "payoff-2265", "date": "2026-08-07"},
                {"external_id": "payment-2265", "date": "2026-09-21"},
            ]},
        }
        successor = {
            "source_key": "loan:2402", "depends_on": ["loan:1784", "loan:2265"],
            "lifecycle": {
                "events": [{"external_id": "disburse-2402", "date": "2026-08-07"}],
                "refinance": {
                    "disbursement_external_id": "disburse-2402",
                    "settlements": [
                        {"predecessor_source_key": "1784", "payoff_external_id": "payoff-1784",
                         "settlement_type": "FULL_CLOSE"},
                        {"predecessor_source_key": "2265", "payoff_external_id": "payoff-2265",
                         "settlement_type": "PARTIAL_PAYDOWN"},
                    ],
                },
            },
        }
        calls = []

        def apply_phase(action, events, finalize):
            calls.append((action["source_key"], [event["external_id"] for event in events], finalize))
            return int(action["source_key"].split(":")[1]), False

        component = _refinance_components([successor, partial, full])[0]
        _replay_refinance_component(component, apply_phase)

        self.assertEqual(calls[:3], [
            ("loan:1784", ["disburse-1784"], False),
            ("loan:2265", ["disburse-2265"], False),
            ("loan:2402", ["disburse-2402"], False),
        ])
        self.assertLess(
            calls.index(("loan:2402", ["disburse-2402"], False)),
            calls.index(("loan:2265", ["disburse-2265", "payoff-2265", "payment-2265"], True)),
        )

    def test_lifecycle_plan_quarantines_inconsistent_consolidation_liquidations(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [
            {"old_credit_id": 1, "payoff_date": "2026-06-11", "disbursement_movement_id": "100"},
            {"old_credit_id": 2, "payoff_date": "2026-06-12", "disbursement_movement_id": "101"},
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("multi_predecessor_refinance_inconsistent_liquidation", result["quarantine_reasons"])

    def test_lifecycle_plan_accepts_cross_client_consolidation_with_legacy_evidence(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["FECHA_OTORGAMIENTO"] = "2026-06-12"
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "payoff_date": "2026-06-11",
                "disbursement_movement_id": "100", "same_owner": 1,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
            },
            {
                "old_credit_id": 2, "payoff_date": "2026-06-11",
                "disbursement_movement_id": "100", "same_owner": 0,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "liquidation_id": "44", "liquidation_operator_id": "MIGRATION.USER",
            },
        ]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertNotIn("cross_client_refinance_requires_authorization", result["quarantine_reasons"])
        self.assertNotIn("isTopup", result["lifecycle"]["application_payload"])
        self.assertNotIn("sourceExactRefinancingQuoteDate", result["lifecycle"]["application_payload"])
        self.assertNotIn("sourceExactRefinancingQuoteDate", result["lifecycle"]["approval_payload"])
        evidence = result["lifecycle"]["refinance"]["settlements"][1]["legacy_cross_client_evidence"]
        self.assertEqual(evidence["authorization_basis"], "LEGACY_SOURCE_LIQUIDATION")
        self.assertEqual(evidence["source_liquidation_id"], "44")
        self.assertEqual(evidence["source_payoff_movement_id"], "92")
        self.assertEqual(evidence["source_operator_id"], "MIGRATION.USER")
        self.assertEqual(evidence["source_payoff_date"], "2026-06-11")

    def test_lifecycle_plan_quarantines_cross_client_refinance_with_incomplete_evidence(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [{
            "old_credit_id": 2, "payoff_date": "2026-06-11",
            "disbursement_movement_id": "100", "same_owner": 0,
            "payoff_movement_id": "92", "payoff_amount": "30.50",
            "payoff_principal": "30.00", "payoff_interest": "0.50",
            "payoff_fee": "0.00", "payoff_penalty": "0.00",
            "liquidation_id": "44", "liquidation_operator_id": "",
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "cross_client_refinance_incomplete_source_evidence:2",
            result["quarantine_reasons"],
        )

    def test_lifecycle_plan_quarantines_reversed_refinance_relationship(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["refinance_incoming"] = [{
            "old_credit_id": 1000, "new_credit_id": 2068,
            "payoff_movement_id": "99", "payoff_amount": "42.00",
            "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            "payoff_reversed": "1",
        }]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn("reversed_refinance_topup_not_supported", result["quarantine_reasons"])

    def test_voided_refinance_classifier_removes_only_complete_net_zero_edge(self):
        voided_link = {
            "old_credit_id": 1, "new_credit_id": 2,
            "payoff_movement_id": "10", "payoff_amount": "42.00",
            "payoff_date": "2026-01-02", "disbursement_movement_id": "20",
            "payoff_reversed": "1",
        }
        active_link = {
            "old_credit_id": 1, "new_credit_id": 3,
            "payoff_movement_id": "12", "payoff_amount": "40.00",
            "payoff_date": "2026-02-02", "disbursement_movement_id": "30",
            "payoff_reversed": "",
        }
        loans = [
            {"ID_CREDITO": 1},
            {
                "ID_CREDITO": 2, "source_state": "3", "MONTO_DESEMBOLSADO": "0",
                "ULTIMO_SALDO": "0", "SALDO_INTERES": "0",
                "SALDO_INTERES_PENDIENTE": "0", "SALDO_MORA": "0",
                "SALDO_SEGURO": "0", "SALDO_RECARGOS": "0", "SALDO_CXC": "0",
                "SALDO_TOTAL": "0",
            },
            {"ID_CREDITO": 3},
        ]
        lifecycles = {
            1: {
                "movements": [
                    {"ID_CREDITO": 1, "ID_MOVIMIENTO_CARTERA": "10", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00019", "REVERSION": "1",
                     "FECHA_OPERACION": "2026-01-02", "MONTO": "42", "MONTO_CAPITAL": "42"},
                    {"ID_CREDITO": 1, "ID_MOVIMIENTO_CARTERA": "11", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00004", "REVERSION": "",
                     "FECHA_OPERACION": "2026-01-03", "MONTO": "42", "MONTO_CAPITAL": "42"},
                ],
                "refinance_incoming": [], "refinance_outgoing": [voided_link, active_link],
            },
            2: {
                "movements": [
                    {"ID_CREDITO": 2, "ID_MOVIMIENTO_CARTERA": "20", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00002", "REVERSION": "1",
                     "FECHA_OPERACION": "2026-01-02", "MONTO": "100", "MONTO_CAPITAL": "100"},
                    {"ID_CREDITO": 2, "ID_MOVIMIENTO_CARTERA": "21", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00030", "REVERSION": "",
                     "FECHA_OPERACION": "2026-01-03", "MONTO": "100", "MONTO_CAPITAL": "100"},
                ],
                "refinance_incoming": [voided_link], "refinance_outgoing": [],
            },
            3: {
                "movements": [], "refinance_incoming": [active_link], "refinance_outgoing": [],
            },
        }

        result = _classify_voided_refinance_attempts(loans, lifecycles)

        self.assertEqual(len(result), 1)
        self.assertEqual(lifecycles[1]["refinance_outgoing"], [active_link])
        self.assertEqual(lifecycles[2]["refinance_incoming"], [])
        self.assertEqual(lifecycles[3]["refinance_incoming"], [active_link])
        self.assertEqual(lifecycles[1]["discarded_voided_refinance_movement_ids"], ["10", "11"])
        self.assertEqual(lifecycles[2]["discarded_voided_refinance_movement_ids"], ["20", "21"])
        self.assertTrue(lifecycles[2]["omit_financial_reconstruction"])

    def test_voided_refinance_classifier_fails_closed_on_nonzero_successor(self):
        link = {
            "old_credit_id": 1, "new_credit_id": 2,
            "payoff_movement_id": "10", "payoff_amount": "42.00",
            "payoff_date": "2026-01-02", "disbursement_movement_id": "20",
            "payoff_reversed": "1",
        }
        loans = [
            {"ID_CREDITO": 1},
            {
                "ID_CREDITO": 2, "source_state": "3", "MONTO_DESEMBOLSADO": "0",
                "ULTIMO_SALDO": "0", "SALDO_INTERES": "0",
                "SALDO_INTERES_PENDIENTE": "0", "SALDO_MORA": "0",
                "SALDO_SEGURO": "0", "SALDO_RECARGOS": "0", "SALDO_CXC": "0",
                "SALDO_TOTAL": "0.01",
            },
        ]
        lifecycles = {
            1: {
                "movements": [
                    {"ID_CREDITO": 1, "ID_MOVIMIENTO_CARTERA": "10", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00019", "REVERSION": "1",
                     "FECHA_OPERACION": "2026-01-02", "MONTO": "42", "MONTO_CAPITAL": "42"},
                    {"ID_CREDITO": 1, "ID_MOVIMIENTO_CARTERA": "11", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00004", "REVERSION": "",
                     "FECHA_OPERACION": "2026-01-03", "MONTO": "42", "MONTO_CAPITAL": "42"},
                ],
                "refinance_incoming": [], "refinance_outgoing": [link],
            },
            2: {
                "movements": [
                    {"ID_CREDITO": 2, "ID_MOVIMIENTO_CARTERA": "20", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00002", "REVERSION": "",
                     "FECHA_OPERACION": "2026-01-02", "MONTO": "100", "MONTO_CAPITAL": "100"},
                    {"ID_CREDITO": 2, "ID_MOVIMIENTO_CARTERA": "21", "CODIGO_SISTEMA": 4,
                     "ID_TRANSACCION": "00030", "REVERSION": "",
                     "FECHA_OPERACION": "2026-01-03", "MONTO": "100", "MONTO_CAPITAL": "100"},
                ],
                "refinance_incoming": [link], "refinance_outgoing": [],
            },
        }

        result = _classify_voided_refinance_attempts(loans, lifecycles)

        self.assertEqual(result, [])
        self.assertEqual(lifecycles[1]["refinance_outgoing"], [link])
        self.assertEqual(lifecycles[2]["refinance_incoming"], [link])
        self.assertNotIn("omit_financial_reconstruction", lifecycles[2])

    def test_lifecycle_plan_omits_classified_voided_refinance_movements(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["movements"].extend([
            {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
             "ID_TRANSACCION": "00019", "REVERSION": "1", "FECHA_OPERACION": "2026-06-21",
             "MONTO": "42", "MONTO_CAPITAL": "42"},
            {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "103", "CODIGO_SISTEMA": 4,
             "ID_TRANSACCION": "00004", "REVERSION": "", "FECHA_OPERACION": "2026-06-22",
             "MONTO": "42", "MONTO_CAPITAL": "42"},
            {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "104", "CODIGO_SISTEMA": 4,
             "ID_TRANSACCION": "00019", "REVERSION": "", "FECHA_OPERACION": "2026-06-23",
             "MONTO": "0"},
        ])
        lifecycle["refinance_outgoing"] = [{
            "old_credit_id": 2068, "new_credit_id": 3001,
            "payoff_movement_id": "104", "payoff_amount": "0",
            "payoff_date": "2026-06-23", "disbursement_movement_id": "200",
        }]
        lifecycle["voided_refinance_attempts"] = [{
            "classification": "reviewed-voided-refinance-attempt",
            "abandoned_successor_source_key": "3000",
        }]
        lifecycle["discarded_voided_refinance_movement_ids"] = ["102", "103"]

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(
            [event["source_movement_id"] for event in result["lifecycle"]["events"]],
            ["100", "101", "104"],
        )
        self.assertEqual(
            result["lifecycle"]["discarded_voided_refinance_movement_ids"], ["102", "103"]
        )

    def test_lifecycle_plan_quarantines_omitted_voided_successor_without_events(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3", "MONTO_DESEMBOLSADO": "0", "ULTIMO_SALDO": "0",
            "SALDO_INTERES": "0", "SALDO_INTERES_PENDIENTE": "0", "SALDO_MORA": "0",
            "SALDO_SEGURO": "0", "SALDO_RECARGOS": "0", "SALDO_TOTAL": "0",
        })
        lifecycle["movements"] = [
            {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "100", "CODIGO_SISTEMA": 4,
             "ID_TRANSACCION": "00002", "REVERSION": "1", "FECHA_OPERACION": "2026-06-11",
             "MONTO": "350", "MONTO_CAPITAL": "350"},
            {"ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
             "ID_TRANSACCION": "00030", "REVERSION": "", "FECHA_OPERACION": "2026-06-12",
             "MONTO": "350", "MONTO_CAPITAL": "350"},
        ]
        lifecycle["charge_details"] = []
        lifecycle["voided_refinance_attempts"] = [{
            "classification": "reviewed-voided-refinance-attempt",
            "predecessor_source_key": "1000",
        }]
        lifecycle["discarded_voided_refinance_movement_ids"] = ["100", "102"]
        lifecycle["omit_financial_reconstruction"] = True

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(
            result["quarantine_reasons"], ["reviewed_voided_refinance_attempt_omitted"]
        )
        self.assertEqual(result["lifecycle"]["events"], [])
        self.assertTrue(result["lifecycle"]["financial_reconstruction_omitted"])

    def test_lifecycle_plan_accepts_approved_undisbursed_without_origination_date(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "2", "FECHA_OTORGAMIENTO": None, "ULTIMO_SALDO": "0",
            "SALDO_TOTAL": "0", "MONTO_APROBADO": "0", "MONTO_DESEMBOLSADO": "0",
            "NO_CUOTAS_APROBADO": 0,
        })
        lifecycle["movements"] = []
        lifecycle["schedule"] = []
        lifecycle["application"].update({
            "FECHA_DESEMBOLSO": "2026-06-20", "FECHA_PACTADA": "2026-06-21",
            "MONTO_APROBADO": "400", "MONTO_SOLICITADO": "500",
            "NO_CUOTAS_APROBADO": 20, "INTERES_MONTO_APROBADO": "84",
        })

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        frozen = result["lifecycle"]
        self.assertEqual(frozen["application_payload"]["expectedDisbursementDate"], "2026-06-20")
        self.assertEqual(frozen["approval_payload"]["expectedDisbursementDate"], "2026-06-20")
        self.assertEqual(frozen["application_payload"]["principal"], "400.00")
        self.assertEqual(frozen["application_payload"]["numberOfRepayments"], 20)
        self.assertEqual(frozen["events"], [])

    def test_lifecycle_plan_does_not_require_native_loan_officer_role(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        target["staff"]["001:00037"]["loan_officer"] = False
        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(result["quarantine_reasons"], [])
        self.assertNotIn("loanOfficerId", result["lifecycle"]["application_payload"])

    def test_lifecycle_preserves_all_three_staff_roles_independently(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["collections_manager_id"] = "00044"
        loan["account_executive_id"] = "00045"
        target["staff"]["001:00044"] = {
            "id": 44, "active": True, "loan_officer": True, "office_id": 1,
        }
        target["staff"]["001:00045"] = {
            "id": 45, "active": False, "loan_officer": False, "office_id": 1,
        }
        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(result["staff_external_ids"], {
            "promoter": "001:00037", "account_executive": "001:00045",
            "collections_manager": "001:00044",
        })
        self.assertEqual(result["lifecycle"]["staff_assignment"]["promoter_staff_id"], 40)
        self.assertEqual(result["lifecycle"]["staff_assignment"]["account_executive_staff_id"], 45)
        self.assertEqual(result["lifecycle"]["staff_assignment"]["collections_manager_staff_id"], 44)
        self.assertNotIn("loanOfficerId", result["lifecycle"]["application_payload"])

    def test_lifecycle_preserves_promoter_without_deriving_loan_officer(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(result["staff_external_ids"]["promoter"], "001:00037")
        self.assertEqual(result["lifecycle"]["staff_assignment"]["promoter_staff_id"], 40)
        self.assertNotIn("loanOfficerId", result["lifecycle"]["application_payload"])

    def test_lifecycle_writer_persists_legacy_timeline_and_recovers_payment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["application"]["FECHA_APROBADO"] = "2026-07-01"
        lifecycle["application"]["FECHA_RESOLUCION"] = "2026-07-02"
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        pending = {"id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
                   "status": {"id": 100}, "transactions": [],
                   "repaymentSchedule": self.calculated_schedule(built["lifecycle"])}
        approved = {**pending, "status": {"id": 200}}
        active = {**pending, "status": {"id": 300}, "transactions": [
            {"id": 1, "externalId": "ARISSTO:CRD-MOV:100", "amount": 350},
        ]}
        paid = {**active, "charges": [{
            "externalId": "ARISSTO:CRD-INS:7001:101:0001", "amount": .1, "amountOutstanding": 0,
        }], "transactions": active["transactions"] + [{
            "id": 2, "externalId": "ARISSTO:CRD-MOV:101", "amount": 10,
            "date": [2026, 6, 20],
            "principalPortion": 8, "interestPortion": 1.9,
            "feeChargesPortion": .1, "penaltyChargesPortion": 0,
        }]}
        api = MagicMock()
        api.calculate_loan_schedule.return_value = self.calculated_schedule(built["lifecycle"])
        api.request.side_effect = [
            {"resourceId": 55}, {}, approved, {}, active, {}, paid,
        ]
        expected_collaterals = [
            {"clientCollateralId": 80, "quantity": "1.00", "valuationId": 90},
        ]
        pending_with_collateral = {**pending, "collateral": expected_collaterals}
        with (
            patch("arissto_sync.loans._find_loan", side_effect=[None, pending]),
            patch("arissto_sync.loans._ensure_loan_collaterals", return_value=expected_collaterals),
            patch(
                "arissto_sync.loans._ensure_existing_loan_collateral_attachments",
                return_value=pending_with_collateral,
            ) as attach_collaterals,
            patch("arissto_sync.loans._ensure_source_insurance_charges", side_effect=lambda api, loan, *_: loan),
            patch("arissto_sync.loans._ensure_recurring_insurance_charge", side_effect=lambda api, loan, *_: loan),
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, False))
        self.assertNotIn("collateral", api.request.call_args_list[0].args[2])
        attach_collaterals.assert_called_once_with(
            api, pending, expected_collaterals, "ARISSTO:CRD:2068", None,
        )
        self.assertEqual(api.upsert_datatable.call_args_list, [
            call(
                "credesal_loan_staff_assignment", "55",
                datatable_api_payload(built["lifecycle"]["staff_assignment"]),
            ),
            call(
                "credesal_loan_mora_terms", "55",
                datatable_api_payload(built["lifecycle"]["mora_terms"]),
            ),
            call(
                "credesal_loan_legacy_timeline", "55",
                datatable_api_payload(built["lifecycle"]["legacy_timeline"]),
            ),
        ])
        commands = [call.kwargs.get("query", {}).get("command") for call in api.request.call_args_list]
        self.assertEqual(commands, [None, "approve", None, "sourceExactDisburse", None, "sourceExactRepayment", None])
        self.assertEqual(
            [check.kwargs["selected"] for check in self.term_guard.call_args_list],
            [False, False, True],
        )
        repayment_payload = api.request.call_args_list[5].args[2]
        self.assertEqual(
            {key: repayment_payload[key] for key in (
                "principalPortion", "interestPortion", "feeChargesPortion", "penaltyChargesPortion",
            )},
            {"principalPortion": "8.00", "interestPortion": "1.90", "feeChargesPortion": "0.10",
             "penaltyChargesPortion": "0.00"},
        )
        self.assertEqual(repayment_payload["feeChargeExternalId"], "ARISSTO:CRD-INS:7001:101:0001")

    def test_full_resync_repayment_preserves_source_fee_charge_and_rebases_cutover(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        repayment = built["lifecycle"]["events"][-1]
        built["lifecycle"]["migration_cutover_date"] = repayment["date"]
        built["lifecycle"]["cutover_insurance_charge"]["amount"] = "0.10"
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {
            "action": "recover-loan",
            "entity_source_key": "2068",
            "external_id": "ARISSTO:CRD:2068",
            "full_resync_insurance_guard": {
                "policy": "source-snapshot-rebase-v1",
                "charge_external_id": built["lifecycle"]["cutover_insurance_charge"]["external_id"],
            },
            "lifecycle": built["lifecycle"],
        }
        cutover_external_id = built["lifecycle"]["cutover_insurance_charge"]["external_id"]
        disbursement = built["lifecycle"]["events"][0]
        active = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 300},
            "charges": [{
                "id": 99, "externalId": cutover_external_id,
                "amount": 0.20, "amountOutstanding": 0.20,
            }],
            "transactions": [{
                "id": 1, "externalId": disbursement["external_id"], "amount": 350,
            }],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
        }
        paid = {
            **active,
            "charges": [{
                "id": 99, "externalId": cutover_external_id,
                "amount": 0.20, "amountOutstanding": 0.10,
            }, {
                "id": 100, "externalId": repayment["historical_insurance_charges"][0]["external_id"],
                "amount": 0.10, "amountOutstanding": 0,
            }],
            "transactions": active["transactions"] + [{
                "id": 2, "externalId": repayment["external_id"], "amount": 10,
                "date": [2026, 6, 20],
                "principalPortion": 8, "interestPortion": 1.9,
                "feeChargesPortion": .1, "penaltyChargesPortion": 0,
                "loanChargePaidByList": [{"chargeId": 100, "amount": .1}],
            }],
        }
        api = MagicMock()
        api.request.side_effect = [active, active, {}, paid, paid]
        expected_collaterals = [{"clientCollateralId": 80, "quantity": "1.00", "valuationId": 90}]
        active["collateral"] = expected_collaterals
        paid["collateral"] = expected_collaterals

        with (
            patch("arissto_sync.loans._find_loan", return_value=active),
            patch("arissto_sync.loans._ensure_loan_collaterals", return_value=expected_collaterals),
            patch("arissto_sync.loans._ensure_pending_native_creation_override", return_value=active),
            patch("arissto_sync.loans._ensure_existing_loan_collateral_attachments", return_value=active),
            patch("arissto_sync.loans._ensure_source_exact_guarantors"),
            patch(
                "arissto_sync.loans._ensure_source_insurance_charges", return_value=paid,
            ) as ensure_insurance,
            patch("arissto_sync.loans._ensure_recurring_insurance_charge", return_value=paid),
            patch("arissto_sync.loans._ensure_source_exact_accrual_catchup"),
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, True))
        repayment_request = next(
            request for request in api.request.call_args_list
            if request.kwargs.get("query") == {"command": "sourceExactRepayment"}
        )
        self.assertEqual(repayment_request.args[2]["feeChargeExternalId"],
                         repayment["historical_insurance_charges"][0]["external_id"])
        self.assertEqual(ensure_insurance.call_count, 1)

    def test_source_exact_accrual_catchup_uses_frozen_cutoff_and_identity(self):
        api = MagicMock()
        action = {
            "external_id": "ARISSTO:CRD:2068",
            "lifecycle": {"migration_cutover_date": "2026-09-15"},
        }
        active = {"id": 55, "status": {"id": 300}}
        with patch("arissto_sync.loans._find_loan", return_value=active):
            refreshed = _ensure_source_exact_accrual_catchup(
                api, active, action, "run-1",
            )

        self.assertIs(refreshed, active)
        request = api.request.call_args
        self.assertEqual(request.args[:2], ("POST", "loans/55"))
        self.assertEqual(request.args[2], {
            "sourceSystem": "ARISSTO",
            "sourceLoanExternalId": "ARISSTO:CRD:2068",
            "cutoffDate": "2026-09-15",
            "dateFormat": "yyyy-MM-dd",
            "locale": "en",
        })
        self.assertEqual(request.kwargs["query"], {"command": "sourceExactAccrualCatchup"})
        self.assertEqual(
            request.kwargs["idempotency_key"],
            _attempt_idempotency_key(
                "ARISSTO:CRD:2068:source-exact-accrual-catchup:2026-09-15", "run-1",
            ),
        )

    def test_lifecycle_writer_skips_accrual_catchup_after_disbursement_reversal(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        disbursement = built["lifecycle"]["events"][0]
        built["lifecycle"].update({
            "events": [
                disbursement,
                {
                    "role": "disbursement-reversal",
                    "external_id": "ARISSTO:CRD-MOV:102",
                    "original_external_id": disbursement["external_id"],
                    "date": disbursement["date"],
                    "amount": disbursement["amount"],
                },
            ],
            "cutover_insurance_charge": None,
            "recurring_insurance_charge": None,
            "terminal_adjustment": None,
            "migration_cutover_date": "2026-09-16",
        })
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        original_transaction = {
            "id": 1,
            "externalId": disbursement["external_id"],
            "amount": 350,
        }
        active = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 300}, "charges": [],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
            "transactions": [original_transaction],
        }
        approved = {
            **active,
            "status": {"id": 200},
            "transactions": [{**original_transaction, "reversed": True}],
        }
        api = MagicMock()
        api.request.side_effect = [active, active, {}, approved, approved]

        with (
            patch("arissto_sync.loans._find_loan", return_value=active),
            patch("arissto_sync.loans._ensure_source_exact_guarantors"),
            patch("arissto_sync.loans._ensure_source_exact_accrual_catchup") as catchup,
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, True))
        commands = [call.kwargs.get("query", {}).get("command") for call in api.request.call_args_list]
        self.assertEqual(commands, [None, None, "sourceExactUndoDisbursal", None, None])
        catchup.assert_not_called()

    def test_lifecycle_writer_verifies_hidden_paid_charge_for_existing_repayment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["cutover_insurance_charge"] = None
        built["lifecycle"]["recurring_insurance_charge"] = None
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        active = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 300}, "charges": [],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
            "transactions": [
                {"id": 1, "externalId": "ARISSTO:CRD-MOV:100", "amount": 350},
                {
                    "id": 2, "externalId": "ARISSTO:CRD-MOV:101", "amount": 10,
                    "date": [2026, 6, 20],
                    "principalPortion": 8, "interestPortion": 1.9,
                    "feeChargesPortion": .1, "penaltyChargesPortion": 0,
                },
            ],
        }
        restored = {**active, "charges": [{
            "externalId": "ARISSTO:CRD-INS:7001:101:0001", "amount": .1,
            "amountOutstanding": 0,
        }]}
        api = MagicMock()
        api.request.side_effect = [active, active, restored["charges"][0]]

        with (
            patch("arissto_sync.loans._find_loan", return_value=active),
            patch("arissto_sync.loans._ensure_source_insurance_charges", return_value=restored) as ensure_charge,
            patch("arissto_sync.loans._ensure_source_exact_guarantors"),
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, True))
        ensure_charge.assert_not_called()
        self.assertEqual(api.request.call_args.args[:2],
                         ("GET", "loans/55/charges/external-id/ARISSTO:CRD-INS:7001:101:0001"))

    def test_lifecycle_writer_does_not_persist_charges_for_reversed_source_repayment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        repayment_event = built["lifecycle"]["events"][-1]
        repayment_event["source_reversed"] = True
        built["lifecycle"]["events"] = [repayment_event]
        built["lifecycle"]["cutover_insurance_charge"] = None
        built["lifecycle"]["recurring_insurance_charge"] = None
        built["lifecycle"]["terminal_adjustment"] = None
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        active = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 300}, "charges": [], "transactions": [],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
        }
        paid = {**active, "transactions": [{
            "id": 2, "externalId": repayment_event["external_id"], "amount": 10,
            "date": [2026, 6, 20],
            "principalPortion": 8, "interestPortion": 1.9,
            "feeChargesPortion": .1, "penaltyChargesPortion": 0,
        }]}
        api = MagicMock()
        api.request.side_effect = [active, {}, paid]

        with (
            patch("arissto_sync.loans._find_loan", return_value=active),
            patch("arissto_sync.loans._ensure_source_insurance_charges") as ensure_insurance,
            patch("arissto_sync.loans._ensure_source_penalty_charge") as ensure_penalty,
            patch("arissto_sync.loans._ensure_source_exact_guarantors"),
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, True))
        ensure_insurance.assert_not_called()
        ensure_penalty.assert_not_called()
        repayment_payload = api.request.call_args_list[1].args[2]
        self.assertNotIn("feeChargeExternalId", repayment_payload)
        self.assertIs(repayment_payload["transientChargeAllocation"], True)

    def test_lifecycle_writer_writes_source_exact_variations_before_approval(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["cutover_insurance_charge"] = None
        built["lifecycle"]["recurring_insurance_charge"] = None
        built["lifecycle"]["events"] = []
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        calculated = self.calculated_schedule(built["lifecycle"])
        calculated["periods"][0]["interestDue"] = "12.01"
        calculated["totalInterestCharged"] = Decimal("18.01")
        api = MagicMock()
        exact = self.calculated_schedule(built["lifecycle"])
        pending_drift = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 100}, "transactions": [], "repaymentSchedule": calculated,
        }
        pending_exact = {**pending_drift, "repaymentSchedule": exact}
        api.calculate_loan_schedule.return_value = calculated
        api.calculate_variable_loan_schedule.return_value = exact
        api.request.side_effect = [{"resourceId": 55}, {}]
        with patch(
            "arissto_sync.loans._find_loan",
            side_effect=[None, pending_drift, pending_exact],
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, False))
        variations = api.calculate_variable_loan_schedule.call_args.args[1]
        self.assertEqual(
            variations["exceptions"]["modifiedinstallments"],
            [{"dueDate": "2026-06-26", "installmentAmount": "187.00"}],
        )
        api.add_loan_schedule_variations.assert_called_once()
        self.assertEqual(
            api.request.call_args.kwargs.get("query", {}).get("command"), "approve",
        )

    def test_zero_tail_variation_is_rejected_before_the_api_preview(self):
        source = [
            {"number": 1, "due_date": "2026-11-15", "principal": "100", "interest": "5"},
            {"number": 2, "due_date": "2026-11-30", "principal": "0", "interest": "0"},
            {"number": 3, "due_date": "2026-12-15", "principal": "0", "interest": "0"},
        ]
        native = {"periods": [
            {"period": r["number"], "dueDate": r["due_date"], "principalDue": "33.33", "interestDue": "2"}
            for r in source]}
        api = MagicMock()
        action = {"lifecycle": {"schedule": source}}
        pending = {"id": 55, "status": {"id": 100}, "repaymentSchedule": native}
        with self.assertRaisesRegex(RuntimeError, "nonpositive_variation_unsupported"):
            _ensure_source_exact_pending_schedule(api, pending, action, None)
        api.calculate_variable_loan_schedule.assert_not_called()
        api.add_loan_schedule_variations.assert_not_called()

    def test_old_partial_manual_loan_is_rebased_before_recovery(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 301
        loan["PORC_INTERES_APROBADO"] = "360"
        loan["INTERES_MONTO_APROBADO"] = "60"
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        action = {"external_id": "ARISSTO:CRD:301", "lifecycle": built["lifecycle"]}
        stale = {
            "id": 275, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "interestRatePerPeriod": 30, "status": {"id": 100},
        }
        rebased = {**stale, "interestRatePerPeriod": 5}
        api = MagicMock()

        with patch("arissto_sync.loans._find_loan", return_value=rebased):
            result = _ensure_pending_native_creation_override(api, stale, action, "retry-1")

        self.assertIs(result, rebased)
        update = api.request.call_args
        self.assertEqual(update.args[:2], ("PUT", "loans/275"))
        self.assertEqual(update.args[2], {
            "locale": "en", "dateFormat": "yyyy-MM-dd", "interestRatePerPeriod": "5",
        })

    def test_native_creation_override_never_rebases_an_active_loan(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 301
        loan["PORC_INTERES_APROBADO"] = "360"
        loan["INTERES_MONTO_APROBADO"] = "60"
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        action = {"external_id": "ARISSTO:CRD:301", "lifecycle": built["lifecycle"]}
        stale = {
            "id": 275, "interestRatePerPeriod": 30, "status": {"id": 300},
        }

        with self.assertRaisesRegex(
            RuntimeError, "existing_loan_native_creation_override_conflict:interestRatePerPeriod",
        ):
            _ensure_pending_native_creation_override(MagicMock(), stale, action, "retry-1")

    def test_fixed_emi_override_never_rebases_an_existing_pending_loan(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["ID_CREDITO"] = 1441
        lifecycle["schedule"][0]["MONTO_CAPITAL"] = "1.45"
        lifecycle["schedule"][0]["MONTO_INTERES"] = "203.84"
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        action = {"external_id": "ARISSTO:CRD:1441", "lifecycle": built["lifecycle"]}
        stale = {
            "id": 275, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "fixedEmiAmount": "205.29", "status": {"id": 100},
        }

        with self.assertRaisesRegex(
            RuntimeError,
            "existing_pending_loan_immutable_native_creation_override_conflict:fixedEmiAmount",
        ):
            _ensure_pending_native_creation_override(MagicMock(), stale, action, "retry-1")

    def test_lifecycle_writer_prepares_refinance_before_source_exact_preview(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["cutover_insurance_charge"] = None
        built["lifecycle"]["recurring_insurance_charge"] = None
        built["lifecycle"]["events"] = []
        built["lifecycle"]["refinance"] = {
            "predecessor_external_id": "ARISSTO:CRD:2096",
            "settlement_classifier": "historical-post-payoff-state-v2",
        }
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"external_id": "ARISSTO:CRD:2243", "lifecycle": built["lifecycle"]}
        predecessor = {"id": 342, "clientId": 900}
        pending = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 100}, "transactions": [],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
        }
        api = MagicMock()
        api.calculate_loan_schedule.return_value = self.calculated_schedule(built["lifecycle"])
        api.request.side_effect = [{"resourceId": 55}, {}]

        def prepare_before_preview(api_arg, predecessor_arg, refinance_arg, attempt_key):
            self.assertEqual(api.calculate_loan_schedule.call_count, 0)
            return predecessor_arg

        with (
            patch("arissto_sync.loans._find_loan", side_effect=[None, predecessor, pending]),
            patch(
                "arissto_sync.loans._ensure_refinance_prepayment_ready",
                side_effect=prepare_before_preview,
            ) as prepare,
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, False))
        prepare.assert_called_once()
        preview_payload = api.calculate_loan_schedule.call_args.args[0]
        self.assertEqual(preview_payload["loanIdToClose"], 342)

    def test_lifecycle_writer_rejects_old_refinance_classification_plan(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        built["lifecycle"]["refinance"] = {"predecessor_external_id": "ARISSTO:CRD:2096"}
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"external_id": "ARISSTO:CRD:2243", "lifecycle": built["lifecycle"]}

        with self.assertRaisesRegex(RuntimeError, "loan_plan_predates_historical_refinance_classifier"):
            _apply_loan_lifecycle(MagicMock(), action, 90)

    def test_lifecycle_writer_only_closes_full_predecessor_for_mixed_consolidation(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["cutover_insurance_charge"] = None
        built["lifecycle"]["recurring_insurance_charge"] = None
        built["lifecycle"]["events"] = []
        built["lifecycle"]["refinance"] = {
            "operation_type": "CONSOLIDATION",
            "settlement_classifier": "historical-post-payoff-state-v2",
            "settlements": [
                {"predecessor_external_id": "ARISSTO:CRD:1", "settlement_type": "FULL_CLOSE"},
                {"predecessor_external_id": "ARISSTO:CRD:2", "settlement_type": "PARTIAL_PAYDOWN"},
            ],
        }
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"external_id": "ARISSTO:CRD:3", "lifecycle": built["lifecycle"]}
        full = {"id": 31, "clientId": 900}
        partial = {"id": 44, "clientId": 900}
        pending = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 100}, "transactions": [],
            "repaymentSchedule": self.calculated_schedule(built["lifecycle"]),
        }
        api = MagicMock()
        api.calculate_loan_schedule.return_value = self.calculated_schedule(built["lifecycle"])
        api.request.side_effect = [{"resourceId": 55}, {}]

        with (
            patch("arissto_sync.loans._find_loan", side_effect=[None, full, partial, pending]),
            patch("arissto_sync.loans._ensure_refinance_prepayment_ready") as prepare,
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, False))
        prepare.assert_called_once_with(api, full, built["lifecycle"]["refinance"]["settlements"][0], None)
        preview_payload = api.calculate_loan_schedule.call_args.args[0]
        self.assertEqual(preview_payload["loanIdsToClose"], [31])
        self.assertEqual(preview_payload["loanIdToClose"], 31)
        create_payload = api.request.call_args_list[0].args[2]
        self.assertEqual(create_payload["loanIdsToClose"], [31])
        self.assertEqual(create_payload["loanIdToClose"], 31)

    def test_lifecycle_writer_rejects_recovered_schedule_drift_before_continuing(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        built["lifecycle"].pop("interest_recalculation_policy", None)
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        calculated = self.calculated_schedule(built["lifecycle"])
        calculated["periods"][0]["dueDate"] = [2026, 6, 27]
        existing = {
            "id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
            "status": {"id": 300}, "transactions": [], "repaymentSchedule": calculated,
        }
        api = MagicMock()

        with (
            patch("arissto_sync.loans._find_loan", return_value=existing),
            self.assertRaisesRegex(RuntimeError, "existing_loan_schedule_mismatch_before_continue"),
        ):
            _apply_loan_lifecycle(api, action, 90)

        api.request.assert_not_called()

    def test_lifecycle_writer_rejects_plan_without_frozen_writer_version(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        built["lifecycle"].pop("schedule_writer")
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}

        with self.assertRaisesRegex(
            RuntimeError, "loan_plan_predates_source_exact_schedule_writer",
        ):
            _apply_loan_lifecycle(MagicMock(), action, 90)

    def test_apply_guard_accepts_frozen_quarantine_and_rejects_reason_drift(self):
        loan = {"ID_CREDITO": 346, "line_id": "00010"}
        source_product = {"line_id": "00010"}
        settings = SimpleNamespace(
            target=SimpleNamespace(name="local", fingerprint="sandbox"),
            source=SimpleNamespace(),
        )
        inspection = {
            "source_blockers": [], "target_blockers": [],
            "schema_signature": "source-schema", "target_schema_signature": "target-schema",
        }
        cases = [
            ("reviewed quarantine", "quarantine-loan",
             ["reviewed_voided_refinance_attempt_omitted"],
             ["reviewed_voided_refinance_attempt_omitted"], True),
            ("propagated chain quarantine", "quarantine-loan",
             ["refinance_chain_quarantined:loan:1728:non_monotonic_source_schedule_dates"],
             [], True),
            ("new quarantine", "create-loan", [], ["new_source_problem"], False),
            ("changed quarantine", "quarantine-loan", ["old_source_problem"],
             ["new_source_problem"], False),
            ("resolved quarantine", "quarantine-loan", ["old_source_problem"], [], False),
            ("frozen missing metrics", "quarantine-loan",
             ["missing_final_metric_source_snapshot"], [], True),
            ("newly missing metrics", "create-loan", [], [], False),
            ("metrics became available", "quarantine-loan",
             ["missing_final_metric_source_snapshot"], [], False),
        ]
        for label, disposition, planned_reasons, rebuilt_reasons, accepted in cases:
            with self.subTest(label=label):
                lifecycle = {"refinance": None, "events": [], "expected": {"source_state": "1"}, "interest_recalculation_policy": "source-exact-off-v1"}
                if label not in {"frozen missing metrics", "newly missing metrics"}:
                    lifecycle["final_metric_alignment"] = {"revision": 1}
                source_hash = _stable_hash({
                    "header": loan, "lifecycle": _loan_source_hash_view(lifecycle),
                })
                action = {
                    "entity_type": "loan", "entity_source_key": "346",
                    "source_key": "loan:346", "external_id": "ARISSTO:CRD:346",
                    "action": disposition, "quarantine_reasons": planned_reasons,
                    "source_hash": source_hash, "lifecycle": lifecycle,
                }
                state = MagicMock()
                state.plan.return_value = {
                    "block": "loans", "target_fingerprint": "sandbox",
                    "source_fingerprint": "arissto", "contract_hash": self.contract.digest,
                    "document": {
                        "component_alignment_plan_revision": 10, "historical_replay_policy": "source-exact-off-v1", "final_metric_alignment_revision": 2, "accrual_control_revision": 1,
                        "source_observed_at": "2026-10-26T15:00:00Z",
                        "applicable": True, "product_writer_registered": True,
                        "loan_writer_registered": True, "collateral_writer_registered": True,
                        "schema_signature": "source-schema",
                        "target_schema_signature": "target-schema",
                        "migration_cutover_date": "2026-09-24",
                        "scope": {}, "actions": [action], "client_office_transfers": [],
                    },
                }
                with (
                    patch("arissto_sync.loans.source_fingerprint", return_value="arissto"),
                    patch("arissto_sync.loans._plan_scope_inspections", return_value=[inspection]),
                    patch("arissto_sync.loans.extract_loan_plan_rows", return_value=([loan], [source_product])),
                    patch("arissto_sync.loans.extract_loan_lifecycle_rows", return_value={346: {}}),
                    patch("arissto_sync.loans.attach_loan_cutover_source_evidence"),
                    patch("arissto_sync.loans.resolve_loan_product_target", return_value={"resources": {}}),
                    patch("arissto_sync.loans.build_loan_product_payload", return_value={}),
                    patch("arissto_sync.loans._build_loan_lifecycle_action", return_value={
                        "lifecycle": lifecycle, "quarantine_reasons": rebuilt_reasons,
                    }),
                    patch("arissto_sync.loans._collateral_runtime_contract", return_value=([], [], [])),
                ):
                    if accepted:
                        returned_plan, _ = _loan_apply_guard(
                            settings, state, self.contract, "frozen-plan", None,
                        )
                        self.assertEqual(returned_plan["document"]["actions"][0]["action"], disposition)
                    else:
                        with self.assertRaisesRegex(
                            RuntimeError, "Loan target or source became inapplicable after planning",
                        ):
                            _loan_apply_guard(settings, state, self.contract, "frozen-plan", None)

    def test_apply_guard_rejects_old_refinance_plan_before_target_or_source_reads(self):
        state = MagicMock()
        state.plan.return_value = {
            "block": "loans", "target_fingerprint": "sandbox", "source_fingerprint": "arissto",
            "contract_hash": self.contract.digest,
            "document": {
                "component_alignment_plan_revision": 10, "historical_replay_policy": "source-exact-off-v1", "final_metric_alignment_revision": 2, "accrual_control_revision": 1,
                        "source_observed_at": "2026-10-26T15:00:00Z",
                "applicable": True,
                "product_writer_registered": True,
                "loan_writer_registered": True,
                "collateral_writer_registered": True,
                "client_office_transfers": [],
                "actions": [{"entity_type": "loan", "lifecycle": {"refinance": {
                    "settlement_classifier": "terminal-status-v1",
                }}}],
            },
        }
        settings = SimpleNamespace(
            target=SimpleNamespace(name="local", fingerprint="sandbox"),
            source=SimpleNamespace(),
        )
        with (
            patch("arissto_sync.loans.source_fingerprint", return_value="arissto"),
            patch("arissto_sync.loans._plan_scope_inspections") as inspect,
            self.assertRaisesRegex(RuntimeError, "historical_policy_not_off|predates the historical refinancing classifier"),
        ):
            _loan_apply_guard(settings, state, self.contract, "old-plan", None)
        inspect.assert_not_called()

    def test_apply_guard_rejects_plan_without_dated_component_guards(self):
        state = MagicMock()
        state.plan.return_value = {
            "block": "loans", "target_fingerprint": "sandbox", "source_fingerprint": "arissto",
            "contract_hash": self.contract.digest, "document": {"applicable": True},
        }
        settings = SimpleNamespace(
            target=SimpleNamespace(name="local", fingerprint="sandbox"), source=SimpleNamespace(),
        )
        with (
            patch("arissto_sync.loans.source_fingerprint", return_value="arissto"),
            self.assertRaisesRegex(RuntimeError, "predates_dated_component_and_event_guards"),
        ):
            _loan_apply_guard(settings, state, self.contract, "old-plan", None)

    def test_closed_source_loan_keeps_cash_exact_and_uses_explicit_cutover_adjustment(self):
        self.assert_closed_source_terminal_adjustment("2.00")

    def test_one_cent_terminal_residual_is_adjusted_to_close_the_loan(self):
        self.assert_closed_source_terminal_adjustment("0.01")

    def assert_closed_source_terminal_adjustment(self, adjustment_amount):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3", "ULTIMO_SALDO": "0", "SALDO_INTERES": "0",
            "SALDO_SEGURO": "0", "SALDO_TOTAL": "0",
        })
        lifecycle["movements"][-1].update({"CODIGO_SISTEMA": 4, "ID_TRANSACCION": "00001"})
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        self.assertEqual(built["lifecycle"]["events"][-1]["role"], "repayment")
        self.assertEqual(
            built["lifecycle"]["terminal_adjustment"]["external_id"],
            "ARISSTO:CRD-CUTOVER:2068",
        )
        built["lifecycle"]["mora_terms"]["fineract_starts_on"] = "2026-06-21"
        action = {"entity_source_key": "2068", "external_id": "ARISSTO:CRD:2068", "lifecycle": built["lifecycle"]}
        pending = {"id": 55, "loanProductId": 90, "isInterestRecalculationEnabled": True, "clientId": 900, "principal": 350,
                   "status": {"id": 100}, "transactions": [],
                   "repaymentSchedule": self.calculated_schedule(built["lifecycle"])}
        approved = {**pending, "status": {"id": 200}}
        active = {**pending, "status": {"id": 300}, "transactions": [
            {"id": 1, "externalId": "ARISSTO:CRD-MOV:100", "amount": 350},
        ]}
        paid = {**active, "summary": {
            "principalOutstanding": 0, "interestOutstanding": adjustment_amount,
            "feeChargesOutstanding": 0, "penaltyChargesOutstanding": 0,
            "totalOutstanding": adjustment_amount,
        }, "charges": [{
            "externalId": "ARISSTO:CRD-INS:7001:101:0001", "amount": .1, "amountOutstanding": 0,
        }],
                "transactions": active["transactions"] + [{
            "id": 2, "externalId": "ARISSTO:CRD-MOV:101", "amount": 10,
            "date": [2026, 6, 20],
            "principalPortion": 8, "interestPortion": 1.9,
            "feeChargesPortion": .1, "penaltyChargesPortion": 0,
        }]}
        closed = {**pending, "status": {"id": 600}, "summary": {
            "principalOutstanding": 0, "interestOutstanding": 0,
            "feeChargesOutstanding": 0, "penaltyChargesOutstanding": 0,
            "totalOutstanding": 0,
        },
                  "transactions": paid["transactions"] + [{
            "id": 3, "externalId": "ARISSTO:CRD-CUTOVER:2068", "amount": adjustment_amount,
            "principalPortion": 0, "interestPortion": adjustment_amount,
            "feeChargesPortion": 0, "penaltyChargesPortion": 0,
        }]}
        api = MagicMock()
        api.calculate_loan_schedule.return_value = self.calculated_schedule(built["lifecycle"])
        api.request.side_effect = [
            {"resourceId": 55}, {}, approved, {}, active, {}, paid, paid, {}, closed,
        ]
        with (
            patch("arissto_sync.loans._find_loan", side_effect=[None, pending]),
            patch("arissto_sync.loans._ensure_source_insurance_charges", side_effect=lambda api, loan, *_: loan),
        ):
            loan_id, recovered = _apply_loan_lifecycle(api, action, 90)

        self.assertEqual((loan_id, recovered), (55, False))
        commands = [call.kwargs.get("query", {}).get("command") for call in api.request.call_args_list]
        self.assertEqual(
            commands,
            [
                None,
                "approve",
                None,
                "sourceExactDisburse",
                None,
                "sourceExactRepayment",
                None,
                None,
                "sourceExactTerminalAdjustment",
                None,
            ],
        )
        terminal_request = api.request.call_args_list[8]
        self.assertEqual(terminal_request.args[2]["transactionAmount"], adjustment_amount)
        self.assertEqual(terminal_request.args[2]["principalPortion"], "0.00")
        self.assertEqual(terminal_request.args[2]["interestPortion"], adjustment_amount)
        self.assertEqual(terminal_request.args[2]["feeChargesPortion"], "0.00")
        self.assertEqual(terminal_request.args[2]["penaltyChargesPortion"], "0.00")

    def test_closed_mobile_collection_payoff_keeps_payment_type_and_separate_adjustment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({"source_state": "3", "ULTIMO_SALDO": "0", "SALDO_TOTAL": "0"})
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(built["quarantine_reasons"], [])
        self.assertEqual(built["lifecycle"]["events"][-1]["role"], "mobile-collection-repayment")
        self.assertEqual(built["lifecycle"]["events"][-1]["payment_type_id"], 9)
        self.assertIsNotNone(built["lifecycle"]["terminal_adjustment"])

    def test_closed_stale_insurance_residue_uses_zero_native_balance_and_exact_events(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3",
            "ULTIMO_SALDO": "0",
            "SALDO_INTERES": "0",
            "SALDO_INTERES_PENDIENTE": "0",
            "SALDO_MORA": "0",
            "SALDO_RECARGOS": "0",
            "SALDO_CXC": "0",
            "SALDO_SEGURO": "0.60",
            "SALDO_TOTAL": "0",
        })
        lifecycle["movements"][-1].update({"CODIGO_SISTEMA": 4, "ID_TRANSACCION": "00001"})

        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(
            built["lifecycle"]["closed_stale_insurance_residue_policy"],
            {
                "classification": "closed-stale-source-insurance-residue",
                "source_insurance_residue": "0.60",
                "authoritative_terminal_total": "0.00",
                "native_fee_balance": "0.00",
                "requires_source_exact_event_reconstruction": True,
            },
        )
        self.assertEqual(built["lifecycle"]["expected"]["fee_balance"], "0.00")
        self.assertEqual(len(built["lifecycle"]["events"]), 2)
        self.assertEqual(built["lifecycle"]["events"][-1]["role"], "repayment")
        self.assertIsNotNone(built["lifecycle"]["terminal_adjustment"])
        self.assertNotIn(
            "closed_stale_insurance_residue_missing_exact_event_reconstruction",
            built["quarantine_reasons"],
        )

    def test_closed_stale_insurance_residue_classifier_fails_closed_on_near_matches(self):
        mutations = {
            "active": {"source_state": "1"},
            "nonzero-principal": {"ULTIMO_SALDO": "0.01"},
            "nonzero-interest": {"SALDO_INTERES": "0.01"},
            "nonzero-pending-interest": {"SALDO_INTERES_PENDIENTE": "0.01"},
            "nonzero-mora": {"SALDO_MORA": "0.01"},
            "nonzero-surcharge": {"SALDO_RECARGOS": "0.01"},
            "nonzero-receivable": {"SALDO_CXC": "0.01"},
            "nonzero-total": {"SALDO_TOTAL": "0.01"},
            "no-insurance-residue": {"SALDO_SEGURO": "0"},
        }
        for name, mutation in mutations.items():
            with self.subTest(name=name):
                loan, lifecycle, target, payload = self.lifecycle_fixture()
                loan.update({
                    "source_state": "3",
                    "ULTIMO_SALDO": "0",
                    "SALDO_INTERES": "0",
                    "SALDO_INTERES_PENDIENTE": "0",
                    "SALDO_MORA": "0",
                    "SALDO_RECARGOS": "0",
                    "SALDO_CXC": "0",
                    "SALDO_SEGURO": "0.60",
                    "SALDO_TOTAL": "0",
                    **mutation,
                })

                built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

                self.assertIsNone(
                    built["lifecycle"]["closed_stale_insurance_residue_policy"]
                )

    def test_closed_stale_insurance_residue_without_events_is_quarantined(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3",
            "ULTIMO_SALDO": "0",
            "SALDO_INTERES": "0",
            "SALDO_INTERES_PENDIENTE": "0",
            "SALDO_MORA": "0",
            "SALDO_RECARGOS": "0",
            "SALDO_CXC": "0",
            "SALDO_SEGURO": "0.60",
            "SALDO_TOTAL": "0",
        })
        lifecycle["movements"] = []
        lifecycle["charge_details"] = []

        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertIn(
            "closed_stale_insurance_residue_missing_exact_event_reconstruction",
            built["quarantine_reasons"],
        )

    def test_closed_loan_with_reversed_then_reissued_disbursement_gets_terminal_adjustment(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan.update({
            "source_state": "3", "ULTIMO_SALDO": "0", "SALDO_INTERES": "0",
            "SALDO_SEGURO": "0", "SALDO_TOTAL": "0",
        })
        lifecycle["movements"].insert(1, {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "102", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00030", "REVERSION": "", "FECHA_OPERACION": "2026-06-11",
            "MONTO": "350", "MONTO_CAPITAL": "350",
        })
        lifecycle["movements"].insert(2, {
            "ID_CREDITO": 2068, "ID_MOVIMIENTO_CARTERA": "103", "CODIGO_SISTEMA": 4,
            "ID_TRANSACCION": "00002", "REVERSION": "", "FECHA_OPERACION": "2026-06-11",
            "MONTO": "350", "MONTO_CAPITAL": "350",
        })

        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(
            [event["role"] for event in built["lifecycle"]["events"][:3]],
            ["disbursement", "disbursement-reversal", "disbursement"],
        )
        self.assertIsNotNone(built["lifecycle"]["terminal_adjustment"])

    def test_cutover_interest_uses_completed_close_without_adding_pending_bucket(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        loan["SALDO_INTERES"] = "82.79"
        loan["SALDO_INTERES_PENDIENTE"] = "82.79"
        loan["_mora_cutover_snapshot"] = {
            "SALDO_INTERES": "62.79", "SALDO_VENCIDO_CAPITAL": "25.48",
            "SALDO_MORA": "0.00", "INTERES_MORA_APROBADO": "0.42",
            "SALDO_PAGADO_CAPITAL": "100.00", "SALDO_RECARGOS": "2.00",
            "SALDO_SEGURO": "3.00", "SALDO_TOTAL": "317.79",
            "ID_ESTADO_CARTERA": 1,
        }
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        self.assertEqual(
            built["lifecycle"]["expected"]["principal_balance"],
            format(Decimal(str(loan["MONTO_DESEMBOLSADO"])) - Decimal("100.00"), "f"),
        )
        self.assertEqual(built["lifecycle"]["expected"]["interest_balance"], "62.79")
        self.assertEqual(built["lifecycle"]["expected"]["due_principal_balance"], "25.48")
        self.assertEqual(built["lifecycle"]["expected"]["penalty_balance"], "2.00")
        self.assertEqual(built["lifecycle"]["expected"]["fee_balance"], "3.00")
        self.assertEqual(built["lifecycle"]["expected"]["total_outstanding"], "317.79")

    @patch("arissto_sync.loan_daily_interest_canary.native_interest_as_of",
           side_effect=lambda loan, day: (Decimal(str(
               (loan.get("summary") or {}).get("totalUnpaidPayableDueInterest", 0)
           )) + Decimal(str(
               (loan.get("summary") or {}).get("totalUnpaidPayableNotDueInterest", 0)
           ))).quantize(Decimal("0.01")))
    def test_reconcile_validates_balances_transactions_and_balanced_journal(self, _projection):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        built = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)
        # Explicit legacy-policy coverage; current historical replay is tested separately.
        built["lifecycle"]["interest_recalculation_policy"] = "daily-native-v1"
        built["lifecycle"]["migration_cutover_date"] = "2026-06-21"
        built["lifecycle"]["expected"]["due_principal_balance"] = "0.00"
        action = {
            "source_key": "loan:2068", "entity_type": "loan", "external_id": "ARISSTO:CRD:2068",
            "lifecycle": built["lifecycle"],
        }
        target_loan = {
            "id": 55, "status": {"id": 300, "value": "Active"},
            "summary": {"principalOutstanding": 342, "interestOutstanding": 1.9,
                        "totalUnpaidPayableDueInterest": 1.0,
                        "totalUnpaidPayableNotDueInterest": .9,
                        "feeChargesOutstanding": .1, "penaltyChargesOutstanding": 0,
                        "totalOutstanding": 344},
            "repaymentSchedule": {
                "totalPrincipalExpected": 350, "totalInterestCharged": 18,
                "periods": [
                    {"period": 1, "dueDate": [2026, 6, 26], "principalDue": 175,
                     "interestDue": 12},
                    {"period": 2, "dueDate": [2026, 7, 11], "principalDue": 175,
                     "interestDue": 6},
                ],
            },
            "transactions": [
                {"id": 1, "externalId": "ARISSTO:CRD-MOV:100", "amount": 350,
                 "date": [2026, 6, 11]},
                {"id": 2, "externalId": "ARISSTO:CRD-MOV:101", "amount": 10,
                 "date": [2026, 6, 20],
                 "principalPortion": 8, "interestPortion": 1.9,
                 "feeChargesPortion": .1, "penaltyChargesPortion": 0},
            ],
        }
        state = MagicMock()
        state.run.return_value = {"block": "loans", "target_fingerprint": "target", "plan_id": "plan"}
        state.plan.return_value = {
            "contract_hash": self.contract.digest, "document": {"actions": [action]},
        }
        state.run_items.return_value = [{"source_key": "loan:2068", "status": "succeeded"}]
        api = MagicMock()
        assignment = built["lifecycle"]["staff_assignment"]
        api.datatable_data.return_value = {
            "columnHeaders": [{"columnName": column} for column in assignment],
            "data": [{"row": list(assignment.values())}],
        }
        api.request.return_value = {"pageItems": [
            {"amount": 10, "entryType": {"value": "DEBIT"}},
            {"amount": 10, "entryType": {"value": "CREDIT"}},
        ]}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            result = reconcile_loans(settings, state, self.contract, "run")
        self.assertTrue(result["ok"])
        self.assertEqual(result["mismatches"], [])
        self.assertNotIn(
            "interest_balance", {row["kind"] for row in result["variances"]}
        )

        target_loan["summary"]["penaltyChargesOutstanding"] = .01
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            penny_mora = reconcile_loans(settings, state, self.contract, "run")
        self.assertIn("penalty_balance", {row["kind"] for row in penny_mora["mismatches"]})
        target_loan["summary"]["penaltyChargesOutstanding"] = 0

        target_loan["transactions"][1]["date"] = [2026, 6, 21]
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            wrong_date = reconcile_loans(settings, state, self.contract, "run")
        self.assertIn("transaction_date", {row["kind"] for row in wrong_date["mismatches"]})
        target_loan["transactions"][1]["date"] = [2026, 6, 20]

        # Remaining contractual interest is not the Arissto accrued-interest
        # comparator. Changing only that future-inclusive value must not create
        # an accrued-interest variance.
        target_loan["summary"]["interestOutstanding"] = 99
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            future_contractual_interest = reconcile_loans(
                settings, state, self.contract, "run"
            )
        self.assertNotIn(
            "interest_balance",
            {row["kind"] for row in future_contractual_interest["variances"]},
        )

        target_loan["summary"]["totalUnpaidPayableNotDueInterest"] = .8
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            accrued_interest_drift = reconcile_loans(
                settings, state, self.contract, "run"
            )
        interest_variance = next(
            row for row in accrued_interest_drift["variances"]
            if row["kind"] == "interest_balance"
        )
        self.assertEqual(interest_variance["classification"], "native_interest_recalculation_variance")
        self.assertEqual(interest_variance["source"], "1.90")
        self.assertEqual(interest_variance["target"], "1.80")
        self.assertEqual(interest_variance["native_as_of"], "2026-06-21")
        target_loan["summary"]["interestOutstanding"] = 1.9
        target_loan["summary"]["totalUnpaidPayableNotDueInterest"] = .9

        # Due principal is the unpaid part of installments due by the last
        # Arissto-owned day, not all outstanding principal.
        built["lifecycle"]["migration_cutover_date"] = "2026-07-01"
        built["lifecycle"]["expected"]["due_principal_balance"] = "10.00"
        target_loan["repaymentSchedule"]["periods"][0]["principalOutstanding"] = 10
        target_loan["repaymentSchedule"]["periods"][1]["principalOutstanding"] = 175
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            due_principal_match = reconcile_loans(settings, state, self.contract, "run")
        self.assertNotIn("due_principal_balance", {row["kind"] for row in due_principal_match["mismatches"]})
        target_loan["repaymentSchedule"]["periods"][0]["principalOutstanding"] = 9
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            due_principal_drift = reconcile_loans(settings, state, self.contract, "run")
        self.assertIn("due_principal_balance", {row["kind"] for row in due_principal_drift["variances"]})
        built["lifecycle"]["expected"]["due_principal_balance"] = "0.00"
        built["lifecycle"]["migration_cutover_date"] = "2026-06-21"
        target_loan["repaymentSchedule"]["periods"][0].pop("principalOutstanding")
        target_loan["repaymentSchedule"]["periods"][1].pop("principalOutstanding")

        # Approved loans have no generated schedule summary yet. Missing native
        # accrued-interest projections are valid only when the source expects
        # no accrued interest.
        active_status = target_loan["status"]
        active_summary = target_loan["summary"]
        source_interest_balance = built["lifecycle"]["expected"]["interest_balance"]
        target_loan["status"] = {"id": 200, "value": "Approved"}
        target_loan["summary"] = {}
        built["lifecycle"]["expected"]["interest_balance"] = "0.00"
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            approved_without_projection = reconcile_loans(
                settings, state, self.contract, "run"
            )
        self.assertNotIn(
            "target_accrued_interest_projection_missing",
            {row["kind"] for row in approved_without_projection["mismatches"]},
        )
        built["lifecycle"]["expected"]["interest_balance"] = "0.01"
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            approved_with_source_interest = reconcile_loans(
                settings, state, self.contract, "run"
            )
        self.assertIn(
            "interest_balance",
            {row["kind"] for row in approved_with_source_interest["variances"]},
        )
        target_loan["status"] = active_status
        target_loan["summary"] = active_summary
        built["lifecycle"]["expected"]["interest_balance"] = source_interest_balance

        # A zero-cash native refinance is represented only by its loan-to-loan
        # transfer disbursement. Fineract persists the deterministic transfer
        # identity instead of the source movement's base external ID.
        disbursement = built["lifecycle"]["events"][0]
        transfer_external_id = f"{disbursement['external_id']}:REFINANCE:1000"
        built["lifecycle"]["refinance"] = {
            "disbursement_external_id": disbursement["external_id"],
            "settlements": [{
                "predecessor_source_key": "1000",
                "predecessor_external_id": "ARISSTO:LOAN:1000",
                "transfer_external_id": transfer_external_id,
            }],
        }
        target_loan["refinancingSettlements"] = [{"loanId": 55}]
        target_loan["transactions"][0]["externalId"] = transfer_external_id
        target_loan["transactions"][0]["type"] = {"id": 1}
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            zero_cash_refinance = reconcile_loans(settings, state, self.contract, "run")
        self.assertTrue(zero_cash_refinance["ok"], zero_cash_refinance["mismatches"])
        self.assertNotIn(
            "transaction_missing", {row["kind"] for row in zero_cash_refinance["mismatches"]}
        )
        target_loan["transactions"][0].pop("type")
        target_loan["transactions"][0]["externalId"] = disbursement["external_id"]
        target_loan.pop("refinancingSettlements")
        built["lifecycle"]["refinance"] = None

        # Historical predecessor loans can retain the deterministic refinancing
        # transfer identity even though their plan records the base movement ID.
        target_loan["transactions"][0].update({
            "externalId": f"{disbursement['external_id']}:REFINANCE:2060",
            "type": {"id": 1},
        })
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            historical_refinance_alias = reconcile_loans(
                settings, state, self.contract, "run"
            )
        self.assertTrue(
            historical_refinance_alias["ok"], historical_refinance_alias["mismatches"]
        )
        self.assertNotIn(
            "transaction_missing",
            {row["kind"] for row in historical_refinance_alias["mismatches"]},
        )
        target_loan["transactions"].append({
            "id": 99,
            "externalId": f"{disbursement['external_id']}:REFINANCE:2061",
            "type": {"id": 1},
            "amount": 350,
        })
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
            self.assertRaisesRegex(
                RuntimeError, "ambiguous_target_refinance_disbursement_alias"
            ),
        ):
            reconcile_loans(settings, state, self.contract, "run")
        target_loan["transactions"].pop()
        target_loan["transactions"][0].pop("type")
        target_loan["transactions"][0]["externalId"] = disbursement["external_id"]

        target_loan["repaymentSchedule"]["periods"][0]["dueDate"] = [2026, 6, 27]
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            schedule_date_drift = reconcile_loans(settings, state, self.contract, "run")
        self.assertTrue(schedule_date_drift["ok"])
        self.assertIn("schedule_due_date", {row["kind"] for row in schedule_date_drift["variances"]})
        target_loan["repaymentSchedule"]["periods"][0]["dueDate"] = [2026, 6, 26]

        target_loan["repaymentSchedule"]["periods"][0]["principalDue"] = 174.99
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            installment_amount_drift = reconcile_loans(settings, state, self.contract, "run")
        self.assertTrue(installment_amount_drift["ok"])
        self.assertIn(
            "schedule_principal", {row["kind"] for row in installment_amount_drift["variances"]}
        )
        target_loan["repaymentSchedule"]["periods"][0]["principalDue"] = 175

        target_loan["transactions"][1]["interestPortion"] = 1.8
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            allocation_drift = reconcile_loans(settings, state, self.contract, "run")
        self.assertFalse(allocation_drift["ok"])
        allocation = next(
            row for row in allocation_drift["mismatches"] if row["kind"] == "transaction_allocation"
        )
        self.assertEqual(allocation["classification"], "blocking_historical_allocation_mismatch")
        target_loan["transactions"][1]["interestPortion"] = 1.9

        built["lifecycle"]["schedule_reconciliation_policy"] = "reviewed-manual-adjustment"
        target_loan["repaymentSchedule"]["periods"][0]["dueDate"] = [2026, 6, 27]
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            reviewed_exception = reconcile_loans(settings, state, self.contract, "run")
        self.assertTrue(reviewed_exception["ok"])
        exception = next(
            row for row in reviewed_exception["variances"] if row["kind"] == "schedule_due_date"
        )
        self.assertEqual(exception["classification"], "native_recalculated_schedule_variance")
        built["lifecycle"]["schedule_reconciliation_policy"] = "exact-source-schedule"
        target_loan["repaymentSchedule"]["periods"][0]["dueDate"] = [2026, 6, 26]

        target_loan["summary"]["principalOutstanding"] = 341
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            drifted = reconcile_loans(settings, state, self.contract, "run")
        self.assertFalse(drifted["ok"])
        self.assertIn("principal_balance", {row["kind"] for row in drifted["mismatches"]})

        built["lifecycle"]["expected"]["source_state"] = "3"
        with (
            patch("arissto_sync.loans.FineractApi", return_value=api),
            patch("arissto_sync.loans._find_loan", return_value=target_loan),
        ):
            closed_drift = reconcile_loans(settings, state, self.contract, "run")
        self.assertFalse(closed_drift["ok"])
        self.assertIn("principal_balance", {row["kind"] for row in closed_drift["mismatches"]})

    def test_mora_cutover_uses_unpaid_historical_penalty_before_creating_an_opening_charge(self):
        api = MagicMock()
        loan = {"id": 81, "status": {"id": 300},
                "summary": {"penaltyChargesOutstanding": "0.31"},
                "charges": [{"externalId": "ARISSTO:CRD-MOV:1:PENALTY", "amountOutstanding": "0.31"}]}
        action = {"entity_source_key": "1807", "lifecycle": {
            "mora_terms": {"source_mora_balance": "0.31", "fineract_starts_on": "2026-10-20"},
            "mora_opening_charge_id": 11,
        }}

        self.assertIs(_ensure_source_mora_opening_charge(api, loan, action, None), loan)
        api.request.assert_not_called()

    def test_mora_cutover_posts_only_the_missing_source_balance(self):
        api = MagicMock()
        loan = {"id": 81, "status": {"id": 300},
                "summary": {"penaltyChargesOutstanding": "0.20"}, "charges": []}
        updated = {"id": 81, "status": {"id": 300},
                   "summary": {"penaltyChargesOutstanding": "0.31"},
                   "charges": [{"externalId": "ARISSTO:CRD-MORA-CUTOVER:1807",
                                "amountOutstanding": "0.11"}]}
        api.request.side_effect = [{}, updated]
        action = {"entity_source_key": "1807", "lifecycle": {
            "mora_terms": {"source_mora_balance": "0.31", "fineract_starts_on": "2026-10-20"},
            "mora_opening_charge_id": 11,
        }}

        self.assertIs(_ensure_source_mora_opening_charge(api, loan, action, None), updated)
        payload = api.request.call_args_list[0].args[2]
        self.assertEqual(payload["amount"], "0.11")
        self.assertEqual(payload["dueDate"], "2026-10-19")

    def test_mora_cutover_uses_namespaced_proof_charge_identity(self):
        api = MagicMock()
        loan = {"id": 81, "status": {"id": 300},
                "summary": {"penaltyChargesOutstanding": "0.20"}, "charges": []}
        external_id = "PROOF:freeze-history-v3:ARISSTO:CRD-MORA-CUTOVER:1826"
        updated = {"id": 81, "status": {"id": 300},
                   "summary": {"penaltyChargesOutstanding": "0.31"},
                   "charges": [{"externalId": external_id, "amountOutstanding": "0.11"}]}
        api.request.side_effect = [{}, updated]
        action = {"entity_source_key": "1826", "lifecycle": {
            "mora_terms": {"source_mora_balance": "0.31", "fineract_starts_on": "2026-10-20"},
            "mora_opening_charge_id": 11,
            "mora_opening_charge_external_id": external_id,
        }}

        self.assertIs(_ensure_source_mora_opening_charge(api, loan, action, None), updated)
        self.assertEqual(api.request.call_args_list[0].args[2]["externalId"], external_id)

    def test_product_payload_is_complete_and_target_specific(self):
        resources = self.target_resources()
        payload = build_loan_product_payload(
            self.contract, self.product("00001", "002", "C-CONSUMO MULTIDESTINOS"), resources
        )

        self.assertEqual(payload["name"], "00001 C-CONSUMO MULTIDESTINOS")
        self.assertEqual(payload["externalId"], "ARISSTO:CRD-LINE:00001")
        self.assertEqual(payload["numberingCode"], "3C1")
        self.assertEqual(payload["idTipoLinea"], "002")
        self.assertEqual(payload["dimensions"], {
            "arisstoCreditLineId": "00001", "arisstoCreditLineTypeId": "002",
        })
        self.assertEqual(payload["principal"], "500.00")
        self.assertEqual(payload["maxPrincipal"], "4905.60")
        self.assertEqual(payload["transactionProcessingStrategyCode"],
                         "credesal-accrued-interest-first-strategy")
        self.assertEqual(payload["charges"], [{"id": 8}, {"id": 12}])
        self.assertEqual(payload["paymentChannelToFundSourceMappings"][0]["paymentTypeId"], 9)
        self.assertTrue(payload["allowVariableInstallments"])
        self.assertTrue(payload["canDefineInstallmentAmount"])
        self.assertFalse(payload["syncExpectedWithDisbursementDate"])
        self.assertEqual(payload["minimumGap"], 1)
        self.assertEqual(payload["maximumGap"], 366)
        for parameter in ACCOUNTING_RESPONSE_KEYS:
            self.assertIsInstance(payload[parameter], int)
        self.assertEqual(payload["loanPortfolioAccountId"], resources["gl_ids"]["1141040101"])
        self.assertEqual(payload["longTermLoanPortfolioAccountId"], resources["gl_ids"]["114204010101"])
        self.assertEqual(payload["receivableInterestAccountId"], resources["gl_ids"]["1141049901"])
        self.assertEqual(payload["longTermInterestReceivableAccountId"], resources["gl_ids"]["1142049901"])

        microcredit = build_loan_product_payload(
            self.contract,
            self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO"),
            resources,
        )
        self.assertEqual(microcredit["maxInterestRatePerPeriod"], "30.00")
        self.assertEqual(microcredit["numberingCode"], "3M1")
        self.assertEqual(microcredit["receivableInterestAccountId"], resources["gl_ids"]["1141039901"])
        self.assertEqual(microcredit["longTermInterestReceivableAccountId"], resources["gl_ids"]["1142039901"])

    def test_legacy_migration_product_name_is_a_safe_update(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["name"] = "Arissto 00001 C-CONSUMO MULTIDESTINOS"
        target = {"resources": self.target_resources(), "products": {"00001": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(24, "00001")], [source_product], target
            )
        self.assertTrue(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "update-product")
        self.assertEqual(plan["actions"][0]["payload"]["name"], "00001 C-CONSUMO MULTIDESTINOS")

    def test_insurance_only_product_gets_reviewed_daily_mora_backfill(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        resources = self.target_resources()
        payload = build_loan_product_payload(self.contract, source_product, resources)
        existing = self.api_product(payload)
        existing["charges"] = [{"id": resources["debt_insurance_charge_id"]}]
        existing["penaltyToIncomeAccountMappings"] = []
        target = {"resources": resources, "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertTrue(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "update-product")
        self.assertTrue(plan["actions"][0]["mora_charge_backfill"])

    def test_enabled_product_cannot_be_converted_by_historical_replay(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        resources = self.target_resources()
        payload = build_loan_product_payload(self.contract, source_product, resources)
        existing = self.api_product(payload)
        existing["isInterestRecalculationEnabled"] = True
        target = {"resources": resources, "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertFalse(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "conflict-product")
        self.assertFalse(plan["actions"][0]["recalculation_enablement"])

    def test_unrelated_product_name_remains_a_conflict(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["name"] = "Manually renamed product"
        target = {"resources": self.target_resources(), "products": {"00001": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(24, "00001")], [source_product], target
            )
        self.assertFalse(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "conflict-product")

    def test_missing_product_numbering_code_is_a_backfillable_update(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["numberingCode"] = None
        target = {"resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        self.assertTrue(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "update-product")

    def test_missing_define_installment_capability_is_a_backfillable_update(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["canDefineInstallmentAmount"] = False
        target = {"resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        self.assertTrue(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "update-product")
        self.assertTrue(plan["actions"][0]["payload"]["canDefineInstallmentAmount"])

    def test_scoped_plan_emits_only_required_product_before_dependent_loan(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        target = {"resources": self.target_resources(), "products": {"00001": None}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(24, "00001")], [source_product], target,
                source_keys=["24"],
            )

        self.assertTrue(plan["applicable"])
        self.assertEqual([row["source_key"] for row in plan["actions"]], ["product:00001", "loan:24"])
        self.assertEqual(plan["actions"][0]["action"], "create-product")
        self.assertEqual(plan["actions"][1]["action"], "create-loan")
        self.assertEqual(plan["actions"][1]["depends_on"], ["product:00001"])
        self.assertEqual(plan["scope"]["required_product_lines"], ["00001"])

    def test_source_freeze_without_frozen_lifecycle_is_quarantined(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        target = {"resources": self.target_resources(), "products": {"00001": None}, "crosswalks": {}}
        loan = self.loan(24, "00001")
        loan["_source_freeze_events"] = [{
            "source_event_id": 17, "blocked": True,
            "effective_date": "2026-07-28", "recorded_at": "2026-07-28T12:00:00",
        }]
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [loan], [source_product], target, source_keys=["24"],
            )
        action = next(row for row in plan["actions"] if row["source_key"] == "loan:24")
        self.assertEqual(action["action"], "quarantine-loan")
        self.assertIn("historical_source_freeze_terminal_unsupported", action["quarantine_reasons"])

    def test_active_source_freeze_is_frozen_into_lifecycle_hash(self):
        events = [{
            "source_event_id": 17, "blocked": True,
            "effective_date": "2026-07-28", "recorded_at": "2026-07-28T12:00:00",
        }]
        action = {"lifecycle": {"expected": {"source_state": "1"}}, "quarantine_reasons": []}
        result = _guard_unmapped_loan_events(action, {"_source_freeze_events": events})
        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(result["lifecycle"]["source_freeze_events"], events)
        self.assertEqual(result["lifecycle_hash"], _stable_hash(result["lifecycle"]))

    def test_source_exact_freeze_history_imports_and_verifies_order(self):
        action = {
            "external_id": "PROOF:freeze-canary:ARISSTO:CRD:1572",
            "lifecycle": {
                "migration_cutover_date": "2026-10-20",
                "source_freeze_events": [
                    {"source_event_id": 20, "blocked": True, "effective_date": "2026-02-03"},
                    {"source_event_id": 21, "blocked": False, "effective_date": "2026-02-03"},
                    {"source_event_id": 22, "blocked": True, "effective_date": "2026-02-03"},
                    {"source_event_id": 30, "blocked": False, "effective_date": "2026-04-22"},
                ],
            },
        }
        expected = [{
            "sourceEventExternalId": f"PROOF:freeze-canary:ARISSTO:AFI-BLOQUEO:{event['source_event_id']}",
            "effectiveDate": event["effective_date"],
            "action": "FREEZE" if event["blocked"] else "UNFREEZE",
        } for event in action["lifecycle"]["source_freeze_events"]]
        api = MagicMock()
        api.request.side_effect = [[], {}, expected]
        with patch("arissto_sync.loans._find_loan", return_value={"id": 42}):
            loan = _ensure_source_exact_freeze_history(api, {"id": 42}, action, None)
        self.assertEqual(loan["id"], 42)
        command = api.request.call_args_list[1]
        self.assertEqual(command.kwargs["query"], {"command": "sourceExactFreezeHistory"})
        self.assertEqual(len(command.args[2]["events"]), 4)

    def test_cutover_interest_waives_only_excess_and_keeps_principal(self):
        action = {"external_id": "PROOF:pause:ARISSTO:CRD:1826", "entity_source_key": "1826",
                  "lifecycle": {"migration_cutover_date": "2026-10-20",
                                "expected": {"source_state": "1", "interest_balance": "54.04"}}}
        before = {"id": 42, "summary": {"totalUnpaidPayableDueInterest": "113.65",
                 "totalUnpaidPayableNotDueInterest": "0", "principalOutstanding": "617.94"},
                  "repaymentSchedule": {"periods": [{"period": 1, "fromDate": [2026, 9, 20],
                     "dueDate": [2026, 10, 19], "interestOutstanding": "113.65"}]}}
        after = {"id": 42, "summary": {"totalUnpaidPayableDueInterest": "54.04",
                "totalUnpaidPayableNotDueInterest": "0", "principalOutstanding": "617.94"},
                 "repaymentSchedule": {"periods": [{"period": 1, "fromDate": [2026, 9, 20],
                    "dueDate": [2026, 10, 19], "interestOutstanding": "54.04"}]}}
        api = MagicMock()
        with (patch("arissto_sync.loans._find_loan_transaction", return_value=None),
              patch("arissto_sync.loans._find_loan", return_value=after)):
            self.assertIs(_ensure_cutover_interest_balance(api, before, action, None), after)
        command = api.request.call_args
        self.assertEqual(command.kwargs["query"], {"command": "sourceExactWaiveInterest"})
        self.assertEqual(command.args[2]["transactionAmount"], "59.61")
        self.assertEqual(command.args[2]["transactionDate"], "2026-10-19")
        self.assertTrue(command.args[2]["externalId"].startswith("PROOF:pause:"))

    def test_cutover_interest_below_source_is_not_silently_adjusted(self):
        action = {"external_id": "PROOF:pause:ARISSTO:CRD:1826", "entity_source_key": "1826",
                  "lifecycle": {"migration_cutover_date": "2026-10-20",
                                "expected": {"source_state": "1", "interest_balance": "54.04"}}}
        loan = {"id": 42, "summary": {"totalUnpaidPayableDueInterest": "53.00",
                "totalUnpaidPayableNotDueInterest": "0", "principalOutstanding": "617.94"},
                "repaymentSchedule": {"periods": [{"period": 1, "fromDate": [2026, 9, 20],
                   "dueDate": [2026, 10, 19], "interestOutstanding": "53.00"}]}}
        api = MagicMock()
        with patch("arissto_sync.loans._find_loan_transaction", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "loan_cutover_interest_below_source"):
                _ensure_cutover_interest_balance(api, loan, action, None)
        api.request.assert_not_called()

    def test_cutover_interest_ignores_post_handoff_live_summary(self):
        action = {"external_id": "PROOF:pause:ARISSTO:CRD:2695", "entity_source_key": "2695",
                  "lifecycle": {"migration_cutover_date": "2026-10-20",
                                "expected": {"source_state": "1", "interest_balance": "23.01"}}}
        loan = {"id": 42, "summary": {"totalUnpaidPayableDueInterest": "0.00",
                "totalUnpaidPayableNotDueInterest": "41.42", "principalOutstanding": "100.00"},
                "repaymentSchedule": {"periods": [{"period": 1, "fromDate": [2026, 10, 15],
                    "dueDate": [2026, 10, 25], "interestDue": "46.02",
                    "interestPaid": "0.00", "interestWaived": "0.00"}]}}
        api = MagicMock()
        with patch("arissto_sync.loans._find_loan_transaction", return_value=None):
            self.assertIs(_ensure_cutover_interest_balance(api, loan, action, None), loan)
        api.request.assert_not_called()

    def test_active_cutover_components_require_exact_cents(self):
        lifecycle = {"migration_cutover_date": "2026-10-20", "expected": {
            "source_state": "1", "due_principal_balance": "10.00",
            "interest_balance": "23.01", "penalty_balance": "2.00",
        }}
        loan = {"summary": {"penaltyChargesOutstanding": "2.00"},
                "repaymentSchedule": {"periods": [
                    {"period": 1, "fromDate": [2026, 10, 1], "dueDate": [2026, 10, 19],
                     "principalOutstanding": "10.00", "interestOutstanding": "23.01"},
                ]}}
        _assert_active_cutover_components(loan, lifecycle)
        for field, value, component in (
            ("principalOutstanding", "10.01", "due_principal"),
            ("interestOutstanding", "23.02", "accrued_interest"),
        ):
            loan["repaymentSchedule"]["periods"][0][field] = value
            with self.assertRaisesRegex(RuntimeError, component):
                _assert_active_cutover_components(loan, lifecycle)
            loan["repaymentSchedule"]["periods"][0][field] = (
                "10.00" if field == "principalOutstanding" else "23.01"
            )
        loan["summary"]["penaltyChargesOutstanding"] = "2.01"
        with self.assertRaisesRegex(RuntimeError, "mora"):
            _assert_active_cutover_components(loan, lifecycle)

    def test_recalculated_active_retry_keeps_native_schedule(self):
        api = MagicMock()
        loan = {"id": 9, "status": {"id": 300}, "isInterestRecalculationEnabled": True,
                "repaymentSchedule": {"periods": []}}
        action = {"lifecycle": {"interest_recalculation_policy": "daily-native-v1", "schedule": [
            {"number": 1, "due_date": "2026-10-01", "principal": "10", "interest": "1"}]}}
        self.assertIs(_ensure_source_exact_pending_schedule(api, loan, action, None), loan)
        api.request.assert_not_called()
        api.add_loan_schedule_variations.assert_not_called()

    def test_serviced_recalculated_retry_does_not_reinstall_active_schedule(self):
        api = MagicMock()
        loan = {"id": 9, "status": {"id": 300}, "isInterestRecalculationEnabled": True,
                "transactions": [{"id": 10, "type": {"id": 2}}]}
        action = {"lifecycle": {"interest_recalculation_policy": "daily-native-v1"}}
        for writer in (_ensure_source_exact_active_schedule, _ensure_source_exact_initial_manual_schedule):
            self.assertIs(writer(api, loan, action, None), loan)
        api.request.assert_not_called()

    def test_new_policy_never_silently_reuses_a_non_recalculating_loan(self):
        action = {"lifecycle": {"interest_recalculation_policy": "daily-native-v1",
                  "application_payload": {"clientId": 900, "principal": "350"}}}
        loan = {"loanProductId": 90, "clientId": 900, "principal": "350",
                "isInterestRecalculationEnabled": False}
        with self.assertRaisesRegex(RuntimeError, "interest_recalculation"):
            _validate_existing_loan(loan, action, 90)
        loan["isInterestRecalculationEnabled"] = True
        _validate_existing_loan(loan, action, 90)

    def test_recalculation_product_drift_is_blocking(self):
        payload = build_loan_product_payload(self.contract,
            self.product("00001", "002", "C-CONSUMO MULTIDESTINOS"), self.target_resources())
        self.assertIs(payload["isInterestRecalculationEnabled"], False)
        for flag in (True, None):
            response = self.api_product(payload)
            response["isInterestRecalculationEnabled"] = flag
            self.assertTrue(loan_product_conflicts(payload, response))

    def test_cutover_interest_skips_historical_refinance_predecessor(self):
        action = {"external_id": "PROOF:alignment:ARISSTO:CRD:1884",
                  "entity_source_key": "1884", "lifecycle": {
                      "migration_cutover_date": "2026-10-20",
                      "expected": {"source_state": "3", "interest_balance": "0.00"}}}
        loan = {"id": 42, "summary": {"totalUnpaidPayableDueInterest": "1.00",
                "totalUnpaidPayableNotDueInterest": "0", "principalOutstanding": "124.17"}}
        api = MagicMock()
        self.assertIs(_ensure_cutover_interest_balance(api, loan, action, None), loan)
        api.request.assert_not_called()

    def test_cutover_interest_rejects_canonical_active_loan(self):
        action = {"external_id": "ARISSTO:CRD:2695", "entity_source_key": "2695",
                  "lifecycle": {"migration_cutover_date": "2026-10-20",
                                "expected": {"source_state": "1", "interest_balance": "23.01"}}}
        with self.assertRaisesRegex(RuntimeError, "loan_cutover_exact_component_alignment_unproved"):
            _ensure_cutover_interest_balance(MagicMock(), {"id": 42}, action, None)

    def test_post_cutover_source_events_are_quarantined(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        target = {"resources": self.target_resources(), "products": {"00001": None}, "crosswalks": {}}
        loan = self.loan(24, "00001")
        loan["_post_cutover_source_events"] = {"movements": 1}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [loan], [source_product], target, source_keys=["24"],
            )
        action = next(row for row in plan["actions"] if row["source_key"] == "loan:24")
        self.assertEqual(action["action"], "quarantine-loan")
        self.assertIn("source_events_after_fineract_accounting_boundary", action["quarantine_reasons"])

    def test_consolidation_plan_depends_on_every_predecessor(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        successor, lifecycle, target, payload = self.lifecycle_fixture()
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        target.update({"products": {"00010": self.api_product(payload)}, "crosswalks": {}, "loans": {}})
        lifecycle["refinance_incoming"] = [
            {
                "old_credit_id": 1, "new_credit_id": 2068,
                "payoff_movement_id": "91", "payoff_amount": "42.00",
                "payoff_principal": "40.00", "payoff_interest": "2.00",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            },
            {
                "old_credit_id": 2, "new_credit_id": 2068,
                "payoff_movement_id": "92", "payoff_amount": "30.50",
                "payoff_principal": "30.00", "payoff_interest": "0.50",
                "payoff_fee": "0.00", "payoff_penalty": "0.00",
                "payoff_date": "2026-06-11", "disbursement_movement_id": "100",
            },
        ]

        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings,
                self.contract,
                [self.loan(1, "00010"), self.loan(2, "00010"), successor],
                [source_product],
                target,
                source_lifecycles={2068: lifecycle},
            )

        actions = {row["source_key"]: row for row in plan["actions"]}
        self.assertEqual(
            actions["loan:2068"]["depends_on"],
            ["product:00010", "loan:1", "loan:2"],
        )

    def test_build_plan_inspects_only_the_selected_loans(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target", pg_url="pg"), source=SimpleNamespace())
        inspection = {
            "source_blockers": [], "target_blockers": [],
            "schema_signature": "source-schema", "target_schema_signature": "target-schema",
        }
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        target = {"resources": self.target_resources(), "products": {"00001": None}, "crosswalks": {}}
        state = MagicMock()
        state.save_plan.return_value = "plan-id"
        with (
            patch("arissto_sync.loans.inspect_loans", side_effect=[inspection, inspection]) as inspect,
            patch("arissto_sync.loans.extract_loan_plan_rows", return_value=(
                [self.loan(24, "00001"), self.loan(25, "00001")], [source_product],
            )),
            patch("arissto_sync.loans.extract_loan_lifecycle_rows", return_value={}),
            patch("arissto_sync.loans.extract_loan_mora_cutover_snapshots", return_value={}),
            patch("arissto_sync.loans.extract_loan_freeze_events", return_value={}),
            patch("arissto_sync.loans.extract_loan_post_cutover_events", return_value={}),
            patch("arissto_sync.loans.resolve_loan_product_target", return_value=target),
            patch("arissto_sync.loans.plan_client_office_transfers", return_value=[]),
            patch("arissto_sync.loans.target_client_office_transfer_blockers", return_value=[]),
            patch("arissto_sync.loans.source_fingerprint", return_value="source"),
        ):
            plan_id, plan = build_loan_plan(
                settings, state, self.contract, ["24", "25"],
                migration_cutover_date="2026-09-05",
            )

        self.assertEqual(plan_id, "plan-id")
        self.assertEqual(
            [call.kwargs["source_key"] for call in inspect.call_args_list],
            [24, 25],
        )
        self.assertEqual(plan["scope"]["required_product_lines"], ["00001"])
        self.assertEqual(plan["migration_cutover_date"], "2026-09-05")

    def test_full_plan_emits_both_products_before_all_loans(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        products = [
            self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO"),
            self.product("00001", "002", "C-CONSUMO MULTIDESTINOS"),
        ]
        target = {"resources": self.target_resources(),
                  "products": {"00001": None, "00010": None}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010"), self.loan(24, "00001")], products, target
            )

        keys = [row["source_key"] for row in plan["actions"]]
        self.assertEqual(keys[:2], ["product:00001", "product:00010"])
        self.assertEqual(set(keys[2:]), {"loan:24", "loan:2068"})
        actions = {row["source_key"]: row for row in plan["actions"]}
        self.assertEqual(actions["loan:24"]["depends_on"], ["product:00001"])
        self.assertEqual(actions["loan:2068"]["depends_on"], ["product:00010"])

    def test_full_lifecycle_extraction_batches_sql_server_parameters(self):
        settings = SimpleNamespace(source=SimpleNamespace())
        connection = MagicMock()
        connection.__enter__.return_value = object()
        loans = [self.loan(loan_id, "00010") for loan_id in range(1, 902)]
        with (
            patch("arissto_sync.loans.source_connection", return_value=connection),
            patch("arissto_sync.loans.select_rows", return_value=[]) as select,
        ):
            result = extract_loan_lifecycle_rows(settings, self.contract, loans)

        self.assertEqual(len(result), 901)
        self.assertEqual(select.call_count, 22)
        parameter_counts = [len(call.args[2]) for call in select.call_args_list]
        self.assertEqual(
            parameter_counts,
            [900, 900, 900, 900, 900, 900, 900, 900, 900, 900, 1800,
             1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 2],
        )
        self.assertLessEqual(max(parameter_counts), 2100)

    def test_lifecycle_plan_preserves_repeated_guarantor_relationships(self):
        loan, lifecycle, target, payload = self.lifecycle_fixture()
        lifecycle["guarantors"] = [
            {"source_guarantor_id": "700", "client_external_id": "0000000700"},
            {"source_guarantor_id": "700", "client_external_id": "0000000700"},
        ]
        target["clients"]["0000000700"] = {"id": 1700, "status": 300, "office_id": 1}

        result = _build_loan_lifecycle_action(self.contract, loan, lifecycle, target, payload)

        self.assertEqual(result["quarantine_reasons"], [])
        self.assertEqual(result["lifecycle"]["guarantors"], [
            {
                "source_guarantor_id": "700",
                "client_external_id": "0000000700",
                "client_id": 1700,
            },
            {
                "source_guarantor_id": "700",
                "client_external_id": "0000000700",
                "client_id": 1700,
            },
        ])

    def test_source_exact_guarantor_writer_preserves_count_and_replays_unchanged(self):
        rows = []

        def request(method, path, payload=None, query=None, idempotency_key=None):
            if method == "GET":
                return list(rows)
            rows.append({
                "status": True,
                "guarantorType": {"id": payload["guarantorTypeId"]},
                "entityId": payload["entityId"],
            })
            return {"resourceId": len(rows)}

        api = SimpleNamespace(request=MagicMock(side_effect=request))
        expected = [{"client_id": 1700}, {"client_id": 1700}]

        _ensure_source_exact_guarantors(api, 9001, expected, "ARISSTO:CRD:123", "run-1")
        _ensure_source_exact_guarantors(api, 9001, expected, "ARISSTO:CRD:123", "run-2")

        posts = [call for call in api.request.call_args_list if call.args[0] == "POST"]
        self.assertEqual(len(posts), 2)
        self.assertTrue(all(call.kwargs["query"] == {"command": "sourceExactCreate"} for call in posts))

    def test_exact_existing_product_is_unchanged_and_missing_crosswalk_is_repairable(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        self.assertEqual(loan_product_conflicts(payload, existing), [])
        target = {"resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        product_action = plan["actions"][0]
        self.assertEqual(product_action["action"], "unchanged-product")
        self.assertTrue(product_action["crosswalk"]["repair_after_product_resolution"])

    def test_api_only_attribute_override_fields_do_not_create_false_product_drift(self):
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["allowAttributeOverrides"] = {
            **payload["allowAttributeOverrides"],
            "isNew": True,
        }
        self.assertEqual(loan_product_conflicts(payload, existing), [])

    def test_existing_external_id_with_contract_drift_blocks_plan(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["transactionProcessingStrategyCode"] = "mifos-standard-strategy"
        target = {"resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {}}
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        self.assertFalse(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "conflict-product")
        self.assertEqual(plan["actions"][0]["reason"], "external_id_product_contract_differs")
        self.assertEqual(plan["actions"][1]["depends_on"], ["product:00010"])

    def test_missing_term_account_references_are_added_only_to_an_empty_product(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        del existing["accountingMappings"]["longTermLoanPortfolioAccount"]
        del existing["accountingMappings"]["longTermInterestReceivableAccount"]
        target = {
            "resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {},
            "product_loan_counts": {payload["externalId"]: 0},
        }
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertTrue(plan["applicable"])
        action = plan["actions"][0]
        self.assertEqual(action["action"], "update-product")
        self.assertEqual(action["term_mapping_backfill"], [
            "longTermInterestReceivableAccountId", "longTermLoanPortfolioAccountId",
        ])

        api = MagicMock()
        updated = self.api_product(payload)
        with patch("arissto_sync.loans._find_loan_product", side_effect=[existing, updated]), patch(
            "arissto_sync.loans.ensure_standard_loan_product_bucket"
        ):
            product_id, recovered = _resolve_or_create_loan_product(api, action, existing)
        self.assertEqual((product_id, recovered), (90, False))
        sent = api.request.call_args.args[2]
        self.assertEqual(sent["longTermLoanPortfolioAccountId"], payload["longTermLoanPortfolioAccountId"])
        self.assertEqual(sent["longTermInterestReceivableAccountId"], payload["longTermInterestReceivableAccountId"])
        self.assertNotIn("receivableInterestAccountId", sent)

        target["product_loan_counts"][payload["externalId"]] = 1
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            blocked = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertFalse(blocked["applicable"])
        self.assertEqual(blocked["actions"][0]["reason"], "term_account_mapping_requires_existing_loan_repair")

        del target["product_loan_counts"]
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            unknown = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertFalse(unknown["applicable"])
        self.assertEqual(unknown["actions"][0]["reason"], "term_account_mapping_requires_existing_loan_repair")

    def test_existing_wrong_interest_account_is_not_replaced_by_prerequisite(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["accountingMappings"]["receivableInterestAccount"] = {"id": 999}
        del existing["accountingMappings"]["longTermLoanPortfolioAccount"]
        target = {
            "resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {},
            "product_loan_counts": {payload["externalId"]: 0},
        }
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(settings, self.contract, [self.loan(2068, "00010")], [source_product], target)
        self.assertFalse(plan["applicable"])
        self.assertEqual(plan["actions"][0]["reason"], "external_id_product_contract_differs")

    def test_historical_rate_envelope_can_widen_existing_migration_product(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload)
        existing["maxInterestRatePerPeriod"] = 20
        target = {
            "resources": self.target_resources(), "products": {"00010": existing}, "crosswalks": {},
        }
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        self.assertTrue(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "update-product")
        self.assertEqual(plan["actions"][0]["payload"]["maxInterestRatePerPeriod"], "30.00")

    def test_crosswalk_without_exact_external_id_product_blocks_plan(self):
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"), source=SimpleNamespace())
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        target = {
            "resources": self.target_resources(),
            "products": {"00010": None},
            "crosswalks": {"00010": {
                "source_key": "00010", "line_id": "00010", "company_id": "001",
                "loan_product_id": 90, "source_hash": "old", "contract_hash": "old",
            }},
        }
        with patch("arissto_sync.loans.source_fingerprint", return_value="source"):
            plan = compose_loan_plan(
                settings, self.contract, [self.loan(2068, "00010")], [source_product], target
            )
        self.assertFalse(plan["applicable"])
        self.assertEqual(plan["actions"][0]["action"], "conflict-product")
        self.assertEqual(
            plan["actions"][0]["reason"],
            "crosswalk_points_to_missing_external_id_product",
        )

    def test_product_apply_recovers_exact_external_id_without_duplicate_create(self):
        source_product = self.product("00010", "001", "M-MICROCREDITO MULTIDESTINO")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload, 90)
        action = {"action": "create-product", "external_id": payload["externalId"], "payload": payload}
        api = MagicMock()
        with patch("arissto_sync.loans._find_loan_product", return_value=existing), patch(
            "arissto_sync.loans.ensure_standard_loan_product_bucket"
        ) as ensure_bucket:
            product_id, recovered = _resolve_or_create_loan_product(api, action, None)
        self.assertEqual(product_id, 90)
        self.assertTrue(recovered)
        ensure_bucket.assert_called_once_with(api, 90, payload["externalId"])
        api.request.assert_not_called()

    def test_product_apply_creates_with_deterministic_key_then_resolves_exact_identity(self):
        source_product = self.product("00001", "002", "C-CONSUMO MULTIDESTINOS")
        payload = build_loan_product_payload(self.contract, source_product, self.target_resources())
        existing = self.api_product(payload, 91)
        action = {"action": "create-product", "external_id": payload["externalId"], "payload": payload}
        api = MagicMock()
        api.request.return_value = {"resourceId": 91}
        with patch("arissto_sync.loans._find_loan_product", side_effect=[None, existing]), patch(
            "arissto_sync.loans.ensure_standard_loan_product_bucket"
        ) as ensure_bucket:
            product_id, recovered = _resolve_or_create_loan_product(api, action, None)
        self.assertEqual(product_id, 91)
        self.assertFalse(recovered)
        ensure_bucket.assert_called_once_with(api, 91, payload["externalId"])
        api.request.assert_called_once_with(
            "POST", "loanproducts", payload, idempotency_key="ARISSTO:CRD-LINE:00001"
        )

    def test_failed_product_blocks_dependent_loan_without_attempt(self):
        product = {
            "source_key": "product:00001", "entity_type": "product", "entity_source_key": "00001",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00001", "payload": {},
            "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        loan = {
            "source_key": "loan:24", "entity_type": "loan", "entity_source_key": "24",
            "action": "create-loan", "depends_on": ["product:00001"],
            "product_action_key": "product:00001", "source_hash": "loan-hash", "target_id": None,
        }
        plan = {"id": "plan", "document": {"actions": [product, loan]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00001": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans.FineractApi"),
            patch("arissto_sync.loans._resolve_or_create_loan_product", side_effect=RuntimeError("failed")),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk") as upsert,
        ):
            _, counts = apply_loan_plan(settings, state, self.contract, "plan")
        self.assertEqual(counts, {"products_failed": 1, "loans_blocked": 1})
        upsert.assert_not_called()
        statuses = {call.args[1]: call.args[4] for call in state.record_item.call_args_list}
        self.assertEqual(statuses, {"product:00001": "failed", "loan:24": "blocked"})

    def test_quarantined_refinance_successor_is_not_changed_to_blocked(self):
        product = {
            "source_key": "product:00010", "entity_type": "product", "entity_source_key": "00010",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00010", "payload": {},
            "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        predecessor = {
            "source_key": "loan:2226", "entity_type": "loan", "entity_source_key": "2226",
            "action": "quarantine-loan", "depends_on": ["product:00010"],
            "product_action_key": "product:00010", "source_hash": "loan-hash-2226",
            "target_id": None, "quarantine_reasons": ["refinance_chain_quarantined"],
        }
        successor = {
            "source_key": "loan:2374", "entity_type": "loan", "entity_source_key": "2374",
            "action": "quarantine-loan", "depends_on": ["product:00010", "loan:2226"],
            "product_action_key": "product:00010", "source_hash": "loan-hash-2374",
            "target_id": None, "quarantine_reasons": ["non_monotonic_source_schedule_dates"],
        }
        plan = {"id": "plan", "document": {"actions": [product, predecessor, successor]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00010": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans.FineractApi"),
            patch("arissto_sync.loans._resolve_or_create_loan_product", return_value=(91, False)),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk"),
        ):
            _, counts = apply_loan_plan(settings, state, self.contract, "plan")

        self.assertEqual(counts, {"succeeded": 1, "loans_quarantined": 2})
        statuses = {call.args[1]: call.args[4] for call in state.record_item.call_args_list}
        self.assertEqual(statuses["loan:2226"], "quarantined")
        self.assertEqual(statuses["loan:2374"], "quarantined")

    def test_legacy_loan_action_without_frozen_lifecycle_fails_closed(self):
        product = {
            "source_key": "product:00001", "entity_type": "product", "entity_source_key": "00001",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00001", "payload": {},
            "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        loan = {
            "source_key": "loan:24", "entity_type": "loan", "entity_source_key": "24",
            "action": "create-loan", "depends_on": ["product:00001"],
            "product_action_key": "product:00001", "source_hash": "loan-hash", "target_id": None,
        }
        plan = {"id": "plan", "document": {"actions": [product, loan]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00001": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans.FineractApi"),
            patch("arissto_sync.loans._resolve_or_create_loan_product", return_value=(91, False)),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk") as upsert,
        ):
            _, counts = apply_loan_plan(settings, state, self.contract, "plan")
        upsert.assert_called_once_with(settings, self.contract, product, 91)
        self.assertEqual(counts, {"succeeded": 1, "loans_failed": 1})
        statuses = {call.args[1]: call.args[4] for call in state.record_item.call_args_list}
        self.assertEqual(statuses, {"product:00001": "succeeded", "loan:24": "failed"})

    def test_independent_loan_lifecycles_run_on_multiple_workers(self):
        product = {
            "source_key": "product:00001", "entity_type": "product", "entity_source_key": "00001",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00001", "payload": {},
            "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        loans = [{
            "source_key": f"loan:{identifier}", "entity_type": "loan", "entity_source_key": str(identifier),
            "action": "create-loan", "depends_on": ["product:00001"],
            "product_action_key": "product:00001", "source_hash": f"loan-hash-{identifier}",
            "external_id": f"ARISSTO:CRD:{identifier}", "target_id": None,
        } for identifier in (1, 2)]
        plan = {"id": "plan", "document": {"actions": [product, *loans]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        barrier = threading.Barrier(2)

        def apply_lifecycle(_api, action, _product_id, _run_id):
            barrier.wait(timeout=2)
            return int(action["entity_source_key"]), False

        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00001": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans.FineractApi"),
            patch("arissto_sync.loans._resolve_or_create_loan_product", return_value=(91, False)),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk"),
            patch("arissto_sync.loans._apply_loan_lifecycle", side_effect=apply_lifecycle),
        ):
            _, counts = apply_loan_plan(
                settings, state, self.contract, "plan",
                controls=LoanApplyControls(workers=2, pause_seconds=0, recovery_attempts=1),
            )

        self.assertEqual(counts, {"succeeded": 1, "loans_succeeded": 2})
        self.assertEqual(state.save_mapping.call_count, 3)

    def test_refinance_dependency_waits_for_predecessor_worker(self):
        product = {
            "source_key": "product:00001", "entity_type": "product", "entity_source_key": "00001",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00001", "payload": {},
            "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        predecessor = {
            "source_key": "loan:1", "entity_type": "loan", "entity_source_key": "1",
            "action": "create-loan", "depends_on": ["product:00001"],
            "product_action_key": "product:00001", "source_hash": "loan-hash-1",
            "external_id": "ARISSTO:CRD:1", "target_id": None,
        }
        successor = {
            "source_key": "loan:2", "entity_type": "loan", "entity_source_key": "2",
            "action": "create-loan", "depends_on": ["product:00001", "loan:1"],
            "product_action_key": "product:00001", "source_hash": "loan-hash-2",
            "external_id": "ARISSTO:CRD:2", "target_id": None,
        }
        plan = {"id": "plan", "document": {"actions": [product, predecessor, successor]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        predecessor_done = threading.Event()

        def apply_lifecycle(_api, action, _product_id, _run_id):
            if action["source_key"] == "loan:1":
                predecessor_done.set()
            elif not predecessor_done.is_set():
                raise AssertionError("successor started before predecessor completed")
            return int(action["entity_source_key"]), False

        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00001": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans.FineractApi"),
            patch("arissto_sync.loans._resolve_or_create_loan_product", return_value=(91, False)),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk"),
            patch("arissto_sync.loans._apply_loan_lifecycle", side_effect=apply_lifecycle),
        ):
            _, counts = apply_loan_plan(
                settings, state, self.contract, "plan",
                controls=LoanApplyControls(workers=2, pause_seconds=0, recovery_attempts=1),
            )

        self.assertEqual(counts, {"succeeded": 1, "loans_succeeded": 2})

    def test_apply_plan_stages_partial_refinance_component_before_final_replay(self):
        product = {
            "source_key": "product:00001", "entity_type": "product", "entity_source_key": "00001",
            "source_company_id": "001", "action": "create-product", "depends_on": [],
            "source_hash": "product-hash", "external_id": "ARISSTO:CRD-LINE:00001",
            "payload": {}, "crosswalk": {"repair_after_product_resolution": True}, "target_id": None,
        }
        predecessor = {
            "source_key": "loan:2", "entity_type": "loan", "entity_source_key": "2",
            "action": "create-loan", "depends_on": ["product:00001"],
            "product_action_key": "product:00001", "source_hash": "loan-hash-2",
            "external_id": "ARISSTO:CRD:2", "target_id": None,
            "lifecycle": {"events": [
                {"external_id": "disburse-2", "date": "2026-07-01"},
                {"external_id": "payoff-2", "date": "2026-08-07"},
                {"external_id": "payment-2", "date": "2026-09-21"},
            ]},
        }
        successor = {
            "source_key": "loan:3", "entity_type": "loan", "entity_source_key": "3",
            "action": "create-loan", "depends_on": ["product:00001", "loan:2"],
            "product_action_key": "product:00001", "source_hash": "loan-hash-3",
            "external_id": "ARISSTO:CRD:3", "target_id": None,
            "lifecycle": {
                "events": [{"external_id": "disburse-3", "date": "2026-08-07"}],
                "refinance": {
                    "disbursement_external_id": "disburse-3",
                    "settlements": [{
                        "predecessor_source_key": "2", "payoff_external_id": "payoff-2",
                        "settlement_type": "PARTIAL_PAYDOWN",
                    }],
                },
            },
        }
        plan = {"id": "plan", "document": {"actions": [product, predecessor, successor]}}
        settings = SimpleNamespace(target=SimpleNamespace(fingerprint="target"))
        state = MagicMock()
        state.start_run.return_value = "run"
        calls = []

        def worker(_settings, _worker_local, _gate, _controls, action, _product_id,
                   _collateral_product_id, _run_id, *, events_override=None, finalize=True):
            calls.append((action["source_key"], len(events_override or []), finalize))
            return int(action["entity_source_key"]), False

        with (
            patch("arissto_sync.loans._loan_apply_guard", return_value=(
                plan, {"products": {"00001": None}, "crosswalks": {}},
            )),
            patch("arissto_sync.loans._resolve_or_create_loan_product", return_value=(91, False)),
            patch("arissto_sync.loans._upsert_loan_product_crosswalk"),
            patch("arissto_sync.loans._loan_worker", side_effect=worker),
        ):
            _, counts = apply_loan_plan(
                settings, state, self.contract, "plan",
                controls=LoanApplyControls(workers=2, pause_seconds=0, recovery_attempts=1),
            )

        self.assertEqual(counts, {"succeeded": 1, "loans_succeeded": 2})
        self.assertEqual(calls, [
            ("loan:2", 1, False), ("loan:3", 1, False),
            ("loan:2", 3, True), ("loan:3", 1, True),
        ])

    def test_product_retry_selection_includes_its_dependent_loans(self):
        actions = [
            {"source_key": "product:00001", "entity_type": "product", "depends_on": []},
            {"source_key": "product:00010", "entity_type": "product", "depends_on": []},
            {"source_key": "loan:24", "entity_type": "loan", "depends_on": ["product:00001"]},
            {"source_key": "loan:2068", "entity_type": "loan", "depends_on": ["product:00010"]},
        ]
        selected = _selected_loan_actions(actions, {"product:00001"})
        self.assertEqual([action["source_key"] for action in selected], ["product:00001", "loan:24"])

    def test_failed_loan_retry_does_not_expand_to_product_siblings(self):
        actions = [
            {"source_key": "product:00001", "entity_type": "product", "depends_on": []},
            {"source_key": "loan:24", "entity_type": "loan", "depends_on": ["product:00001"]},
            {"source_key": "loan:25", "entity_type": "loan", "depends_on": ["product:00001"]},
        ]
        selected = _selected_loan_actions(actions, {"loan:24"})
        self.assertEqual(
            [action["source_key"] for action in selected], ["product:00001", "loan:24"]
        )

    def test_failed_loan_retry_includes_complete_prerequisite_chain(self):
        actions = [
            {"source_key": "product:00001", "entity_type": "product", "depends_on": []},
            {
                "source_key": "loan:1", "entity_type": "loan",
                "depends_on": ["product:00001"],
            },
            {
                "source_key": "loan:2", "entity_type": "loan",
                "depends_on": ["product:00001", "loan:1"],
            },
            {
                "source_key": "loan:3", "entity_type": "loan",
                "depends_on": ["product:00001", "loan:2"],
            },
        ]

        selected = _selected_loan_actions(actions, {"loan:3"})

        self.assertEqual(
            [action["source_key"] for action in selected],
            ["product:00001", "loan:1", "loan:2", "loan:3"],
        )

    def test_successful_refinance_marks_full_close_predecessor_as_terminal(self):
        actions = [
            {
                "source_key": "loan:2", "entity_type": "loan",
                "lifecycle": {"refinance": {"settlements": [{
                    "predecessor_source_key": "1", "settlement_type": "FULL_CLOSE",
                }]}},
            },
            {
                "source_key": "loan:3", "entity_type": "loan",
                "lifecycle": {"refinance": {"settlements": [{
                    "predecessor_source_key": "2", "settlement_type": "FULL_CLOSE",
                }]}},
            },
        ]
        items = [
            {"source_key": "loan:2", "status": "recovered"},
            {"source_key": "loan:3", "status": "failed"},
        ]

        self.assertEqual(
            _successful_full_close_predecessors(actions, items), {"loan:1"}
        )

    def test_intrinsic_quarantine_propagates_across_whole_refinance_component(self):
        actions = [
            {
                "source_key": "loan:1", "action": "create-loan", "depends_on": ["product:00010"],
                "quarantine_reasons": [],
            },
            {
                "source_key": "loan:2", "action": "quarantine-loan",
                "depends_on": ["product:00010", "loan:1"],
                "quarantine_reasons": ["unpaired_reversal"],
            },
            {
                "source_key": "loan:3", "action": "recover-loan",
                "depends_on": ["product:00010", "loan:2"], "quarantine_reasons": [],
            },
        ]

        changed = _propagate_intrinsic_refinance_quarantines(actions)

        self.assertEqual(changed, {"loan:1": "create-loan", "loan:3": "recover-loan"})
        self.assertEqual({action["action"] for action in actions}, {"quarantine-loan"})
        for action in actions:
            self.assertIn(
                "refinance_chain_quarantined:loan:2:unpaired_reversal",
                action["quarantine_reasons"],
            )

    def test_missing_target_prerequisite_does_not_become_permanent_chain_quarantine(self):
        actions = [
            {
                "source_key": "loan:1", "action": "create-loan", "depends_on": ["product:00010"],
                "quarantine_reasons": [],
            },
            {
                "source_key": "loan:2", "action": "quarantine-loan",
                "depends_on": ["product:00010", "loan:1"],
                "quarantine_reasons": ["missing_target_client"],
            },
        ]

        changed = _propagate_intrinsic_refinance_quarantines(actions)

        self.assertEqual(changed, {})
        self.assertEqual(actions[0]["action"], "create-loan")
        self.assertEqual(actions[0]["quarantine_reasons"], [])

    def test_retry_recovers_failed_and_unjournaled_crash_actions(self):
        actions = [
            {"source_key": "product:00001"},
            {"source_key": "product:00010"},
            {"source_key": "loan:24"},
            {"source_key": "loan:2068"},
        ]
        items = [
            {"source_key": "product:00001", "status": "succeeded"},
            {"source_key": "product:00010", "status": "failed"},
            {"source_key": "loan:24", "status": "deferred"},
        ]
        self.assertEqual(loan_retry_keys(actions, items), {"product:00010", "loan:2068"})

    def test_retry_includes_only_blocked_descendants_of_failures(self):
        actions = [
            {"source_key": "product:00001", "depends_on": []},
            {"source_key": "loan:1", "depends_on": ["product:00001"]},
            {"source_key": "loan:2", "depends_on": ["loan:1", "product:00001"]},
            {"source_key": "loan:3", "depends_on": ["product:00001"]},
        ]
        items = [
            {"source_key": "product:00001", "status": "succeeded"},
            {"source_key": "loan:1", "status": "failed"},
            {"source_key": "loan:2", "status": "blocked"},
            {"source_key": "loan:3", "status": "blocked"},
        ]
        self.assertEqual(loan_retry_keys(actions, items), {"loan:1", "loan:2"})

    def test_retry_includes_entire_failed_office_transfer_cohort(self):
        actions = [
            {"source_key": "loan:101", "depends_on": []},
            {"source_key": "loan:283", "depends_on": ["loan:101"]},
            {"source_key": "loan:115", "depends_on": []},
            {"source_key": "loan:987", "depends_on": []},
            {"source_key": "loan:999", "depends_on": []},
        ]
        items = [
            {"source_key": "loan:101", "status": "failed",
             "error_code": "client_office_transfer_pretransfer_balance_mismatch"},
            {"source_key": "loan:283", "status": "blocked",
             "error_code": "client_office_transfer_cohort_failed"},
            {"source_key": "loan:115", "status": "blocked",
             "error_code": "client_office_transfer_cohort_failed"},
            {"source_key": "loan:987", "status": "blocked",
             "error_code": "client_office_transfer_cohort_failed"},
            {"source_key": "loan:999", "status": "blocked",
             "error_code": "unrelated_dependency_failed"},
        ]
        self.assertEqual(loan_retry_keys(actions, items),
                         {"loan:101", "loan:283", "loan:115", "loan:987"})

    def test_plan_retry_journal_preserves_successes_omitted_from_partial_retries(self):
        with tempfile.TemporaryDirectory() as directory:
            state = State(Path(directory) / "state.sqlite3")
            plan_id = state.save_plan(
                "target", "loans", "source", "contract", {"actions": []}
            )
            plan = state.plan(plan_id)
            full_run = state.start_run(plan)
            state.record_item(full_run, "loan:1", "create-loan", "hash-1", "succeeded")
            state.record_item(full_run, "loan:2", "create-loan", "hash-2", "failed")
            retry_run = state.start_run(plan)
            state.record_item(retry_run, "loan:1", "create-loan", "hash-1", "failed")
            state.record_item(retry_run, "loan:2", "create-loan", "hash-2", "failed")

            journal = state.plan_run_items(plan_id)

            self.assertEqual(
                {item["source_key"]: item["status"] for item in journal},
                {"loan:1": "succeeded", "loan:2": "failed"},
            )
            self.assertEqual(
                loan_retry_keys(
                    [{"source_key": "loan:1"}, {"source_key": "loan:2"}], journal
                ),
                {"loan:2"},
            )

    def test_plan_retry_journal_does_not_downgrade_failure_to_blocked(self):
        with tempfile.TemporaryDirectory() as directory:
            state = State(Path(directory) / "state.sqlite3")
            plan_id = state.save_plan(
                "target", "loans", "source", "contract", {"actions": []}
            )
            plan = state.plan(plan_id)
            failed_run = state.start_run(plan)
            state.record_item(
                failed_run, "loan:1", "create-loan", "hash-1", "failed", error_code="boom"
            )
            blocked_retry = state.start_run(plan)
            state.record_item(
                blocked_retry, "loan:1", "create-loan", "hash-1", "blocked",
                error_code="loan_dependency_failed",
            )

            journal = state.plan_run_items(plan_id)

            self.assertEqual(
                {item["source_key"]: item["status"] for item in journal},
                {"loan:1": "failed"},
            )
            self.assertEqual(
                loan_retry_keys([{"source_key": "loan:1"}], journal),
                {"loan:1"},
            )

    def test_namespaced_plan_keys_prevent_product_and_loan_collision(self):
        self.assertEqual(product_action_key("00001"), "product:00001")
        self.assertEqual(loan_action_key(1), "loan:1")
        self.assertNotEqual(product_action_key("00001"), loan_action_key(1))
        with tempfile.TemporaryDirectory() as directory:
            state = State(Path(directory) / "state.sqlite3")
            plan_id = state.save_plan("target", "loans", "source", "contract", {"actions": []})
            run_id = state.start_run({
                "id": plan_id,
                "target_fingerprint": "target",
                "block": "loans",
            })
            state.record_item(run_id, "product:00001", "create-product", "product-hash", "succeeded")
            state.record_item(run_id, "loan:1", "create-loan", "loan-hash", "succeeded")
            self.assertEqual(
                {item["source_key"] for item in state.run_items(run_id)},
                {"product:00001", "loan:1"},
            )

    def test_reversal_pairing_consumes_exact_signatures_in_lifo_order(self):
        def row(loan, movement, transaction, amount, *, reversed="", system=4, day=1, principal=None):
            return {
                "ID_CREDITO": loan, "ID_MOVIMIENTO_CARTERA": movement, "CODIGO_SISTEMA": system,
                "ID_TRANSACCION": transaction, "REVERSION": reversed,
                "FECHA_OPERACION": f"2026-01-{day:02d}", "MONTO": amount,
                "MONTO_CAPITAL": amount if principal is None else principal,
            }

        rows = [
            row(1, "0001", "00002", "100", day=1),
            row(1, "0002", "00030", "100", day=2),
            row(1, "0003", "00001", "10", reversed="1", day=3),
            row(1, "0004", "00001", "10", reversed="1", day=4),
            row(1, "0005", "00004", "10", day=5),
            row(1, "0006", "00004", "10", day=6),
            row(2, "0007", "00004", "7", day=7),
        ]
        result = pair_loan_reversals(rows)

        self.assertEqual(result["pair_count"], 3)
        self.assertEqual(result["repayment_pair_count"], 2)
        self.assertEqual(result["disbursement_pair_count"], 1)
        repayment_pairs = [item for item in result["pairs"] if item["kind"] == "repayment"]
        self.assertEqual(
            [(item["original_movement_id"], item["reversal_movement_id"]) for item in repayment_pairs],
            [("0004", "0005"), ("0003", "0006")],
        )
        self.assertEqual(result["lifo_disambiguated_count"], 1)
        self.assertEqual(result["duplicate_original_count"], 0)
        self.assertEqual(result["unpaired_reversed_original_count"], 0)
        self.assertEqual(result["issues"], [
            {"code": "orphan_repayment_reversal", "loan_id": 2, "reversal_movement_id": "0007"}
        ])

    def test_classifier_recognizes_only_complete_zero_cash_component_reallocation(self):
        def row(movement, transaction, amount, principal, interest, *, reversed="", day=1, close="1430"):
            return {
                "ID_CREDITO": 83, "ID_MOVIMIENTO_CARTERA": movement, "CODIGO_SISTEMA": 4,
                "ID_TRANSACCION": transaction, "REVERSION": reversed,
                "FECHA_OPERACION": f"2024-09-{day:02d}", "MONTO": amount,
                "MONTO_CAPITAL": principal, "MONTO_INTERES": interest,
                "ID_CIERRE_DIARIO": close, "ID_USUARIO": "00001", "ID_USR_CREO": "00001",
                "ID_CAJA": None, "ID_PARTIDA": None, "ID_TIPO_PAGO": 9,
            }

        rows = [
            row("5020", "00001", "10.00", "7.85", "2.15", reversed="1", day=1),
            row("5021", "00001", "10.00", "10.00", "0.00", reversed="1", day=1),
            row("5026", "00004", "10.00", "7.85", "2.15", day=1),
            row("5027", "00004", "10.00", "10.00", "0.00", day=1),
            row("5037", "00004", "10.00", "7.85", "2.15", day=2, close="1431"),
            row("5038", "00004", "10.00", "10.00", "0.00", day=2, close="1431"),
            row("5039", "00001", "20.00", "20.00", "0.00", day=2, close="1431"),
        ]
        pairing = pair_loan_reversals(rows)
        result = classify_source_exact_component_reallocations(rows, pairing)

        self.assertEqual(result["movement_ids"], {"5037", "5038", "5039"})
        self.assertEqual(result["classifications"], [{
            "loan_id": 83, "source_reversal_movement_ids": ["5037", "5038"],
            "source_repayment_movement_id": "5039", "date": "2024-09-02",
            "principal": "2.15", "interest": "-2.15", "source_close_id": "1431",
            "source_actor_id": "00001", "source_payment_type_id": "9",
        }])

        rows[-1]["MONTO"] = "19.99"
        self.assertEqual(
            classify_source_exact_component_reallocations(rows, pair_loan_reversals(rows))["classifications"], []
        )

    def test_source_only_canary_reports_gate_five_readiness(self):
        complete_schema = [
            [{"column_name": column, "data_type": "varchar"} for column in sorted(required)]
            for required in REQUIRED_COLUMNS.values()
        ]
        results = complete_schema + [
            [{"loan_count": 1, "null_loan_keys": 0, "distinct_loan_keys": 1,
              "blank_account_numbers": 0, "distinct_account_numbers": 1}],
            [{"company_id": "001", "line_id": "00010", "loan_count": 1}],
            [{"loan_state": "1", "loan_type": "1", "loan_count": 1}],
            [{"loan_count": 1, "missing_application_count": 0}],
            [{"collateral_count": 0, "loans_with_collateral": 0,
              "missing_valuation_dates": 0, "invalid_valuation_totals": 0,
              "unsupported_types": 0}],
            [{"valuation_history_count": 0, "registration_history_count": 0}],
            [{"loan_count": 1, "loans_with_schedule": 1, "loans_without_schedule": 0,
              "installment_count": 12, "null_due_dates": 0, "first_due_date_mismatches": 0}],
            [{"movement_count": 2, "blank_movement_keys": 0, "distinct_movement_keys": 2,
              "missing_loan_keys": 0, "loans_with_movements": 1}],
            [
                {"system_code": "4", "transaction_code": "00002", "transaction_name": "DESEMBOLSO",
                 "reversed": 0, "movement_count": 1},
                {"system_code": "14", "transaction_code": "00011", "transaction_name": "CD-PAGO CREDITO",
                 "reversed": 0, "movement_count": 1},
            ],
            [{"movement_count": 2, "null_fecha_operacion": 0, "null_fecha_valor": 0,
              "null_fecha_pago": 0, "null_dt_movimiento": 0, "null_dt_creo": 0,
              "movements_without_timestamp": 0}],
            [{"movement_count": 2, "savings_component_count": 0, "contribution_component_count": 0,
              "overlapping_other_and_insurance_count": 0, "component_residual_count": 0}],
            [{"link_count": 0, "predecessor_count": 0, "successor_count": 0,
              "active_link_count": 0, "reversed_link_count": 0,
              "multi_predecessor_successor_count": 0,
              "ambiguous_successor_predecessor_count": 0}],
            [{"tagged_schedule_rows": 6603, "restructure_snapshot_count": 174,
              "linked_loan_count": 1, "archival_unlinked_rows": 6603,
              "linked_schedule_rows": 0, "unresolved_revision_count": 0}],
            [],
        ]
        connection = MagicMock()
        connection.__enter__.return_value = object()
        source = SimpleNamespace(server="source", port=1433, database="arissto")
        with (
            patch("arissto_sync.loans.source_connection", return_value=connection),
            patch("arissto_sync.loans.select_rows", side_effect=results),
            patch("arissto_sync.loans.source_fingerprint", return_value="source-fingerprint"),
        ):
            report = inspect_loans(source, self.contract, "123")

        self.assertTrue(report["read_ready"])
        self.assertTrue(report["ready"])
        self.assertEqual(report["scope"], {"kind": "loan", "source_key": 123})
        self.assertEqual(report["source_blockers"], [])
        self.assertEqual(
            report["source"]["restructure_population"]["classification"],
            "historical_revisions_linked_via_revision_pending_import",
        )
        self.assertNotIn("implementation_gate:native_schedule_proof", report["blockers"])
        self.assertNotIn("implementation_gate:native_reversal_pairing_proof", report["blockers"])
        self.assertEqual(report["source"]["reversal_pairing"]["movement_order"],
                         ["FECHA_OPERACION", "ID_MOVIMIENTO_CARTERA"])
        self.assertEqual(report["source"]["transactions"][1]["contract_role"], "mobile-collection-repayment")
        self.assertEqual(
            report["source"]["historical_schedule_exception"]["reviewed_source_loan_ids"],
            [24, 435, 945],
        )
        self.assertFalse(report["source"]["historical_schedule_exception"]["scope_applies"])
        self.assertFalse(report["source"]["historical_schedule_exception"]["blocking"])
        self.assertEqual(
            report["source"]["refinance_graph"]["supported_native_path"],
            "fineract_refinancing_settlement_transfers",
        )
        self.assertEqual(
            report["source"]["refinance_graph"]["multi_predecessor_policy"],
            "same_client_operational_cross_client_source_exact_legacy_evidence",
        )
        self.assertEqual(report["target"], {"postgres_inspection": "not-requested"})
        self.assertFalse(report["target_ready"])

    def test_unmapped_transaction_is_a_source_blocker(self):
        complete_schema = [
            [{"column_name": column, "data_type": "varchar"} for column in sorted(required)]
            for required in REQUIRED_COLUMNS.values()
        ]
        results = complete_schema + [
            [{"loan_count": 1, "null_loan_keys": 0, "distinct_loan_keys": 1,
              "blank_account_numbers": 0, "distinct_account_numbers": 1}],
            [{"company_id": "001", "line_id": "00010", "loan_count": 1}],
            [],
            [{"loan_count": 1, "missing_application_count": 0}],
            [{"collateral_count": 0, "loans_with_collateral": 0,
              "missing_valuation_dates": 0, "invalid_valuation_totals": 0,
              "unsupported_types": 0}],
            [{"valuation_history_count": 0, "registration_history_count": 0}],
            [{"loan_count": 1, "loans_with_schedule": 0, "loans_without_schedule": 1,
              "installment_count": 0, "null_due_dates": 0, "first_due_date_mismatches": 0}],
            [{"movement_count": 1, "blank_movement_keys": 0, "distinct_movement_keys": 1,
              "missing_loan_keys": 0, "loans_with_movements": 1}],
            [{"system_code": "9", "transaction_code": "99999", "transaction_name": "UNKNOWN",
              "reversed": 0, "movement_count": 1}],
            [{"movement_count": 1, "movements_without_timestamp": 0}],
            [{"movement_count": 1, "savings_component_count": 0, "contribution_component_count": 0,
              "overlapping_other_and_insurance_count": 0, "component_residual_count": 0}],
            [{"link_count": 0, "predecessor_count": 0, "successor_count": 0,
              "active_link_count": 0, "reversed_link_count": 0,
              "multi_predecessor_successor_count": 0,
              "ambiguous_successor_predecessor_count": 0}],
            [{"tagged_schedule_rows": 0, "restructure_snapshot_count": 0,
              "linked_loan_count": 0, "archival_unlinked_rows": 0,
              "linked_schedule_rows": 0}],
            [],
        ]
        connection = MagicMock()
        connection.__enter__.return_value = object()
        source = SimpleNamespace(server="source", port=1433, database="arissto")
        with (
            patch("arissto_sync.loans.source_connection", return_value=connection),
            patch("arissto_sync.loans.select_rows", side_effect=results),
            patch("arissto_sync.loans.source_fingerprint", return_value="source-fingerprint"),
        ):
            report = inspect_loans(source, self.contract, "123")
        self.assertFalse(report["read_ready"])
        self.assertIn("unmapped_loan_transaction:9:99999", report["source_blockers"])

    def test_compact_reconciliation_report_groups_findings_and_preserves_identities(self):
        result = {
            "run_id": "run-1",
            "ok": False,
            "counts": {"loans": 3},
            "mismatches": [
                {"source_key": "loan:1254", "kind": "transaction_allocation",
                 "classification": "blocking_historical_allocation_mismatch", "movement": "1"},
                {"source_key": "loan:1254", "kind": "transaction_allocation",
                 "classification": "blocking_historical_allocation_mismatch", "movement": "2"},
                {"source_key": "loan:1315", "kind": "transaction_allocation",
                 "classification": "blocking_historical_allocation_mismatch", "movement": "3"},
                {"source_key": "loan:1934", "kind": "schedule_interest"},
            ],
            "variances": [
                {"source_key": "loan:1254", "kind": "native_schedule_component_variance"},
            ],
            "failed_or_quarantined": [
                {"source_key": "loan:2120", "status": "failed", "error_code": "invalid-variation"},
            ],
            "adjustments": [],
        }

        report = compact_loan_reconciliation_report(result, sample_limit=1)

        self.assertEqual(report["blocking_mismatch_count"], 4)
        self.assertEqual(report["blocking_affected_source_keys"], ["loan:1254", "loan:1315", "loan:1934"])
        allocation = next(row for row in report["mismatch_groups"]
                          if row["kind"] == "transaction_allocation")
        self.assertEqual(allocation["count"], 3)
        self.assertEqual(allocation["affected_source_keys"], ["loan:1254", "loan:1315"])
        self.assertEqual(len(allocation["samples"]), 1)
        self.assertEqual(report["variance_count"], 1)
        self.assertEqual(report["failed_or_quarantined_count"], 1)

        with self.assertRaisesRegex(ValueError, "sample_limit"):
            compact_loan_reconciliation_report(result, sample_limit=-1)


class LoanTermAccountProofTests(unittest.TestCase):
    @staticmethod
    def contract():
        return {
            "term_account_contract": {
                "expected_disbursement_date": "2026-06-11",
                "expected_maturity_date": "2027-06-12",
                "term_days": 366,
                "classification": "short",
                "portfolio_account_id": 829,
                "interest_receivable_account_id": 885,
            },
        }

    @staticmethod
    def target(selected=False):
        loan = {"timeline": {
            "expectedDisbursementDate": [2026, 6, 11],
            "expectedMaturityDate": [2027, 6, 12],
        }}
        if selected:
            loan.update({
                "portfolioAccountExpectedDisbursementDate": [2026, 6, 11],
                "portfolioAccountExpectedMaturityDate": [2027, 6, 12],
                "portfolioAccountTermDays": 366,
                "portfolioAccountGlId": 829,
                "portfolioInterestReceivableGlId": 885,
                "portfolioAccountSelectionReason": "EXPECTED_DATES_366_DAY_RULE",
            })
        return loan

    def test_pending_loan_maturity_must_match_source_before_posting(self):
        lifecycle = self.contract()
        _verify_loan_term_account_contract(self.target(), lifecycle, selected=False)
        shifted = self.target()
        shifted["timeline"]["expectedMaturityDate"] = [2027, 6, 13]
        with self.assertRaisesRegex(RuntimeError, "loan_term_target_date_mismatch:expectedMaturityDate"):
            _verify_loan_term_account_contract(shifted, lifecycle, selected=False)
        shifted = self.target()
        shifted["timeline"].pop("expectedMaturityDate")
        with self.assertRaisesRegex(RuntimeError, "loan_term_target_date_missing:expectedMaturityDate"):
            _verify_loan_term_account_contract(shifted, lifecycle, selected=False)

    def test_reviewed_schedule_maturity_variance_must_keep_same_account_class(self):
        lifecycle = self.contract()
        lifecycle["term_account_contract"]["maturity_date_policy"] = "class-equivalent-source-schedule-variance"
        lifecycle["term_account_contract"]["source_schedule_maturity_date"] = "2027-06-10"
        shifted = self.target(selected=True)
        shifted["timeline"]["expectedMaturityDate"] = [2027, 6, 10]
        shifted["portfolioAccountExpectedMaturityDate"] = [2027, 6, 10]
        shifted["portfolioAccountTermDays"] = 364
        _verify_loan_term_account_contract(shifted, lifecycle, selected=True)
        shifted["timeline"]["expectedMaturityDate"] = [2027, 6, 13]
        with self.assertRaisesRegex(RuntimeError, "loan_term_target_account_classification_mismatch"):
            _verify_loan_term_account_contract(shifted, lifecycle, selected=False)

    def test_selected_account_and_evidence_must_match_frozen_contract(self):
        lifecycle = self.contract()
        _verify_loan_term_account_contract(self.target(selected=True), lifecycle, selected=True)
        wrong = self.target(selected=True)
        wrong["portfolioAccountGlId"] = 835
        with self.assertRaisesRegex(RuntimeError, "loan_term_selection_mismatch:portfolioAccountGlId"):
            _verify_loan_term_account_contract(wrong, lifecycle, selected=True)
        wrong = self.target(selected=True)
        wrong["portfolioAccountTermDays"] = 367
        with self.assertRaisesRegex(RuntimeError, "loan_term_selection_mismatch:portfolioAccountTermDays"):
            _verify_loan_term_account_contract(wrong, lifecycle, selected=True)

    def test_old_plan_without_frozen_term_contract_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, "loan_plan_missing_frozen_term_account_contract"):
            _verify_loan_term_account_contract(self.target(), {}, selected=False)


if __name__ == "__main__":
    unittest.main()
