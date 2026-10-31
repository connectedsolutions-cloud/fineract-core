from __future__ import annotations

import hashlib
import copy
import json
import os
import re
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import Future, ThreadPoolExecutor, as_completed
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, ROUND_HALF_DOWN
from pathlib import Path
from typing import Any

import requests

from .arissto import IDENTIFIER, select_rows, source_connection, source_fingerprint
from .config import Settings, SourceConfig
from .client_office_transfers import (attach_pretransfer_loan_balances, plan_client_office_transfers,
                                      target_client_office_transfer_blockers,
                                      extract_client_office_transfer_cohorts,
                                      client_office_transfer_cohort_blockers)
from .connections import FineractApi, FineractError, postgres_connection, postgres_schema
from .delinquency_prerequisite import ensure_standard_loan_product_bucket
from .engine import datatable_api_payload
from .loan_source_window import bound_active_loan_histories
from .state import State
from .sql_writer import ControlledSqlWriter


BLOCK = "loans"
SOURCE_SYSTEM = "ARISSTO"
DEFAULT_LOAN_WORKERS = 2
DEFAULT_FINERACT_PAUSE_SECONDS = 30.0
DEFAULT_FINERACT_RECOVERY_ATTEMPTS = 3
MAX_LOAN_WORKERS = 4
HISTORICAL_REPLAY_POLICY = "source-exact-off-v1"
NATIVE_INTEREST_RECALCULATION = {"isInterestRecalculationEnabled": False}

TRANSIENT_FINERACT_STATUSES = {429, 500, 502, 503, 504}
CLOSED_REFINANCE_HISTORICAL_SCHEDULE_LOANS = (
    281, 283, 284, 285, 286, 315, 331, 632, 634, 635,
    636, 639, 640, 641, 648, 971, 983, 992, 995, 998,
)

ACCOUNTING_RESPONSE_KEYS = {
    "fundSourceAccountId": "fundSourceAccount",
    "loanPortfolioAccountId": "loanPortfolioAccount",
    "longTermLoanPortfolioAccountId": "longTermLoanPortfolioAccount",
    "transfersInSuspenseAccountId": "transfersInSuspenseAccount",
    "receivableInterestAccountId": "receivableInterestAccount",
    "longTermInterestReceivableAccountId": "longTermInterestReceivableAccount",
    "receivableFeeAccountId": "receivableFeeAccount",
    "receivablePenaltyAccountId": "receivablePenaltyAccount",
    "interestOnLoanAccountId": "interestOnLoanAccount",
    "incomeFromFeeAccountId": "incomeFromFeeAccount",
    "incomeFromPenaltyAccountId": "incomeFromPenaltyAccount",
    "incomeFromRecoveryAccountId": "incomeFromRecoveryAccount",
    "incomeFromChargeOffFeesAccountId": "incomeFromChargeOffFeesAccount",
    "incomeFromChargeOffInterestAccountId": "incomeFromChargeOffInterestAccount",
    "incomeFromChargeOffPenaltyAccountId": "incomeFromChargeOffPenaltyAccount",
    "incomeFromGoodwillCreditInterestAccountId": "incomeFromGoodwillCreditInterestAccount",
    "incomeFromGoodwillCreditFeesAccountId": "incomeFromGoodwillCreditFeesAccount",
    "incomeFromGoodwillCreditPenaltyAccountId": "incomeFromGoodwillCreditPenaltyAccount",
    "writeOffAccountId": "writeOffAccount",
    "goodwillCreditAccountId": "goodwillCreditAccount",
    "chargeOffExpenseAccountId": "chargeOffExpenseAccount",
    "chargeOffFraudExpenseAccountId": "chargeOffFraudExpenseAccount",
    "overpaymentLiabilityAccountId": "overpaymentLiabilityAccount",
}
TERM_ACCOUNT_MAPPING_PARAMETERS = frozenset({
    "loanPortfolioAccountId", "longTermLoanPortfolioAccountId",
    "receivableInterestAccountId", "longTermInterestReceivableAccountId",
})

ATTRIBUTE_OVERRIDE_FIELDS = (
    "amortizationType",
    "interestType",
    "transactionProcessingStrategyCode",
    "interestCalculationPeriodType",
    "inArrearsTolerance",
    "repaymentEvery",
    "graceOnPrincipalAndInterestPayment",
    "graceOnArrearsAgeing",
)

REVERSAL_COMPONENTS = (
    "MONTO", "MONTO_CAPITAL", "MONTO_INTERES", "MONTO_INT_PENDIENTES", "MONTO_MORA",
    "MONTO_OTROS", "MONTO_SEGURO", "MONTO_RECARGOS", "MONTO_CXC", "MONTO_AHORRO",
    "MONTO_APORTACION", "MONTO_IVA", "MONTO_IVA_INTERES", "MONTO_IVA_MORA",
    "MONTO_IVA_INTERES_PEND", "MONTO_IVA_OTROS",
)

REQUIRED_COLUMNS = {
    "product_table": {
        "ID_EMPRESA", "ID_LINEA_CREDITO", "ID_TIPO_LINEA", "CODIGO_LINEA_CREDITO", "NOMBRE_LINEA",
        "ESTADO_LINEA", "MONTO_INI", "MONTO_FIN", "TASA_INTERES", "TASA_INTERES_INI", "TASA_INTERES_FIN",
        "PLAZO_INI", "PLAZO_FIN", "ID_TIPO_PLAN_PAGO", "PRIORIDAD_MORA", "PRIORIDAD_INTERES",
        "PRIORIDAD_CAPITAL", "COBRO_MOVIL", "PROVI_INT_NORMAL", "ID_CUENTA_CARGO_PROVI",
    },
    "loan_table": {
        "ID_CREDITO", "NO_PRESTAMO", "ID_EMPRESA", "ID_SUCURSAL", "ID_LINEA_CREDITO",
        "ID_SOCIO", "ID_SOLICITUD_CREDITO", "ID_PRESTAMO_NO", "ID_ESTADO_CARTERA",
        "ID_TIPO_CREDITO", "ID_SLU", "ID_PROMOTOR", "ID_EJECUTIVO_CUENTA", "ID_GESTOR_COBRO",
        "FECHA_PRIMER_PAGO", "MONTO_APROBADO",
        "MONTO_DESEMBOLSADO", "PORC_INTERES_APROBADO", "PLAZO_APROBADO",
        "NO_CUOTAS_APROBADO", "ID_FRECUENCIA", "FECHA_OTORGAMIENTO", "FECHA_VENCIMIENTO",
        "ULTIMO_SALDO", "SALDO_INTERES", "SALDO_INTERES_PENDIENTE", "SALDO_MORA",
        "SALDO_SEGURO", "SALDO_RECARGOS", "SALDO_CXC", "SALDO_TOTAL",
    },
    "application_table": {
        "ID_EMPRESA", "ID_SUCURSAL", "ID_LINEA_CREDITO", "ID_SOCIO", "ID_SOLICITUD_CREDITO",
        "FECHA_SOLICITUD", "FECHA_APROBADO", "FECHA_RESOLUCION", "FECHA_DESEMBOLSO",
        "FECHA_PACTADA", "FECHA_FIRMA",
    },
    "guarantor_table": {
        "ID_EMPRESA", "ID_SUCURSAL", "ID_LINEA_CREDITO", "ID_SOCIO", "ID_SOLICITUD_CREDITO",
        "ID_EMPRESA_FIADOR", "ID_SUCURSAL_FIADOR", "ID_SOCIO_FIADOR",
    },
    "guarantor_party_table": {
        "ID_EMPRESA", "ID_SUCURSAL", "ID_SOCIO", "NUMERO_AFILIACION",
    },
    "collateral_table": {
        "ID_EMPRESA", "ID_SUCURSAL", "ID_LINEA_CREDITO", "ID_SOCIO", "ID_SOLICITUD_CREDITO",
        "ID_SOLICITUD_GARANTIA", "ID_TIPO_GARANTIA", "ID_SUB_GARANTIA", "VALOR_ESTIMADO",
        "DESCRIPCION", "PROPIEDAD_SOLICITANTE", "RELACION_PROPIETARIO", "DIRECCION",
        "ANIO_VEHICULO", "MARCA_VEHICULO", "MODELO_VEHICULO", "PLACA", "COLOR",
        "NUMERO_MOTOR", "NUMERO_CHASIS", "NUMERO_VIN", "CLASE_VEHICULO", "CAPACIDAD_VEHICULO",
        "FECHA_VENCIMIENTO_TARJETA", "DESCRIPCION_INMUEBLE", "NUMERO_MATRICULA",
        "MATRICULA_INMUEBLE", "NATURALEZA", "AREA", "DERECHO_PROPIEDAD", "GRAVAMENES",
        "EMBARGO_JUDICIAL", "SOLVENCIA_MUNICIPAL", "FECHA_VALUO", "VALUO_TOTAL",
        "VALUO_TERRENO", "VALUO_CONSTRUCCION", "VALUO_MERCADO", "PRECIO_VENTA",
        "PERITO_VALUADOR", "EMPRESA_VALUADORA", "OPINION_PERITO", "COSTO_VALUO",
    },
    "collateral_valuation_table": {
        "ID_GARANTIA_VALUO", "ID_SOLICITUD_GARANTIA", "FECHA_VALUO", "DESCRIPCION",
        "VALUO_TOTAL", "VALUO_TERRENO", "VALUO_CONSTRUCCION", "VALUO_MERCADO",
        "PRECIO_VENTA", "PERITO_VALUADOR", "EMPRESA_VALUADORA", "OPINION_PERITO", "COSTO_VALUO",
    },
    "collateral_registration_table": {
        "ID_GARANTIA_INSCRIPCION", "ID_SOLICITUD_GARANTIA", "ID_ENCARGADO_INSCRIPCION",
        "FECHA_PRESENTACIÓN", "FECHA_INSCRIPCION", "NUMERO_INSCRIPCION", "ESTADO_INSCRIPCION",
        "MONTO_PRESTAMO", "MONTO_COMPRAVENTA", "TIPO_CONTRATO", "OBSERVACION_INSCRIPCION",
    },
    "schedule_table": {
        "ID_CREDITO", "NO_CUOTA", "FECHA_PAGO", "MONTO_CAPITAL", "MONTO_INTERES",
        "MONTO_OTROS", "MONTO_APORTACION", "ID_REESTRUCTURACION", "CUOTA_DIFERIDA",
    },
    "schedule_adjustment_table": {"ID_CREDITO", "ID_REESTRUCTURACION"},
    "movement_table": {
        "ID_CREDITO", "ID_MOVIMIENTO_CARTERA", "ID_CRD_MOVIMIENTO", "CODIGO_SISTEMA",
        "ID_TRANSACCION", "REVERSION", "MONTO", "MONTO_PAGADO", "REINTEGRO_MONTO",
        "MONTO_CAPITAL", "MONTO_INTERES",
        "MONTO_INT_PENDIENTES", "MONTO_MORA", "MONTO_OTROS", "MONTO_SEGURO", "MONTO_RECARGOS",
        "MONTO_CXC", "MONTO_AHORRO", "MONTO_APORTACION", "MONTO_IVA", "MONTO_IVA_INTERES",
        "MONTO_IVA_MORA", "MONTO_IVA_INTERES_PEND", "MONTO_IVA_OTROS", "FECHA_OPERACION",
        "FECHA_VALOR", "FECHA_PAGO", "DT_MOVIMIENTO", "DT_CREO",
        "ID_CIERRE_DIARIO", "ID_USUARIO", "ID_USR_CREO", "ID_CAJA", "ID_PARTIDA", "ID_TIPO_PAGO",
    },
    "charge_table": {
        "ID_RECARGO_CARTERA", "NOMBRE_CARGO", "ID_TIPO_CARGO",
    },
    "charge_detail_table": {
        "ID_RECARGO_CARTERA", "ID_MOVIMIENTO_CARTERA", "MONTO_COBRADO",
    },
    "liquidation_header_table": {
        "ID_LIQUIDACION", "ID_EMPRESA", "ID_SUCURSAL", "ID_SOLICITUD_CREDITO",
        "ID_LINEA_CREDITO", "ID_SOCIO", "ID_PRESTAMO_NO", "CLASE_LIQ", "ID_USUARIO",
    },
    "liquidation_detail_table": {
        "ID_LIQUIDACION", "ID_EMPRESA", "ID_SUCURSAL", "ID_SOLICITUD_CREDITO",
        "ID_LINEA_CREDITO", "ID_SOCIO", "ID_PRESTAMO_NO", "ID_CRD_MOVIMIENTO", "MONTO",
    },
    "transaction_catalog_table": {"CODIGO_SISTEMA", "ID_TRANSACCION", "TRANSACCION"},
}

REQUIRED_TARGET_COLUMNS = {
    "m_product_loan": {
        "id", "name", "short_name", "numbering_code", "external_id", "currency_code", "accounting_type", "id_tipo_linea",
        "loan_transaction_strategy_code", "principal_amount", "min_principal_amount", "max_principal_amount",
        "nominal_interest_rate_per_period", "min_nominal_interest_rate_per_period",
        "max_nominal_interest_rate_per_period", "repay_every", "repayment_period_frequency_enum",
        "number_of_repayments", "min_number_of_repayments", "max_number_of_repayments",
    },
    "m_client": {"id", "external_id", "status_enum", "office_id", "office_joining_date", "activation_date"},
    "m_client_transfer_details": {
        "client_id", "from_office_id", "to_office_id", "proposed_transfer_date", "transfer_type",
    },
    "m_office": {"id", "opening_date"},
    "m_loan_transaction": {
        "loan_id", "office_id", "transaction_type_enum", "transaction_date", "amount", "is_reversed",
        "principal_portion_derived", "interest_portion_derived",
        "fee_charges_portion_derived", "penalty_charges_portion_derived",
    },
    "m_staff": {"id", "external_id", "is_active", "office_id"},
    "credesal_loan_staff_assignment": {
        "loan_id", "client_id", "arissto_company_id", "arissto_promoter_person_id",
        "arissto_account_executive_person_id", "arissto_collections_manager_person_id",
        "promoter_staff_id", "account_executive_staff_id", "collections_manager_staff_id",
        "created_at", "updated_at",
    },
    "credesal_loan_legacy_timeline": {
        "loan_id", "source_submitted_on", "source_approved_on", "source_resolution_on",
        "source_disbursed_on", "effective_approved_on", "classification", "created_at", "updated_at",
    },
    "credesal_loan_mora_terms": {
        "loan_id", "monthly_rate_percent", "grace_days", "last_source_mora_payment_on",
        "fineract_starts_on", "source_mora_balance", "created_at", "updated_at",
    },
    "credesal_loan_metric_alignment": {"loan_id", "request_id", "payload_hash", "source_through_date", "before_json", "target_json", "after_json"},
    "m_loan_repayment_schedule": {"loan_id", "migration_metric_baseline", "migration_interest_forecast"},
    "credesal_loan_product_map": {
        "id", "source_system", "source_key", "source_hash", "contract_hash", "loan_product_id",
        "arissto_company_id", "arissto_line_id", "mapping_status", "created_at", "updated_at",
    },
    "m_loan": {"id", "account_no", "external_id", "product_id", "client_id", "loan_officer_id", "loan_status_id",
               "submittedon_date", "total_outstanding_derived", "portfolio_account_gl_id",
               "portfolio_interest_receivable_gl_id", "portfolio_account_expected_disbursedon_date",
               "portfolio_account_expected_maturedon_date", "portfolio_account_term_days",
               "portfolio_account_selection_reason"},
    "m_guarantor": {"id", "loan_id", "type_enum", "entity_id", "is_active"},
    "m_collateral_management": {"id", "name", "quality", "base_price", "unit_type", "pct_to_base", "currency"},
    "m_client_collateral_management": {"id", "client_id", "collateral_id", "quantity"},
    "m_client_collateral_asset": {"id", "client_collateral_id", "external_id", "asset_type", "status"},
    "m_client_collateral_vehicle": {"asset_id", "manufacture_year", "make", "model", "plate", "chassis_number", "vin"},
    "m_client_collateral_property": {"asset_id", "address", "registry_number", "property_nature", "area"},
    "m_collateral_valuation": {
        "id", "asset_id", "external_id", "valuation_type", "valuation_date", "currency_code", "total_value", "status",
    },
    "m_collateral_registration": {"id", "asset_id", "external_id"},
    "m_loan_collateral_management": {
        "id", "loan_id", "client_collateral_id", "quantity", "valuation_id", "pledged_value", "eligible_value",
        "valuation_date",
    },
    "m_loan_topup": {"id", "loan_id", "closure_loan_id", "operation_type", "topup_amount"},
    "m_loan_refinancing_settlement": {
        "id", "refinancing_id", "closure_loan_id", "account_transfer_details_id",
        "repayment_transaction_id", "settlement_amount", "principal_portion", "interest_portion",
        "fee_charges_portion", "penalty_charges_portion", "legacy_cross_client",
        "authorization_basis", "source_system", "source_liquidation_id",
        "source_payoff_movement_id", "source_operator_id", "source_payoff_date",
        "predecessor_client_id", "successor_client_id",
    },
    "m_loan_transaction": {
        "id", "loan_id", "external_id", "reversal_external_id", "is_reversed", "transaction_type_enum",
        "transaction_date", "amount", "principal_portion_derived", "interest_portion_derived",
        "fee_charges_portion_derived", "penalty_charges_portion_derived", "is_source_exact_allocation",
        "source_exact_principal_portion", "source_exact_interest_portion",
        "source_exact_fee_charges_portion", "source_exact_penalty_charges_portion",
        "source_exact_reallocation_system", "source_exact_reversal_movement_ids",
        "source_exact_repayment_movement_id",
    },
    "m_permission": {"id", "code"},
    "acc_product_mapping": {"id", "product_id", "product_type", "gl_account_id", "financial_account_type", "payment_type"},
    "acc_gl_account": {"id", "gl_code", "name", "classification_enum", "disabled"},
}


@dataclass(frozen=True)
class LoanContract:
    raw: dict[str, Any]

    @classmethod
    def load(cls, path: Path) -> "LoanContract":
        value = json.loads(path.read_text(encoding="utf-8"))
        if value.get("version") != 1:
            raise ValueError("Loans mapping requires version 1")
        if value.get("source_freeze_history_policy") != "active-and-repaid-history-v2":
            raise ValueError("Loans mapping requires active and repaid source freeze history")
        if value.get("source_window_projection_policy") != "dated-source-real-history-v4":
            raise ValueError("Loans mapping requires the dated-source paid-refinance projection policy")
        if value.get("cutover_insurance_balance_policy") != "dated-source-snapshot-v1":
            raise ValueError("Loans mapping requires dated-source cutover insurance balances")
        if value.get("final_metric_alignment_policy") != "source-active-only-v1":
            raise ValueError("Loans mapping requires source-active-only final metrics")
        if value.get("terminal_adjustment_policy") != "closed-after-outgoing-refinance-later-repayment-v1":
            raise ValueError("Loans mapping requires the reviewed terminal adjustment policy")
        for section in (
            "source", "identity", "collateral_contract", "product_contract", "target", "supported_transactions",
            "historical_schedule_exceptions", "historical_reference_only_schedules",
            "native_creation_overrides", "active_manual_schedule_imports",
            "full_resync_contract",
            "source_error_quarantines",
            "timestamp_precedence_candidates", "movement_order",
            "implementation_gates",
        ):
            if section not in value:
                raise ValueError(f"Loans mapping is missing {section!r}")
        full_resync_contract = value["full_resync_contract"]
        if full_resync_contract != {
            "active_schedule_drift": "replace-and-reprocess-v1",
            "requires_target_schedule_hash": True,
            "requires_transaction_count": True,
        }:
            raise ValueError("Loans full re-sync contract is not the reviewed replace-and-reprocess contract")
        for table in value["source"].values():
            if not isinstance(table, str) or not IDENTIFIER.fullmatch(table):
                raise ValueError(f"Unsafe loans source table: {table!r}")
        if value["identity"].get("loan_key") != "ID_CREDITO":
            raise ValueError("Loans mapping must use ID_CREDITO as the loan key")
        if value["identity"].get("movement_key") != "ID_MOVIMIENTO_CARTERA":
            raise ValueError("Loans mapping must use ID_MOVIMIENTO_CARTERA as the movement key")
        if value["identity"].get("product_key") != ["ID_LINEA_CREDITO"]:
            raise ValueError("Loans mapping must use only ID_LINEA_CREDITO as the product key")
        if value["identity"].get("product_external_id") != "ARISSTO:CRD-LINE:{ID_LINEA_CREDITO}":
            raise ValueError("Loans mapping has an invalid product external ID template")
        if value["identity"].get("legacy_insurance_charge_external_id") != (
            "ARISSTO:CRD-INS-LEGACY:{ID_MOVIMIENTO_CARTERA}"
        ):
            raise ValueError("Loans mapping has an invalid legacy-insurance external ID template")
        collateral_contract = value["collateral_contract"]
        if collateral_contract.get("target_currency") != "USD":
            raise ValueError("Collateral valuations must use the reviewed USD target currency")
        if collateral_contract.get("supported_types") != {"002": "PROPERTY", "004": "VEHICLE"}:
            raise ValueError("Loans mapping has an unreviewed collateral type scope")
        if collateral_contract.get("supported_subtypes") != {
            "002:001": "TERRENO", "002:002": "VIVIENDA",
            "004:008": "VEHICULO", "004:009": "MOTOCICLETA",
        }:
            raise ValueError("Loans mapping has an unreviewed collateral subtype scope")
        if collateral_contract.get("child_history_policy") != "block-if-populated-until-chronology-reviewed":
            raise ValueError("Collateral child history must remain blocked until its chronology is reviewed")
        if collateral_contract.get("missing_valuation_date_policy") not in {"allow", "quarantine-loan"}:
            raise ValueError("Collateral missing-valuation-date policy must be reviewed")
        if collateral_contract.get("non_positive_valuation_policy") not in {"allow", "quarantine-loan"}:
            raise ValueError("Collateral non-positive-valuation policy must be reviewed")
        if collateral_contract.get("undercovered_loan_policy") not in {"allow", "quarantine-loan"}:
            raise ValueError("Collateral undercoverage policy must be reviewed")
        product_contract = value["product_contract"]
        if product_contract.get("interest_recalculation") != NATIVE_INTEREST_RECALCULATION:
            raise ValueError("Historical loans require interest recalculation disabled")
        if product_contract.get("target_baseline") != "empty-business-data":
            raise ValueError("Loans product planning must assume an empty business-data target")
        if product_contract.get("product_ownership") != "loans-service-creates-native-products":
            raise ValueError("The loans service must own native loan-product creation")
        if product_contract.get("resolution_policy") != "external-id-create-or-validate":
            raise ValueError("Loan products must resolve only by their deterministic external ID")
        if product_contract.get("reuse_unowned_products") is not False:
            raise ValueError("Loans migration cannot reuse unowned native products")
        if product_contract.get("crosswalk_write_timing") != "after-native-product-create":
            raise ValueError("Loan product crosswalks must follow native product creation")
        if product_contract.get("creation_scope") != "reviewed-lines-required-by-selected-loans":
            raise ValueError("Loan product creation must remain limited to reviewed lines required by the plan")
        portfolio_policy = product_contract.get("portfolio_account_policy")
        if not isinstance(portfolio_policy, dict):
            raise ValueError("Loans product contract must define its portfolio-account policy")
        if portfolio_policy.get("mode") != "term-based-dual-native-accounts":
            raise ValueError("Each native loan product must use reviewed short and long portfolio accounts")
        if portfolio_policy.get("source_primary_field") != "ID_CUENTA_CARGO_CAPITAL":
            raise ValueError("Native portfolio accounts must come from the reviewed source primary field")
        if portfolio_policy.get("dynamic_gl_switching") is not True:
            raise ValueError("Loan portfolio GL selection must be loan-specific")
        if portfolio_policy.get("split_products_by_historical_account") is not False:
            raise ValueError("Historical source accounts cannot split a native loan product")
        if portfolio_policy.get("reviewed_primary_gl_by_line") != {
            "00001": "1141040101", "00010": "1141030101",
        }:
            raise ValueError("Reviewed loan lines must retain their single primary portfolio accounts")
        if portfolio_policy.get("reviewed_long_gl_by_line") != {
            "00001": "114204010101", "00010": "1142030101",
        }:
            raise ValueError("Reviewed long-term portfolio accounts must match the source GL families")
        if portfolio_policy.get("reviewed_short_interest_receivable_gl_by_line") != {
            "00001": "1141049901", "00010": "1141039901",
        }:
            raise ValueError("Reviewed short-term interest receivable accounts must match the source GL families")
        if portfolio_policy.get("reviewed_long_interest_receivable_gl_by_line") != {
            "00001": "1142049901", "00010": "1142039901",
        }:
            raise ValueError("Reviewed long-term interest receivable accounts must match the source GL families")
        dimension_contract = product_contract.get("dimension_contract")
        if not isinstance(dimension_contract, dict):
            raise ValueError("Loans product contract must define reporting dimensions")
        if dimension_contract.get("product_native_type_field") != {
            "target": "m_product_loan.id_tipo_linea", "source": "CRD_LINEA_CREDITO.ID_TIPO_LINEA",
        }:
            raise ValueError("Loan product type must preserve Arissto ID_TIPO_LINEA")
        if dimension_contract.get("journal_propagation") != "m_loan.dimensions-to-acc_gl_journal_entry.dimensions":
            raise ValueError("Loan dimensions must propagate to journal entries")
        if dimension_contract.get("report_filter") != "json-containment":
            raise ValueError("Loan journal reporting must use native JSON dimension containment")
        reviewed_terms = product_contract.get("reviewed_product_terms")
        if not isinstance(reviewed_terms, dict) or set(reviewed_terms) != {"00001", "00010"}:
            raise ValueError("Loans mapping must freeze product terms for the two populated source lines")
        required_terms = {
            "principal", "minPrincipal", "maxPrincipal", "numberOfRepayments",
            "minNumberOfRepayments", "maxNumberOfRepayments", "interestRatePerPeriod",
            "minInterestRatePerPeriod", "maxInterestRatePerPeriod",
        }
        for line_id, terms in reviewed_terms.items():
            if not isinstance(terms, dict) or set(terms) != required_terms:
                raise ValueError(f"Loan product terms are incomplete for line {line_id}")
        accounting_codes = product_contract.get("accounting_gl_codes")
        if not isinstance(accounting_codes, dict) or set(accounting_codes) != (
            set(ACCOUNTING_RESPONSE_KEYS) - {"loanPortfolioAccountId", "longTermLoanPortfolioAccountId",
                                             "receivableInterestAccountId", "longTermInterestReceivableAccountId"}
        ):
            raise ValueError("Loans mapping must freeze every shared native accounting GL role")
        resources = product_contract.get("target_resources")
        if not isinstance(resources, dict) or set(resources) != {
            "daily_mora_charge", "debt_insurance_charge", "historical_debt_insurance_charge",
            "historical_penalty_charge", "mobile_collection_payment_type",
            "mobile_collection_fund_source_gl",
        }:
            raise ValueError("Loans mapping must freeze charge and payment-channel target resources")
        insurance = resources["debt_insurance_charge"]
        if resources["daily_mora_charge"] != {
            "name": "Interes por mora", "amount": "0.42", "charge_time_type": 19,
            "calculation_type": 1, "income_or_liability_gl": "611001010003",
        }:
            raise ValueError("Loans mapping has an invalid daily mora target contract")
        if insurance != {
            "amount": "0.06", "charge_time_type": 8, "calculation_type": 8,
            "income_or_liability_gl": "222007020102",
        }:
            raise ValueError("Loans mapping has an invalid debt-insurance target contract")
        if resources["historical_penalty_charge"] != {
            "name": "Arissto historical penalty allocation", "charge_time_type": 2, "calculation_type": 1,
        }:
            raise ValueError("Loans mapping has an invalid historical-penalty target contract")
        if resources["historical_debt_insurance_charge"] != {
            "name": "Arissto historical debt-insurance allocation", "charge_time_type": 2,
            "calculation_type": 1, "income_or_liability_gl": "222007020102",
        }:
            raise ValueError("Loans mapping has an invalid historical debt-insurance target contract")
        if value.get("movement_order") != ["FECHA_OPERACION", "ID_MOVIMIENTO_CARTERA"]:
            raise ValueError("Loans mapping must order movements by FECHA_OPERACION then ID_MOVIMIENTO_CARTERA")
        expected_schedule_exceptions = {
            "00001": [24, 435, 945],
            "00010": [23, 90, 301, 317, 340, 359, 1117, 1182, 1484, 1743, 1748,
                      2069, 2241, 2254, 2355],
        }
        if set(value["historical_schedule_exceptions"]) != set(expected_schedule_exceptions):
            raise ValueError("Loans mapping has an unreviewed historical schedule exception scope")
        for line_id, expected_loan_ids in expected_schedule_exceptions.items():
            schedule_exception = value["historical_schedule_exceptions"].get(line_id)
            if not isinstance(schedule_exception, dict):
                raise ValueError(f"Loans mapping must define the reviewed line {line_id} schedule exception")
            if schedule_exception.get("classification") != "manual-adjustment":
                raise ValueError(f"Line {line_id} schedule exceptions must be classified as manual adjustments")
            if schedule_exception.get("plan_behavior") != "accept-native-schedule":
                raise ValueError(f"Line {line_id} manual adjustments must accept the native schedule")
            if schedule_exception.get("blocking") is not False:
                raise ValueError(f"Line {line_id} manual adjustments must be non-blocking")
            if schedule_exception.get("synthesize_missing_installments") is not False:
                raise ValueError(f"Line {line_id} manual adjustments cannot synthesize installments")
            if schedule_exception.get("synthesize_adjustment_transactions") is not False:
                raise ValueError(f"Line {line_id} manual adjustments cannot synthesize transactions")
            if schedule_exception.get("source_loan_ids") != expected_loan_ids:
                raise ValueError(
                    f"Line {line_id} manual adjustments must remain limited to reviewed loans {expected_loan_ids}"
                )
            if schedule_exception.get("required_reconciliation") != [
                "source-movement-identities", "source-movement-component-totals", "cutover-balances", "terminal-status",
            ]:
                raise ValueError(f"Line {line_id} manual adjustments must retain exact lifecycle reconciliation")
        reference_only_requirements = {
            "plan_behavior": "accept-native-schedule",
            "blocking": False,
            "synthesize_missing_installments": False,
            "synthesize_adjustment_transactions": False,
            "required_reconciliation": [
                "source-movement-identities", "source-movement-component-totals",
                "cutover-balances", "terminal-status",
            ],
        }
        expected_reference_only_schedules = {
            "26": {
                "classification": "closed-zero-principal-schedule-with-exact-lifecycle",
                **reference_only_requirements,
            },
            "83": {
                "classification": "incomplete-source-contractual-schedule",
                **reference_only_requirements,
            },
            **{
                str(loan_id): {
                    "classification": "trailing-zero-core-schedule-rows",
                    **reference_only_requirements,
                }
                for loan_id in (8, 1739, 1795, 1893, 2063, 2111, 2482)
            },
            **{
                str(loan_id): {
                    "classification": "terminal-zero-core-charge-only-row",
                    **reference_only_requirements,
                }
                for loan_id in (381, 1775, 1871, 1926, 2006)
            },
            "closed-refinance-predecessors": {
                "classification": "closed-refinance-predecessor-historical-schedule",
                "source_loan_ids": list(CLOSED_REFINANCE_HISTORICAL_SCHEDULE_LOANS),
                **reference_only_requirements,
            },
        }
        if value["historical_reference_only_schedules"] != expected_reference_only_schedules:
            raise ValueError("Loans mapping has an unreviewed reference-only schedule scope")
        expected_native_creation_overrides = {
            str(loan_id): {
                "classification": "reviewed-manual-adjustment-stale-header-rate",
                "interest_rate_source": "portfolio-approved",
            }
            for loan_id in (301, 1117, 1182)
        }
        expected_native_creation_overrides["24"] = {
            "classification": "reviewed-manual-adjustment-header-installment-count",
            "number_of_repayments_source": "approved-header",
            "expected_header_repayments": 6,
            "expected_schedule_rows": 5,
        }
        expected_native_creation_overrides["805"] = {
            "classification": "reviewed-early-payoff-future-interest-cutover",
            "terminal_adjustment_maximum_source": "source-schedule-total",
        }
        expected_native_creation_overrides["1638"] = {
            "classification": "reviewed-early-payoff-future-interest-cutover",
            "terminal_adjustment_maximum_source": "source-schedule-total",
        }
        expected_native_creation_overrides["2482"] = {
            "classification": "reviewed-early-payoff-future-interest-cutover",
            "terminal_adjustment_maximum_source": "source-schedule-total",
        }
        expected_native_creation_overrides["1182"]["terminal_adjustment_maximum_source"] = (
            "source-schedule-total"
        )
        expected_native_creation_overrides["1441"] = {
            "classification": "source-exact-initial-emi-floor",
            "fixed_emi_source": "reviewed-active-import-cardinality-amount",
            "fixed_emi_amount": "205.31",
            "expected_first_source_core_installment": "205.29",
            "schedule_writer": "fineract-source-exact-active-schedule-v1",
        }
        reviewed_refinance_dates = {
            "2357": ("2267", "2026-07-30", "2026-09-28", "433.00", "432.95"),
            "2427": ("2334", "2026-08-12", "2026-09-29", "493.00", "492.18"),
            "2498": ("2294", "2026-08-28", "2026-09-28", "165.00", "164.88"),
            "2499": ("2354", "2026-08-28", "2026-09-28", "172.00", "171.71"),
        }
        for loan_id, (predecessor, effective, contractual, principal, payoff) in reviewed_refinance_dates.items():
            expected_native_creation_overrides[loan_id] = {
                "classification": "reviewed-refinance-application-quote-date",
                "expected_disbursement_source": "effective-financial-disbursement",
                "predecessor_source_key": predecessor,
                "expected_effective_disbursement_date": effective,
                "expected_contractual_origin_date": contractual,
                "contractual_origin_policy": "reviewed-date-or-proven-revision-v1",
                "expected_principal": principal,
                "expected_payoff_amount": payoff,
            }
        if value["native_creation_overrides"] != expected_native_creation_overrides:
            raise ValueError("Loans mapping has an unreviewed native creation override scope")
        expected_active_manual_imports = {
            str(loan_id): {
                "classification": "reviewed-active-manual-schedule-import",
                "expected_line_id": "00010",
                "expected_source_state": "1",
                "expected_adjustment_count": adjustment_count,
                "expected_schedule_rows": schedule_rows,
                "schedule_writer": "fineract-source-exact-active-schedule-v1",
            }
            for loan_id, adjustment_count, schedule_rows in (
                (479, 2, 5), (1738, 2, 19), (1841, 1, 15), (1869, 1, 28),
            )
        }
        expected_active_manual_imports["1738"]["terminal_zero_core_charge_only_row"] = True
        if value["active_manual_schedule_imports"] != expected_active_manual_imports:
            raise ValueError("Loans mapping has an unreviewed active manual schedule import scope")
        expected_source_error_quarantines = {
            "2120": {
                "classification": "superseded-undisbursed-shell",
                "plan_behavior": "quarantine-loan",
                "replacement_loan_id": 2121,
                "create_target_loan": False,
            },
        }
        if value["source_error_quarantines"] != expected_source_error_quarantines:
            raise ValueError("Loans mapping has an unreviewed source-error quarantine scope")
        return cls(value)

    @property
    def digest(self) -> str:
        material = json.dumps(self.raw, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(material.encode()).hexdigest()


def canonical_source_key(value: str | int | None) -> int | None:
    if value is None:
        return None
    text = str(value).strip()
    if not re.fullmatch(r"[1-9][0-9]*", text):
        raise ValueError("Loans source key must be a positive integer ID_CREDITO")
    return int(text)


def product_action_key(line_id: str) -> str:
    value = _clean(line_id)
    if not re.fullmatch(r"[0-9]{5}", value):
        raise ValueError(f"Invalid Arissto credit-line identity: {line_id!r}")
    return f"product:{value}"


def collateral_product_action_key() -> str:
    return "collateral-product:arissto"


def loan_action_key(loan_id: str | int) -> str:
    value = canonical_source_key(loan_id)
    if value is None:
        raise ValueError("Loan action key requires ID_CREDITO")
    return f"loan:{value}"


def _json_default(value: Any) -> str:
    if isinstance(value, Decimal):
        return format(value, "f")
    if hasattr(value, "isoformat"):
        return value.isoformat()
    raise TypeError(type(value).__name__)


def _stable_hash(value: Any) -> str:
    material = json.dumps(value, sort_keys=True, separators=(",", ":"), default=_json_default)
    return hashlib.sha256(material.encode()).hexdigest()


def _post_boundary_only_loan_drift(
    planned: dict[str, Any], current: dict[str, Any], first_fineract_date: str | None,
) -> bool:
    """Accept a frozen source snapshot only when new movements belong to Fineract's day."""
    if not first_fineract_date:
        return False
    old = _loan_source_hash_view(planned)
    new = _loan_source_hash_view(current)
    if old is None or new is None:
        return False
    old_events = old.get("events") or []
    new_events = new.get("events") or []
    if not old_events or any(event.get("date", "") >= first_fineract_date for event in old_events):
        return False
    old_ids = {event.get("external_id") for event in old_events}
    later = [event for event in new_events if event.get("external_id") not in old_ids]
    if not later or any(event.get("date", "") < first_fineract_date for event in later):
        return False
    new["events"] = [event for event in new_events if event.get("external_id") in old_ids]
    for field in ("principal_balance", "interest_balance", "fee_balance", "penalty_balance", "total_outstanding"):
        if field in (old.get("expected") or {}):
            new.setdefault("expected", {})[field] = old["expected"][field]
    for field in ("cutover_insurance_charge", "recurring_insurance_charge"):
        if field in old:
            new[field] = old[field]
    return _stable_hash(new) == _stable_hash(old)


def _loan_source_hash_view(lifecycle: dict[str, Any] | None) -> dict[str, Any] | None:
    """Keep mutable target repair evidence outside the Arissto source identity."""
    if lifecycle is None:
        return None
    view = copy.deepcopy(lifecycle)
    refinance = view.get("refinance")
    if refinance:
        refinance.pop("historical_insert_repair", None)
        refinance.pop("requires_historical_insert", None)
        refinance.pop("expected_later_transactions", None)
        for settlement in refinance.get("settlements") or []:
            settlement.pop("requires_historical_insert", None)
            settlement.pop("expected_later_transactions", None)
    return view


def _enum_id(value: Any) -> int | None:
    if isinstance(value, dict):
        value = value.get("id")
    return int(value) if value is not None else None


def _decimal_text(value: Any) -> str:
    return format(Decimal(str(value or 0)).normalize(), "f")


def _source_exact_schedule_hash(rows: list[dict[str, Any]]) -> str:
    material = "\n".join(
        "|".join((
            str(int(row["installmentNumber"])),
            _iso_date(row["fromDate"], "schedule from date"),
            _iso_date(row["dueDate"], "schedule due date"),
            _decimal_text(row["principal"]),
            _decimal_text(row["interest"]),
        ))
        for row in rows
    )
    return hashlib.sha256(material.encode()).hexdigest()


def _source_exact_installments(action: dict[str, Any]) -> list[dict[str, Any]]:
    lifecycle = action["lifecycle"]
    disbursement = next(
        (event for event in lifecycle.get("events") or [] if event.get("role") == "disbursement"),
        None,
    )
    if disbursement is None:
        raise RuntimeError("loan_source_exact_active_schedule_disbursement_missing")
    anchor_policy = (
        lifecycle.get("contractual_schedule_anchor_policy")
        or lifecycle.get("active_manual_schedule_import_policy")
        or {}
    )
    previous_due_date = anchor_policy.get("contractual_schedule_start_date") or disbursement["date"]
    installments = []
    for row in lifecycle.get("schedule") or []:
        installments.append({
            "installmentNumber": int(row["number"]),
            "fromDate": previous_due_date,
            "dueDate": row["due_date"],
            "principal": row["principal"],
            "interest": row["interest"],
        })
        previous_due_date = row["due_date"]
    if lifecycle.get("source_exact_remaining_schedule_policy"):
        policy = lifecycle["source_exact_remaining_schedule_policy"]
        if not installments:
            raise RuntimeError("loan_source_exact_remaining_schedule_empty")
        installments = [{
            "installmentNumber": 1,
            "fromDate": disbursement["date"],
            "dueDate": policy["bridge_due_date"],
            "principal": policy["bridge_principal"],
            "interest": policy["bridge_interest"],
        }, *[
            {**row, "installmentNumber": row["installmentNumber"] + 1,
             "fromDate": policy["bridge_due_date"] if index == 0 else row["fromDate"]}
            for index, row in enumerate(installments)
        ]]
    return installments


def _dimensions(value: Any) -> dict[str, Any]:
    if value in (None, ""):
        return {}
    if isinstance(value, str):
        parsed = json.loads(value)
        if not isinstance(parsed, dict):
            raise ValueError("Loan product dimensions must be a JSON object")
        return parsed
    if not isinstance(value, dict):
        raise ValueError("Loan product dimensions must be an object")
    return value


def build_loan_product_payload(
    contract: LoanContract,
    source_product: dict[str, Any],
    target_resources: dict[str, Any],
) -> dict[str, Any]:
    """Freeze one complete, target-specific native product in the plan."""
    line_id = _clean(source_product.get("line_id") or source_product.get("ID_LINEA_CREDITO"))
    line_type = _clean(source_product.get("line_type") or source_product.get("ID_TIPO_LINEA"))
    line_name = _clean(source_product.get("line_name") or source_product.get("NOMBRE_LINEA"))
    line_family = line_name[:1].upper()
    if not re.fullmatch(r"[A-Z]", line_family):
        raise ValueError(f"Credit line {line_id} has no valid numbering family in its name")
    terms = contract.raw["product_contract"]["reviewed_product_terms"].get(line_id)
    if terms is None:
        raise ValueError(f"Credit line {line_id} has no reviewed native product terms")
    gl_ids = target_resources["gl_ids"]
    payload: dict[str, Any] = {
        "name": f"{line_id} {line_name}"[:100],
        "shortName": f"A{line_id[-3:]}",
        "numberingCode": f"3{line_family}1",
        "description": f"Native migration product for Arissto credit line {line_id}",
        "externalId": contract.raw["identity"]["product_external_id"].format(ID_LINEA_CREDITO=line_id),
        "idTipoLinea": line_type,
        "dimensions": {"arisstoCreditLineId": line_id, "arisstoCreditLineTypeId": line_type},
        "currencyCode": contract.raw["target"]["currency"],
        "digitsAfterDecimal": 2,
        "inMultiplesOf": 0,
        **terms,
        "repaymentEvery": 1,
        "repaymentFrequencyType": 2,
        "interestRateFrequencyType": 2,
        "amortizationType": 1,
        "interestType": 0,
        "interestCalculationPeriodType": 0,
        "transactionProcessingStrategyCode": contract.raw["product_contract"]["transaction_strategy"],
        "accountingRule": 3,
        "daysInMonthType": 1,
        "daysInYearType": 1,
        **contract.raw["product_contract"]["interest_recalculation"],
        "syncExpectedWithDisbursementDate": False,
        "loanScheduleType": "CUMULATIVE",
        "loanScheduleProcessingType": "HORIZONTAL",
        "canUseForTopup": True,
        # A bounded source-exact loan may need a valid fixed staging EMI before
        # the pending-application term-variation API installs its exact plan.
        "canDefineInstallmentAmount": True,
        # Historical Arissto schedules are imposed while the application is
        # pending through Fineract's native term-variation API.
        "allowVariableInstallments": True,
        "minimumGap": 1,
        "maximumGap": 366,
        "allowAttributeOverrides": {
            "amortizationType": True,
            "interestType": True,
            "transactionProcessingStrategyCode": True,
            "interestCalculationPeriodType": True,
            "inArrearsTolerance": True,
            "repaymentEvery": True,
            "graceOnPrincipalAndInterestPayment": True,
            "graceOnArrearsAgeing": True,
        },
        "locale": "en",
    }
    for parameter, gl_code in contract.raw["product_contract"]["accounting_gl_codes"].items():
        payload[parameter] = int(gl_ids[gl_code])
    portfolio_code = contract.raw["product_contract"]["portfolio_account_policy"]["reviewed_primary_gl_by_line"][line_id]
    payload["loanPortfolioAccountId"] = int(gl_ids[portfolio_code])
    long_portfolio_code = contract.raw["product_contract"]["portfolio_account_policy"]["reviewed_long_gl_by_line"][line_id]
    payload["longTermLoanPortfolioAccountId"] = int(gl_ids[long_portfolio_code])
    interest_policy = contract.raw["product_contract"]["portfolio_account_policy"]
    short_interest_code = interest_policy["reviewed_short_interest_receivable_gl_by_line"][line_id]
    long_interest_code = interest_policy["reviewed_long_interest_receivable_gl_by_line"][line_id]
    payload["receivableInterestAccountId"] = int(gl_ids[short_interest_code])
    payload["longTermInterestReceivableAccountId"] = int(gl_ids[long_interest_code])
    charge_id = int(target_resources["debt_insurance_charge_id"])
    insurance_account_id = int(gl_ids[
        contract.raw["product_contract"]["target_resources"]["debt_insurance_charge"]["income_or_liability_gl"]
    ])
    mora_charge_id = int(target_resources["daily_mora_charge_id"])
    mora_income_account_id = int(gl_ids[
        contract.raw["product_contract"]["target_resources"]["daily_mora_charge"]["income_or_liability_gl"]
    ])
    payload["charges"] = [{"id": charge_id}, {"id": mora_charge_id}]
    payload["feeToIncomeAccountMappings"] = [{"chargeId": charge_id, "incomeAccountId": insurance_account_id}]
    payload["penaltyToIncomeAccountMappings"] = [{
        "chargeId": mora_charge_id, "incomeAccountId": mora_income_account_id,
    }]
    payload["paymentChannelToFundSourceMappings"] = [{
        "paymentTypeId": int(target_resources["mobile_collection_payment_type_id"]),
        "fundSourceAccountId": int(gl_ids[
            contract.raw["product_contract"]["target_resources"]["mobile_collection_fund_source_gl"]
        ]),
    }]
    return payload


def loan_product_contract_view(value: dict[str, Any], *, planned: bool) -> dict[str, Any]:
    """Normalize create payloads and API reads to the same strict comparison shape."""
    def scalar(name: str, response_name: str | None = None) -> Any:
        result = value.get(name if planned else (response_name or name))
        return result

    view: dict[str, Any] = {
        "name": scalar("name"),
        "shortName": scalar("shortName"),
        "numberingCode": scalar("numberingCode"),
        "description": scalar("description") or "",
        "externalId": scalar("externalId"),
        "idTipoLinea": scalar("idTipoLinea"),
        "dimensions": _dimensions(scalar("dimensions")),
        "currencyCode": scalar("currencyCode") if planned else (value.get("currency") or {}).get("code"),
        "digitsAfterDecimal": int(scalar("digitsAfterDecimal") if planned else (value.get("currency") or {}).get("decimalPlaces", 0)),
        "inMultiplesOf": int(scalar("inMultiplesOf") if planned else (value.get("currency") or {}).get("inMultiplesOf", 0)),
    }
    decimal_fields = (
        "principal", "minPrincipal", "maxPrincipal", "interestRatePerPeriod",
        "minInterestRatePerPeriod", "maxInterestRatePerPeriod",
    )
    integer_fields = (
        "numberOfRepayments", "minNumberOfRepayments", "maxNumberOfRepayments", "repaymentEvery",
    )
    for name in decimal_fields:
        view[name] = _decimal_text(value.get(name))
    for name in integer_fields:
        view[name] = int(value.get(name) or 0)
    enum_fields = (
        "repaymentFrequencyType", "interestRateFrequencyType", "amortizationType", "interestType",
        "interestCalculationPeriodType", "accountingRule", "daysInMonthType", "daysInYearType",
    )
    for name in enum_fields:
        view[name] = _enum_id(value.get(name))
    view["transactionProcessingStrategyCode"] = value.get("transactionProcessingStrategyCode")
    view["isInterestRecalculationEnabled"] = value.get("isInterestRecalculationEnabled")
    if view["isInterestRecalculationEnabled"]:
        recalculation = value if planned else (value.get("interestRecalculationData") or {})
        for request_name, response_name in (
            ("interestRecalculationCompoundingMethod", "interestRecalculationCompoundingType"),
            ("rescheduleStrategyMethod", "rescheduleStrategyType"),
            ("recalculationRestFrequencyType", "recalculationRestFrequencyType"),
            ("preClosureInterestCalculationStrategy", "preClosureInterestCalculationStrategy"),
        ):
            view[request_name] = _enum_id(recalculation.get(request_name if planned else response_name))
        view["recalculationRestFrequencyInterval"] = recalculation.get("recalculationRestFrequencyInterval")
        view["isArrearsBasedOnOriginalSchedule"] = bool(recalculation.get("isArrearsBasedOnOriginalSchedule", False))
    view["syncExpectedWithDisbursementDate"] = bool(value.get("syncExpectedWithDisbursementDate", False))
    view["canUseForTopup"] = bool(value.get("canUseForTopup", False))
    view["canDefineInstallmentAmount"] = bool(value.get("canDefineInstallmentAmount", False))
    view["allowVariableInstallments"] = bool(value.get("allowVariableInstallments", False))
    view["minimumGap"] = int(value.get("minimumGap") or 0)
    maximum_gap = value.get("maximumGap")
    view["maximumGap"] = int(maximum_gap) if maximum_gap not in (None, 0) else None
    view["loanScheduleType"] = value.get("loanScheduleType") if planned else (value.get("loanScheduleType") or {}).get("code")
    view["loanScheduleProcessingType"] = (
        value.get("loanScheduleProcessingType") if planned else (value.get("loanScheduleProcessingType") or {}).get("code")
    )
    overrides = value.get("allowAttributeOverrides") or {}
    view["allowAttributeOverrides"] = {
        name: bool(overrides.get(name, False)) for name in ATTRIBUTE_OVERRIDE_FIELDS
    }
    if planned:
        for parameter in ACCOUNTING_RESPONSE_KEYS:
            view[parameter] = int(value[parameter])
        view["charges"] = sorted(int(item["id"]) for item in value.get("charges", []))
        view["paymentChannelToFundSourceMappings"] = sorted(
            (int(item["paymentTypeId"]), int(item["fundSourceAccountId"]))
            for item in value.get("paymentChannelToFundSourceMappings", [])
        )
        view["feeToIncomeAccountMappings"] = sorted(
            (int(item["chargeId"]), int(item["incomeAccountId"]))
            for item in value.get("feeToIncomeAccountMappings", [])
        )
        view["penaltyToIncomeAccountMappings"] = sorted(
            (int(item["chargeId"]), int(item["incomeAccountId"]))
            for item in value.get("penaltyToIncomeAccountMappings", [])
        )
    else:
        mappings = value.get("accountingMappings") or {}
        for parameter, response_key in ACCOUNTING_RESPONSE_KEYS.items():
            account = mappings.get(response_key) or {}
            view[parameter] = int(account.get("id") or 0)
        view["charges"] = sorted(int(item["id"]) for item in value.get("charges", []))
        view["paymentChannelToFundSourceMappings"] = sorted(
            (int((item.get("paymentType") or {}).get("id") or 0), int((item.get("fundSourceAccount") or {}).get("id") or 0))
            for item in value.get("paymentChannelToFundSourceMappings") or []
        )
        view["feeToIncomeAccountMappings"] = sorted(
            (int((item.get("charge") or {}).get("id") or 0), int((item.get("incomeAccount") or {}).get("id") or 0))
            for item in value.get("feeToIncomeAccountMappings") or []
        )
        view["penaltyToIncomeAccountMappings"] = sorted(
            (int((item.get("charge") or {}).get("id") or 0),
             int((item.get("incomeAccount") or {}).get("id") or 0))
            for item in value.get("penaltyToIncomeAccountMappings") or []
        )
    return view


def loan_product_conflicts(payload: dict[str, Any], existing: dict[str, Any]) -> list[dict[str, Any]]:
    expected = loan_product_contract_view(payload, planned=True)
    actual = loan_product_contract_view(existing, planned=False)
    return [
        {"field": field, "expected": expected[field], "actual": actual.get(field)}
        for field in expected if expected[field] != actual.get(field)
    ]


def _schema_signature(schema: Any) -> str:
    return hashlib.sha256(json.dumps(schema, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def _clean(value: Any) -> str:
    return str(value or "").strip()


def _loan_staff_external_ids(loan: dict[str, Any]) -> dict[str, str | None]:
    """Preserve each Arissto role independently; none is projected to Fineract's loan officer."""
    company_id = _clean(loan.get("company_id"))
    role_fields = {
        "promoter": "promoter_id",
        "account_executive": "account_executive_id",
        "collections_manager": "collections_manager_id",
    }
    result: dict[str, str | None] = {}
    for role, field in role_fields.items():
        person_id = _clean(loan.get(field))
        result[role] = f"{company_id}:{person_id}" if company_id and person_id else None
    return result


def _amount(value: Any) -> Decimal:
    return Decimal(str(value or 0)).quantize(Decimal("0.01"))


def _source_period_interest(
    opening_principal: Decimal, annual_rate: Decimal, start_date: date, due_date: date,
    *, include_start_date: bool, fixed_365: bool,
) -> Decimal:
    """Reproduce fixed-365 legacy or period-start Actual/Actual interest."""
    days = (due_date - start_date).days + (1 if include_start_date else 0)
    leap_start_year = start_date.year % 400 == 0 or (
        start_date.year % 4 == 0 and start_date.year % 100 != 0
    )
    denominator = Decimal("365" if fixed_365 or not leap_start_year else "366")
    return (
        opening_principal * annual_rate * Decimal(days) / Decimal("100") / denominator
    ).quantize(Decimal("0.01"), rounding=ROUND_HALF_DOWN)


def _classify_first_accrual_day(
    loan: dict[str, Any], schedule: list[dict[str, Any]], effective_disbursement_date: str,
) -> dict[str, Any] | None:
    """Classify the bounded legacy inclusive-first-day schedule signature.

    Applicability is derived from frozen product, frequency, date, rate, and
    installment facts. Source IDs and historical cutoff dates are deliberately
    excluded. A partial signature fails closed instead of receiving the rule by
    analogy.
    """
    line_id = _clean(loan.get("line_id"))
    if line_id not in {"00001", "00010"} or int(loan.get("ID_FRECUENCIA") or 0) != 30:
        return None
    if len(schedule) < 2:
        return None
    try:
        origin_date = date.fromisoformat(_iso_date(loan.get("FECHA_OTORGAMIENTO"), "loan origin"))
        disbursement_date = date.fromisoformat(effective_disbursement_date)
        due_dates = [date.fromisoformat(_iso_date(row.get("FECHA_PAGO"), "schedule due")) for row in schedule]
    except (TypeError, ValueError):
        return None
    effective_disbursement_candidate = bool(
        line_id == "00001" and disbursement_date == origin_date - timedelta(days=1)
    )
    if line_id == "00001" and not effective_disbursement_candidate:
        return None
    principal = _amount(loan.get("MONTO_APROBADO") or loan.get("MONTO_DESEMBOLSADO"))
    annual_rate = Decimal(str(loan.get("PORC_INTERES_APROBADO") or 0))
    if principal <= 0 or annual_rate <= 0 or due_dates[0] <= origin_date:
        return None
    if any(current <= previous for previous, current in zip(due_dates, due_dates[1:])):
        return None
    if any(
        row.get("ID_REESTRUCTURACION") is not None or int(row.get("CUOTA_DIFERIDA") or 0) != 0
        for row in schedule
    ):
        return None

    first_interest = _amount(schedule[0].get("MONTO_INTERES"))
    inclusive_interest = _source_period_interest(
        principal, annual_rate, origin_date, due_dates[0], include_start_date=True, fixed_365=True,
    )
    exclusive_interest = _source_period_interest(
        principal, annual_rate, origin_date, due_dates[0], include_start_date=False, fixed_365=False,
    )
    opening_principal = principal - _amount(schedule[0].get("MONTO_CAPITAL"))
    later_legacy_periods_match = True
    later_normal_periods_match = True
    for previous_due, due_date, row in zip(due_dates, due_dates[1:], schedule[1:]):
        legacy_interest = _source_period_interest(
            opening_principal, annual_rate, previous_due, due_date,
            include_start_date=False, fixed_365=True,
        )
        normal_interest = _source_period_interest(
            opening_principal, annual_rate, previous_due, due_date,
            include_start_date=False, fixed_365=False,
        )
        actual_interest = _amount(row.get("MONTO_INTERES"))
        later_legacy_periods_match &= actual_interest == legacy_interest
        later_normal_periods_match &= actual_interest == normal_interest
        opening_principal -= _amount(row.get("MONTO_CAPITAL"))

    inclusive_first = first_interest == inclusive_interest and first_interest != exclusive_interest
    exclusive_first = first_interest == exclusive_interest
    if inclusive_first and later_legacy_periods_match and line_id == "00010":
        return {
            "classification": "legacy-inclusive-first-accrual-day",
            "interest_charged_from_date": (origin_date - timedelta(days=1)).isoformat(),
            "days_in_year_type": 365,
            "source_origin_date": origin_date.isoformat(),
            "first_due_date": due_dates[0].isoformat(),
            "first_interest": format(first_interest, "f"),
        }
    if (
        inclusive_first
        and later_legacy_periods_match
        and effective_disbursement_candidate
    ):
        return {
            "classification": "effective-disbursement-first-accrual-day",
            "interest_charged_from_date": disbursement_date.isoformat(),
            "days_in_year_type": 365,
            "source_origin_date": origin_date.isoformat(),
            "effective_disbursement_date": disbursement_date.isoformat(),
            "first_due_date": due_dates[0].isoformat(),
            "first_interest": format(first_interest, "f"),
        }
    if exclusive_first and later_normal_periods_match:
        return {"classification": "normal-exclusive-first-accrual-day"}
    if inclusive_first or later_legacy_periods_match or later_normal_periods_match:
        return {"classification": "ambiguous-first-accrual-day-signature"}
    return None


def _nominal_schedule_period_start(first_due_date: date, frequency: int) -> date | None:
    """Return the period start Fineract normally infers from the first due date."""
    if frequency == 15:
        return first_due_date - timedelta(days=15)
    if frequency != 30:
        return None
    year = first_due_date.year
    month = first_due_date.month - 1
    if month == 0:
        year -= 1
        month = 12
    next_month = date(year + (month == 12), 1 if month == 12 else month + 1, 1)
    last_day = (next_month - timedelta(days=1)).day
    return date(year, month, min(first_due_date.day, last_day))


def _classify_source_exact_contractual_anchor(
    loan: dict[str, Any], schedule: list[dict[str, Any]], adjustment_summary: dict[str, Any],
) -> dict[str, Any] | None:
    """Recognize an unadjusted schedule whose first period starts at FECHA_OTORGAMIENTO."""
    if len(schedule) < 2 or int(adjustment_summary.get("adjustment_count") or 0) != 0:
        return None
    frequency = int(loan.get("ID_FRECUENCIA") or 0)
    try:
        origin_date = date.fromisoformat(_iso_date(loan.get("FECHA_OTORGAMIENTO"), "loan origin"))
        due_dates = [date.fromisoformat(_iso_date(row.get("FECHA_PAGO"), "schedule due")) for row in schedule]
    except (TypeError, ValueError):
        return None
    nominal_start = _nominal_schedule_period_start(due_dates[0], frequency)
    if nominal_start is None or nominal_start == origin_date or due_dates[0] <= origin_date:
        return None
    if [int(row.get("NO_CUOTA") or 0) for row in schedule] != list(range(1, len(schedule) + 1)):
        return None
    if any(current <= previous for previous, current in zip(due_dates, due_dates[1:])):
        return None
    if any(
        row.get("ID_REESTRUCTURACION") is not None or int(row.get("CUOTA_DIFERIDA") or 0) != 0
        for row in schedule
    ):
        return None
    principal = _amount(loan.get("MONTO_APROBADO") or loan.get("MONTO_DESEMBOLSADO"))
    annual_rate = Decimal(str(loan.get("PORC_INTERES_APROBADO") or 0))
    if principal <= 0 or annual_rate <= 0:
        return None
    if sum((_amount(row.get("MONTO_CAPITAL")) for row in schedule), Decimal("0.00")) != principal:
        return None
    opening_principal = principal
    previous_due = origin_date
    for due_date, row in zip(due_dates, schedule):
        expected_interest = _source_period_interest(
            opening_principal, annual_rate, previous_due, due_date,
            include_start_date=False, fixed_365=False,
        )
        if _amount(row.get("MONTO_INTERES")) != expected_interest:
            return None
        opening_principal -= _amount(row.get("MONTO_CAPITAL"))
        previous_due = due_date
    return {
        "classification": "source-exact-contractual-origin-anchor",
        "contractual_schedule_start_date": origin_date.isoformat(),
        "native_nominal_schedule_start_date": nominal_start.isoformat(),
    }


def _iso_date(value: Any, field: str) -> str:
    if isinstance(value, (list, tuple)) and len(value) >= 3:
        return date(int(value[0]), int(value[1]), int(value[2])).isoformat()
    if isinstance(value, datetime):
        value = value.date()
    if isinstance(value, date):
        return value.isoformat()
    text = str(value or "")[:10]
    try:
        return date.fromisoformat(text).isoformat()
    except ValueError as exc:
        raise ValueError(f"Invalid {field} date: {value!r}") from exc


def _classify_closed_stale_insurance_residue(loan: dict[str, Any]) -> dict[str, Any] | None:
    """Recognize a closed zero-debt loan whose header retains only stale insurance.

    This is source-derived rather than tied to the currently known loan IDs.
    Actual movements and charge allocations remain authoritative history; the
    contradictory header residue must not become collectible Fineract debt.
    """
    if _clean(loan.get("source_state")) != "3":
        return None
    source_insurance = _amount(loan.get("SALDO_SEGURO"))
    if source_insurance <= 0:
        return None
    zero_fields = (
        "ULTIMO_SALDO",
        "SALDO_INTERES",
        "SALDO_INTERES_PENDIENTE",
        "SALDO_MORA",
        "SALDO_RECARGOS",
        "SALDO_CXC",
        "SALDO_TOTAL",
    )
    if any(_amount(loan.get(field)) != 0 for field in zero_fields):
        return None
    return {
        "classification": "closed-stale-source-insurance-residue",
        "source_insurance_residue": format(source_insurance, "f"),
        "authoritative_terminal_total": "0.00",
        "native_fee_balance": "0.00",
        "requires_source_exact_event_reconstruction": True,
    }


def _frequency_terms(frequency_id: int, installment_count: int) -> tuple[int, int, int]:
    """Return Fineract loan term, repayment every, and frequency enum."""
    if frequency_id == 1:
        return installment_count, 1, 0
    if frequency_id == 7:
        return installment_count, 1, 1
    if frequency_id == 15:
        return installment_count * 15, 15, 0
    if frequency_id == 30:
        return installment_count, 1, 2
    raise ValueError(f"Unsupported Arissto repayment frequency: {frequency_id}")


def _movement_component_total(row: dict[str, Any]) -> Decimal:
    return sum((_amount(row.get(column)) for column in (
        "MONTO_CAPITAL", "MONTO_INTERES", "MONTO_INT_PENDIENTES", "MONTO_MORA",
        "MONTO_SEGURO", "MONTO_RECARGOS", "MONTO_CXC", "MONTO_AHORRO", "MONTO_APORTACION",
        "MONTO_IVA_INTERES", "MONTO_IVA_MORA", "MONTO_IVA_INTERES_PEND", "MONTO_IVA_OTROS",
    )), Decimal("0.00"))


def _movement_refund(row: dict[str, Any], component_total: Decimal) -> Decimal | None:
    """Return source cash returned to the payer when every refund fact agrees."""
    if row.get("MONTO_PAGADO") is None or row.get("REINTEGRO_MONTO") is None:
        return None
    gross = _amount(row.get("MONTO"))
    applied = _amount(row.get("MONTO_PAGADO"))
    refund = _amount(row.get("REINTEGRO_MONTO"))
    if gross < applied or refund <= 0:
        return None
    if gross - applied != refund or applied != component_total:
        return None
    return refund


def _is_verified_legacy_other_insurance(
    row: dict[str, Any], role: str, insurance_details: list[dict[str, Any]],
) -> bool:
    """Recognize pre-detail debt insurance only from balance and subledger provenance."""
    amount = _amount(row.get("MONTO_OTROS"))
    return (
        role in {"repayment", "adjusted-repayment", "mobile-collection-repayment"}
        and amount > 0
        and _amount(row.get("MONTO_SEGURO")) == 0
        and not insurance_details
        and _amount(row.get("LEGACY_OTHER_PRE_BALANCE")) == amount
        and _amount(row.get("LEGACY_OTHER_POST_BALANCE")) == 0
        and _amount(row.get("LEGACY_OTHER_PRE_PAID")) == 0
        and _amount(row.get("LEGACY_OTHER_POST_PAID")) == amount
        and int(row.get("LEGACY_OTHER_INSURANCE_LEDGER_COUNT") or 0) == 1
    )


def _loan_status_matches(source_state: str, target_status: dict[str, Any]) -> bool:
    status_id = int(target_status.get("id") or -1)
    if source_state == "1":
        return status_id == 300
    if source_state == "2":
        return status_id in {100, 200}
    if source_state == "3":
        return bool(target_status.get("closed")) or status_id in {600, 601, 602, 700}
    return False


def _successful_full_close_predecessors(
    actions: list[dict[str, Any]], plan_items: list[dict[str, Any]],
) -> set[str]:
    """Return loans expected to be closed by a successful refinance successor."""
    successful = {
        item["source_key"] for item in plan_items
        if item["status"] in {"succeeded", "recovered", "unchanged", "reconciled"}
    }
    predecessors: set[str] = set()
    for action in actions:
        if action.get("entity_type") != "loan" or action["source_key"] not in successful:
            continue
        refinance = (action.get("lifecycle") or {}).get("refinance") or {}
        for settlement in _refinance_settlements(refinance):
            if settlement.get("settlement_type") == "FULL_CLOSE":
                predecessors.add(loan_action_key(settlement["predecessor_source_key"]))
    return predecessors


def _reversal_signature(row: dict[str, Any]) -> tuple[Decimal, ...]:
    return tuple(_amount(row.get(column)) for column in REVERSAL_COMPONENTS)


def _movement_order(row: dict[str, Any]) -> tuple[Any, str]:
    operation_date = row.get("FECHA_OPERACION")
    if isinstance(operation_date, datetime):
        operation_date = operation_date.date()
    return operation_date, _clean(row.get("ID_MOVIMIENTO_CARTERA"))


def _is_reversed_repayment(row: dict[str, Any]) -> bool:
    system = str(row.get("CODIGO_SISTEMA"))
    transaction = _clean(row.get("ID_TRANSACCION"))
    return _clean(row.get("REVERSION")) == "1" and (
        (system == "4" and transaction in {"00001", "00013", "00019"})
        or (system == "14" and transaction == "00011")
    )


def pair_loan_reversals(rows: list[dict[str, Any]]) -> dict[str, Any]:
    """Pair source reversal notes without date/amount-only inference.

    Arissto marks the original repayment as reversed and then records a 00004
    compensating note. Disbursement reversals use 00030 but do not consistently
    mark the original 00002 row. Within a loan, exact component identity plus
    the frozen business order makes both relationships a LIFO event chain.
    """
    pools: dict[int, dict[str, list[dict[str, Any]]]] = defaultdict(
        lambda: {"payments": [], "disbursements": []}
    )
    pairs: list[dict[str, Any]] = []
    issues: list[dict[str, Any]] = []
    disambiguated: Counter[str] = Counter()

    ordered = sorted(rows, key=lambda row: (int(row["ID_CREDITO"]), *_movement_order(row)))
    for row in ordered:
        loan_id = int(row["ID_CREDITO"])
        system = str(row.get("CODIGO_SISTEMA"))
        transaction = _clean(row.get("ID_TRANSACCION"))
        if _is_reversed_repayment(row):
            pools[loan_id]["payments"].append(row)
            continue
        if system == "4" and transaction == "00002":
            pools[loan_id]["disbursements"].append(row)
            continue
        if system != "4" or transaction not in {"00004", "00030"}:
            continue

        kind = "payments" if transaction == "00004" else "disbursements"
        matches = [candidate for candidate in pools[loan_id][kind]
                   if _reversal_signature(candidate) == _reversal_signature(row)]
        if not matches:
            reversal_kind = "repayment" if transaction == "00004" else "disbursement"
            issues.append({
                "code": f"orphan_{reversal_kind}_reversal",
                "loan_id": loan_id,
                "reversal_movement_id": _clean(row.get("ID_MOVIMIENTO_CARTERA")),
            })
            continue
        if len(matches) > 1:
            disambiguated[kind] += 1
        original = max(matches, key=_movement_order)
        pools[loan_id][kind].remove(original)
        pairs.append({
            "kind": "repayment" if transaction == "00004" else "disbursement",
            "loan_id": loan_id,
            "original_movement_id": _clean(original.get("ID_MOVIMIENTO_CARTERA")),
            "reversal_movement_id": _clean(row.get("ID_MOVIMIENTO_CARTERA")),
            "original_transaction": f"{original.get('CODIGO_SISTEMA')}:{_clean(original.get('ID_TRANSACCION'))}",
            "amount": str(_amount(row.get("MONTO"))),
            "candidate_count": len(matches),
        })

    unpaired_reversed = [
        {
            "code": "reversed_original_without_note",
            "loan_id": loan_id,
            "movement_id": _clean(row.get("ID_MOVIMIENTO_CARTERA")),
            "transaction": f"{row.get('CODIGO_SISTEMA')}:{_clean(row.get('ID_TRANSACCION'))}",
        }
        for loan_id, pool in pools.items() for row in pool["payments"]
    ]
    issues.extend(unpaired_reversed)
    original_counts = Counter(item["original_movement_id"] for item in pairs)
    duplicate_originals = sorted(key for key, count in original_counts.items() if count > 1)
    repayment_types = Counter(
        item["original_transaction"] for item in pairs if item["kind"] == "repayment"
    )
    return {
        "movement_order": ["FECHA_OPERACION", "ID_MOVIMIENTO_CARTERA"],
        "pair_count": len(pairs),
        "repayment_pair_count": sum(item["kind"] == "repayment" for item in pairs),
        "disbursement_pair_count": sum(item["kind"] == "disbursement" for item in pairs),
        "lifo_disambiguated_count": sum(disambiguated.values()),
        "lifo_disambiguated_by_kind": dict(sorted(disambiguated.items())),
        "repayment_original_type_counts": dict(sorted(repayment_types.items())),
        "duplicate_original_count": len(duplicate_originals),
        "duplicate_original_movement_ids": duplicate_originals,
        "unpaired_reversed_original_count": len(unpaired_reversed),
        "issue_count": len(issues),
        "affected_loan_count": len({int(issue["loan_id"]) for issue in issues}),
        "issues": issues,
        "pairs": pairs,
    }


def classify_source_exact_component_reallocations(
    rows: list[dict[str, Any]], pairing: dict[str, Any]
) -> dict[str, Any]:
    """Recognize a complete Arissto reversal/reapplication atom, never a lone note."""
    by_id = {_clean(row.get("ID_MOVIMIENTO_CARTERA")): row for row in rows}
    paired_signatures = {
        (int(pair["loan_id"]), _reversal_signature(by_id[pair["reversal_movement_id"]]))
        for pair in pairing["pairs"] if pair["kind"] == "repayment"
    }
    orphan_ids = {
        issue["reversal_movement_id"] for issue in pairing["issues"]
        if issue["code"] == "orphan_repayment_reversal"
    }
    groups: dict[tuple[Any, ...], list[dict[str, Any]]] = defaultdict(list)
    for movement_id in orphan_ids:
        row = by_id[movement_id]
        groups[(int(row["ID_CREDITO"]), _movement_order(row)[0], _clean(row.get("ID_CIERRE_DIARIO")),
                _clean(row.get("ID_USUARIO")), row.get("ID_TIPO_PAGO"))].append(row)

    classified: list[dict[str, Any]] = []
    for key, notes in groups.items():
        loan_id, operation_date, close_id, actor_id, payment_type_id = key
        if not close_id or not actor_id or payment_type_id is None:
            continue
        if any((loan_id, _reversal_signature(note)) not in paired_signatures for note in notes):
            continue
        last_note = max(notes, key=_movement_order)
        candidates = [row for row in rows if int(row["ID_CREDITO"]) == loan_id
                      and _movement_order(row)[0] == operation_date
                      and _clean(row.get("ID_CIERRE_DIARIO")) == close_id
                      and _clean(row.get("ID_USUARIO")) == actor_id
                      and row.get("ID_TIPO_PAGO") == payment_type_id
                      and _movement_order(row) > _movement_order(last_note)
                      and not _is_reversed_repayment(row)
                      and f"{row.get('CODIGO_SISTEMA')}:{_clean(row.get('ID_TRANSACCION'))}"
                      in {"4:00001", "4:00013", "14:00011"}]
        if len(candidates) != 1:
            continue
        repayment = candidates[0]
        if sum((_amount(note.get("MONTO")) for note in notes), Decimal("0")) != _amount(repayment.get("MONTO")):
            continue
        principal = _amount(repayment.get("MONTO_CAPITAL")) - sum(
            (_amount(note.get("MONTO_CAPITAL")) for note in notes), Decimal("0"))
        interest = (_amount(repayment.get("MONTO_INTERES")) + _amount(repayment.get("MONTO_INT_PENDIENTES"))) - sum(
            (_amount(note.get("MONTO_INTERES")) + _amount(note.get("MONTO_INT_PENDIENTES")) for note in notes), Decimal("0"))
        unsupported = sum((_amount(row.get(column)) for row in notes + [repayment]
                           for column in ("MONTO_MORA", "MONTO_OTROS", "MONTO_SEGURO", "MONTO_RECARGOS", "MONTO_CXC",
                                          "MONTO_AHORRO", "MONTO_APORTACION", "MONTO_IVA", "MONTO_IVA_INTERES",
                                          "MONTO_IVA_MORA", "MONTO_IVA_INTERES_PEND", "MONTO_IVA_OTROS")), Decimal("0"))
        if unsupported != 0 or principal <= 0 or interest >= 0 or principal + interest != 0:
            continue
        classified.append({
            "loan_id": loan_id,
            "source_reversal_movement_ids": sorted(_clean(note["ID_MOVIMIENTO_CARTERA"]) for note in notes),
            "source_repayment_movement_id": _clean(repayment["ID_MOVIMIENTO_CARTERA"]),
            "date": _iso_date(repayment.get("FECHA_OPERACION"), "FECHA_OPERACION"),
            "principal": format(principal, "f"), "interest": format(interest, "f"),
            "source_close_id": close_id, "source_actor_id": actor_id,
            "source_payment_type_id": str(payment_type_id),
        })
    movement_ids = {movement_id for item in classified
                    for movement_id in item["source_reversal_movement_ids"] + [item["source_repayment_movement_id"]]}
    return {"classifications": classified, "movement_ids": movement_ids}


def _classify_voided_refinance_attempts(
    loans: list[dict[str, Any]], lifecycles: dict[int, dict[str, Any]],
) -> list[dict[str, Any]]:
    """Remove only source-proven net-zero refinance attempts from the effective graph.

    Arissto retains the abandoned successor and both sides of the reversed
    accounting lifecycle.  Those rows are valuable provenance but must not
    make a later valid successor look ambiguous or be replayed into Fineract.
    A partial signature changes nothing, leaving the existing graph quarantine
    to fail closed.
    """
    loan_by_id = {int(row["ID_CREDITO"]): row for row in loans}
    classifications: list[dict[str, Any]] = []
    classified_keys: set[tuple[int, int, str, str]] = set()

    for predecessor_id, predecessor_lifecycle in lifecycles.items():
        predecessor_movements = list(predecessor_lifecycle.get("movements") or [])
        predecessor_pairing = pair_loan_reversals(predecessor_movements)
        predecessor_pairs = {
            (item["original_movement_id"], item["original_transaction"]): item
            for item in predecessor_pairing["pairs"]
        }
        for link in list(predecessor_lifecycle.get("refinance_outgoing") or []):
            if _clean(link.get("payoff_reversed")) != "1":
                continue
            successor_id = int(link["new_credit_id"])
            successor = loan_by_id.get(successor_id)
            successor_lifecycle = lifecycles.get(successor_id)
            if successor is None or successor_lifecycle is None:
                continue

            payoff_movement_id = _clean(link.get("payoff_movement_id"))
            disbursement_movement_id = _clean(link.get("disbursement_movement_id"))
            payoff_pair = predecessor_pairs.get((payoff_movement_id, "4:00019"))
            if payoff_pair is None:
                continue

            successor_movements = list(successor_lifecycle.get("movements") or [])
            successor_pairing = pair_loan_reversals(successor_movements)
            disbursement_pair = next((
                item for item in successor_pairing["pairs"]
                if item["kind"] == "disbursement"
                and item["original_movement_id"] == disbursement_movement_id
                and item["original_transaction"] == "4:00002"
            ), None)
            movement_types = {
                (str(row.get("CODIGO_SISTEMA")), _clean(row.get("ID_TRANSACCION")))
                for row in successor_movements
            }
            zero_balance_fields = (
                "MONTO_DESEMBOLSADO", "ULTIMO_SALDO", "SALDO_INTERES",
                "SALDO_INTERES_PENDIENTE", "SALDO_MORA", "SALDO_SEGURO",
                "SALDO_RECARGOS", "SALDO_CXC", "SALDO_TOTAL",
            )
            complete_signature = (
                disbursement_pair is not None
                and not predecessor_pairing["issues"]
                and not successor_pairing["issues"]
                and len(successor_movements) == 2
                and movement_types == {("4", "00002"), ("4", "00030")}
                and _clean(successor.get("source_state")) == "3"
                and all(_amount(successor.get(field)) == 0 for field in zero_balance_fields)
            )
            if not complete_signature:
                continue

            key = (
                int(predecessor_id), successor_id, payoff_movement_id,
                disbursement_movement_id,
            )
            if key in classified_keys:
                continue
            classified_keys.add(key)
            classification = {
                "classification": "reviewed-voided-refinance-attempt",
                "predecessor_source_key": str(predecessor_id),
                "abandoned_successor_source_key": str(successor_id),
                "payoff_movement_id": payoff_movement_id,
                "payoff_reversal_movement_id": payoff_pair["reversal_movement_id"],
                "disbursement_movement_id": disbursement_movement_id,
                "disbursement_reversal_movement_id": disbursement_pair["reversal_movement_id"],
                "financial_effect": "net-zero-omitted-from-target",
            }
            classifications.append(classification)
            predecessor_lifecycle.setdefault("voided_refinance_attempts", []).append(classification)
            predecessor_lifecycle.setdefault("discarded_voided_refinance_movement_ids", []).extend([
                payoff_movement_id, payoff_pair["reversal_movement_id"],
            ])
            successor_lifecycle.setdefault("voided_refinance_attempts", []).append(classification)
            successor_lifecycle.setdefault("discarded_voided_refinance_movement_ids", []).extend([
                disbursement_movement_id, disbursement_pair["reversal_movement_id"],
            ])
            successor_lifecycle["omit_financial_reconstruction"] = True

    if not classifications:
        return []

    for lifecycle in lifecycles.values():
        outgoing = list(lifecycle.get("refinance_outgoing") or [])
        incoming = list(lifecycle.get("refinance_incoming") or [])
        lifecycle["refinance_outgoing"] = [
            link for link in outgoing
            if (
                int(link["old_credit_id"]), int(link["new_credit_id"]),
                _clean(link.get("payoff_movement_id")),
                _clean(link.get("disbursement_movement_id")),
            ) not in classified_keys
        ]
        lifecycle["refinance_incoming"] = [
            link for link in incoming
            if (
                int(link["old_credit_id"]), int(link["new_credit_id"]),
                _clean(link.get("payoff_movement_id")),
                _clean(link.get("disbursement_movement_id")),
            ) not in classified_keys
        ]
        if lifecycle.get("discarded_voided_refinance_movement_ids"):
            lifecycle["discarded_voided_refinance_movement_ids"] = sorted(set(
                lifecycle["discarded_voided_refinance_movement_ids"]
            ))
    return classifications


def extract_loan_plan_rows(
    settings: Settings, contract: LoanContract, source_keys: list[str] | None = None,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    selected = [canonical_source_key(value) for value in dict.fromkeys(source_keys or [])]
    loan_table = contract.raw["source"]["loan_table"]
    product_table = contract.raw["source"]["product_table"]
    where = ""
    params: tuple[Any, ...] = ()
    if selected:
        where = " WHERE c.ID_CREDITO IN (" + ",".join("?" for _ in selected) + ")"
        params = tuple(selected)
    with source_connection(settings.source) as conn:
        # A Fineract top-up is one atomic loan-to-loan lifecycle. Expand an
        # explicit scope to the complete predecessor/successor chain so a
        # reviewed scoped plan can never migrate only half of a refinance.
        if selected:
            expanded = set(selected)
            while True:
                selected_placeholders = ",".join("?" for _ in expanded)
                links = select_rows(conn, f"""
                    SELECT DISTINCT old.ID_CREDITO AS old_credit_id,newc.ID_CREDITO AS new_credit_id
                    FROM [dbo].[{contract.raw['source']['movement_table']}] old
                    JOIN [dbo].[{contract.raw['source']['liquidation_detail_table']}] d
                      ON d.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO
                    JOIN [dbo].[{contract.raw['source']['liquidation_header_table']}] h
                      ON h.ID_LIQUIDACION=d.ID_LIQUIDACION
                     AND h.ID_EMPRESA=d.ID_EMPRESA AND h.ID_SUCURSAL=d.ID_SUCURSAL
                     AND h.ID_SOLICITUD_CREDITO=d.ID_SOLICITUD_CREDITO
                     AND h.ID_LINEA_CREDITO=d.ID_LINEA_CREDITO AND h.ID_SOCIO=d.ID_SOCIO
                     AND h.ID_PRESTAMO_NO=d.ID_PRESTAMO_NO
                    JOIN [dbo].[{loan_table}] newc
                      ON newc.ID_EMPRESA=h.ID_EMPRESA AND newc.ID_SUCURSAL=h.ID_SUCURSAL
                     AND newc.ID_SOLICITUD_CREDITO=h.ID_SOLICITUD_CREDITO
                     AND newc.ID_LINEA_CREDITO=h.ID_LINEA_CREDITO AND newc.ID_SOCIO=h.ID_SOCIO
                     AND newc.ID_PRESTAMO_NO=h.ID_PRESTAMO_NO
                    WHERE old.CODIGO_SISTEMA=4 AND RTRIM(old.ID_TRANSACCION)='00019'
                      AND (old.ID_CREDITO IN ({selected_placeholders})
                           OR newc.ID_CREDITO IN ({selected_placeholders}))
                """, tuple(expanded) + tuple(expanded))
                discovered = expanded | {
                    int(value) for row in links
                    for value in (row["old_credit_id"], row["new_credit_id"])
                }
                if discovered == expanded:
                    break
                expanded = discovered
            selected = sorted(expanded)
            where = " WHERE c.ID_CREDITO IN (" + ",".join("?" for _ in selected) + ")"
            params = tuple(selected)
        loans = select_rows(conn, f"""
            SELECT c.ID_CREDITO,RTRIM(c.ID_EMPRESA) AS company_id,
                   RTRIM(c.ID_LINEA_CREDITO) AS line_id,RTRIM(c.NO_PRESTAMO) AS account_number,
                   RTRIM(c.ID_SOCIO) AS client_source_key,RTRIM(c.ID_SUCURSAL) AS branch_id,
                   RTRIM(c.ID_ESTADO_CARTERA) AS source_state,RTRIM(c.ID_TIPO_CREDITO) AS loan_type,
                   c.ID_SLU AS slu_id,RTRIM(c.ID_SOLICITUD_CREDITO) AS application_id,
                   RTRIM(c.ID_PROMOTOR) AS promoter_id,RTRIM(c.ID_EJECUTIVO_CUENTA) AS account_executive_id,
                   RTRIM(c.ID_GESTOR_COBRO) AS collections_manager_id,
                   c.MONTO_APROBADO,c.MONTO_DESEMBOLSADO,
                   c.PORC_INTERES_APROBADO,c.INTERES_MONTO_APROBADO,
                   c.PLAZO_APROBADO,c.NO_CUOTAS_APROBADO,c.ID_FRECUENCIA,
                   c.FECHA_OTORGAMIENTO,c.FECHA_PRIMER_PAGO,c.FECHA_VENCIMIENTO,
                   c.SALDO_CAPITAL,c.ULTIMO_SALDO,c.SALDO_INTERES,c.SALDO_INTERES_PENDIENTE,c.SALDO_MORA,
                   c.INTERES_MORA_APROBADO,c.DIAS_GRACIA,c.FECHA_ULTIMO_PAGOMOR,
                   c.SALDO_SEGURO,c.SALDO_RECARGOS,c.SALDO_CXC,c.SALDO_TOTAL
            FROM [dbo].[{loan_table}] c{where}
            ORDER BY c.ID_CREDITO
        """, params)
        if selected:
            actual = {int(row["ID_CREDITO"]) for row in loans}
            missing = sorted(set(selected) - actual)
            if missing:
                raise ValueError(f"Selected Arissto loans do not exist: {missing}")
        required_lines = sorted({_clean(row["line_id"]) for row in loans})
        if not required_lines:
            products: list[dict[str, Any]] = []
        else:
            product_where = ",".join("?" for _ in required_lines)
            products = select_rows(conn, f"""
                SELECT RTRIM(l.ID_EMPRESA) AS company_id,RTRIM(l.ID_LINEA_CREDITO) AS line_id,
                       RTRIM(l.ID_TIPO_LINEA) AS line_type,RTRIM(l.CODIGO_LINEA_CREDITO) AS line_code,
                       RTRIM(l.NOMBRE_LINEA) AS line_name,RTRIM(l.ESTADO_LINEA) AS line_state,
                       l.MONTO_INI AS minimum_principal,l.MONTO_FIN AS maximum_principal,
                       l.TASA_INTERES AS default_interest_rate,l.TASA_INTERES_INI AS minimum_interest_rate,
                       l.TASA_INTERES_FIN AS maximum_interest_rate,l.PLAZO_INI AS minimum_term,
                       l.PLAZO_FIN AS maximum_term,l.ID_TIPO_PLAN_PAGO AS schedule_type,
                       l.PRIORIDAD_MORA AS penalty_priority,l.PRIORIDAD_INTERES AS interest_priority,
                       l.PRIORIDAD_CAPITAL AS principal_priority,l.COBRO_MOVIL AS mobile_collection_enabled,
                       l.PROVI_INT_NORMAL AS provision_interest,
                       RTRIM(l.ID_CUENTA_CARGO_PROVI) AS interest_receivable_source_account
                FROM [dbo].[{product_table}] l
                WHERE RTRIM(l.ID_LINEA_CREDITO) IN ({product_where})
                ORDER BY l.ID_LINEA_CREDITO
            """, tuple(required_lines))
    by_line = Counter(_clean(row["line_id"]) for row in products)
    invalid = [line for line in required_lines if by_line[line] != 1]
    if invalid:
        raise RuntimeError(f"Required credit lines are missing or duplicated: {invalid}")
    return loans, products


def extract_loan_lifecycle_rows(
    settings: Settings, contract: LoanContract, loans: list[dict[str, Any]],
) -> dict[int, dict[str, Any]]:
    """Extract every source fact that a loan plan must freeze before apply."""
    loan_ids = sorted(int(row["ID_CREDITO"]) for row in loans)
    if not loan_ids:
        return {}
    source = contract.raw["source"]
    # SQL Server accepts at most 2,100 parameters per statement. A complete
    # migration currently contains more loans than that, while scoped canaries
    # do not, so freeze the lifecycle in deterministic batches. Keep the batch
    # below half the limit because the refinance query binds the same IDs twice.
    loan_id_batches = [loan_ids[offset:offset + 900] for offset in range(0, len(loan_ids), 900)]
    applications: list[dict[str, Any]] = []
    guarantors: list[dict[str, Any]] = []
    collaterals: list[dict[str, Any]] = []
    collateral_valuations: list[dict[str, Any]] = []
    collateral_registrations: list[dict[str, Any]] = []
    schedules: list[dict[str, Any]] = []
    schedule_adjustments: list[dict[str, Any]] = []
    archived_adjustment_schedules: list[dict[str, Any]] = []
    movements: list[dict[str, Any]] = []
    charge_details: list[dict[str, Any]] = []
    refinance_links: list[dict[str, Any]] = []
    with source_connection(settings.source) as conn:
        for batch in loan_id_batches:
            placeholders = ",".join("?" for _ in batch)
            applications.extend(select_rows(conn, f"""
            SELECT c.ID_CREDITO,s.FECHA_SOLICITUD,s.FECHA_APROBADO,s.FECHA_RESOLUCION,
                   s.FECHA_DESEMBOLSO,s.FECHA_PACTADA,s.FECHA_FIRMA,
                   s.MONTO_APROBADO,s.MONTO_SOLICITADO,s.CANTIDAD_SOLICITADA,
                   s.NO_CUOTAS_APROBADO,s.PLAZO_APROBADO,s.INTERES_MONTO_APROBADO
            FROM [dbo].[{source['loan_table']}] c
            LEFT JOIN [dbo].[{source['application_table']}] s
              ON s.ID_EMPRESA=c.ID_EMPRESA AND s.ID_SUCURSAL=c.ID_SUCURSAL
             AND s.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND s.ID_SOCIO=c.ID_SOCIO
             AND s.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            WHERE c.ID_CREDITO IN ({placeholders})
        """, tuple(batch)))
            guarantors.extend(select_rows(conn, f"""
            SELECT c.ID_CREDITO,
                   RTRIM(f.ID_SOCIO_FIADOR) AS source_guarantor_id,
                   RTRIM(gs.NUMERO_AFILIACION) AS client_external_id
            FROM [dbo].[{source['loan_table']}] c
            JOIN [dbo].[{source['guarantor_table']}] f
              ON f.ID_EMPRESA=c.ID_EMPRESA AND f.ID_SUCURSAL=c.ID_SUCURSAL
             AND f.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND f.ID_SOCIO=c.ID_SOCIO
             AND f.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            JOIN [dbo].[{source['guarantor_party_table']}] gs
              ON gs.ID_EMPRESA=f.ID_EMPRESA_FIADOR
             AND gs.ID_SUCURSAL=f.ID_SUCURSAL_FIADOR
             AND gs.ID_SOCIO=f.ID_SOCIO_FIADOR
            WHERE c.ID_CREDITO IN ({placeholders})
            ORDER BY c.ID_CREDITO,f.ID_SOCIO_FIADOR,f.ID_EMPRESA_FIADOR,f.ID_SUCURSAL_FIADOR
        """, tuple(batch)))
            collaterals.extend(select_rows(conn, f"""
            SELECT c.ID_CREDITO,g.ID_SOLICITUD_GARANTIA,
                   RTRIM(g.ID_TIPO_GARANTIA) AS type_id,RTRIM(g.ID_SUB_GARANTIA) AS subtype_id,
                   g.VALOR_ESTIMADO,g.DESCRIPCION,g.PROPIEDAD_SOLICITANTE,g.RELACION_PROPIETARIO,g.DIRECCION,
                   g.ANIO_VEHICULO,g.MARCA_VEHICULO,g.MODELO_VEHICULO,g.PLACA,g.COLOR,
                   g.NUMERO_MOTOR,g.NUMERO_CHASIS,g.NUMERO_VIN,g.CLASE_VEHICULO,g.CAPACIDAD_VEHICULO,
                   g.FECHA_VENCIMIENTO_TARJETA,g.DESCRIPCION_INMUEBLE,g.NUMERO_MATRICULA,g.MATRICULA_INMUEBLE,
                   g.NATURALEZA,g.AREA,g.DERECHO_PROPIEDAD,g.GRAVAMENES,g.EMBARGO_JUDICIAL,g.SOLVENCIA_MUNICIPAL,
                   g.FECHA_VALUO,g.VALUO_TOTAL,g.VALUO_TERRENO,g.VALUO_CONSTRUCCION,g.VALUO_MERCADO,g.PRECIO_VENTA,
                   g.PERITO_VALUADOR,g.EMPRESA_VALUADORA,g.OPINION_PERITO,g.COSTO_VALUO
            FROM [dbo].[{source['loan_table']}] c
            JOIN [dbo].[{source['collateral_table']}] g
              ON g.ID_EMPRESA=c.ID_EMPRESA AND g.ID_SUCURSAL=c.ID_SUCURSAL
             AND g.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND g.ID_SOCIO=c.ID_SOCIO
             AND g.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            WHERE c.ID_CREDITO IN ({placeholders})
            ORDER BY c.ID_CREDITO,g.ID_SOLICITUD_GARANTIA
        """, tuple(batch)))
            collateral_valuations.extend(select_rows(conn, f"""
            SELECT c.ID_CREDITO,v.ID_GARANTIA_VALUO,v.ID_SOLICITUD_GARANTIA
            FROM [dbo].[{source['loan_table']}] c
            JOIN [dbo].[{source['collateral_table']}] g
              ON g.ID_EMPRESA=c.ID_EMPRESA AND g.ID_SUCURSAL=c.ID_SUCURSAL
             AND g.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND g.ID_SOCIO=c.ID_SOCIO
             AND g.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            JOIN [dbo].[{source['collateral_valuation_table']}] v
              ON v.ID_SOLICITUD_GARANTIA=g.ID_SOLICITUD_GARANTIA
            WHERE c.ID_CREDITO IN ({placeholders})
            ORDER BY c.ID_CREDITO,v.ID_GARANTIA_VALUO
        """, tuple(batch)))
            collateral_registrations.extend(select_rows(conn, f"""
            SELECT c.ID_CREDITO,r.ID_GARANTIA_INSCRIPCION,r.ID_SOLICITUD_GARANTIA
            FROM [dbo].[{source['loan_table']}] c
            JOIN [dbo].[{source['collateral_table']}] g
              ON g.ID_EMPRESA=c.ID_EMPRESA AND g.ID_SUCURSAL=c.ID_SUCURSAL
             AND g.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND g.ID_SOCIO=c.ID_SOCIO
             AND g.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            JOIN [dbo].[{source['collateral_registration_table']}] r
              ON r.ID_SOLICITUD_GARANTIA=g.ID_SOLICITUD_GARANTIA
            WHERE c.ID_CREDITO IN ({placeholders})
            ORDER BY c.ID_CREDITO,r.ID_GARANTIA_INSCRIPCION
        """, tuple(batch)))
            schedules.extend(select_rows(conn, f"""
            SELECT p.ID_CREDITO,p.NO_CUOTA,p.FECHA_PAGO,p.MONTO_CAPITAL,p.MONTO_INTERES,
                   p.SALDO_ANTERIOR,p.SALDO_ACTUAL,
                   p.MONTO_OTROS,p.MONTO_APORTACION,p.ID_REESTRUCTURACION,p.CUOTA_DIFERIDA
            FROM [dbo].[{source['schedule_table']}] p
            WHERE p.ID_CREDITO IN ({placeholders})
            ORDER BY p.ID_CREDITO,p.NO_CUOTA,p.FECHA_PAGO,p.ID_PLAN_PAGO
        """, tuple(batch)))
            schedule_adjustments.extend(select_rows(conn, f"""
            SELECT r.ID_CREDITO,r.ID_REESTRUCTURACION,r.DT_CREO,r.MONTO_REESTRUCTURADO,
                   r.PLAZO_APROBADO,r.INTERES_MONTO_APROBADO,r.INTERES_MORA_APROBADO,
                   r.DIA_PAGO,r.FLAT,r.ID_TIPO_PLAN_PAGO,r.MONTO_CUOTA_APROBADO,
                   r.MONTO_CUOTA_NORMAL_APROBADO,r.FECHA_OTORGAMIENTO,
                   r.FECHA_VENCIMIENTO,r.FECHA_REESTRUCTURACION,r.TIPO_REESTRUCTURACION
            FROM [dbo].[{source['schedule_adjustment_table']}] r
            WHERE r.ID_CREDITO IN ({placeholders})
            ORDER BY r.ID_CREDITO,r.DT_CREO,r.ID_REESTRUCTURACION
        """, tuple(batch)))
            archived_adjustment_schedules.extend(select_rows(conn, f"""
            SELECT r.ID_CREDITO,p.ID_REESTRUCTURACION,p.NO_CUOTA,p.FECHA_PAGO,
                   p.MONTO_CAPITAL,p.MONTO_INTERES,p.MONTO_OTROS,p.MONTO_APORTACION,
                   p.CUOTA_DIFERIDA
            FROM [dbo].[{source['schedule_table']}] p
            JOIN [dbo].[{source['schedule_adjustment_table']}] r
              ON r.ID_REESTRUCTURACION=p.ID_REESTRUCTURACION
            WHERE r.ID_CREDITO IN ({placeholders}) AND p.ID_CREDITO IS NULL
            ORDER BY r.ID_CREDITO,p.ID_REESTRUCTURACION,p.NO_CUOTA,p.FECHA_PAGO
        """, tuple(batch)))
            movements.extend(select_rows(conn, f"""
            SELECT m.ID_CREDITO,m.ID_MOVIMIENTO_CARTERA,m.ID_CRD_MOVIMIENTO,
                   m.CODIGO_SISTEMA,m.ID_TRANSACCION,m.REVERSION,
                   m.FECHA_OPERACION,m.FECHA_VALOR,m.FECHA_PAGO,m.DT_MOVIMIENTO,m.DT_CREO,
                   m.ID_CIERRE_DIARIO,m.ID_USUARIO,m.ID_USR_CREO,m.ID_CAJA,m.ID_PARTIDA,m.ID_TIPO_PAGO,
                   m.MONTO,m.MONTO_PAGADO,m.REINTEGRO_MONTO,
                   m.MONTO_CAPITAL,m.MONTO_INTERES,m.MONTO_INT_PENDIENTES,m.MONTO_MORA,
                   m.MONTO_OTROS,m.MONTO_SEGURO,m.MONTO_RECARGOS,m.MONTO_CXC,m.MONTO_AHORRO,
                   m.MONTO_APORTACION,m.MONTO_IVA,m.MONTO_IVA_INTERES,m.MONTO_IVA_MORA,
                   m.MONTO_IVA_INTERES_PEND,m.MONTO_IVA_OTROS,
                   (SELECT TOP (1) p.SALDO_OTROS FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=m.ID_CRD_MOVIMIENTO AND p.PRE_POS='1')
                       AS LEGACY_OTHER_PRE_BALANCE,
                   (SELECT TOP (1) p.SALDO_OTROS FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=m.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS LEGACY_OTHER_POST_BALANCE,
                   (SELECT TOP (1) p.SALDO_PAGADO_OTROS FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=m.ID_CRD_MOVIMIENTO AND p.PRE_POS='1')
                       AS LEGACY_OTHER_PRE_PAID,
                   (SELECT TOP (1) p.SALDO_PAGADO_OTROS FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=m.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS LEGACY_OTHER_POST_PAID,
                   (SELECT COUNT(*)
                    FROM dbo.CRD_MOV_CARTERA_CONTABLE x
                    JOIN dbo.CNT_CATALOGO_CUENTAS a
                      ON a.ID_EMPRESA=x.ID_EMPRESA AND a.ID_CUENTA=x.ID_CUENTA
                    WHERE x.ID_MOVIMIENTO_CARTERA=m.ID_MOVIMIENTO_CARTERA
                      AND COALESCE(x.CARGO,0)=0 AND COALESCE(x.ABONO,0)=COALESCE(m.MONTO_OTROS,0)
                      AND RTRIM(a.NOMBRE_CUENTA) IN ('SEGURO DE DEUDA','INTERESES Y OTROS POR COBRAR'))
                       AS LEGACY_OTHER_INSURANCE_LEDGER_COUNT
            FROM [dbo].[{source['movement_table']}] m
            WHERE m.ID_CREDITO IN ({placeholders})
            ORDER BY m.ID_CREDITO,m.FECHA_OPERACION,m.ID_MOVIMIENTO_CARTERA
        """, tuple(batch)))
            charge_details.extend(select_rows(conn, f"""
            SELECT m.ID_CREDITO,d.ID_MOVIMIENTO_CARTERA,d.ID_RECARGO_CARTERA,
                   d.ID_PAGOS,d.MONTO_COBRADO,c.NOMBRE_CARGO,c.ID_TIPO_CARGO
            FROM [dbo].[{source['charge_detail_table']}] d
            JOIN [dbo].[{source['movement_table']}] m
              ON m.ID_MOVIMIENTO_CARTERA=d.ID_MOVIMIENTO_CARTERA
            JOIN [dbo].[{source['charge_table']}] c
              ON c.ID_RECARGO_CARTERA=d.ID_RECARGO_CARTERA
            WHERE m.ID_CREDITO IN ({placeholders})
              AND RTRIM(c.NOMBRE_CARGO)='SEGURO DE DEUDA'
            ORDER BY m.ID_CREDITO,d.ID_MOVIMIENTO_CARTERA,d.ID_RECARGO_CARTERA,d.ID_PAGOS
        """, tuple(batch)))
            refinance_links.extend(select_rows(conn, f"""
            SELECT old.ID_CREDITO AS old_credit_id,
                   old.ID_MOVIMIENTO_CARTERA AS payoff_movement_id,
                   old.FECHA_OPERACION AS payoff_date,old.MONTO AS payoff_amount,
                   old.MONTO_CAPITAL AS payoff_principal,
                   old.MONTO_INTERES + old.MONTO_INT_PENDIENTES AS payoff_interest,
                   old.MONTO_SEGURO AS payoff_fee,
                   old.MONTO_MORA + old.MONTO_RECARGOS AS payoff_penalty,
                   old.REVERSION AS payoff_reversed,
                   h.ID_LIQUIDACION AS liquidation_id,
                   RTRIM(h.ID_USUARIO) AS liquidation_operator_id,
                   newc.ID_CREDITO AS new_credit_id,
                   CASE WHEN oldc.ID_SOCIO=newc.ID_SOCIO THEN 1 ELSE 0 END AS same_owner,
                   oldc.ID_ESTADO_CARTERA AS predecessor_current_state,
                   oldc.SALDO_TOTAL AS predecessor_current_balance,
                   (SELECT TOP (1) p.ID_ESTADO_CARTERA FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS predecessor_post_payoff_state,
                   (SELECT COUNT(*) FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS predecessor_post_payoff_snapshot_count,
                   (SELECT TOP (1) p.ID_CRD_MOVIMIENTO_PRE_POS FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS predecessor_post_payoff_snapshot_id,
                   (SELECT TOP (1) p.SALDO_PAGADO_CAPITAL FROM dbo.CRD_MOVIMIENTO_PRE_POS p
                    WHERE p.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO AND p.PRE_POS='2')
                       AS predecessor_post_payoff_paid_principal,
                   (SELECT COUNT(*) FROM [dbo].[{source['movement_table']}] later
                    WHERE later.ID_CREDITO=old.ID_CREDITO
                      AND later.FECHA_OPERACION>old.FECHA_OPERACION
                      AND COALESCE(RTRIM(later.REVERSION),'')<>'1'
                      AND NOT (later.MONTO_PAGADO=0 AND later.REINTEGRO_MONTO=later.MONTO
                               AND later.MONTO>0)
                      AND ((later.CODIGO_SISTEMA=4 AND RTRIM(later.ID_TRANSACCION) IN ('00001','00013'))
                        OR (later.CODIGO_SISTEMA=14 AND RTRIM(later.ID_TRANSACCION)='00011')))
                       AS later_posted_payment_count,
                   newdis.ID_MOVIMIENTO_CARTERA AS disbursement_movement_id
            FROM [dbo].[{source['movement_table']}] old
            JOIN [dbo].[{source['loan_table']}] oldc ON oldc.ID_CREDITO=old.ID_CREDITO
            JOIN [dbo].[{source['liquidation_detail_table']}] d
              ON d.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO
            JOIN [dbo].[{source['liquidation_header_table']}] h
              ON h.ID_LIQUIDACION=d.ID_LIQUIDACION
             AND h.ID_EMPRESA=d.ID_EMPRESA AND h.ID_SUCURSAL=d.ID_SUCURSAL
             AND h.ID_SOLICITUD_CREDITO=d.ID_SOLICITUD_CREDITO
             AND h.ID_LINEA_CREDITO=d.ID_LINEA_CREDITO AND h.ID_SOCIO=d.ID_SOCIO
             AND h.ID_PRESTAMO_NO=d.ID_PRESTAMO_NO
            JOIN [dbo].[{source['loan_table']}] newc
              ON newc.ID_EMPRESA=h.ID_EMPRESA AND newc.ID_SUCURSAL=h.ID_SUCURSAL
             AND newc.ID_SOLICITUD_CREDITO=h.ID_SOLICITUD_CREDITO
             AND newc.ID_LINEA_CREDITO=h.ID_LINEA_CREDITO AND newc.ID_SOCIO=h.ID_SOCIO
             AND newc.ID_PRESTAMO_NO=h.ID_PRESTAMO_NO
            LEFT JOIN [dbo].[{source['movement_table']}] newdis
              ON newdis.ID_CREDITO=newc.ID_CREDITO
             AND newdis.CODIGO_SISTEMA=4 AND RTRIM(newdis.ID_TRANSACCION)='00002'
            WHERE old.CODIGO_SISTEMA=4 AND RTRIM(old.ID_TRANSACCION)='00019'
              AND h.CLASE_LIQ=2
              AND (old.ID_CREDITO IN ({placeholders}) OR newc.ID_CREDITO IN ({placeholders}))
            ORDER BY old.ID_CREDITO,newc.ID_CREDITO
        """, tuple(batch) + tuple(batch)))

    # A refinance whose predecessor and successor fall into different batches
    # is selected once by each batch. Collapse it before attaching the link to
    # either lifecycle so the frozen plan stays stable across batch boundaries.
    unique_refinance_links: dict[tuple[Any, ...], dict[str, Any]] = {}
    for row in refinance_links:
        key = (
            row["old_credit_id"], row["new_credit_id"], row["payoff_movement_id"],
            row.get("disbursement_movement_id"),
        )
        unique_refinance_links[key] = row
    refinance_links = list(unique_refinance_links.values())
    insurance_details_by_movement: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for detail in charge_details:
        insurance_details_by_movement[_clean(detail.get("ID_MOVIMIENTO_CARTERA"))].append(detail)
    for link in refinance_links:
        link["payoff_insurance_details"] = insurance_details_by_movement.get(
            _clean(link.get("payoff_movement_id")), []
        )

    result = {loan_id: {
        "application": None, "guarantors": [], "collaterals": [], "collateral_valuations": [],
        "collateral_registrations": [], "schedule": [], "movements": [], "charge_details": [],
        "schedule_adjustment_summary": {"adjustment_count": 0, "adjustments": [],
                                        "archived_schedules": {}},
        "refinance_incoming": [], "refinance_outgoing": [],
    } for loan_id in loan_ids}
    for row in applications:
        result[int(row["ID_CREDITO"])]["application"] = row
    for row in guarantors:
        result[int(row["ID_CREDITO"])]["guarantors"].append(row)
    for row in collaterals:
        result[int(row["ID_CREDITO"])]["collaterals"].append(row)
    for row in collateral_valuations:
        result[int(row["ID_CREDITO"])]["collateral_valuations"].append(row)
    for row in collateral_registrations:
        result[int(row["ID_CREDITO"])]["collateral_registrations"].append(row)
    for row in schedules:
        result[int(row["ID_CREDITO"])]["schedule"].append(row)
    for row in schedule_adjustments:
        summary = result[int(row["ID_CREDITO"])]["schedule_adjustment_summary"]
        summary["adjustments"].append(row)
        summary["adjustment_count"] += 1
        summary["last_adjustment_created_at"] = row.get("DT_CREO")
    for row in archived_adjustment_schedules:
        summary = result[int(row["ID_CREDITO"])]["schedule_adjustment_summary"]
        summary["archived_schedules"].setdefault(str(row["ID_REESTRUCTURACION"]), []).append(row)
    for row in movements:
        result[int(row["ID_CREDITO"])]["movements"].append(row)
    for row in charge_details:
        result[int(row["ID_CREDITO"])]["charge_details"].append(row)
    for row in refinance_links:
        old_id, new_id = int(row["old_credit_id"]), int(row["new_credit_id"])
        if old_id in result:
            result[old_id]["refinance_outgoing"].append(row)
        if new_id in result:
            result[new_id]["refinance_incoming"].append(row)
    _classify_voided_refinance_attempts(loans, result)
    return result


def extract_loan_mora_cutover_snapshots(
    settings: Settings, loans: list[dict[str, Any]], migration_cutover_date: str,
) -> dict[int, dict[str, Any]]:
    """Freeze the latest committed Arissto snapshot on S = first Fineract day minus one.

    Current CRD_CARTERA balances cannot stand in for an earlier source day.
    """
    source_day = date.fromisoformat(migration_cutover_date) - timedelta(days=1)
    loan_ids = sorted(int(row["ID_CREDITO"]) for row in loans)
    snapshots: dict[int, dict[str, Any]] = {}
    with source_connection(settings.source) as conn:
        for offset in range(0, len(loan_ids), 900):
            batch = loan_ids[offset:offset + 900]
            if not batch:
                continue
            placeholders = ",".join("?" for _ in batch)
            rows = select_rows(conn, f"""
                WITH ranked AS (SELECT h.ID_CREDITO,h.SALDO_MORA,h.FECHA_ULTIMO_PAGOMOR,
                       h.INTERES_MORA_APROBADO,h.DIAS_MORA,h.SALDO_VENCIDO_CAPITAL,
                       h.CRD_CONGELADO,h.FECHA_CONGELAMIENTO,
                       h.SALDO_INTERES,h.SALDO_PAGADO_CAPITAL,h.SALDO_PAGADO_INTERES,h.SALDO_PAGADO_SEGURO,h.SALDO_PAGADO_OTROS,h.MONTO_DESEMBOLSADO,h.SALDO_RECARGOS,
                       h.SALDO_SEGURO,h.SALDO_TOTAL,h.ID_ESTADO_CARTERA,
                       h.PLAZO_APROBADO,h.INTERES_MONTO_APROBADO,h.DIA_PAGO,h.FLAT,h.ID_TIPO_PLAN_PAGO,
                       h.MONTO_CUOTA_APROBADO,h.MONTO_CUOTA_NORMAL_APROBADO,h.FECHA_OTORGAMIENTO,
                       h.FECHA_VENCIMIENTO,h.FECHA_REESTRUCTURACION,h.FECHA_PRIMER_PAGO,h.ID_FRECUENCIA,
                       h.MONTO_APROBADO,
                       h.ID_CRD_HISTORICO_DIARIO,CAST(c.FECHA_OPERACION AS date) AS source_day,
                       ROW_NUMBER() OVER (PARTITION BY h.ID_CREDITO ORDER BY c.FECHA_OPERACION DESC,h.ID_CRD_HISTORICO_DIARIO DESC) AS source_rank
                FROM dbo.CRD_HISTORICO_DIARIO h
                JOIN dbo.CIERRE_DIARIO c ON c.ID_CIERRE_DIARIO=h.ID_CIERRE_DIARIO
                WHERE CAST(c.FECHA_OPERACION AS date)<=?
                  AND h.ID_CREDITO IN ({placeholders})
                 ) SELECT * FROM ranked WHERE source_rank=1
            """, (source_day, *batch))
            for row in rows:
                snapshots.setdefault(int(row["ID_CREDITO"]), row)
    return snapshots


def extract_loan_freeze_events(
    settings: Settings, loans: list[dict[str, Any]], migration_cutover_date: str,
) -> dict[int, list[dict[str, Any]]]:
    """Find source freeze history that the loan writer cannot yet reproduce.

    This is a plan guard, not a pause classifier. Restriction type 4 may affect
    more than one component, so no native pause command is inferred here.
    """
    source_day = date.fromisoformat(migration_cutover_date) - timedelta(days=1)
    loan_ids = sorted(int(row["ID_CREDITO"]) for row in loans)
    events: dict[int, list[dict[str, Any]]] = {}
    with source_connection(settings.source) as conn:
        for offset in range(0, len(loan_ids), 900):
            batch = loan_ids[offset:offset + 900]
            if not batch:
                continue
            placeholders = ",".join("?" for _ in batch)
            rows = select_rows(conn, f"""
                SELECT c.ID_CREDITO,b.ID_BLOQUEO_CUENTA,b.BLOQUEO,b.FECHA,b.DT_CREO
                FROM dbo.AFI_BLOQUEO_CUENTA b
                JOIN dbo.CRD_CARTERA c
                  ON LTRIM(RTRIM(b.NO_CUENTA))=LTRIM(RTRIM(c.NO_PRESTAMO))
                WHERE b.TIPO_PRODUCTO='3' AND b.TIPO_RESTRICCION='4'
                  AND CAST(b.FECHA AS date)<=?
                  AND c.ID_CREDITO IN ({placeholders})
                ORDER BY c.ID_CREDITO,b.FECHA,b.DT_CREO,b.ID_BLOQUEO_CUENTA
            """, (source_day, *batch))
            for row in rows:
                loan_id = int(row["ID_CREDITO"])
                events.setdefault(loan_id, []).append({
                    "source_event_id": int(row["ID_BLOQUEO_CUENTA"]),
                    "blocked": _clean(row["BLOQUEO"]) == "1",
                    "effective_date": row["FECHA"].date().isoformat(),
                    "recorded_at": row["DT_CREO"].isoformat(),
                })
    return events


def extract_loan_post_cutover_events(
    settings: Settings, loans: list[dict[str, Any]], migration_cutover_date: str,
) -> dict[int, dict[str, int]]:
    """Count source events that cannot be replayed across Fineract's boundary."""
    source_day = date.fromisoformat(migration_cutover_date) - timedelta(days=1)
    loan_ids = sorted(int(row["ID_CREDITO"]) for row in loans)
    result: dict[int, dict[str, int]] = {}
    with source_connection(settings.source) as conn:
        for offset in range(0, len(loan_ids), 900):
            batch = loan_ids[offset:offset + 900]
            if not batch:
                continue
            placeholders = ",".join("?" for _ in batch)
            for label, sql in (
                ("movements", f"""
                    SELECT ID_CREDITO,COUNT(*) AS event_count
                    FROM dbo.CRD_MOVIMIENTOS_CARTERA
                    WHERE ID_CREDITO IN ({placeholders}) AND CAST(FECHA_OPERACION AS date)>?
                    GROUP BY ID_CREDITO
                """),
                ("revisions", f"""
                    SELECT ID_CREDITO,COUNT(*) AS event_count
                    FROM dbo.CRD_REESTRUCTURACION
                    WHERE ID_CREDITO IN ({placeholders}) AND CAST(DT_CREO AS date)>?
                    GROUP BY ID_CREDITO
                """),
            ):
                for row in select_rows(conn, sql, (*batch, source_day)):
                    result.setdefault(int(row["ID_CREDITO"]), {})[label] = int(row["event_count"])
    return result


def attach_loan_cutover_source_evidence(
    settings: Settings, loans: list[dict[str, Any]], migration_cutover_date: str,
) -> None:
    snapshots = extract_loan_mora_cutover_snapshots(settings, loans, migration_cutover_date)
    freeze_events = extract_loan_freeze_events(settings, loans, migration_cutover_date)
    post_cutover_events = extract_loan_post_cutover_events(settings, loans, migration_cutover_date)
    for loan in loans:
        source_key = int(loan["ID_CREDITO"])
        if source_key in freeze_events:
            loan["_source_freeze_events"] = freeze_events[source_key]
        if source_key in post_cutover_events:
            loan["_post_cutover_source_events"] = post_cutover_events[source_key]
        snapshot = snapshots.get(source_key)
        if snapshot is not None:
            loan["_mora_cutover_snapshot"] = snapshot
            if (_clean(loan.get("source_state")) == "1" and _iso_date(snapshot.get("source_day"), "source close")
                    != (date.fromisoformat(migration_cutover_date) - timedelta(days=1)).isoformat()):
                loan["_mora_cutover_snapshot_missing"] = True
        elif _clean(loan.get("source_state")) == "1":
            loan["_mora_cutover_snapshot_missing"] = True


def _api_list(value: Any) -> list[dict[str, Any]]:
    if isinstance(value, list):
        return value
    if isinstance(value, dict):
        return value.get("pageItems") or value.get("content") or []
    return []


def _find_loan_product(api: FineractApi, external_id: str) -> dict[str, Any] | None:
    try:
        return api.request("GET", f"loanproducts/external-id/{external_id}")
    except FineractError as exc:
        if "(404)" in str(exc):
            return None
        raise


def _collateral_product_payload(contract: LoanContract) -> dict[str, Any]:
    configured = contract.raw["collateral_contract"]["collateral_product"]
    return {
        **configured,
        "currency": contract.raw["collateral_contract"]["target_currency"],
        "locale": "en",
    }


def _collateral_product_view(value: dict[str, Any]) -> dict[str, Any]:
    return {
        "name": value.get("name"),
        "quality": value.get("quality"),
        "basePrice": _decimal_text(value.get("basePrice")),
        "pctToBase": _decimal_text(value.get("pctToBase")),
        "unitType": value.get("unitType"),
        "currency": value.get("currency") if isinstance(value.get("currency"), str)
        else (value.get("currency") or {}).get("code"),
    }


def _find_collateral_product(api: FineractApi, contract: LoanContract) -> dict[str, Any] | None:
    expected_name = contract.raw["collateral_contract"]["collateral_product"]["name"]
    products = _api_list(api.request("GET", "collateral-management"))
    matches = [row for row in products if row.get("name") == expected_name]
    legacy = [row for row in products if row.get("name") == "ARISSTO-COLLATERAL"]
    if len(matches) > 1 or len(legacy) > 1:
        raise RuntimeError("collateral_product_name_is_not_unique")
    # Treat an existing old-name product as a contract conflict. This prevents
    # the new name from silently creating a second collateral product.
    return matches[0] if matches else (legacy[0] if legacy else None)


def _resource_id(result: dict[str, Any]) -> int:
    for field in ("resourceId", "entityId", "loanProductId"):
        if result.get(field) is not None:
            return int(result[field])
    raise RuntimeError("Fineract loan-product response has no resource identifier")


@contextmanager
def _postgres_write_connection(url: str):
    try:
        import psycopg
    except ImportError as exc:  # pragma: no cover - runtime dependency
        raise RuntimeError("psycopg is required for loan-product provenance writes") from exc
    with psycopg.connect(url, autocommit=False) as conn:
        yield conn


def _upsert_loan_product_crosswalk(
    settings: Settings, contract: LoanContract, action: dict[str, Any], product_id: int,
) -> None:
    if not settings.target.pg_url:
        raise RuntimeError("Target PostgreSQL URL is required for loan-product crosswalk writes")
    line_id = str(action["entity_source_key"])
    company_id = str(action["source_company_id"])
    with _postgres_write_connection(settings.target.pg_url) as conn:
        writer = ControlledSqlWriter(conn, BLOCK)
        with writer.entity_transaction("upsert_loan_product_crosswalk"):
            existing = conn.execute(
                "SELECT loan_product_id,arissto_company_id,arissto_line_id "
                "FROM credesal_loan_product_map WHERE source_system=%s AND source_key=%s FOR UPDATE",
                (SOURCE_SYSTEM, line_id),
            ).fetchone()
            if existing and (
                int(existing[0]) != int(product_id)
                or str(existing[1]) != company_id
                or str(existing[2]) != line_id
            ):
                raise RuntimeError("loan_product_crosswalk_identity_changed_after_plan")
            if existing:
                conn.execute(
                    "UPDATE credesal_loan_product_map SET source_hash=%s,contract_hash=%s,"
                    "mapping_status='ACTIVE',updated_at=CURRENT_TIMESTAMP "
                    "WHERE source_system=%s AND source_key=%s",
                    (action["source_hash"], contract.digest, SOURCE_SYSTEM, line_id),
                )
            else:
                conn.execute(
                    "INSERT INTO credesal_loan_product_map "
                    "(source_system,source_key,source_hash,contract_hash,loan_product_id,"
                    "arissto_company_id,arissto_line_id,mapping_status,updated_at) "
                    "VALUES (%s,%s,%s,%s,%s,%s,%s,'ACTIVE',CURRENT_TIMESTAMP)",
                    (
                        SOURCE_SYSTEM, line_id, action["source_hash"], contract.digest,
                        int(product_id), company_id, line_id,
                    ),
                )


def _plan_scope_inspections(
    settings: Settings, contract: LoanContract, source_keys: list[str] | None,
) -> list[dict[str, Any]]:
    selected = [canonical_source_key(value) for value in dict.fromkeys(source_keys or [])]
    if selected:
        return [
            inspect_loans(settings.source, contract, source_key=source_key, target_pg_url=settings.target.pg_url)
            for source_key in selected
        ]
    return [inspect_loans(settings.source, contract, target_pg_url=settings.target.pg_url)]


def resolve_loan_product_target(
    settings: Settings, contract: LoanContract, source_products: list[dict[str, Any]],
    loans: list[dict[str, Any]] | None = None,
    source_lifecycles: dict[int, dict[str, Any]] | None = None,
) -> dict[str, Any]:
    if not settings.target.pg_url:
        raise RuntimeError("Target PostgreSQL URL is required for loans planning")
    lines = sorted(_clean(row["line_id"]) for row in source_products)
    product_external_ids = [
        contract.raw["identity"]["product_external_id"].format(ID_LINEA_CREDITO=line_id)
        for line_id in lines
    ]
    product_contract = contract.raw["product_contract"]
    shared_codes = set(product_contract["accounting_gl_codes"].values())
    shared_codes.add(product_contract["target_resources"]["debt_insurance_charge"]["income_or_liability_gl"])
    shared_codes.add(product_contract["target_resources"]["daily_mora_charge"]["income_or_liability_gl"])
    shared_codes.add(product_contract["target_resources"]["mobile_collection_fund_source_gl"])
    portfolio = product_contract["portfolio_account_policy"]["reviewed_primary_gl_by_line"]
    long_portfolio = product_contract["portfolio_account_policy"]["reviewed_long_gl_by_line"]
    short_interest = product_contract["portfolio_account_policy"]["reviewed_short_interest_receivable_gl_by_line"]
    long_interest = product_contract["portfolio_account_policy"]["reviewed_long_interest_receivable_gl_by_line"]
    for line_id in lines:
        if line_id not in portfolio:
            raise RuntimeError(f"Credit line {line_id} has no reviewed portfolio GL mapping")
        shared_codes.add(portfolio[line_id])
        if line_id not in long_portfolio:
            raise RuntimeError(f"Credit line {line_id} has no reviewed long-term portfolio GL mapping")
        shared_codes.add(long_portfolio[line_id])
        if line_id not in short_interest or line_id not in long_interest:
            raise RuntimeError(f"Credit line {line_id} has no reviewed interest receivable GL mapping")
        shared_codes.add(short_interest[line_id])
        shared_codes.add(long_interest[line_id])
    loans = loans or []
    source_lifecycles = source_lifecycles or {}
    client_external_ids = sorted(
        {_clean(row.get("client_source_key")) for row in loans if _clean(row.get("client_source_key"))}
        | {
            _clean(guarantor.get("client_external_id"))
            for lifecycle in source_lifecycles.values()
            for guarantor in lifecycle.get("guarantors", [])
            if _clean(guarantor.get("client_external_id"))
        }
    )
    staff_external_ids = sorted({
        external_id for row in loans for external_id in _loan_staff_external_ids(row).values() if external_id
    })
    loan_external_ids = sorted({
        contract.raw["identity"]["loan_external_id"].format(ID_CREDITO=int(row["ID_CREDITO"]))
        for row in loans
    })
    with postgres_connection(settings.target.pg_url) as conn:
        rows = conn.execute(
            "SELECT id,gl_code,disabled,account_usage FROM acc_gl_account WHERE gl_code=ANY(%s) ORDER BY gl_code,id",
            (sorted(shared_codes),),
        ).fetchall()
        by_code: dict[str, list[tuple[int, bool, int]]] = defaultdict(list)
        for identifier, code, disabled, account_usage in rows:
            by_code[str(code)].append((int(identifier), bool(disabled), int(account_usage)))
        invalid = sorted(code for code in shared_codes if len(by_code.get(code, [])) != 1
                         or by_code[code][0][1] or by_code[code][0][2] != 1)
        if invalid:
            raise RuntimeError(f"Loan product GL codes are missing, duplicated, disabled, or not posting details: {invalid}")
        gl_ids = {code: values[0][0] for code, values in by_code.items()}
        product_loan_count_rows = conn.execute(
            "SELECT p.external_id,COUNT(l.id) FROM m_product_loan p "
            "LEFT JOIN m_loan l ON l.product_id=p.id "
            "WHERE p.external_id=ANY(%s) GROUP BY p.external_id",
            (product_external_ids,),
        ).fetchall()
        crosswalk_rows = conn.execute(
            "SELECT source_key,source_hash,contract_hash,loan_product_id,arissto_company_id,arissto_line_id,mapping_status "
            "FROM credesal_loan_product_map WHERE source_system=%s AND source_key=ANY(%s)",
            (SOURCE_SYSTEM, lines),
        ).fetchall()
        client_rows = conn.execute(
            "SELECT external_id,id,status_enum,office_id,activation_date "
            "FROM m_client WHERE external_id=ANY(%s)",
            (client_external_ids,),
        ).fetchall() if client_external_ids else []
        staff_rows = conn.execute(
            "SELECT external_id,id,is_active,office_id FROM m_staff WHERE external_id=ANY(%s)",
            (staff_external_ids,),
        ).fetchall() if staff_external_ids else []
        loan_rows = conn.execute(
            "SELECT external_id,id,product_id,client_id,loan_status_id FROM m_loan WHERE external_id=ANY(%s)",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
        schedule_rows = conn.execute(
            "SELECT l.external_id,s.installment,s.fromdate,s.duedate,s.principal_amount,s.interest_amount "
            "FROM m_loan l JOIN m_loan_repayment_schedule s ON s.loan_id=l.id "
            "WHERE l.external_id=ANY(%s) AND s.is_down_payment=false AND s.is_additional=false "
            "ORDER BY l.external_id,s.installment",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
        transaction_count_rows = conn.execute(
            "SELECT l.external_id,COUNT(t.id) FROM m_loan l "
            "LEFT JOIN m_loan_transaction t ON t.loan_id=l.id AND t.is_reversed=false "
            "AND t.transaction_type_enum<>1 WHERE l.external_id=ANY(%s) GROUP BY l.external_id",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
        latest_source_transaction_rows = conn.execute(
            "SELECT l.external_id,MAX(t.transaction_date) FROM m_loan l "
            "JOIN m_loan_transaction t ON t.loan_id=l.id "
            "WHERE l.external_id=ANY(%s) AND t.is_reversed=false "
            "AND (t.external_id LIKE 'ARISSTO:CRD-MOV:%%' "
            "OR t.external_id LIKE 'PROOF:%%:ARISSTO:CRD-MOV:%%') "
            "GROUP BY l.external_id",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
        native_transaction_rows = conn.execute(
            "SELECT l.external_id,l.id,t.external_id,t.transaction_date,t.amount,"
            "t.principal_portion_derived,t.interest_portion_derived,"
            "t.fee_charges_portion_derived,t.penalty_charges_portion_derived "
            "FROM m_loan l JOIN m_loan_transaction t ON t.loan_id=l.id "
            "WHERE l.external_id=ANY(%s) AND t.is_reversed=false "
            "AND t.transaction_type_enum NOT IN (10,17,19,32,34) "
            "AND (t.external_id LIKE 'ARISSTO:%%' "
            "OR t.external_id LIKE 'PROOF:%%:ARISSTO:%%') "
            "ORDER BY l.external_id,t.transaction_date,t.id",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
        refinancing_settlement_rows = conn.execute(
            "SELECT successor.external_id,predecessor.external_id,s.settlement_type,"
            "s.settlement_amount,s.principal_portion,s.interest_portion,"
            "s.fee_charges_portion,s.penalty_charges_portion,repayment.external_id "
            "FROM m_loan_refinancing_settlement s "
            "JOIN m_loan_topup topup ON topup.id=s.refinancing_id "
            "JOIN m_loan successor ON successor.id=topup.loan_id "
            "JOIN m_loan predecessor ON predecessor.id=s.closure_loan_id "
            "LEFT JOIN m_loan_transaction repayment ON repayment.id=s.repayment_transaction_id "
            "WHERE successor.external_id=ANY(%s)",
            (loan_external_ids,),
        ).fetchall() if loan_external_ids else []
    crosswalks = {
        str(row[0]): {
            "source_key": str(row[0]), "source_hash": str(row[1]), "contract_hash": str(row[2]),
            "loan_product_id": int(row[3]), "company_id": str(row[4]), "line_id": str(row[5]),
            "mapping_status": str(row[6]),
        }
        for row in crosswalk_rows
    }
    api = FineractApi(settings.target)
    has_source_collateral = any(
        lifecycle.get("collaterals")
        for lifecycle in source_lifecycles.values()
    )
    collateral_product = _find_collateral_product(api, contract) if has_source_collateral else None
    charge_contract = product_contract["target_resources"]["debt_insurance_charge"]
    matching_charges = []
    for charge in _api_list(api.request("GET", "charges")):
        income = charge.get("incomeOrLiabilityAccount") or charge.get("creditAccount") or {}
        if (
            _enum_id(charge.get("chargeTimeType")) == int(charge_contract["charge_time_type"])
            and _enum_id(charge.get("chargeCalculationType")) == int(charge_contract["calculation_type"])
            and _decimal_text(charge.get("amount")) == _decimal_text(charge_contract["amount"])
            and str(income.get("glCode") or "") == charge_contract["income_or_liability_gl"]
        ):
            matching_charges.append(charge)
    if len(matching_charges) != 1:
        raise RuntimeError(f"Expected one reviewed debt-insurance charge; found {len(matching_charges)}")
    mora_contract = product_contract["target_resources"]["daily_mora_charge"]
    mora_charges = []
    for charge in _api_list(api.request("GET", "charges")):
        income = charge.get("incomeOrLiabilityAccount") or charge.get("creditAccount") or {}
        if (charge.get("name") == mora_contract["name"]
                and bool(charge.get("penalty")) and bool(charge.get("active"))
                and _enum_id(charge.get("chargeTimeType")) == int(mora_contract["charge_time_type"])
                and _enum_id(charge.get("chargeCalculationType")) == int(mora_contract["calculation_type"])
                and _decimal_text(charge.get("amount")) == _decimal_text(mora_contract["amount"])
                and str(income.get("glCode") or "") == mora_contract["income_or_liability_gl"]):
            mora_charges.append(charge)
    if len(mora_charges) != 1:
        raise RuntimeError(f"Expected one reviewed daily mora charge; found {len(mora_charges)}")
    historical_insurance_contract = product_contract["target_resources"]["historical_debt_insurance_charge"]
    historical_insurance_charges = []
    for charge in _api_list(api.request("GET", "charges")):
        income = charge.get("incomeOrLiabilityAccount") or charge.get("creditAccount") or {}
        if (
            charge.get("name") == historical_insurance_contract["name"]
            and not bool(charge.get("penalty"))
            and bool(charge.get("active"))
            and _enum_id(charge.get("chargeTimeType"))
            == int(historical_insurance_contract["charge_time_type"])
            and _enum_id(charge.get("chargeCalculationType"))
            == int(historical_insurance_contract["calculation_type"])
            and str(income.get("glCode") or "")
            == historical_insurance_contract["income_or_liability_gl"]
        ):
            historical_insurance_charges.append(charge)
    if len(historical_insurance_charges) != 1:
        raise RuntimeError(
            "Expected one reviewed historical debt-insurance charge; "
            f"found {len(historical_insurance_charges)}"
        )
    penalty_contract = product_contract["target_resources"]["historical_penalty_charge"]
    penalty_charges = [
        charge for charge in _api_list(api.request("GET", "charges"))
        if charge.get("name") == penalty_contract["name"]
        and bool(charge.get("penalty"))
        and bool(charge.get("active"))
        and _enum_id(charge.get("chargeTimeType")) == int(penalty_contract["charge_time_type"])
        and _enum_id(charge.get("chargeCalculationType")) == int(penalty_contract["calculation_type"])
    ]
    if len(penalty_charges) != 1:
        raise RuntimeError(f"Expected one reviewed historical penalty charge; found {len(penalty_charges)}")
    payment_name = product_contract["target_resources"]["mobile_collection_payment_type"]
    payment_types = [row for row in _api_list(api.request("GET", "paymenttypes")) if row.get("name") == payment_name]
    if len(payment_types) != 1:
        raise RuntimeError(f"Expected one {payment_name!r} payment type; found {len(payment_types)}")
    products = {}
    for line_id in lines:
        external_id = contract.raw["identity"]["product_external_id"].format(ID_LINEA_CREDITO=line_id)
        products[line_id] = _find_loan_product(api, external_id)
    schedules_by_external_id: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for external_id, installment, from_date, due_date, principal, interest in schedule_rows:
        schedules_by_external_id[str(external_id)].append({
            "installmentNumber": int(installment),
            "fromDate": from_date.isoformat(),
            "dueDate": due_date.isoformat(),
            "principal": _decimal_text(principal),
            "interest": _decimal_text(interest),
        })
    transaction_counts = {str(external_id): int(count) for external_id, count in transaction_count_rows}
    latest_source_transaction_dates = {
        str(external_id): transaction_date.isoformat()
        for external_id, transaction_date in latest_source_transaction_rows
        if transaction_date is not None
    }
    native_transactions: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for loan_external_id, loan_id, transaction_external_id, date_value, amount, principal, interest, fee, penalty in native_transaction_rows:
        native_transactions[str(loan_external_id)].append({
            "loanId": int(loan_id), "externalId": str(transaction_external_id),
            "date": date_value.isoformat(), "amount": _decimal_text(amount),
            "principal": _decimal_text(principal), "interest": _decimal_text(interest),
            "fee": _decimal_text(fee), "penalty": _decimal_text(penalty),
        })
    refinancing_settlements: dict[str, dict[str, dict[str, Any]]] = defaultdict(dict)
    for successor, predecessor, settlement_type, amount, principal, interest, fee, penalty, repayment in refinancing_settlement_rows:
        refinancing_settlements[str(successor)][str(predecessor)] = {
            "settlement_type": str(settlement_type),
            "amount": _decimal_text(amount),
            "allocation": {
                "principal": _decimal_text(principal),
                "interest": _decimal_text(interest),
                "fee": _decimal_text(fee),
                "penalty": _decimal_text(penalty),
            },
            "repayment_external_id": str(repayment) if repayment is not None else None,
        }
    return {
        "product_loan_counts": {str(external_id): int(count) for external_id, count in product_loan_count_rows},
        "resources": {
            "gl_ids": gl_ids,
            "debt_insurance_charge_id": int(matching_charges[0]["id"]),
            "daily_mora_charge_id": int(mora_charges[0]["id"]),
            "historical_debt_insurance_charge_id": int(historical_insurance_charges[0]["id"]),
            "historical_penalty_charge_id": int(penalty_charges[0]["id"]),
            "mobile_collection_payment_type_id": int(payment_types[0]["id"]),
        },
        "products": products,
        "refinancing_settlements": dict(refinancing_settlements),
        "collateral_product": collateral_product,
        "crosswalks": crosswalks,
        "clients": {
            str(external_id): {
                "id": int(identifier), "status": int(status), "office_id": int(office_id),
                "activation_date": activation_date.isoformat() if activation_date else None,
            }
            for external_id, identifier, status, office_id, activation_date in client_rows
        },
        "staff": {
            str(external_id): {
                "id": int(identifier), "active": bool(active), "office_id": int(office_id),
            }
            for external_id, identifier, active, office_id in staff_rows
        },
        "loans": {
            str(external_id): {
                "id": int(identifier), "product_id": int(product_id), "client_id": int(client_id),
                "status": int(status),
                "schedule": schedules_by_external_id.get(str(external_id), []),
                "non_disbursement_transaction_count": transaction_counts.get(str(external_id), 0),
                "latest_source_transaction_date": latest_source_transaction_dates.get(str(external_id)),
                "native_transactions": native_transactions.get(str(external_id), []),
            }
            for external_id, identifier, product_id, client_id, status in loan_rows
        },
    }


def _optional_iso_date(value: Any, field: str) -> str | None:
    return None if value in (None, "") else _iso_date(value, field)


def _source_boolean(value: Any) -> bool | None:
    normalized = _clean(value).upper()
    if normalized in {"1", "S", "Y", "TRUE"}:
        return True
    if normalized in {"0", "N", "F", "FALSE"}:
        return False
    return None


def _collateral_runtime_contract(
    contract: LoanContract, loan: dict[str, Any], source_lifecycle: dict[str, Any],
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[str]]:
    collateral_contract = contract.raw["collateral_contract"]
    summaries: list[dict[str, Any]] = []
    runtime: list[dict[str, Any]] = []
    quarantines: list[str] = []
    if source_lifecycle.get("collateral_valuations"):
        quarantines.append("collateral_valuation_history_chronology_not_reviewed")
    if source_lifecycle.get("collateral_registrations"):
        quarantines.append("collateral_registration_history_chronology_not_reviewed")
    total_value = Decimal("0.00")
    for row in source_lifecycle.get("collaterals") or []:
        source_id = int(row["ID_SOLICITUD_GARANTIA"])
        type_id = _clean(row.get("type_id"))
        subtype_id = _clean(row.get("subtype_id"))
        asset_type = collateral_contract["supported_types"].get(type_id)
        subtype = collateral_contract["supported_subtypes"].get(f"{type_id}:{subtype_id}")
        if asset_type is None:
            quarantines.append(f"unsupported_collateral_type:{type_id or 'blank'}")
            continue
        if subtype is None:
            quarantines.append(f"unsupported_collateral_subtype:{type_id}:{subtype_id or 'blank'}")
            continue
        valuation_date = _optional_iso_date(row.get("FECHA_VALUO"), "collateral valuation")
        valuation_total = _amount(row.get("VALUO_TOTAL") or row.get("VALOR_ESTIMADO"))
        if valuation_date is None and collateral_contract["missing_valuation_date_policy"] == "quarantine-loan":
            quarantines.append(f"collateral_valuation_date_missing:{source_id}")
        if valuation_total <= 0 and collateral_contract["non_positive_valuation_policy"] == "quarantine-loan":
            quarantines.append(f"collateral_valuation_total_invalid:{source_id}")
        total_value += max(valuation_total, Decimal("0.00"))
        asset_external_id = collateral_contract["asset_external_id"].format(
            ID_SOLICITUD_GARANTIA=source_id,
        )
        valuation_external_id = collateral_contract["valuation_external_id"].format(
            ID_SOLICITUD_GARANTIA=source_id,
        )
        vehicle = None
        property_detail = None
        if asset_type == "VEHICLE":
            year_text = _clean(row.get("ANIO_VEHICULO"))
            vehicle = {
                "manufactureYear": int(year_text) if year_text.isdigit() else None,
                "make": _clean(row.get("MARCA_VEHICULO")) or None,
                "model": _clean(row.get("MODELO_VEHICULO")) or None,
                "plate": _clean(row.get("PLACA")) or None,
                "color": _clean(row.get("COLOR")) or None,
                "engineNumber": _clean(row.get("NUMERO_MOTOR")) or None,
                "chassisNumber": _clean(row.get("NUMERO_CHASIS")) or None,
                "vin": _clean(row.get("NUMERO_VIN")) or None,
                "vehicleTypeCodeValueId": None,
                "vehicleClass": _clean(row.get("CLASE_VEHICULO")) or subtype,
                "capacity": _clean(row.get("CAPACIDAD_VEHICULO")) or None,
                "registrationExpiryDate": _optional_iso_date(
                    row.get("FECHA_VENCIMIENTO_TARJETA"), "vehicle registration expiry",
                ),
                "qualityCodeValueId": None,
            }
        else:
            property_detail = {
                "propertyTypeCodeValueId": None,
                "propertyDescription": _clean(row.get("DESCRIPCION_INMUEBLE")) or subtype,
                "address": _clean(row.get("DIRECCION")) or None,
                "departmentCode": None,
                "municipalityCode": None,
                "registryNumber": _clean(row.get("MATRICULA_INMUEBLE") or row.get("NUMERO_MATRICULA")) or None,
                "propertyNature": _clean(row.get("NATURALEZA")) or None,
                "area": format(_amount(row.get("AREA")), "f") if row.get("AREA") is not None else None,
                "areaUnit": None,
                "ownershipRights": _clean(row.get("DERECHO_PROPIEDAD")) or None,
                "hasLiens": _source_boolean(row.get("GRAVAMENES")),
                "hasJudicialAttachment": _source_boolean(row.get("EMBARGO_JUDICIAL")),
                "municipalClearanceStatus": _clean(row.get("SOLVENCIA_MUNICIPAL")) or None,
            }
        asset_payload = {
            "externalId": asset_external_id,
            "assetType": asset_type,
            "description": _clean(row.get("DESCRIPCION")) or None,
            "ownedByClient": _source_boolean(row.get("PROPIEDAD_SOLICITANTE")),
            "ownerRelationship": _clean(row.get("RELACION_PROPIETARIO")) or None,
            "status": "ACTIVE",
            "vehicle": vehicle,
            "property": property_detail,
        }
        valuation_payload = {
            "externalId": valuation_external_id,
            "valuationType": "INITIAL",
            "valuationDate": valuation_date,
            "currencyCode": collateral_contract["target_currency"],
            "totalValue": format(valuation_total, "f"),
            "landValue": format(_amount(row.get("VALUO_TERRENO")), "f") if row.get("VALUO_TERRENO") is not None else None,
            "constructionValue": format(_amount(row.get("VALUO_CONSTRUCCION")), "f")
            if row.get("VALUO_CONSTRUCCION") is not None else None,
            "marketValue": format(_amount(row.get("VALUO_MERCADO")), "f") if row.get("VALUO_MERCADO") is not None else None,
            "saleValue": format(_amount(row.get("PRECIO_VENTA")), "f") if row.get("PRECIO_VENTA") is not None else None,
            "appraiser": _clean(row.get("PERITO_VALUADOR")) or None,
            "appraisalCompany": _clean(row.get("EMPRESA_VALUADORA")) or None,
            "appraiserOpinion": _clean(row.get("OPINION_PERITO")) or None,
            "appraisalCost": format(_amount(row.get("COSTO_VALUO")), "f") if row.get("COSTO_VALUO") is not None else None,
            "status": "FINAL",
        }
        source_payload_hash = _stable_hash({"asset": asset_payload, "valuation": valuation_payload})
        summary = {
            "source_id": source_id,
            "type_id": type_id,
            "subtype_id": subtype_id,
            "asset_type": asset_type,
            "asset_external_id": asset_external_id,
            "valuation_external_id": valuation_external_id,
            "valuation_date": valuation_date,
            "total_value": format(valuation_total, "f"),
            "source_payload_hash": source_payload_hash,
        }
        summaries.append(summary)
        runtime.append({**summary, "asset": asset_payload, "valuation": valuation_payload})
    principal = _amount(loan.get("MONTO_APROBADO"))
    if (
        summaries
        and total_value < principal
        and collateral_contract["undercovered_loan_policy"] == "quarantine-loan"
    ):
        quarantines.append(f"collateral_valuation_under_covers_principal:{format(total_value, 'f')}:{format(principal, 'f')}")
    return summaries, runtime, quarantines


_ADJUSTMENT_CONTRACT_FIELDS = (
    "PLAZO_APROBADO", "INTERES_MONTO_APROBADO", "INTERES_MORA_APROBADO",
    "DIA_PAGO", "FLAT", "ID_TIPO_PLAN_PAGO", "MONTO_CUOTA_APROBADO",
    "MONTO_CUOTA_NORMAL_APROBADO", "FECHA_OTORGAMIENTO",
    "FECHA_VENCIMIENTO", "FECHA_REESTRUCTURACION", "TIPO_REESTRUCTURACION",
)


def _adjustment_schedule_signature(
    rows: list[dict[str, Any]], *, ignore_zero_due_dates: bool = False,
) -> tuple[tuple[Any, ...], ...]:
    """Compare archived and current installment economics without source row IDs."""
    result = []
    for row in sorted(rows, key=lambda item: (int(item["NO_CUOTA"]), _iso_date(item["FECHA_PAGO"], "FECHA_PAGO"))):
        amounts = tuple(format(_amount(row.get(field)), "f") for field in (
            "MONTO_CAPITAL", "MONTO_INTERES", "MONTO_OTROS", "MONTO_APORTACION",
        ))
        zero_marker = int(row.get("CUOTA_DIFERIDA") or 0)
        due_date = _iso_date(row["FECHA_PAGO"], "FECHA_PAGO")
        if ignore_zero_due_dates and all(_amount(amount) == 0 for amount in amounts) and not zero_marker:
            due_date = None
        result.append((int(row["NO_CUOTA"]), due_date, *amounts, zero_marker))
    return tuple(result)


def _repeated_schedule_adjustment_candidates(
    summary: dict[str, Any], current_schedule: list[dict[str, Any]],
    current_principal: Decimal,
) -> list[tuple[datetime, dict[str, Any]]]:
    """Find earlier adjustment anchors only when later snapshots repeat the plan."""
    adjustments = sorted(
        summary.get("adjustments") or [],
        key=lambda row: (row.get("DT_CREO") or datetime.min, int(row["ID_REESTRUCTURACION"])),
    )
    if len(adjustments) < 2:
        return []
    archived = summary.get("archived_schedules") or {}
    latest = adjustments[-1]
    latest_id = str(latest["ID_REESTRUCTURACION"])
    latest_rows = archived.get(latest_id) or []
    if (not isinstance(latest.get("DT_CREO"), datetime) or not latest_rows
            or _amount(latest.get("MONTO_REESTRUCTURADO")) != current_principal
            or _adjustment_schedule_signature(latest_rows, ignore_zero_due_dates=True)
            != _adjustment_schedule_signature(current_schedule, ignore_zero_due_dates=True)):
        return []
    latest_signature = _adjustment_schedule_signature(latest_rows)
    latest_contract = tuple(latest.get(field) for field in _ADJUSTMENT_CONTRACT_FIELDS)
    candidates = []
    for index, row in enumerate(adjustments[:-1]):
        created_at = row.get("DT_CREO")
        if not isinstance(created_at, datetime) or created_at >= latest["DT_CREO"]:
            continue
        tail = adjustments[index:]
        if any(
            _amount(item.get("MONTO_REESTRUCTURADO")) != current_principal
            or tuple(item.get(field) for field in _ADJUSTMENT_CONTRACT_FIELDS) != latest_contract
            or _adjustment_schedule_signature(
                archived.get(str(item["ID_REESTRUCTURACION"])) or []
            ) != latest_signature
            for item in tail
        ):
            continue
        candidates.append((created_at, {
            "classification": "repeated-source-schedule-adjustment",
            "anchor_adjustment_id": int(row["ID_REESTRUCTURACION"]),
            "latest_adjustment_id": int(latest["ID_REESTRUCTURACION"]),
            "archived_schedule_hash": _stable_hash(latest_signature),
        }))
    return candidates


def _repaid_schedule_balance_reference(loan: dict[str, Any], cutoff: str | None) -> dict[str, Any] | None:
    """A stale historical mora running balance is not a future COB obligation."""
    snapshot = loan.get("_mora_cutover_snapshot") or {}
    if (not cutoff or _clean(loan.get("source_state")) != "3"
            or _clean(snapshot.get("ID_ESTADO_CARTERA")) != "3"
            or loan.get("_post_cutover_source_events") or loan.get("_mora_cutover_snapshot_missing")
            or not snapshot.get("ID_CRD_HISTORICO_DIARIO")
            or str(snapshot.get("source_day"))[:10] != (date.fromisoformat(cutoff)-timedelta(days=1)).isoformat()
            or snapshot.get("MONTO_DESEMBOLSADO") is None or _amount(snapshot["MONTO_DESEMBOLSADO"]) <= 0
            or snapshot.get("SALDO_PAGADO_CAPITAL") is None
            or _amount(snapshot["SALDO_PAGADO_CAPITAL"]) != _amount(snapshot["MONTO_DESEMBOLSADO"])):
        return None
    for field in ("SALDO_TOTAL", "SALDO_INTERES", "SALDO_MORA", "SALDO_RECARGOS"):
        if snapshot.get(field) is None or _amount(snapshot[field]) != 0:
            return None
    if any(_amount(loan.get(field)) != 0 for field in ("ULTIMO_SALDO", "SALDO_TOTAL", "SALDO_MORA")):
        return None
    return {"classification": "fully-repaid-historical-mora-schedule-balance-variance",
            "source_snapshot_id": str(snapshot["ID_CRD_HISTORICO_DIARIO"]),
            "source_through_date": str(snapshot["source_day"])[:10],
            "principal_fully_paid": True, "no_dated_debt": True}


def _net_terminal_interest_offset(schedule: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], dict[str, Any]] | None:
    """Net one backdated terminal offset into its exact same-day installment.

    No amount or date moves between days. This shape is usable only after the
    caller proves the remaining-principal revision and historical payment split.
    """
    if len(schedule) < 3 or [r["number"] for r in schedule] != list(range(1, len(schedule) + 1)):
        return None
    prior, tail = schedule[:-1], schedule[-1]
    if (any(b["due_date"] <= a["due_date"] for a, b in zip(prior, prior[1:]))
            or any(_amount(r.get(k)) < 0 for r in prior for k in ("principal", "interest", "other"))
            or _amount(tail.get("interest")) >= 0 or _amount(tail.get("principal")) <= 0
            or _amount(tail.get("other")) != 0 or tail["due_date"] >= prior[-1]["due_date"]):
        return None
    matches = [r for r in prior if r["due_date"] == tail["due_date"]]
    if len(matches) != 1 or _amount(matches[0]["interest"]) + _amount(tail["interest"]) < 0:
        return None
    result = [dict(r) for r in prior]
    merged = next(r for r in result if r["number"] == matches[0]["number"])
    for field in ("principal", "interest", "other"):
        merged[field] = format(_amount(merged.get(field)) + _amount(tail.get(field)), "f")
    return result, {"classification": "same-day-terminal-interest-offset-v1",
                    "source_installments": [matches[0]["number"], tail["number"]],
                    "due_date": tail["due_date"], "source_schedule_hash": _stable_hash(schedule),
                    "net_schedule_hash": _stable_hash(result)}


def _dated_principal_revision_chain(
    summary: dict[str, Any], schedule: list[dict[str, Any]],
    events: list[dict[str, Any]], movements: list[dict[str, Any]], principal: Decimal,
) -> dict[str, Any] | None:
    """Prove successive remaining plans without trusting stale revision amounts.

    An archive is the superseded plan, not the replacement created at its header
    timestamp. Every transition must conserve dated principal. Raw archives are
    evidence only; invalid old dates/interest never enter the operative schedule.
    """
    adjustments = summary.get("adjustments") or []
    if len(adjustments) < 2 or len(adjustments) != int(summary.get("adjustment_count") or 0):
        return None
    if any(not isinstance(row.get("DT_CREO"), datetime) for row in adjustments):
        return None
    if len({row["DT_CREO"].tzinfo for row in adjustments}) != 1:
        return None
    adjustments = sorted(adjustments, key=lambda row: row["DT_CREO"])
    times = [row["DT_CREO"] for row in adjustments]
    if (len(set(times)) != len(times)
            or len({row["ID_REESTRUCTURACION"] for row in adjustments}) != len(times)):
        return None
    if (not schedule or [int(row["NO_CUOTA"]) for row in schedule] != list(range(1, len(schedule) + 1))
            or any(_amount(row.get(key)) < 0 for row in schedule for key in ("MONTO_CAPITAL", "MONTO_INTERES"))):
        return None
    due_dates = [_iso_date(row["FECHA_PAGO"], "revision schedule due") for row in schedule]
    if any(b <= a for a, b in zip(due_dates, due_dates[1:])) or times[-1].date().isoformat() >= due_dates[0]:
        return None
    roles = {"repayment", "adjusted-repayment", "mobile-collection-repayment",
             "repayment-reversal", "source-exact-component-reallocation", "native-refinance-payoff"}
    paid_events = [event for event in events if event["role"] in roles]
    created_by_id = {_clean(row.get("ID_MOVIMIENTO_CARTERA")): row.get("DT_CREO") for row in movements}
    dated = []
    for event in paid_events:
        created = created_by_id.get(_clean(event.get("source_movement_id")))
        # Equal timestamps cannot establish which transaction the revision saw.
        if (not isinstance(created, datetime) or created.tzinfo != times[0].tzinfo
                or created in times):
            return None
        dated.append((created, event))
    archives = summary.get("archived_schedules") or {}
    previous_remaining = principal
    stages = []
    warnings = []
    for revision in adjustments:
        at = revision["DT_CREO"]
        archive = archives.get(str(revision["ID_REESTRUCTURACION"])) or []
        archived_principal = sum((_amount(row.get("MONTO_CAPITAL")) for row in archive), Decimal("0.00"))
        if not archive or archived_principal != previous_remaining:
            return None
        archive_dates = [_iso_date(row["FECHA_PAGO"], "archived revision due") for row in archive]
        if (any(b <= a for a, b in zip(archive_dates, archive_dates[1:]))
                or any(_amount(row.get("MONTO_INTERES")) < 0 for row in archive)):
            warnings.append({"code": "archived_schedule_anomaly", "revision_id": int(revision["ID_REESTRUCTURACION"])})
        historical = [event for created, event in dated if created < at]
        if any(event["date"] > at.date().isoformat() for event in historical):
            return None
        paid = sum(((-1 if event["role"] == "repayment-reversal" else 1)
                    * _amount(event.get("allocation", {}).get("principal")) for event in historical), Decimal("0.00"))
        remaining = principal - paid
        if not Decimal("0.00") < remaining <= previous_remaining:
            return None
        reported = revision.get("MONTO_REESTRUCTURADO")
        if reported is not None and _amount(reported) != remaining:
            warnings.append({"code": "stale_revision_header_amount", "revision_id": int(revision["ID_REESTRUCTURACION"]),
                             "reported": format(_amount(reported), "f"), "derived": format(remaining, "f")})
        stages.append({"revision_id": int(revision["ID_REESTRUCTURACION"]), "created_at": at.isoformat(),
                       "archived_principal": format(archived_principal, "f"), "remaining_principal": format(remaining, "f")})
        previous_remaining = remaining
    current_principal = sum((_amount(row.get("MONTO_CAPITAL")) for row in schedule), Decimal("0.00"))
    # Only the multi-stage signature needs this compatibility path. Simpler
    # cases retain their existing classifiers and their existing audit shape.
    if current_principal != previous_remaining or len({stage["remaining_principal"] for stage in stages}) < 2:
        return None
    return {
        "classification": "source-dated-principal-revision-chain-v1",
        "anchor_adjustment_id": int(adjustments[-1]["ID_REESTRUCTURACION"]),
        "adjustment_created_at": times[-1].isoformat(), "stages": stages, "warnings": warnings,
        "current_schedule_hash": _stable_hash(schedule),
        "source_evidence_hash": _stable_hash({"summary": summary, "payment_creation_times": dated}),
        "source_evidence": json.loads(json.dumps({"summary": summary,
            "payment_creation_times": [{"movement_id": event.get("source_movement_id"), "created_at": created}
                                       for created, event in dated]}, default=_json_default)),
    }


def _build_loan_lifecycle_action(
    contract: LoanContract,
    loan: dict[str, Any],
    source_lifecycle: dict[str, Any] | None,
    target: dict[str, Any],
    product_payload: dict[str, Any],
    migration_cutover_date: str | None = None,
) -> dict[str, Any]:
    loan_id = int(loan["ID_CREDITO"])
    line_id = _clean(loan["line_id"])
    application = (source_lifecycle or {}).get("application")
    schedule = list((source_lifecycle or {}).get("schedule") or [])
    schedule_adjustment_summary = dict(
        (source_lifecycle or {}).get("schedule_adjustment_summary") or {"adjustment_count": 0}
    )
    movements = list((source_lifecycle or {}).get("movements") or [])
    charge_details = list((source_lifecycle or {}).get("charge_details") or [])
    source_guarantors = list((source_lifecycle or {}).get("guarantors") or [])
    collaterals, _runtime_collaterals, collateral_quarantines = _collateral_runtime_contract(
        contract, loan, source_lifecycle or {},
    )
    refinance_incoming = list((source_lifecycle or {}).get("refinance_incoming") or [])
    refinance_outgoing = list((source_lifecycle or {}).get("refinance_outgoing") or [])
    voided_refinance_attempts = list(
        (source_lifecycle or {}).get("voided_refinance_attempts") or []
    )
    discarded_voided_refinance_movement_ids = {
        _clean(value) for value in
        ((source_lifecycle or {}).get("discarded_voided_refinance_movement_ids") or [])
    }
    quarantines: list[str] = []
    quarantines.extend(collateral_quarantines)

    source_error = contract.raw["source_error_quarantines"].get(str(loan_id))
    if source_error is not None:
        quarantines.append(
            "reviewed_source_error:"
            f"{source_error['classification']}:replacement-loan-{source_error['replacement_loan_id']}"
        )

    client_external_id = _clean(loan.get("client_source_key"))
    client = target.get("clients", {}).get(client_external_id)
    if client is None:
        quarantines.append("missing_target_client")
    elif int(client.get("status") or -1) != 300:
        quarantines.append("target_client_not_active")

    staff_external_ids = _loan_staff_external_ids(loan)
    staff_by_role = {
        role: target.get("staff", {}).get(external_id) if external_id else None
        for role, external_id in staff_external_ids.items()
    }
    missing_staff_roles = [
        role for role, external_id in staff_external_ids.items() if external_id and staff_by_role[role] is None
    ]
    if missing_staff_roles:
        quarantines.append("missing_target_assigned_staff:" + ",".join(missing_staff_roles))
    if application is None:
        quarantines.append("missing_source_application")
    guarantors = []
    for source_guarantor in source_guarantors:
        guarantor_external_id = _clean(source_guarantor.get("client_external_id"))
        source_guarantor_id = _clean(source_guarantor.get("source_guarantor_id"))
        target_guarantor = target.get("clients", {}).get(guarantor_external_id)
        if target_guarantor is None:
            quarantines.append(f"missing_target_guarantor_client:{source_guarantor_id}")
            continue
        if int(target_guarantor.get("status") or -1) != 300:
            quarantines.append(f"target_guarantor_client_not_active:{source_guarantor_id}")
            continue
        guarantors.append({
            "source_guarantor_id": source_guarantor_id,
            "client_external_id": guarantor_external_id,
            "client_id": int(target_guarantor["id"]),
        })
    if (source_lifecycle or {}).get("omit_financial_reconstruction"):
        quarantines.append("reviewed_voided_refinance_attempt_omitted")

    if any(row.get("ID_REESTRUCTURACION") is not None for row in schedule):
        quarantines.append("native_restructure_proof_pending")
    if loan.get("_mora_cutover_snapshot_missing"):
        quarantines.append("source_mora_cutover_snapshot_missing")
    historical_schedule_balance_reference = None
    # The COB calculator derives Arissto's before/after balances from the
    # native repayment schedule. Admit only source plans where that identity
    # is exact; a reworked source plan needs its balances migrated explicitly.
    if any("SALDO_ANTERIOR" in row or "SALDO_ACTUAL" in row for row in schedule):
        scheduled_balance = sum((_amount(row.get("MONTO_CAPITAL")) for row in schedule), Decimal("0.00"))
        for row in schedule:
            next_balance = scheduled_balance - _amount(row.get("MONTO_CAPITAL"))
            if (row.get("SALDO_ANTERIOR") is None or row.get("SALDO_ACTUAL") is None
                    or _amount(row["SALDO_ANTERIOR"]) != scheduled_balance
                    or _amount(row["SALDO_ACTUAL"]) != next_balance):
                historical_schedule_balance_reference = _repaid_schedule_balance_reference(loan, migration_cutover_date)
                if historical_schedule_balance_reference is None:
                    quarantines.append("mora_schedule_balance_mismatch")
                break
            scheduled_balance = next_balance
    if len(refinance_incoming) > 1:
        consolidation_disbursements = {
            _clean(link.get("disbursement_movement_id")) for link in refinance_incoming
        }
        consolidation_dates = {_iso_date(link.get("payoff_date"), "refinance payoff") for link in refinance_incoming}
        if len(consolidation_disbursements) != 1 or len(consolidation_dates) != 1:
            quarantines.append("multi_predecessor_refinance_inconsistent_liquidation")
    if len(refinance_outgoing) > 1:
        quarantines.append("ambiguous_refinance_successor")
    if any(_clean(link.get("payoff_reversed")) == "1" for link in refinance_incoming + refinance_outgoing):
        quarantines.append("reversed_refinance_topup_not_supported")
    if not schedule and any(
        str(row.get("CODIGO_SISTEMA")) == "4" and _clean(row.get("ID_TRANSACCION")) == "00002"
        for row in movements
    ):
        quarantines.append("disbursed_loan_has_no_schedule")

    pairing = pair_loan_reversals(movements)
    component_reallocations = classify_source_exact_component_reallocations(movements, pairing)
    classified_reversal_ids = {
        movement_id for item in component_reallocations["classifications"]
        for movement_id in item["source_reversal_movement_ids"]
    }
    unresolved_pairing_issues = [
        issue for issue in pairing["issues"]
        if issue.get("reversal_movement_id") not in classified_reversal_ids
    ]
    if unresolved_pairing_issues:
        quarantines.extend(sorted({str(issue["code"]) for issue in unresolved_pairing_issues}))
    pair_by_reversal = {item["reversal_movement_id"]: item for item in pairing["pairs"]}
    movement_by_id = {_clean(row.get("ID_MOVIMIENTO_CARTERA")): row for row in movements}
    discarded_manual_adjustments: list[dict[str, Any]] = []
    discarded_manual_adjustment_ids: set[str] = set()
    for pair in pairing["pairs"]:
        original = movement_by_id.get(pair["original_movement_id"])
        reversal = movement_by_id.get(pair["reversal_movement_id"])
        if (
            pair["kind"] == "repayment"
            and pair["original_transaction"] == "4:00013"
            and original is not None and reversal is not None
            and _movement_component_total(original) != _amount(original.get("MONTO"))
            and _movement_component_total(reversal) != _amount(reversal.get("MONTO"))
        ):
            discarded_manual_adjustment_ids.update({
                pair["original_movement_id"], pair["reversal_movement_id"],
            })
            discarded_manual_adjustments.append({
                "original_movement_id": pair["original_movement_id"],
                "reversal_movement_id": pair["reversal_movement_id"],
                "classification": "paired-reversed-manual-adjusted-payment",
            })
    supported = contract.raw["supported_transactions"]
    insurance_details_by_movement: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for detail in charge_details:
        insurance_details_by_movement[_clean(detail.get("ID_MOVIMIENTO_CARTERA"))].append(detail)
    events: list[dict[str, Any]] = []
    refunded_unapplied_movements: list[dict[str, Any]] = []
    for row in sorted(movements, key=_movement_order):
        movement_id = _clean(row["ID_MOVIMIENTO_CARTERA"])
        if (
            movement_id in discarded_manual_adjustment_ids
            or movement_id in discarded_voided_refinance_movement_ids
            or movement_id in component_reallocations["movement_ids"]
        ):
            continue
        code = f"{row.get('CODIGO_SISTEMA')}:{_clean(row.get('ID_TRANSACCION'))}"
        role = supported.get(code)
        if role is None:
            quarantines.append(f"unsupported_transaction:{code}")
            continue
        if role == "refinance-payoff-candidate":
            links = [
                link for link in refinance_outgoing
                if _clean(link.get("payoff_movement_id")) == movement_id
            ]
            if len(links) != 1:
                quarantines.append(f"unresolved_refinance_link:{movement_id}")
                continue
            role = "native-refinance-payoff"
            refinance_link = links[0]
        insurance_details = insurance_details_by_movement.get(movement_id, [])
        insurance_detail_total = sum(
            (_amount(detail.get("MONTO_COBRADO")) for detail in insurance_details), Decimal("0.00")
        )
        movement_insurance = _amount(row.get("MONTO_SEGURO"))
        movement_other = _amount(row.get("MONTO_OTROS"))
        component_total = _movement_component_total(row)
        legacy_other_insurance = _is_verified_legacy_other_insurance(row, role, insurance_details)
        if movement_insurance == 0 and insurance_details:
            component_total += insurance_detail_total
        elif legacy_other_insurance:
            component_total += movement_other
        refund = _movement_refund(row, component_total)
        applied_amount = _amount(row.get("MONTO_PAGADO")) if refund is not None else _amount(row.get("MONTO"))
        if abs(applied_amount - component_total) > Decimal("0.01"):
            quarantines.append(f"component_residual:{movement_id}")
        if any(_amount(row.get(name)) for name in ("MONTO_AHORRO", "MONTO_APORTACION", "MONTO_CXC")):
            quarantines.append(f"unsupported_cross_product_component:{movement_id}")
        if insurance_details:
            if movement_insurance > 0 and abs(movement_insurance - insurance_detail_total) > Decimal("0.01"):
                quarantines.append(f"insurance_detail_mismatch:{movement_id}")
            elif movement_insurance == 0 and abs(movement_other - insurance_detail_total) > Decimal("0.01"):
                quarantines.append(f"legacy_insurance_detail_mismatch:{movement_id}")
        elif movement_insurance > 0 and role in {
            "repayment", "adjusted-repayment", "mobile-collection-repayment"
        }:
            quarantines.append(f"insurance_detail_missing:{movement_id}")
        if refund is not None and applied_amount == 0:
            refunded_unapplied_movements.append({
                "source_movement_id": movement_id,
                "source_transaction": code,
                "gross_amount": format(_amount(row.get("MONTO")), "f"),
                "refund_amount": format(refund, "f"),
                "classification": "fully-refunded-unapplied-collection",
            })
            continue
        fee_allocation = insurance_detail_total if insurance_details else (
            movement_other if legacy_other_insurance else Decimal("0.00")
        )
        event: dict[str, Any] = {
            "source_movement_id": movement_id,
            "external_id": contract.raw["identity"]["movement_external_id"].format(
                ID_MOVIMIENTO_CARTERA=movement_id
            ),
            "source_transaction": code,
            "role": role,
            "date": _iso_date(row.get("FECHA_OPERACION"), "FECHA_OPERACION"),
            "amount": format(applied_amount, "f"),
            "source_reversed": _clean(row.get("REVERSION")) == "1",
            "allocation": {
                "principal": format(_amount(row.get("MONTO_CAPITAL")), "f"),
                "interest": format(
                    _amount(row.get("MONTO_INTERES")) + _amount(row.get("MONTO_INT_PENDIENTES")), "f"
                ),
                "penalty": format(_amount(row.get("MONTO_MORA")) + _amount(row.get("MONTO_RECARGOS")), "f"),
                "fee": format(fee_allocation, "f"),
            },
        }
        if refund is not None:
            event["source_gross_amount"] = format(_amount(row.get("MONTO")), "f")
            event["source_refund_amount"] = format(refund, "f")
            event["amount_classification"] = "source-applied-amount-after-refund"
        if insurance_details and role in {
            "repayment", "adjusted-repayment", "mobile-collection-repayment"
        }:
            event["historical_insurance_charges"] = [
                {
                    "source_charge_id": _clean(detail.get("ID_RECARGO_CARTERA")),
                    "source_payment_id": _clean(detail.get("ID_PAGOS")),
                    "external_id": contract.raw["identity"]["insurance_charge_external_id"].format(
                        ID_RECARGO_CARTERA=_clean(detail.get("ID_RECARGO_CARTERA")),
                        ID_MOVIMIENTO_CARTERA=movement_id,
                        ID_PAGOS=_clean(detail.get("ID_PAGOS")),
                    ),
                    "charge_id": int(target["resources"]["historical_debt_insurance_charge_id"]),
                    "amount": format(_amount(detail.get("MONTO_COBRADO")), "f"),
                    "due_date": _iso_date(row.get("FECHA_OPERACION"), "FECHA_OPERACION"),
                }
                for detail in insurance_details
            ]
        elif legacy_other_insurance and role in {
            "repayment", "adjusted-repayment", "mobile-collection-repayment"
        }:
            event["historical_insurance_charges"] = [{
                "source_charge_id": None,
                "source_payment_id": None,
                "external_id": contract.raw["identity"]["legacy_insurance_charge_external_id"].format(
                    ID_MOVIMIENTO_CARTERA=movement_id,
                ),
                "charge_id": int(target["resources"]["historical_debt_insurance_charge_id"]),
                "amount": format(movement_other, "f"),
                "due_date": _iso_date(row.get("FECHA_OPERACION"), "FECHA_OPERACION"),
                "classification": "legacy-other-balance-confirmed-as-debt-insurance",
            }]
        if _amount(event["allocation"]["penalty"]) > 0:
            event["penalty_charge_external_id"] = f"{event['external_id']}:PENALTY"
            event["penalty_charge_id"] = int(target["resources"]["historical_penalty_charge_id"])
        if role == "native-refinance-payoff":
            successor_id = int(refinance_link["new_credit_id"])
            event.update({
                "successor_source_key": str(successor_id),
                "successor_disbursement_external_id": contract.raw["identity"]["movement_external_id"].format(
                    ID_MOVIMIENTO_CARTERA=_clean(refinance_link["disbursement_movement_id"])
                ),
                "adjustment_external_id": contract.raw["identity"]["refinance_adjustment_external_id"].format(
                    OLD_ID_CREDITO=loan_id, NEW_ID_CREDITO=successor_id
                ),
                "final_adjustment_external_id": contract.raw["identity"]["refinance_final_adjustment_external_id"].format(
                    OLD_ID_CREDITO=loan_id, NEW_ID_CREDITO=successor_id
                ),
            })
        if role in {"repayment-reversal", "disbursement-reversal"}:
            pair = pair_by_reversal.get(movement_id)
            if pair is None:
                quarantines.append(f"unpaired_reversal:{movement_id}")
            else:
                event["original_external_id"] = contract.raw["identity"]["movement_external_id"].format(
                    ID_MOVIMIENTO_CARTERA=pair["original_movement_id"]
                )
        if role == "mobile-collection-repayment":
            event["payment_type_id"] = int(target["resources"]["mobile_collection_payment_type_id"])
        event["event_hash"] = _stable_hash(event)
        events.append(event)

    for reallocation in component_reallocations["classifications"]:
        repayment_id = reallocation["source_repayment_movement_id"]
        event = {
            "source_movement_id": repayment_id,
            "source_reversal_movement_ids": reallocation["source_reversal_movement_ids"],
            "source_repayment_movement_id": repayment_id,
            "external_id": contract.raw["identity"]["component_reallocation_external_id"].format(
                ID_MOVIMIENTO_CARTERA=repayment_id
            ),
            "source_transaction": "ARISSTO:COMPOSITE-REALLOCATION",
            "role": "source-exact-component-reallocation",
            "date": reallocation["date"], "amount": "0.00", "source_reversed": False,
            "allocation": {"principal": reallocation["principal"], "interest": reallocation["interest"],
                           "fee": "0.00", "penalty": "0.00"},
            "source_close_id": reallocation["source_close_id"],
            "source_actor_id": reallocation["source_actor_id"],
            "source_payment_type_id": reallocation["source_payment_type_id"],
        }
        event["event_hash"] = _stable_hash(event)
        events.append(event)
    events.sort(key=lambda event: (event["date"], event["source_movement_id"]))

    closed_stale_insurance_residue_policy = _classify_closed_stale_insurance_residue(loan)
    if closed_stale_insurance_residue_policy is not None and (
        not events or (source_lifecycle or {}).get("omit_financial_reconstruction")
    ):
        quarantines.append("closed_stale_insurance_residue_missing_exact_event_reconstruction")

    # Closed source loans can retain a target residual because Fineract owns the
    # native historical allocation. Keep every cash movement exact and freeze a
    # separate, deterministic native goodwill adjustment policy for that cutover
    # bridge; never disguise the bridge as a customer repayment.
    disbursement_reversal_originals = {
        event.get("original_external_id")
        for event in events
        if event["role"] == "disbursement-reversal"
    }
    has_disbursement_reversal = bool(disbursement_reversal_originals)
    has_effective_disbursement = any(
        event["role"] == "disbursement"
        and event["external_id"] not in disbursement_reversal_originals
        for event in events
    )
    terminal_adjustment = None
    payoff_candidates = [
        event for event in events
        if event["role"] in {"repayment", "adjusted-repayment", "mobile-collection-repayment", "native-refinance-payoff"}
        and not event.get("source_reversed")
    ]
    # Freeze a bounded end-phase correction for every source-closed loan,
    # including full/partial refinance predecessors. It is never posted here.
    if (
        _clean(loan.get("source_state")) == "3"
        and _amount(loan.get("SALDO_TOTAL")) == 0
        and (not has_disbursement_reversal or has_effective_disbursement)
    ):
        if payoff_candidates:
            payoff = payoff_candidates[-1]
            maximum_amount = _amount(loan.get("MONTO_APROBADO"))
            creation_override = contract.raw["native_creation_overrides"].get(str(loan_id)) or {}
            if creation_override.get("terminal_adjustment_maximum_source") == "source-schedule-total":
                maximum_amount = sum(
                    (
                        _amount(row.get("MONTO_CAPITAL"))
                        + _amount(row.get("MONTO_INTERES"))
                        + _amount(row.get("MONTO_OTROS"))
                    )
                    for row in schedule
                )
            terminal_adjustment = {
                "command": "sourceExactTerminalAdjustment",
                "external_id": contract.raw["identity"]["cutover_adjustment_external_id"].format(
                    ID_CREDITO=loan_id
                ),
                "date": payoff["date"],
                "amount_policy": "exact_target_component_delta_to_source_terminal_balances",
                "maximum_amount": format(maximum_amount, "f"),
                "classification": "explicit_migration_cutover_adjustment",
            }

    cutover_insurance_charge = None
    recurring_insurance_charge = None
    # Opening debt insurance and final metrics share the same dated source state.
    # The current header may already include activity owned by Fineract after T.
    insurance_snapshot = loan.get("_mora_cutover_snapshot") or loan
    source_insurance_outstanding = _amount(insurance_snapshot.get("SALDO_SEGURO", loan.get("SALDO_SEGURO")))
    insurance_source_state = _clean(insurance_snapshot.get("ID_ESTADO_CARTERA", loan.get("source_state")))
    if source_insurance_outstanding > 0 and insurance_source_state == "1":
        cutover_date = max(
            (event["date"] for event in events),
            default=_iso_date(loan.get("FECHA_OTORGAMIENTO"), "insurance cutover date"),
        )
        cutover_insurance_charge = {
            "external_id": contract.raw["identity"]["insurance_cutover_charge_external_id"].format(
                ID_CREDITO=loan_id
            ),
            "charge_id": int(target["resources"]["historical_debt_insurance_charge_id"]),
            "amount": format(source_insurance_outstanding, "f"),
            "due_date": cutover_date,
            "classification": "source_insurance_cutover_outstanding",
        }
        recurring_insurance_charge = {
            "external_id": contract.raw["identity"]["insurance_recurring_charge_external_id"].format(
                ID_CREDITO=loan_id
            ),
            "charge_id": int(target["resources"]["debt_insurance_charge_id"]),
            "amount": contract.raw["product_contract"]["target_resources"]["debt_insurance_charge"]["amount"],
            "submitted_on_date": migration_cutover_date or date.today().isoformat(),
            "classification": "post_migration_recurring_debt_insurance",
        }

    disbursements = [event for event in events if event["role"] == "disbursement"]
    planned_disbursement_value = None if application is None else (
        application.get("FECHA_DESEMBOLSO") or application.get("FECHA_PACTADA")
        or application.get("FECHA_FIRMA") or application.get("FECHA_APROBADO")
        or application.get("FECHA_RESOLUCION") or application.get("FECHA_SOLICITUD")
    )
    effective_disbursement_date = (
        disbursements[0]["date"] if disbursements else
        _iso_date(
            loan.get("FECHA_OTORGAMIENTO") or planned_disbursement_value,
            "planned disbursement",
        )
    )
    contractual_origin_date = (
        _iso_date(loan["FECHA_OTORGAMIENTO"], "contractual origin")
        if loan.get("FECHA_OTORGAMIENTO") else effective_disbursement_date
    )
    contractual_maturity_date = (
        _iso_date(loan["FECHA_VENCIMIENTO"], "contractual maturity")
        if loan.get("FECHA_VENCIMIENTO") else None
    )
    source_maturity_pending = bool(
        contractual_maturity_date is None
        and _clean(loan.get("source_state")) == "2"
        and not events
    )
    if contractual_maturity_date is None and not source_maturity_pending:
        quarantines.append("missing_source_contractual_maturity")
    approval_value = None if application is None else (
        application.get("FECHA_APROBADO") or application.get("FECHA_RESOLUCION")
    )
    submitted_value = None if application is None else application.get("FECHA_SOLICITUD")
    approved_date = _iso_date(approval_value or effective_disbursement_date, "approval")
    submitted_date = _iso_date(submitted_value or approved_date, "submission")
    source_submitted_date = submitted_date
    source_approved_date = approved_date
    client_activation_date = (
        _iso_date(client.get("activation_date"), "client activation")
        if client and client.get("activation_date") else None
    )
    legacy_timeline = None
    ordered_movements = sorted(movements, key=_movement_order)
    first_movement = ordered_movements[0] if ordered_movements else None
    first_due_date = (
        min(_iso_date(row["FECHA_PAGO"], "first due") for row in schedule)
        if schedule else None
    )
    first_is_effective_disbursement = bool(first_movement) and (
        str(first_movement.get("CODIGO_SISTEMA") or "").strip() == "4"
        and _clean(first_movement.get("ID_TRANSACCION")) == "00002"
        and _iso_date(first_movement.get("FECHA_OPERACION"), "first movement")
        == effective_disbursement_date
    )
    coherent_financial_start = (
        bool(disbursements)
        and first_is_effective_disbursement
        and first_due_date is not None
        and first_due_date > effective_disbursement_date
    )
    if submitted_date > approved_date:
        quarantines.append("invalid_source_application_date_order")
    elif client_activation_date and submitted_date < client_activation_date:
        coherent_pre_activation_stamp = (
            approved_date < client_activation_date <= effective_disbursement_date
            and coherent_financial_start
        )
        if coherent_pre_activation_stamp:
            legacy_timeline = {
                "source_submitted_on": source_submitted_date,
                "source_approved_on": (
                    _iso_date(application.get("FECHA_APROBADO"), "source approval")
                    if application and application.get("FECHA_APROBADO") else None
                ),
                "source_resolution_on": (
                    _iso_date(application.get("FECHA_RESOLUCION"), "source resolution")
                    if application and application.get("FECHA_RESOLUCION") else None
                ),
                "source_disbursed_on": effective_disbursement_date,
                "effective_approved_on": client_activation_date,
                "classification": "legacy-pre-client-activation-application-stamp",
            }
            submitted_date = client_activation_date
            approved_date = client_activation_date
        elif client_activation_date > effective_disbursement_date:
            quarantines.append("target_client_activation_after_effective_disbursement")
        else:
            quarantines.append("invalid_target_client_activation_date_order")
    elif approved_date > effective_disbursement_date:
        coherent_legacy_timeline = (
            submitted_date <= effective_disbursement_date
            and coherent_financial_start
        )
        if coherent_legacy_timeline:
            legacy_timeline = {
                "source_submitted_on": submitted_date,
                "source_approved_on": (
                    _iso_date(application.get("FECHA_APROBADO"), "source approval")
                    if application and application.get("FECHA_APROBADO") else None
                ),
                "source_resolution_on": (
                    _iso_date(application.get("FECHA_RESOLUCION"), "source resolution")
                    if application and application.get("FECHA_RESOLUCION") else None
                ),
                "source_disbursed_on": effective_disbursement_date,
                "effective_approved_on": effective_disbursement_date,
                "classification": "legacy-late-approval-stamp",
            }
            approved_date = effective_disbursement_date
        else:
            quarantines.append("invalid_source_application_date_order")

    application_installments = None if application is None else application.get("NO_CUOTAS_APROBADO")
    native_creation_override = contract.raw["native_creation_overrides"].get(str(loan_id)) or {}
    installment_count = len(schedule) or int(
        loan.get("NO_CUOTAS_APROBADO") or application_installments or 0
    )
    if native_creation_override.get("number_of_repayments_source") == "approved-header":
        header_installments = int(
            loan.get("NO_CUOTAS_APROBADO") or application_installments or 0
        )
        expected_header = int(native_creation_override["expected_header_repayments"])
        expected_schedule_rows = int(native_creation_override["expected_schedule_rows"])
        if header_installments != expected_header:
            quarantines.append("native_creation_override_header_repayments_changed")
        elif len(schedule) != expected_schedule_rows:
            quarantines.append("native_creation_override_schedule_row_count_changed")
        else:
            installment_count = header_installments
    try:
        loan_term, repay_every, frequency_type = _frequency_terms(
            int(loan.get("ID_FRECUENCIA") or 0), installment_count
        )
    except ValueError:
        quarantines.append(f"unsupported_frequency:{loan.get('ID_FRECUENCIA')}")
        loan_term, repay_every, frequency_type = 0, 0, 0
    application_rate = None if application is None else application.get("INTERES_MONTO_APROBADO")
    if native_creation_override.get("interest_rate_source") == "portfolio-approved":
        portfolio_rate = loan.get("INTERES_MONTO_APROBADO")
        if portfolio_rate in (None, "") or Decimal(str(portfolio_rate)) <= 0:
            quarantines.append("native_creation_override_missing_portfolio_rate")
            annual_rate = Decimal("0")
        else:
            annual_rate = Decimal(str(portfolio_rate))
    else:
        annual_rate = Decimal(str(loan.get("PORC_INTERES_APROBADO") or application_rate or 0))
    periodic_rate = annual_rate / Decimal("12")
    application_principal = None if application is None else (
        application.get("MONTO_APROBADO")
        or application.get("MONTO_SOLICITADO")
        or application.get("CANTIDAD_SOLICITADA")
    )
    principal = _amount(loan.get("MONTO_APROBADO"))
    if principal == 0:
        principal = _amount(loan.get("MONTO_DESEMBOLSADO"))
    if principal == 0:
        principal = _amount(application_principal)
    revision_chain = _dated_principal_revision_chain(
        schedule_adjustment_summary, schedule, events, movements, principal,
    )
    native_expected_disbursement_date = contractual_origin_date
    refinance_quote_date_policy = None
    if native_creation_override.get("expected_disbursement_source") == "effective-financial-disbursement":
        reviewed_link = refinance_incoming[0] if len(refinance_incoming) == 1 else None
        reviewed_signature_matches = (
            reviewed_link is not None
            and str(reviewed_link["new_credit_id"]) == str(loan_id)
            and any(event.get("role") == "disbursement"
                    and _clean(event.get("source_movement_id")) == _clean(reviewed_link.get("disbursement_movement_id"))
                    and event.get("date") == effective_disbursement_date
                    and _amount(event.get("amount")) == principal for event in events)
            and int(reviewed_link.get("later_posted_payment_count") or 0) == 0
            and str(reviewed_link["old_credit_id"]) == native_creation_override["predecessor_source_key"]
            and _iso_date(reviewed_link["payoff_date"], "reviewed refinance payoff") == effective_disbursement_date
            and effective_disbursement_date == native_creation_override["expected_effective_disbursement_date"]
            and (contractual_origin_date == native_creation_override["expected_contractual_origin_date"]
                 or (revision_chain is not None
                     and native_creation_override.get("contractual_origin_policy") == "reviewed-date-or-proven-revision-v1"
                     and contractual_origin_date == revision_chain["adjustment_created_at"][:10]))
            and principal == _amount(native_creation_override["expected_principal"])
            and _amount(reviewed_link["payoff_amount"]) == _amount(native_creation_override["expected_payoff_amount"])
            and _amount(reviewed_link["payoff_amount"]) <= principal
        )
        if reviewed_signature_matches:
            # Native refinancing quotes the predecessor at this application date.
            # Keep the successor's contractual start; pass the source payoff
            # date independently to the guarded refinance quote validation.
            refinance_quote_date_policy = {
                "classification": "reviewed-source-refinance-quote-date",
                "actual_disbursement_date": effective_disbursement_date,
                "contractual_origin_date": contractual_origin_date,
                "payoff_movement_id": _clean(reviewed_link.get("payoff_movement_id")),
                "payoff_amount": format(_amount(reviewed_link["payoff_amount"]), "f"),
            }
        else:
            quarantines.append("reviewed_refinance_application_date_signature_changed")
    elif refinance_incoming and contractual_origin_date > effective_disbursement_date:
        # The application quote must use the actual source refinance day. A
        # later contractual origin would quote accrued predecessor interest
        # that was not part of the historical payoff. For a consolidation,
        # prove every payoff belongs to the same source disbursement and day.
        disbursement_ids = {
            _clean(link.get("disbursement_movement_id")) for link in refinance_incoming
        }
        disbursement_id = next(iter(disbursement_ids)) if len(disbursement_ids) == 1 else None
        disbursements = [
            event for event in events if event.get("role") == "disbursement"
            and _clean(event.get("source_movement_id")) == disbursement_id
            and event.get("date") == effective_disbursement_date
        ]
        payoff_amounts = [_amount(link.get("payoff_amount")) for link in refinance_incoming]
        if (
            disbursement_id and len(disbursements) == 1
            and all(str(link.get("new_credit_id")) == str(loan_id) for link in refinance_incoming)
            and all(
                _iso_date(link["payoff_date"], "refinance payoff") == effective_disbursement_date
                for link in refinance_incoming
            )
            and all(amount > 0 for amount in payoff_amounts)
            and sum(payoff_amounts, Decimal("0.00")) <= principal
            and all(
                int(link.get("later_posted_payment_count") or 0) == 0
                or (
                    len(refinance_incoming) > 1
                    and int(link.get("later_posted_payment_count") or 0) > 0
                    and int(link.get("predecessor_post_payoff_state") or -1) == 1
                    and int(link.get("predecessor_current_state") or -1) == 3
                )
                for link in refinance_incoming
            )
        ):
            refinance_quote_date_policy = {
                "classification": "source-proven-refinance-quote-date",
                "actual_disbursement_date": effective_disbursement_date,
                "contractual_origin_date": contractual_origin_date,
                "disbursement_movement_id": disbursement_id,
            }
            if len(refinance_incoming) == 1:
                link = refinance_incoming[0]
                refinance_quote_date_policy.update({
                    "payoff_movement_id": _clean(link.get("payoff_movement_id")),
                    "payoff_amount": format(payoff_amounts[0], "f"),
                })
            else:
                refinance_quote_date_policy.update({
                    "payoff_movement_ids": [
                        _clean(link.get("payoff_movement_id")) for link in refinance_incoming
                    ],
                    "payoff_amount_total": format(sum(payoff_amounts, Decimal("0.00")), "f"),
                })
        else:
            quarantines.append("refinance_application_quote_date_unproven")
    first_accrual_day_policy = _classify_first_accrual_day(
        loan, schedule, effective_disbursement_date,
    )
    term_account_contract = None
    if contractual_maturity_date is not None:
        term_days = (date.fromisoformat(contractual_maturity_date)
                     - date.fromisoformat(native_expected_disbursement_date)).days
        if term_days <= 0:
            quarantines.append("invalid_source_contractual_term_dates")
        else:
            long_term = term_days > 366
            term_account_contract = {
                "expected_disbursement_date": native_expected_disbursement_date,
                "expected_maturity_date": contractual_maturity_date,
                "term_days": term_days,
                "classification": "long" if long_term else "short",
                "maturity_date_policy": "exact",
                "portfolio_account_id": int(product_payload[
                    "longTermLoanPortfolioAccountId" if long_term else "loanPortfolioAccountId"
                ]),
                "interest_receivable_account_id": int(product_payload[
                    "longTermInterestReceivableAccountId" if long_term else "receivableInterestAccountId"
                ]),
            }
    contractual_anchor_policy = _classify_source_exact_contractual_anchor(
        loan, schedule, schedule_adjustment_summary,
    )
    if (
        first_accrual_day_policy is not None
        and first_accrual_day_policy["classification"] == "ambiguous-first-accrual-day-signature"
    ):
        quarantines.append("ambiguous_first_accrual_day_signature")
    application_payload: dict[str, Any] = {
        "clientId": int(client["id"]) if client else None,
        "principal": format(principal, "f"),
        "loanTermFrequency": loan_term,
        "loanTermFrequencyType": frequency_type,
        "numberOfRepayments": installment_count,
        "repaymentEvery": repay_every,
        "repaymentFrequencyType": frequency_type,
        "interestRatePerPeriod": format(periodic_rate.normalize(), "f"),
        "interestRateFrequencyType": int(product_payload["interestRateFrequencyType"]),
        "amortizationType": int(product_payload["amortizationType"]),
        "interestType": int(product_payload["interestType"]),
        "interestCalculationPeriodType": int(product_payload["interestCalculationPeriodType"]),
        "transactionProcessingStrategyCode": product_payload["transactionProcessingStrategyCode"],
        "loanType": "individual",
        "externalId": contract.raw["identity"]["loan_external_id"].format(ID_CREDITO=loan_id),
        "submittedOnDate": submitted_date,
        "expectedDisbursementDate": native_expected_disbursement_date,
        "dateFormat": "yyyy-MM-dd",
        "locale": "en",
        "charges": [],
        "dimensions": {
            "arisstoCreditLineId": line_id,
            "arisstoCreditTypeId": _clean(loan.get("loan_type")),
            "arisstoSluId": loan.get("slu_id"),
        },
    }
    if (
        first_accrual_day_policy is not None
        and first_accrual_day_policy["classification"] in {
            "legacy-inclusive-first-accrual-day",
            "effective-disbursement-first-accrual-day",
        }
    ):
        application_payload["interestChargedFromDate"] = first_accrual_day_policy[
            "interest_charged_from_date"
        ]
        application_payload["daysInYearType"] = first_accrual_day_policy["days_in_year_type"]
    if schedule:
        application_payload["repaymentsStartingFromDate"] = _iso_date(schedule[0]["FECHA_PAGO"], "first due")
    if native_creation_override.get("fixed_emi_source") == "reviewed-active-import-cardinality-amount":
        if not schedule:
            quarantines.append("native_creation_override_missing_source_schedule")
        else:
            first_source_core_installment = (
                _amount(schedule[0].get("MONTO_CAPITAL"))
                + _amount(schedule[0].get("MONTO_INTERES"))
            )
            expected_first_source_core_installment = _amount(
                native_creation_override.get("expected_first_source_core_installment")
            )
            staging_emi = _amount(native_creation_override.get("fixed_emi_amount"))
            if first_source_core_installment != expected_first_source_core_installment:
                quarantines.append("native_creation_override_first_source_installment_changed")
            elif staging_emi <= first_source_core_installment:
                quarantines.append("native_creation_override_invalid_first_source_installment")
            else:
                application_payload["fixedEmiAmount"] = format(staging_emi, "f")
    staff_assignment = {
        "client_id": int(client["id"]) if client else None,
        "arissto_company_id": _clean(loan.get("company_id")) or None,
        "arissto_promoter_person_id": _clean(loan.get("promoter_id")) or None,
        "arissto_account_executive_person_id": _clean(loan.get("account_executive_id")) or None,
        "arissto_collections_manager_person_id": _clean(loan.get("collections_manager_id")) or None,
        "promoter_staff_id": int(staff_by_role["promoter"]["id"]) if staff_by_role["promoter"] else None,
        "account_executive_staff_id": int(staff_by_role["account_executive"]["id"])
        if staff_by_role["account_executive"] else None,
        "collections_manager_staff_id": int(staff_by_role["collections_manager"]["id"])
        if staff_by_role["collections_manager"] else None,
    }
    mora_snapshot = loan.get("_mora_cutover_snapshot") or loan
    mora_terms = {
        "monthly_rate_percent": format(_amount(mora_snapshot.get("INTERES_MORA_APROBADO")), "f"),
        "grace_days": int(loan.get("DIAS_GRACIA") or 0),
        "last_source_mora_payment_on": (
            _iso_date(mora_snapshot["FECHA_ULTIMO_PAGOMOR"], "last mora payment")
            if mora_snapshot.get("FECHA_ULTIMO_PAGOMOR") else None
        ),
        "fineract_starts_on": migration_cutover_date,
        "source_mora_balance": format(_amount(mora_snapshot.get("SALDO_MORA")), "f"),
    }

    refinance = None
    if refinance_incoming and "multi_predecessor_refinance_inconsistent_liquidation" not in quarantines:
        settlements = []
        for link in sorted(refinance_incoming, key=lambda value: int(value["old_credit_id"])):
            predecessor_id = int(link["old_credit_id"])
            post_payoff_state = link.get("predecessor_post_payoff_state")
            later_payment_count = int(link.get("later_posted_payment_count") or 0)
            if later_payment_count and post_payoff_state is None:
                quarantines.append(f"refinance_post_payoff_state_missing:{predecessor_id}")
            elif later_payment_count and int(post_payoff_state) != 1:
                quarantines.append(f"refinance_payment_after_closed_payoff:{predecessor_id}")
            partial_paydown = post_payoff_state is not None and int(post_payoff_state) == 1 and (
                later_payment_count > 0
                or (
                    int(link.get("predecessor_current_state") or -1) == 1
                    and _amount(link.get("predecessor_current_balance")) > Decimal("0.01")
                )
            )
            predecessor_external_id = contract.raw["identity"]["loan_external_id"].format(
                ID_CREDITO=predecessor_id
            )
            existing_predecessor = target.get("loans", {}).get(predecessor_external_id)
            settlement = {
            "predecessor_source_key": str(predecessor_id),
            "predecessor_external_id": predecessor_external_id,
            "payoff_external_id": contract.raw["identity"]["movement_external_id"].format(
                ID_MOVIMIENTO_CARTERA=_clean(link["payoff_movement_id"])
            ),
            "payoff_amount": format(_amount(link["payoff_amount"]), "f"),
            "payoff_date": _iso_date(link["payoff_date"], "refinance payoff"),
            "predecessor_source_terminal_state": int(link.get("predecessor_current_state") or -1),
            "predecessor_source_terminal_balance": format(
                _amount(link.get("predecessor_current_balance")), "f"
            ),
            "later_posted_payment_count": later_payment_count,
            "payoff_allocation": {
                "principal": format(_amount(link.get("payoff_principal")), "f"),
                "interest": format(_amount(link.get("payoff_interest")), "f"),
                "fee": format(_amount(link.get("payoff_fee")), "f"),
                "penalty": format(_amount(link.get("payoff_penalty")), "f"),
            },
            "settlement_type": (
                "PARTIAL_PAYDOWN" if partial_paydown else "FULL_CLOSE"
            ),
            "adjustment_external_id": contract.raw["identity"]["refinance_adjustment_external_id"].format(
                OLD_ID_CREDITO=predecessor_id, NEW_ID_CREDITO=loan_id
            ),
            "final_adjustment_external_id": contract.raw["identity"]["refinance_final_adjustment_external_id"].format(
                OLD_ID_CREDITO=predecessor_id, NEW_ID_CREDITO=loan_id
            ),
            }
            successor_external_id = contract.raw["identity"]["loan_external_id"].format(
                ID_CREDITO=loan_id
            )
            target_settlement = target.get("refinancing_settlements", {}).get(
                successor_external_id, {}
            ).get(predecessor_external_id)
            target_matches = _target_refinance_settlement_matches(settlement, target_settlement)
            existing_successor = target.get("loans", {}).get(successor_external_id)
            if (
                existing_successor is not None
                and int(existing_successor.get("status") or -1) in {300, 600, 601, 602, 700}
                and not target_matches
            ):
                quarantines.append(f"historical_refinance_chain_rebuild_required:{predecessor_id}")
            if (
                partial_paydown
                and existing_predecessor is not None
                and int(existing_predecessor.get("status") or -1) in {600, 601, 602, 700}
                and not target_matches
            ):
                quarantines.append(
                    f"historical_partial_paydown_closed_later_requires_chain_replay:{predecessor_id}"
                )
            if (
                partial_paydown
                and existing_predecessor is not None
                and not target_matches
                and (existing_predecessor.get("latest_source_transaction_date") or "")
                > settlement["payoff_date"]
            ):
                if (
                    int(existing_predecessor.get("status") or -1) == 300
                    and (existing_successor is None or int(existing_successor.get("status") or -1) in {100, 200})
                ):
                    settlement["requires_historical_insert"] = True
                else:
                    quarantines.append(
                        f"historical_partial_paydown_target_ahead_of_unposted_settlement:{predecessor_id}"
                    )
            if str(link.get("same_owner")) in {"0", "False", "false"}:
                settlement["legacy_cross_client_evidence"] = {
                    "authorization_basis": "LEGACY_SOURCE_LIQUIDATION",
                    "source_system": "ARISSTO",
                    "source_liquidation_id": _clean(link.get("liquidation_id")),
                    "source_payoff_movement_id": _clean(link.get("payoff_movement_id")),
                    "source_operator_id": _clean(link.get("liquidation_operator_id")),
                    "source_payoff_date": _iso_date(link.get("payoff_date"), "refinance payoff"),
                }
                if any(not value for value in settlement["legacy_cross_client_evidence"].values()):
                    quarantines.append(
                        f"cross_client_refinance_incomplete_source_evidence:{predecessor_id}"
                    )
            payoff_insurance_details = link.get("payoff_insurance_details") or []
            payoff_fee = _amount(settlement["payoff_allocation"]["fee"])
            payoff_insurance_total = sum(
                (_amount(detail.get("MONTO_COBRADO")) for detail in payoff_insurance_details),
                Decimal("0.00"),
            )
            if abs(payoff_fee - payoff_insurance_total) > Decimal("0.01"):
                quarantines.append(
                    f"refinance_payoff_insurance_detail_mismatch:{_clean(link['payoff_movement_id'])}"
                )
            if payoff_insurance_details:
                settlement["historical_insurance_charges"] = [
                {
                    "source_charge_id": _clean(detail.get("ID_RECARGO_CARTERA")),
                    "source_payment_id": _clean(detail.get("ID_PAGOS")),
                    "external_id": contract.raw["identity"]["insurance_charge_external_id"].format(
                        ID_RECARGO_CARTERA=_clean(detail.get("ID_RECARGO_CARTERA")),
                        ID_MOVIMIENTO_CARTERA=_clean(link["payoff_movement_id"]),
                        ID_PAGOS=_clean(detail.get("ID_PAGOS")),
                    ),
                    "charge_id": int(target["resources"]["historical_debt_insurance_charge_id"]),
                    "amount": format(_amount(detail.get("MONTO_COBRADO")), "f"),
                    "due_date": _iso_date(link["payoff_date"], "payoff_date"),
                }
                for detail in payoff_insurance_details
                ]
            if _amount(settlement["payoff_allocation"]["penalty"]) > 0:
                settlement["penalty_charge_external_id"] = f"{settlement['payoff_external_id']}:PENALTY"
                settlement["penalty_charge_id"] = int(target["resources"]["historical_penalty_charge_id"])
            settlements.append(settlement)
        disbursement_external_id = contract.raw["identity"]["movement_external_id"].format(
            ID_MOVIMIENTO_CARTERA=_clean(refinance_incoming[0]["disbursement_movement_id"])
        )
        for settlement in settlements:
            settlement["transfer_external_id"] = (
                f"{disbursement_external_id}:REFINANCE:{settlement['predecessor_source_key']}"
            )
        historical_insert = any(settlement.get("requires_historical_insert") for settlement in settlements)
        if historical_insert:
            for settlement in settlements:
                predecessor = target.get("loans", {}).get(settlement["predecessor_external_id"]) or {}
                settlement["expected_later_transactions"] = [
                    row for row in predecessor.get("native_transactions") or []
                    if row["date"] >= settlement["payoff_date"]
                ]
                if (
                    settlement.get("requires_historical_insert")
                    and not settlement["expected_later_transactions"]
                ):
                    quarantines.append(
                        "historical_refinance_target_history_missing:"
                        f"{settlement['predecessor_source_key']}"
                    )
        refinance = {
            "operation_type": "SINGLE_REFINANCE" if len(settlements) == 1 else "CONSOLIDATION",
            "disbursement_external_id": disbursement_external_id,
            "settlements": settlements,
            "classification": "native_fineract_refinancing_with_source_exact_component_bridge",
            "settlement_classifier": "historical-post-payoff-state-v2",
            "historical_insert_repair": historical_insert,
        }
        if len(settlements) == 1:
            # Preserve the frozen-plan shape accepted by older recovery and reporting code.
            refinance.update(settlements[0])
            refinance["topup_transfer_external_id"] = settlements[0]["transfer_external_id"]
        # Cross-client historical settlements are attached only by the
        # permission-gated source-exact disbursement command. Keeping them out
        # of the application payload preserves the ordinary same-client rule.
        closing_settlements = [
            settlement for settlement in settlements
            if settlement.get("settlement_type", "FULL_CLOSE") == "FULL_CLOSE"
        ]
        if not closing_settlements:
            quarantines.append("refinance_without_full_close_settlement")
        elif not any(
            settlement.get("legacy_cross_client_evidence") for settlement in closing_settlements
        ):
            application_payload["isTopup"] = True

    normalized_schedule = [{
        "number": int(row["NO_CUOTA"]),
        "due_date": _iso_date(row["FECHA_PAGO"], "FECHA_PAGO"),
        "principal": format(_amount(row.get("MONTO_CAPITAL")), "f"),
        "interest": format(_amount(row.get("MONTO_INTERES")), "f"),
        "other": format(_amount(row.get("MONTO_OTROS")), "f"),
    } for row in schedule]
    schedule_exception = contract.raw["historical_schedule_exceptions"].get(line_id) or {}
    reviewed_schedule_exception = (
        loan_id in {int(value) for value in schedule_exception.get("source_loan_ids", [])}
        and schedule_exception.get("plan_behavior") == "accept-native-schedule"
    )
    reference_only_schedules = contract.raw["historical_reference_only_schedules"]
    reference_only_schedule = reference_only_schedules.get(str(loan_id)) or {}
    closed_refinance_reference = reference_only_schedules.get(
        "closed-refinance-predecessors"
    ) or {}
    if loan_id in {
        int(value) for value in closed_refinance_reference.get("source_loan_ids", [])
    }:
        reference_only_schedule = closed_refinance_reference
    reference_only_classification = reference_only_schedule.get("classification")
    reference_only_signature_matches = True
    if reference_only_classification == "closed-zero-principal-schedule-with-exact-lifecycle":
        lifecycle_principal = sum(
            (_amount(event.get("allocation", {}).get("principal")) for event in events
             if event.get("role") != "disbursement"),
            Decimal("0.00"),
        )
        reference_only_signature_matches = bool(
            _clean(loan.get("source_state")) == "3"
            and principal > 0
            and normalized_schedule
            and all(_amount(period.get("principal")) == 0 for period in normalized_schedule)
            and any(_amount(period.get("interest")) > 0 for period in normalized_schedule)
            and sum(1 for event in events if event.get("role") == "disbursement") == 1
            and sum(1 for event in events if event.get("role") == "native-refinance-payoff") == 1
            and lifecycle_principal == principal
        )
        if not reference_only_signature_matches:
            quarantines.append(
                "historical_reference_schedule_signature_mismatch:"
                "closed-zero-principal-schedule-with-exact-lifecycle"
            )
    elif reference_only_classification == "closed-refinance-predecessor-historical-schedule":
        schedule_numbers = [period["number"] for period in normalized_schedule]
        lifecycle_principal = sum(
            (
                -_amount(event.get("allocation", {}).get("principal"))
                if event.get("role") == "repayment-reversal"
                else _amount(event.get("allocation", {}).get("principal"))
            )
            for event in events
            if event.get("role") != "disbursement"
        )
        reference_only_signature_matches = bool(
            _clean(loan.get("source_state")) == "3"
            and principal > 0
            and normalized_schedule
            and sum(
                (_amount(period.get("principal")) for period in normalized_schedule),
                Decimal("0.00"),
            ) == principal
            and schedule_numbers == list(range(1, len(normalized_schedule) + 1))
            and all(
                current["due_date"] > previous["due_date"]
                for previous, current in zip(normalized_schedule, normalized_schedule[1:])
            )
            and all(
                row.get("ID_REESTRUCTURACION") is None
                and int(row.get("CUOTA_DIFERIDA") or 0) == 0
                for row in schedule
            )
            and sum(1 for event in events if event.get("role") == "disbursement") == 1
            and sum(1 for event in events if event.get("role") == "native-refinance-payoff") == 1
            and lifecycle_principal == principal
            and _amount(loan.get("ULTIMO_SALDO")) == 0
            and _amount(loan.get("SALDO_TOTAL")) == 0
        )
        if not reference_only_signature_matches:
            quarantines.append(
                "historical_reference_schedule_signature_mismatch:"
                "closed-refinance-predecessor-historical-schedule"
            )
    elif reference_only_classification == "terminal-zero-core-charge-only-row":
        terminal_period = normalized_schedule[-1] if normalized_schedule else None
        zero_core_periods = [
            period for period in normalized_schedule
            if _amount(period.get("principal")) == 0 and _amount(period.get("interest")) == 0
        ]
        schedule_numbers = [period["number"] for period in normalized_schedule]
        reference_only_signature_matches = bool(
            len(normalized_schedule) >= 2
            and terminal_period is not None
            and zero_core_periods == [terminal_period]
            and _amount(terminal_period.get("other")) > 0
            and _amount(schedule[-1].get("MONTO_APORTACION")) == 0
            and sum(
                (_amount(period.get("principal")) for period in normalized_schedule[:-1]),
                Decimal("0.00"),
            ) == principal
            and schedule_numbers == list(range(1, len(normalized_schedule) + 1))
            and all(
                current["due_date"] > previous["due_date"]
                for previous, current in zip(normalized_schedule, normalized_schedule[1:])
            )
            and all(
                row.get("ID_REESTRUCTURACION") is None
                and int(row.get("CUOTA_DIFERIDA") or 0) == 0
                for row in schedule
            )
        )
        if not reference_only_signature_matches:
            quarantines.append(
                "historical_reference_schedule_signature_mismatch:"
                "terminal-zero-core-charge-only-row"
            )
    reviewed_reference_only_schedule = (
        reference_only_schedule.get("plan_behavior") == "accept-native-schedule"
        and reference_only_signature_matches
    )
    active_manual_import = contract.raw["active_manual_schedule_imports"].get(str(loan_id)) or {}
    active_manual_import_policy = None
    effective_schedule = normalized_schedule
    source_schedule_provenance = None
    same_day_terminal_aggregation = None
    if active_manual_import:
        schedule_numbers = [period["number"] for period in normalized_schedule]
        terminal_zero_core_charge_only = bool(
            active_manual_import.get("terminal_zero_core_charge_only_row")
        )
        terminal_period = normalized_schedule[-1] if normalized_schedule else None
        terminal_signature_matches = not terminal_zero_core_charge_only or bool(
            terminal_period is not None
            and _amount(terminal_period.get("principal")) == 0
            and _amount(terminal_period.get("interest")) == 0
            and _amount(terminal_period.get("other")) > 0
            and _amount(schedule[-1].get("MONTO_APORTACION")) == 0
            and all(
                _amount(period.get("principal")) > 0 or _amount(period.get("interest")) > 0
                for period in normalized_schedule[:-1]
            )
        )
        active_manual_signature_matches = bool(
            active_manual_import.get("classification") == "reviewed-active-manual-schedule-import"
            and line_id == active_manual_import.get("expected_line_id")
            and _clean(loan.get("source_state")) == active_manual_import.get("expected_source_state")
            and int(schedule_adjustment_summary.get("adjustment_count") or 0)
            == int(active_manual_import.get("expected_adjustment_count") or 0)
            and len(normalized_schedule) == int(active_manual_import.get("expected_schedule_rows") or 0)
            and schedule_numbers == list(range(1, len(normalized_schedule) + 1))
            and all(
                current["due_date"] > previous["due_date"]
                for previous, current in zip(normalized_schedule, normalized_schedule[1:])
            )
            and all(int(row.get("CUOTA_DIFERIDA") or 0) == 0 for row in schedule)
            and terminal_signature_matches
            and sum(
                (_amount(period.get("principal")) for period in normalized_schedule),
                Decimal("0.00"),
            ) == principal
        )
        if active_manual_signature_matches:
            if terminal_zero_core_charge_only:
                effective_schedule = normalized_schedule[:-1]
                source_schedule_provenance = normalized_schedule
                loan_term, repay_every, frequency_type = _frequency_terms(
                    int(loan.get("ID_FRECUENCIA") or 0), len(effective_schedule),
                )
                application_payload.update({
                    "loanTermFrequency": loan_term,
                    "loanTermFrequencyType": frequency_type,
                    "numberOfRepayments": len(effective_schedule),
                    "repaymentEvery": repay_every,
                    "repaymentFrequencyType": frequency_type,
                })
            active_manual_import_policy = {
                **active_manual_import,
                "contractual_schedule_start_date": _iso_date(
                    loan.get("FECHA_OTORGAMIENTO"), "loan origin",
                ),
            }
        else:
            quarantines.append("active_manual_schedule_import_signature_mismatch")
    if not active_manual_import and len(normalized_schedule) >= 2:
        previous_period, terminal_period = normalized_schedule[-2:]
        schedule_numbers = [period["number"] for period in normalized_schedule]
        source_state = _clean(loan.get("source_state"))
        lifecycle_principal = sum(
            (
                -_amount(event.get("allocation", {}).get("principal"))
                if event.get("role") == "repayment-reversal"
                else _amount(event.get("allocation", {}).get("principal"))
            )
            for event in events
            if event.get("role") != "disbursement"
        )
        refinance_payoffs = [
            event for event in events if event.get("role") == "native-refinance-payoff"
        ]
        closed_refinance_signature = bool(
            source_state == "3"
            and sum(1 for event in events if event.get("role") == "disbursement") == 1
            and len(refinance_payoffs) == 1
            and events[-1] == refinance_payoffs[0]
            and refinance_payoffs[0].get("successor_source_key")
            and lifecycle_principal == principal
            and all(
                _amount(loan.get(field)) == 0
                for field in (
                    "ULTIMO_SALDO", "SALDO_INTERES", "SALDO_INTERES_PENDIENTE",
                    "SALDO_MORA", "SALDO_SEGURO", "SALDO_RECARGOS", "SALDO_CXC",
                    "SALDO_TOTAL",
                )
            )
        )
        terminal_same_day_signature = bool(
            (source_state == "1" or closed_refinance_signature)
            and terminal_period["due_date"] == previous_period["due_date"]
            and _amount(terminal_period.get("principal")) > 0
            and _amount(terminal_period.get("interest")) == 0
            and _amount(terminal_period.get("other")) == 0
            and _amount(schedule[-1].get("MONTO_APORTACION")) == 0
            and schedule[-1].get("ID_REESTRUCTURACION") is None
            and int(schedule[-1].get("CUOTA_DIFERIDA") or 0) == 0
            and schedule_numbers == list(range(1, len(normalized_schedule) + 1))
            and all(
                current["due_date"] > previous["due_date"]
                for previous, current in zip(normalized_schedule[:-2], normalized_schedule[1:-1])
            )
        )
        if terminal_same_day_signature:
            merged_period = {
                **previous_period,
                "principal": format(
                    _amount(previous_period.get("principal"))
                    + _amount(terminal_period.get("principal")),
                    "f",
                ),
                "interest": format(
                    _amount(previous_period.get("interest"))
                    + _amount(terminal_period.get("interest")),
                    "f",
                ),
                "other": format(
                    _amount(previous_period.get("other"))
                    + _amount(terminal_period.get("other")),
                    "f",
                ),
            }
            effective_schedule = [*normalized_schedule[:-2], merged_period]
            source_schedule_provenance = normalized_schedule
            same_day_terminal_aggregation = {
                "classification": "source-exact-same-day-terminal-aggregation",
                "source_state": source_state,
                "closed_refinance_signature": closed_refinance_signature,
                "source_installments": [previous_period["number"], terminal_period["number"]],
                "target_installment": merged_period["number"],
                "due_date": merged_period["due_date"],
            }
    # A regenerated source plan can describe only the remaining principal. Keep
    # the historical paid principal in one explicit target period, then import
    # every current Arissto installment without recalculating its components.
    terminal_interest_offset = None
    if (int(schedule_adjustment_summary.get("adjustment_count") or 0) > 0
            and _clean(loan.get("source_state")) == "1"
            and not reviewed_schedule_exception and not reviewed_reference_only_schedule and not active_manual_import
            and Decimal("0.00") < sum((_amount(r.get("principal")) for r in effective_schedule), Decimal("0.00")) < principal):
        netted = _net_terminal_interest_offset(effective_schedule)
        if netted is not None:
            source_schedule_provenance = normalized_schedule
            effective_schedule, terminal_interest_offset = netted
    remaining_schedule_policy = None
    current_schedule_principal = sum(
        (_amount(row.get("principal")) for row in effective_schedule), Decimal("0.00")
    )
    if (
        Decimal("0.00") < current_schedule_principal < principal and effective_schedule
        and not reviewed_schedule_exception and not reviewed_reference_only_schedule
        and not active_manual_import
        and all(current["due_date"] > previous["due_date"]
                for previous, current in zip(effective_schedule, effective_schedule[1:]))
    ):
        first_due = date.fromisoformat(effective_schedule[0]["due_date"])
        bridge_due = first_due - timedelta(days=1)
        principal_paid = sum(
            (-_amount(event.get("allocation", {}).get("principal"))
             if event["role"] == "repayment-reversal" else
             _amount(event.get("allocation", {}).get("principal")))
            for event in events
            if event["role"] in {
                "repayment", "adjusted-repayment", "mobile-collection-repayment",
                "repayment-reversal", "source-exact-component-reallocation", "native-refinance-payoff",
            }
        )
        interest_paid = sum(
            (-_amount(event.get("allocation", {}).get("interest"))
             if event["role"] == "repayment-reversal" else
             _amount(event.get("allocation", {}).get("interest")))
            for event in events
            if event["role"] in {
                "repayment", "adjusted-repayment", "mobile-collection-repayment",
                "repayment-reversal", "source-exact-component-reallocation", "native-refinance-payoff",
            }
        )
        bridge_principal = principal - current_schedule_principal
        source_state = _clean(loan.get("source_state"))
        expected_principal = _amount(loan.get("ULTIMO_SALDO"))
        # An adjustment can replace the remaining plan before later payments.
        # Use source adjustment rows and movement creation timestamps rather
        # than a loan-ID list to prove the historical/ongoing split.
        reviewed_post_adjustment = False
        adjustment_proof = None
        candidate_adjustments = []
        adjustments = sorted(
            schedule_adjustment_summary.get("adjustments") or [],
            key=lambda row: (row.get("DT_CREO") or datetime.min,
                             int(row["ID_REESTRUCTURACION"])),
        )
        if adjustments:
            latest = adjustments[-1]
            latest_at = latest.get("DT_CREO")
            archived_latest = (schedule_adjustment_summary.get("archived_schedules") or {}).get(
                str(latest["ID_REESTRUCTURACION"]),
            ) or []
            archived_matches = not archived_latest or (
                _adjustment_schedule_signature(archived_latest, ignore_zero_due_dates=True)
                == _adjustment_schedule_signature(schedule, ignore_zero_due_dates=True)
            )
            if (
                isinstance(latest_at, datetime)
                and _amount(latest.get("MONTO_REESTRUCTURADO")) == current_schedule_principal
                and int(schedule_adjustment_summary.get("adjustment_count") or 0) == len(adjustments)
                and archived_matches
            ):
                candidate_adjustments.append((latest_at, {
                    "classification": "source-adjustment-remaining-schedule",
                    "anchor_adjustment_id": int(latest["ID_REESTRUCTURACION"]),
                    "adjustment_created_at": latest_at.isoformat(),
                    "current_schedule_hash": _stable_hash(_adjustment_schedule_signature(schedule)),
                }))
        candidate_adjustments.extend(
            _repeated_schedule_adjustment_candidates(
                schedule_adjustment_summary, schedule, current_schedule_principal,
            )
        )
        # Some source adjustments archive the superseded full-principal plan,
        # while the live plan starts with only the unpaid principal. The archive
        # cannot be compared row-for-row to its replacement. Require the latest
        # adjustment, its dated archive, and the exact payment split below.
        if adjustments and len(adjustments) == int(schedule_adjustment_summary.get("adjustment_count") or 0):
            latest = adjustments[-1]
            latest_at = latest.get("DT_CREO")
            archived_latest = (schedule_adjustment_summary.get("archived_schedules") or {}).get(
                str(latest["ID_REESTRUCTURACION"]),
            ) or []
            archived_principal = sum(
                (_amount(row.get("MONTO_CAPITAL")) for row in archived_latest), Decimal("0.00")
            )
            archived_signature = _adjustment_schedule_signature(archived_latest)
            current_signature = _adjustment_schedule_signature(schedule)
            # A revised-principal archive may differ only in the final due date
            # and interest. Any changed principal or earlier installment stays
            # quarantined until its source history is explained.
            terminal_revision = bool(
                archived_principal == current_schedule_principal
                and len(archived_signature) == len(current_signature)
                and len(current_signature) > 0
                and archived_signature[:-1] == current_signature[:-1]
                and archived_signature[-1][0] == current_signature[-1][0]
                and archived_signature[-1][2] == current_signature[-1][2]
                and archived_signature[-1][4:] == current_signature[-1][4:]
            )
            archive_provenance = (
                "superseded-full-principal"
                if archived_principal == principal and archived_principal > current_schedule_principal
                else "terminal-date-interest-revision" if terminal_revision else None
            )
            reported_amount = latest.get("MONTO_REESTRUCTURADO")
            if (
                isinstance(latest_at, datetime)
                and latest_at.date() <= first_due
                and archived_latest
                and archive_provenance
                and not any(created_at == latest_at for created_at, _ in candidate_adjustments)
                and (reported_amount is None
                     or _amount(reported_amount) == current_schedule_principal)
            ):
                candidate_adjustments.append((latest_at, {
                    "classification": "source-adjustment-temporal-remaining-schedule",
                    "anchor_adjustment_id": int(latest["ID_REESTRUCTURACION"]),
                    "adjustment_created_at": latest_at.isoformat(),
                    "archive_provenance": archive_provenance,
                    "archived_schedule_hash": _stable_hash(archived_signature),
                    "current_schedule_hash": _stable_hash(current_signature),
                }))
        # The first real replacement can precede later schedule edits. Prove
        # its full-principal archive and then the exact dated paid/unpaid split;
        # later edits need not repeat obsolete interest or installment dates.
        archived_by_adjustment = schedule_adjustment_summary.get("archived_schedules") or {}
        if len(adjustments) == int(schedule_adjustment_summary.get("adjustment_count") or 0):
            for index, anchor in enumerate(adjustments):
                created = anchor.get("DT_CREO")
                archived = archived_by_adjustment.get(str(anchor["ID_REESTRUCTURACION"])) or []
                if (not isinstance(created, datetime) or created.date() > first_due or not archived
                        or sum((_amount(row.get("MONTO_CAPITAL")) for row in archived), Decimal("0.00")) != principal):
                    continue
                tail_archives = [archived_by_adjustment.get(str(row["ID_REESTRUCTURACION"])) or []
                                 for row in adjustments[index:]]
                if any(not rows or sum((_amount(row.get("MONTO_CAPITAL")) for row in rows), Decimal("0.00"))
                       not in {principal,current_schedule_principal} for rows in tail_archives):
                    continue
                if any(at == created for at,_ in candidate_adjustments):
                    continue
                candidate_adjustments.append((created, {
                    "classification": "source-full-archive-dated-principal-replacement",
                    "anchor_adjustment_id": int(anchor["ID_REESTRUCTURACION"]),
                    "adjustment_created_at": created.isoformat(),
                    "archive_provenance": "superseded-full-principal",
                    "archived_schedule_hash": _stable_hash(_adjustment_schedule_signature(archived)),
                    "current_schedule_hash": _stable_hash(_adjustment_schedule_signature(schedule)),
                }))
        if revision_chain is not None:
            candidate_adjustments.append((
                datetime.fromisoformat(revision_chain["adjustment_created_at"]), revision_chain,
            ))
        distinct_candidates = {}
        for created_at, proof in candidate_adjustments:
            if created_at not in distinct_candidates or proof is not None:
                distinct_candidates[created_at] = proof
        candidate_adjustments = list(distinct_candidates.items())
        if candidate_adjustments:
            movement_created_at = {
                _clean(row.get("ID_MOVIMIENTO_CARTERA")): row.get("DT_CREO")
                for row in movements
            }
            matches = []
            for adjustment_created_at, proof in candidate_adjustments:
                if not isinstance(adjustment_created_at, datetime):
                    continue
                historical_principal = Decimal("0.00")
                historical_interest = Decimal("0.00")
                historical_events = []
                later_events = []
                missing_created_at = False
                for event in events:
                    if event["role"] not in {
                        "repayment", "adjusted-repayment", "mobile-collection-repayment",
                        "repayment-reversal", "source-exact-component-reallocation", "native-refinance-payoff",
                    }:
                        continue
                    created_at = movement_created_at.get(_clean(event.get("source_movement_id")))
                    if not isinstance(created_at, datetime):
                        missing_created_at = True
                        break
                    if created_at == adjustment_created_at:
                        missing_created_at = True
                        break
                    if created_at < adjustment_created_at:
                        historical_events.append(event)
                        sign = -1 if event["role"] == "repayment-reversal" else 1
                        historical_principal += sign * _amount(event.get("allocation", {}).get("principal"))
                        historical_interest += sign * _amount(event.get("allocation", {}).get("interest"))
                    else:
                        later_events.append(event)
                if missing_created_at:
                    continue
                last_historical_date = max(
                    (event["date"] for event in historical_events
                     if event["role"] != "disbursement"), default=None,
                )
                matches_signature = (
                    bool(later_events) and historical_principal == bridge_principal
                    and last_historical_date is not None
                    and last_historical_date <= bridge_due.isoformat()
                    and all(event["date"] > last_historical_date for event in later_events
                            if event["role"] != "disbursement")
                    and historical_interest >= 0
                    and expected_principal == principal - principal_paid
                    and (source_state == "1" or
                         (source_state == "3" and principal_paid == principal))
                )
                if matches_signature:
                    matches.append((historical_interest, proof))
            # Several source revisions with no intervening cash can prove the
            # same bridge. Keep every corroborating anchor; different historical
            # interest totals remain ambiguous and are never selected by guess.
            if len(matches) > 1 and len({amount for amount, _ in matches}) == 1:
                amount, proof = matches[0]
                proof = {**(proof or {}), "corroborating_adjustment_ids": sorted({
                    candidate["anchor_adjustment_id"] for _, candidate in matches
                    if candidate and "anchor_adjustment_id" in candidate})}
                matches = [(amount, proof)]
            if len(matches) == 1:
                reviewed_post_adjustment = True
                interest_paid, adjustment_proof = matches[0]
        complete_history = (
            source_state == "1" and principal_paid == bridge_principal
            and expected_principal == current_schedule_principal
        ) or (
            source_state == "3" and principal_paid == principal
            and expected_principal == Decimal("0.00")
        )
        if (
            (complete_history or reviewed_post_adjustment) and interest_paid >= 0
            and date.fromisoformat(effective_disbursement_date) < bridge_due
            and (reviewed_post_adjustment or all(
                date.fromisoformat(event["date"]) <= bridge_due for event in events
                if event["role"] != "disbursement"))
            and [row["number"] for row in effective_schedule]
            == list(range(1, len(effective_schedule) + 1))
            and all(current["due_date"] > previous["due_date"]
                    for previous, current in zip(effective_schedule, effective_schedule[1:]))
        ):
            remaining_schedule_policy = {
                "classification": "source-exact-remaining-principal-with-historical-bridge",
                "bridge_due_date": bridge_due.isoformat(),
                "bridge_principal": format(bridge_principal, "f"),
                "bridge_interest": format(interest_paid, "f"),
            }
            if adjustment_proof is not None:
                remaining_schedule_policy["adjustment_proof"] = adjustment_proof
        elif int(schedule_adjustment_summary.get("adjustment_count") or 0) > 0:
            quarantines.append("source_exact_remaining_schedule_signature_mismatch")
    if terminal_interest_offset is not None and remaining_schedule_policy is None:
        quarantines.append("terminal_interest_offset_requires_dated_remaining_proof")
    unordered_source_schedule = any(
        current["due_date"] <= previous["due_date"]
        for previous, current in zip(effective_schedule, effective_schedule[1:])
    )
    if unordered_source_schedule and source_schedule_provenance is None:
        source_schedule_provenance = normalized_schedule
    if term_account_contract and effective_schedule:
        final_source_due = effective_schedule[-1]["due_date"]
        if final_source_due != contractual_maturity_date:
            scheduled_days = (date.fromisoformat(final_source_due)
                              - date.fromisoformat(native_expected_disbursement_date)).days
            if scheduled_days <= 0 or (scheduled_days > 366) != (term_account_contract["term_days"] > 366):
                quarantines.append("source_schedule_maturity_crosses_account_boundary")
            else:
                term_account_contract["maturity_date_policy"] = "class-equivalent-source-schedule-variance"
                term_account_contract["source_schedule_maturity_date"] = final_source_due
    compatibility_projection = None
    if (remaining_schedule_policy is not None and revision_chain is not None
            and (remaining_schedule_policy.get("adjustment_proof") or {}).get("classification")
            == "source-dated-principal-revision-chain-v1"):
        projected_count = len(effective_schedule) + 1
        compatibility_projection = {
            "policy": "dated-principal-revision-chain-v1",
            "approved_installment_count": int(application_installments or loan.get("NO_CUOTAS_APROBADO") or installment_count),
            "current_header_installment_count": int(loan.get("NO_CUOTAS_APROBADO") or installment_count),
            "current_source_installment_count": len(effective_schedule),
            "native_installment_count": projected_count,
            "original_application_date": source_submitted_date,
            "actual_refinance_date": effective_disbursement_date,
            "reviewed_contractual_origin_date": native_creation_override.get("expected_contractual_origin_date"),
            "current_contractual_origin_date": contractual_origin_date,
            "current_maturity_date": contractual_maturity_date,
            "arissto_through": (date.fromisoformat(migration_cutover_date) - timedelta(days=1)).isoformat()
                if migration_cutover_date else None,
            "fineract_starts": migration_cutover_date,
            "writer_command": "sourceExactResyncSchedule",
            "refinance_links": json.loads(json.dumps(refinance_incoming, default=_json_default)),
        }
        projected_term, _, _ = _frequency_terms(int(loan.get("ID_FRECUENCIA") or 0), projected_count)
        application_payload.update(numberOfRepayments=projected_count, loanTermFrequency=projected_term)
    reviewed_native_schedule = (
        reviewed_schedule_exception or reviewed_reference_only_schedule
        or unordered_source_schedule
    )
    lifecycle = {
        "application_payload": application_payload,
        "historical_schedule_balance_reference": historical_schedule_balance_reference,
        "after_boundary_refinance_links": json.loads(json.dumps(
            (source_lifecycle or {}).get("after_boundary_refinance_links") or [], default=_json_default)),
        "contractual_maturity_date": contractual_maturity_date,
        "term_account_contract": term_account_contract,
        "source_maturity_pending": source_maturity_pending,
        "guarantors": guarantors,
        "collaterals": collaterals,
        "staff_assignment": staff_assignment,
        "mora_terms": mora_terms,
        "mora_opening_charge_id": int(target["resources"]["historical_penalty_charge_id"]),
        "legacy_timeline": legacy_timeline,
        "first_accrual_day_policy": first_accrual_day_policy,
        "contractual_schedule_anchor_policy": contractual_anchor_policy,
        "active_manual_schedule_import_policy": active_manual_import_policy,
        "source_exact_remaining_schedule_policy": remaining_schedule_policy,
        "terminal_interest_offset": terminal_interest_offset,
        "refinance_quote_date_policy": refinance_quote_date_policy,
        "native_creation_override": native_creation_override or None,
        "approval_payload": {
            "approvedOnDate": approved_date,
            "approvedLoanAmount": format(principal, "f"),
            "expectedDisbursementDate": native_expected_disbursement_date,
            "dateFormat": "yyyy-MM-dd",
            "locale": "en",
        },
        "schedule": effective_schedule,
        "source_schedule_provenance": source_schedule_provenance,
        "same_day_terminal_aggregation": same_day_terminal_aggregation,
        "interest_recalculation_policy": HISTORICAL_REPLAY_POLICY,
        "schedule_reconciliation_policy": (
            "reviewed-manual-adjustment" if reviewed_schedule_exception
            else "historical-reference-only" if reviewed_reference_only_schedule
            else "unordered-source-schedule-dates" if unordered_source_schedule
            else "exact-source-schedule"
        ),
        "schedule_writer": (
            None if reviewed_native_schedule
            else "fineract-source-exact-active-schedule-v1"
            if same_day_terminal_aggregation is not None
            else "fineract-source-exact-remaining-schedule-v1"
            if remaining_schedule_policy is not None
            else (active_manual_import_policy or {}).get("schedule_writer")
            or native_creation_override.get("schedule_writer")
            or (
                "fineract-source-exact-active-schedule-v1"
                if contractual_anchor_policy is not None
                else "fineract-variable-installments-v1"
            )
        ),
        "events": events,
        "discarded_manual_adjustments": discarded_manual_adjustments,
        "voided_refinance_attempts": voided_refinance_attempts,
        "discarded_voided_refinance_movement_ids": sorted(
            discarded_voided_refinance_movement_ids
        ),
        "financial_reconstruction_omitted": bool(
            (source_lifecycle or {}).get("omit_financial_reconstruction")
        ),
        "refunded_unapplied_movements": refunded_unapplied_movements,
        "refinance": refinance,
        "terminal_adjustment": terminal_adjustment,
        "cutover_insurance_charge": cutover_insurance_charge,
        "recurring_insurance_charge": recurring_insurance_charge,
        "migration_cutover_date": migration_cutover_date,
        "closed_stale_insurance_residue_policy": closed_stale_insurance_residue_policy,
        "expected": {
            "source_state": _clean(mora_snapshot.get("ID_ESTADO_CARTERA", loan.get("source_state"))),
            # Historical SALDO_CAPITAL is paid capital, not outstanding. Derive
            # outstanding from the loan's disbursement and the dated paid counter.
            "principal_balance": format(
                _amount(mora_snapshot.get("MONTO_DESEMBOLSADO", loan.get("MONTO_DESEMBOLSADO"))) - _amount(mora_snapshot["SALDO_PAGADO_CAPITAL"])
                if mora_snapshot.get("SALDO_PAGADO_CAPITAL") is not None
                else _amount(loan.get("ULTIMO_SALDO")), "f"
            ),
            # SALDO_INTERES already includes the pending-interest bucket.
            # Adding SALDO_INTERES_PENDIENTE would count it twice.
            "interest_balance": format(
                _amount(mora_snapshot.get("SALDO_INTERES", loan.get("SALDO_INTERES"))), "f"
            ),
            "due_principal_balance": (
                format(_amount(mora_snapshot["SALDO_VENCIDO_CAPITAL"]), "f")
                if loan.get("_mora_cutover_snapshot") else None
            ),
            "penalty_balance": format(
                _amount(mora_snapshot.get("SALDO_MORA", loan.get("SALDO_MORA")))
                + _amount(mora_snapshot.get("SALDO_RECARGOS", loan.get("SALDO_RECARGOS"))), "f"
            ),
            "fee_balance": (
                closed_stale_insurance_residue_policy["native_fee_balance"]
                if closed_stale_insurance_residue_policy is not None
                else format(_amount(mora_snapshot.get("SALDO_SEGURO", loan.get("SALDO_SEGURO"))), "f")
            ),
            "total_outstanding": format(_amount(mora_snapshot.get("SALDO_TOTAL", loan.get("SALDO_TOTAL"))), "f"),
        },
        "reversal_pairing": {key: pairing[key] for key in (
            "pair_count", "repayment_pair_count", "disbursement_pair_count", "issues"
        )},
    }
    if compatibility_projection is not None:
        lifecycle["compatibility_projection"] = compatibility_projection
        compatibility_projection["replacement_schedule_hash"] = _source_exact_schedule_hash(
            _source_exact_installments({"lifecycle": lifecycle}))
        _validate_compatibility_projection({"lifecycle": lifecycle})
    if lifecycle.get("refinance"):
        for settlement in _refinance_settlements(lifecycle["refinance"]):
            settlement["historical_replay_policy"] = HISTORICAL_REPLAY_POLICY
    from .loan_metric_alignment import freeze as freeze_final_metrics
    lifecycle["final_metric_alignment"] = freeze_final_metrics(loan, lifecycle["expected"], target["resources"], migration_cutover_date, events)
    if lifecycle.get("refinance"):
        application_payload.pop("isTopup", None)
        application_payload.pop("loanIdToClose", None)
        application_payload.pop("loanIdsToClose", None)
        application_payload.pop("sourceExactRefinancingQuoteDate", None)
        lifecycle["approval_payload"].pop("sourceExactRefinancingQuoteDate", None)
        lifecycle["refinance_application_policy"] = "guarded-disbursement-settlements-v1"
    if refinance_quote_date_policy is not None and application_payload.get("isTopup"):
        application_payload["sourceExactRefinancingQuoteDate"] = effective_disbursement_date
        lifecycle["approval_payload"]["sourceExactRefinancingQuoteDate"] = effective_disbursement_date
    if (
        lifecycle["schedule_reconciliation_policy"] == "exact-source-schedule"
        and lifecycle["schedule_writer"] == "fineract-variable-installments-v1"
    ):
        lifecycle["source_exact_manual_fallback"] = "initial-zero-servicing-v1"
    return {
        "lifecycle": lifecycle,
        "lifecycle_hash": _stable_hash(_loan_source_hash_view(lifecycle)),
        "quarantine_reasons": sorted(set(quarantines)),
        "client_external_id": client_external_id,
        "staff_external_ids": staff_external_ids,
    }


def _proof_external_id(namespace: str, external_id: str) -> str:
    value = f"PROOF:{namespace}:{external_id}"
    if len(value) > 100:
        raise ValueError(f"Namespaced loan proof external ID exceeds 100 characters: {external_id}")
    return value


def _proof_namespace_collaterals(
    collaterals: list[dict[str, Any]], namespace: str,
) -> list[dict[str, Any]]:
    result = json.loads(json.dumps(collaterals))
    for collateral in result:
        for field in ("asset_external_id", "valuation_external_id"):
            if collateral.get(field):
                collateral[field] = _proof_external_id(namespace, collateral[field])
        asset = collateral.get("asset")
        if asset and asset.get("externalId"):
            asset["externalId"] = _proof_external_id(namespace, asset["externalId"])
        valuation = collateral.get("valuation")
        if valuation and valuation.get("externalId"):
            valuation["externalId"] = _proof_external_id(namespace, valuation["externalId"])
    return result


def _proof_namespace_lifecycle(lifecycle: dict[str, Any], namespace: str) -> dict[str, Any]:
    result = json.loads(json.dumps(lifecycle))
    result["mora_opening_charge_external_id"] = _proof_external_id(
        namespace,
        "ARISSTO:CRD-MORA-CUTOVER:"
        + result["application_payload"]["externalId"].rsplit(":", 1)[-1],
    )
    result["application_payload"]["externalId"] = _proof_external_id(
        namespace, result["application_payload"]["externalId"]
    )
    result["collaterals"] = _proof_namespace_collaterals(
        result.get("collaterals") or [], namespace,
    )
    for event in result["events"]:
        for field, value in list(event.items()):
            if field.endswith("external_id") and value:
                event[field] = _proof_external_id(namespace, value)
        for charge in event.get("historical_insurance_charges") or []:
            charge["external_id"] = _proof_external_id(namespace, charge["external_id"])
    refinance = result.get("refinance")
    if refinance:
        for field in (
            "predecessor_external_id", "payoff_external_id", "disbursement_external_id",
            "topup_transfer_external_id", "adjustment_external_id", "final_adjustment_external_id",
            "penalty_charge_external_id",
        ):
            if refinance.get(field):
                refinance[field] = _proof_external_id(namespace, refinance[field])
        for charge in refinance.get("historical_insurance_charges") or []:
            charge["external_id"] = _proof_external_id(namespace, charge["external_id"])
        for settlement in refinance.get("settlements") or []:
            for field in (
                "predecessor_external_id", "payoff_external_id", "transfer_external_id",
                "adjustment_external_id", "final_adjustment_external_id", "penalty_charge_external_id",
            ):
                if settlement.get(field):
                    settlement[field] = _proof_external_id(namespace, settlement[field])
            for charge in settlement.get("historical_insurance_charges") or []:
                charge["external_id"] = _proof_external_id(namespace, charge["external_id"])
    adjustment = result.get("terminal_adjustment")
    if adjustment and adjustment.get("external_id"):
        adjustment["external_id"] = _proof_external_id(namespace, adjustment["external_id"])
    cutover_charge = result.get("cutover_insurance_charge")
    if cutover_charge and cutover_charge.get("external_id"):
        cutover_charge["external_id"] = _proof_external_id(namespace, cutover_charge["external_id"])
    recurring_charge = result.get("recurring_insurance_charge")
    if recurring_charge and recurring_charge.get("external_id"):
        recurring_charge["external_id"] = _proof_external_id(namespace, recurring_charge["external_id"])
    return result


def _propagate_intrinsic_refinance_quarantines(
    loan_actions: list[dict[str, Any]],
) -> dict[str, str]:
    """Quarantine a whole refinance component when one source node is intrinsically unsafe."""
    by_key = {action["source_key"]: action for action in loan_actions}
    graph: dict[str, set[str]] = {key: set() for key in by_key}
    for action in loan_actions:
        for dependency in action.get("depends_on") or []:
            if dependency in by_key:
                graph[action["source_key"]].add(dependency)
                graph[dependency].add(action["source_key"])

    roots: dict[str, list[str]] = {}
    for key, action in by_key.items():
        intrinsic = [
            reason for reason in action.get("quarantine_reasons") or []
            if not str(reason).startswith("missing_target_")
        ]
        if intrinsic:
            roots[key] = intrinsic

    original_actions: dict[str, str] = {}
    for root, reasons in sorted(roots.items()):
        component = set()
        pending = [root]
        while pending:
            current = pending.pop()
            if current in component:
                continue
            component.add(current)
            pending.extend(graph[current] - component)
        if len(component) == 1 and not graph[root]:
            continue
        for key in sorted(component):
            action = by_key[key]
            markers = [
                f"refinance_chain_quarantined:{root}:{reason}" for reason in reasons
            ]
            existing_reasons = list(action.get("quarantine_reasons") or [])
            action["quarantine_reasons"] = existing_reasons + [
                marker for marker in markers if marker not in existing_reasons
            ]
            if action["action"] != "quarantine-loan":
                original_actions.setdefault(key, action["action"])
                action["action"] = "quarantine-loan"
    return original_actions


def _guard_unmapped_loan_events(
    lifecycle_action: dict[str, Any], loan: dict[str, Any],
) -> dict[str, Any]:
    freeze_events = loan.get("_source_freeze_events") or []
    if freeze_events:
        lifecycle = lifecycle_action.get("lifecycle")
        if lifecycle and lifecycle.get("financial_reconstruction_omitted"):
            # Fully voided/superseded records stay provenance only.
            lifecycle["source_freeze_events"] = freeze_events
        elif lifecycle and lifecycle["expected"]["source_state"] == "3":
            from .loan_accrual_controls import freeze as validate_history
            try:
                # Closed snapshot flags are not active handoff obligations. Keep
                # source history and chronology, without final metric controls.
                validate_history({}, lifecycle["migration_cutover_date"], freeze_events)
                lifecycle["source_freeze_events"] = freeze_events
                lifecycle["source_freeze_history_mode"] = "repaid-history-v2"
            except (ValueError, KeyError) as exc:
                lifecycle_action["quarantine_reasons"].append(str(exc))
        elif lifecycle is None or lifecycle["expected"]["source_state"] != "1":
            lifecycle_action["quarantine_reasons"] = sorted(set(
                lifecycle_action["quarantine_reasons"]
                + ["historical_source_freeze_terminal_unsupported"]
            ))
        else:
            lifecycle["source_freeze_events"] = freeze_events
        if lifecycle:
            lifecycle_action["lifecycle_hash"] = _stable_hash(_loan_source_hash_view(lifecycle))
    lifecycle = lifecycle_action.get("lifecycle")
    if lifecycle is not None and lifecycle.get("migration_cutover_date") and lifecycle["expected"]["source_state"] == "1":
        from .loan_accrual_controls import freeze as freeze_controls
        try:
            lifecycle["accrual_controls"] = freeze_controls(loan, lifecycle["migration_cutover_date"], freeze_events)
            lifecycle_action["lifecycle_hash"] = _stable_hash(_loan_source_hash_view(lifecycle))
        except ValueError as exc:
            lifecycle_action["quarantine_reasons"] = sorted(set(lifecycle_action["quarantine_reasons"] + [str(exc)]))
    if loan.get("_bounded_source_window"):
        lifecycle_action["source_window"] = loan["_bounded_source_window"]
    if loan.get("_post_cutover_source_events"):
        lifecycle_action["quarantine_reasons"] = sorted(set(
            lifecycle_action["quarantine_reasons"]
            + ["source_events_after_fineract_accounting_boundary"]
        ))
        lifecycle_action["post_cutover_source_event_counts"] = loan["_post_cutover_source_events"]
    return lifecycle_action


def compose_loan_plan(
    settings: Settings,
    contract: LoanContract,
    loans: list[dict[str, Any]],
    source_products: list[dict[str, Any]],
    target: dict[str, Any],
    readiness_blockers: list[str] | None = None,
    source_keys: list[str] | None = None,
    source_lifecycles: dict[int, dict[str, Any]] | None = None,
    proof_namespace: str | None = None,
    migration_cutover_date: str | None = None,
) -> dict[str, Any]:
    migration_cutover_date = migration_cutover_date or date.today().isoformat()
    by_line = {_clean(row["line_id"]): row for row in source_products}
    product_actions: list[dict[str, Any]] = []
    collateral_product_actions: list[dict[str, Any]] = []
    conflicts: list[str] = []
    counts: Counter[str] = Counter()
    collateral_product_dependency: str | None = None
    if any(lifecycle.get("collaterals") for lifecycle in (source_lifecycles or {}).values()):
        payload = _collateral_product_payload(contract)
        existing = target.get("collateral_product")
        action_name = "create-collateral-product" if existing is None else "unchanged-collateral-product"
        conflict = existing is not None and _collateral_product_view(existing) != _collateral_product_view(payload)
        if conflict:
            action_name = "conflict-collateral-product"
            conflicts.append("collateral-product:arissto:contract_differs")
        collateral_product_dependency = collateral_product_action_key()
        collateral_product_actions.append({
            "source_key": collateral_product_dependency,
            "entity_type": "collateral-product",
            "entity_source_key": "arissto",
            "action": action_name,
            "depends_on": [],
            "source_hash": _stable_hash(contract.raw["collateral_contract"]),
            "target_id": int(existing["id"]) if existing else None,
            "payload": payload,
            "payload_hash": _stable_hash(_collateral_product_view(payload)),
        })
        counts[action_name] += 1
    for line_id in sorted(by_line):
        source_product = by_line[line_id]
        action_key = product_action_key(line_id)
        source_hash = _stable_hash(source_product)
        payload = build_loan_product_payload(contract, source_product, target["resources"])
        existing = target["products"].get(line_id)
        crosswalk = target["crosswalks"].get(line_id)
        mismatch: list[dict[str, Any]] = []
        missing_term_roles: set[str] = set()
        mora_charge_backfill = False
        recalculation_enablement = False
        reason: str | None = None
        if existing is None:
            action = "create-product"
            if crosswalk is not None:
                action, reason = "conflict-product", "crosswalk_points_to_missing_external_id_product"
        else:
            mismatch = loan_product_conflicts(payload, existing)
            if mismatch:
                fields = {row["field"] for row in mismatch}
                missing_term_roles = {
                    row["field"] for row in mismatch
                    if row["field"] in TERM_ACCOUNT_MAPPING_PARAMETERS and row["actual"] == 0
                }
                term_reference_backfill = bool(missing_term_roles) and all(
                    row["field"] not in TERM_ACCOUNT_MAPPING_PARAMETERS or row["field"] in missing_term_roles
                    for row in mismatch
                )
                product_loan_count = target.get("product_loan_counts", {}).get(payload["externalId"])
                term_backfill_safe = product_loan_count == 0
                migration_enablement_fields = {
                    "canUseForTopup", "allowVariableInstallments", "canDefineInstallmentAmount",
                    "minimumGap", "maximumGap",
                    # Widening the rate ceiling is migration-safe: it admits
                    # frozen historical contracts without repricing existing
                    # or future loans. The reviewed envelope is still fixed in
                    # config/loans.json and compared exactly after the update.
                    "maxInterestRatePerPeriod",
                }
                numbering_code_backfill = all(
                    row["field"] != "numberingCode" or row["actual"] in (None, "")
                    for row in mismatch
                )
                source_line_name = _clean(source_product.get("line_name") or source_product.get("NOMBRE_LINEA"))
                legacy_name = f"Arissto {line_id} {source_line_name}"[:100]
                legacy_name_rename = all(
                    row["field"] != "name" or row["actual"] == legacy_name
                    for row in mismatch
                )
                mora_id = int(target["resources"]["daily_mora_charge_id"])
                insurance_id = int(target["resources"]["debt_insurance_charge_id"])
                actual_view = loan_product_contract_view(existing, planned=False)
                mora_charge_backfill = (
                    bool(fields & {"charges", "penaltyToIncomeAccountMappings"})
                    and actual_view["charges"] == [insurance_id]
                    and actual_view["penaltyToIncomeAccountMappings"] == []
                    and sorted(int(row["id"]) for row in payload["charges"]) == sorted([insurance_id, mora_id])
                )
                permitted_mora_fields = {"charges", "penaltyToIncomeAccountMappings"} if mora_charge_backfill else set()
                # Historical replay never converts existing recalculation-enabled products.
                permitted_recalculation_fields: set[str] = set()
                if (fields.issubset(migration_enablement_fields | {"numberingCode", "name"}
                                    | missing_term_roles | permitted_mora_fields | permitted_recalculation_fields)
                        and numbering_code_backfill and legacy_name_rename
                        and (not term_reference_backfill or term_backfill_safe)):
                    action, reason = "update-product", None
                else:
                    action, reason = "conflict-product", (
                        "term_account_mapping_requires_existing_loan_repair"
                        if term_reference_backfill and not term_backfill_safe
                        else "external_id_product_contract_differs"
                    )
            elif crosswalk is not None and int(crosswalk["loan_product_id"]) != int(existing["id"]):
                action, reason = "conflict-product", "crosswalk_product_identity_differs"
            elif crosswalk is not None and (
                crosswalk["source_key"] != line_id or crosswalk["line_id"] != line_id
                or crosswalk["company_id"] != _clean(source_product["company_id"])
            ):
                action, reason = "conflict-product", "crosswalk_source_identity_differs"
            else:
                action = "unchanged-product"
        repair_crosswalk = bool(
            action == "unchanged-product" and (
                crosswalk is None or crosswalk["source_hash"] != source_hash
                or crosswalk["contract_hash"] != contract.digest
            )
        )
        item = {
            "source_key": action_key,
            "entity_type": "product",
            "entity_source_key": line_id,
            "source_company_id": _clean(source_product["company_id"]),
            "action": action,
            "depends_on": [],
            "source_hash": source_hash,
            "external_id": payload["externalId"],
            "target_id": int(existing["id"]) if existing else None,
            "payload": payload,
            "payload_hash": _stable_hash(loan_product_contract_view(payload, planned=True)),
            "term_mapping_backfill": sorted(missing_term_roles) if action == "update-product" else [],
            "mora_charge_backfill": mora_charge_backfill if action == "update-product" else False,
            "recalculation_enablement": recalculation_enablement if action == "update-product" else False,
            "product_before_hash": _stable_hash(loan_product_contract_view(existing, planned=False)) if existing else None,
            "crosswalk": {
                "exists": crosswalk is not None,
                "repair_after_product_resolution": repair_crosswalk or action == "create-product",
            },
        }
        if reason:
            item["reason"] = reason
            item["conflicts"] = mismatch
            conflicts.append(f"{action_key}:{reason}")
        product_actions.append(item)
        counts[action] += 1

    product_payloads = {
        action["entity_source_key"]: action["payload"] for action in product_actions
    }
    loan_actions: list[dict[str, Any]] = []
    for loan in sorted(loans, key=lambda row: int(row["ID_CREDITO"])):
        loan_id = int(loan["ID_CREDITO"])
        line_id = _clean(loan["line_id"])
        dependency = product_action_key(line_id)
        external_id = contract.raw["identity"]["loan_external_id"].format(ID_CREDITO=loan_id)
        raw_lifecycle = (source_lifecycles or {}).get(loan_id)
        if raw_lifecycle is not None:
            lifecycle_action = _build_loan_lifecycle_action(
                contract, loan, raw_lifecycle, target, product_payloads[line_id], migration_cutover_date
            )
        else:
            lifecycle_action = {
                "lifecycle": None, "lifecycle_hash": None,
                "quarantine_reasons": ["missing_frozen_source_lifecycle"] if source_lifecycles is not None else [],
                "client_external_id": _clean(loan.get("client_source_key")), "staff_external_id": None,
            }
        lifecycle_action = _guard_unmapped_loan_events(lifecycle_action, loan)
        if (migration_cutover_date and lifecycle_action.get("lifecycle")
                and lifecycle_action["lifecycle"]["expected"]["source_state"] == "1"
                and not lifecycle_action["lifecycle"].get("final_metric_alignment")):
            lifecycle_action["quarantine_reasons"].append("missing_final_metric_source_snapshot")
        # The source guard must describe Arissto, not the local-only proof
        # identity overlay applied to the frozen writer payload below.
        source_hash = _stable_hash({
            "header": loan, "lifecycle": _loan_source_hash_view(lifecycle_action["lifecycle"]),
        })
        if proof_namespace and lifecycle_action.get("lifecycle"):
            external_id = _proof_external_id(proof_namespace, external_id)
            lifecycle_action["lifecycle"] = _proof_namespace_lifecycle(
                lifecycle_action["lifecycle"], proof_namespace
            )
            lifecycle_action["lifecycle_hash"] = _stable_hash(
                _loan_source_hash_view(lifecycle_action["lifecycle"])
            )
        existing_loan = target.get("loans", {}).get(external_id)
        action_name = "quarantine-loan" if lifecycle_action["quarantine_reasons"] else (
            "recover-loan" if existing_loan else "create-loan"
        )
        refinance_dependencies = []
        if lifecycle_action.get("lifecycle") and lifecycle_action["lifecycle"].get("refinance"):
            refinance_dependencies = [
                loan_action_key(int(settlement["predecessor_source_key"]))
                for settlement in lifecycle_action["lifecycle"]["refinance"]["settlements"]
            ]
        action = {
            "source_key": loan_action_key(loan_id),
            "entity_type": "loan",
            "entity_source_key": str(loan_id),
            "action": action_name,
            "depends_on": [dependency] + ([collateral_product_dependency] if (
                collateral_product_dependency and raw_lifecycle and raw_lifecycle.get("collaterals")
            ) else []) + refinance_dependencies,
            "product_action_key": dependency,
            "product_line_id": line_id,
            "external_id": external_id,
            "source_hash": source_hash,
            "target_id": int(existing_loan["id"]) if existing_loan else None,
            **lifecycle_action,
        }
        loan_actions.append(action)
        counts[action_name] += 1
    changed_actions = _propagate_intrinsic_refinance_quarantines(loan_actions)
    for source_key, previous_action in changed_actions.items():
        counts[previous_action] -= 1
        counts["quarantine-loan"] += 1
    actions = collateral_product_actions + product_actions + loan_actions
    action_keys = [action["source_key"] for action in actions]
    if len(action_keys) != len(set(action_keys)):
        raise RuntimeError("Loan plan action keys are not unique after namespacing")
    blockers = sorted(set(readiness_blockers or []) | set(conflicts))
    return {
        "version": 1,
        "component_alignment_plan_revision": 10,
        "historical_replay_policy": HISTORICAL_REPLAY_POLICY,
        "final_metric_alignment_revision": 2,
        "accrual_control_revision": 1,
        "source_observed_at": datetime.now(timezone.utc).isoformat(),
        "block": BLOCK,
        "target_fingerprint": settings.target.fingerprint,
        "source_fingerprint": source_fingerprint(settings.source),
        "contract_hash": contract.digest,
        "migration_cutover_date": migration_cutover_date,
        "applicable": not blockers,
        "planner_phase": "product-aware-sequential-actions",
        "writer_registered": source_lifecycles is not None,
        "product_writer_registered": True,
        "collateral_writer_registered": True,
        "loan_writer_registered": source_lifecycles is not None,
        "scope": {
            "mode": "explicit-source-keys" if source_keys else "full-block",
            "requested_source_keys": source_keys or [],
            "loan_count": len(loans),
            "required_product_lines": sorted(by_line),
            "proof_namespace": proof_namespace,
        },
        "counts": dict(counts),
        "readiness_blockers": blockers,
        "actions": actions,
    }


def build_loan_plan(
    settings: Settings, state: State, contract: LoanContract, source_keys: list[str] | None = None,
    proof_namespace: str | None = None, migration_cutover_date: str | None = None,
    *, skip_unchanged: bool = False, retain_seeded: bool = False,
) -> tuple[str, dict[str, Any]]:
    if proof_namespace:
        if settings.target.name != "local":
            raise ValueError("Loan proof namespaces are restricted to the local target")
        if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,23}", proof_namespace):
            raise ValueError("Loan proof namespace must match [a-z0-9][a-z0-9-]{0,23}")
    inspections = _plan_scope_inspections(settings, contract, source_keys)
    if migration_cutover_date is None:
        raise RuntimeError("Loans planning requires an explicit first Fineract accounting date")
    loans, source_products = extract_loan_plan_rows(settings, contract, source_keys)
    source_lifecycles = extract_loan_lifecycle_rows(settings, contract, loans)
    attach_loan_cutover_source_evidence(settings, loans, migration_cutover_date)
    bound_active_loan_histories(loans, source_lifecycles, migration_cutover_date, contract.raw["supported_transactions"])
    target = resolve_loan_product_target(settings, contract, source_products, loans, source_lifecycles)
    blockers = sorted({
        blocker
        for inspection in inspections
        for blocker in list(inspection["source_blockers"]) + list(inspection["target_blockers"])
    })
    document = compose_loan_plan(
        settings, contract, loans, source_products, target, blockers, source_keys, source_lifecycles,
        proof_namespace, migration_cutover_date,
    )
    client_keys = {
        _clean(row.get("client_source_key")) for row in loans
        if _clean(row.get("client_source_key"))
    }
    document["client_office_transfers"] = attach_pretransfer_loan_balances(
        settings, plan_client_office_transfers(
            settings, target.get("clients", {}), client_keys, require_all=not bool(source_keys),
        ),
    )
    transfer_clients = {event["client_external_id"] for event in document.get("client_office_transfers", [])}
    transfer_counts = Counter(event["client_external_id"] for event in document["client_office_transfers"])
    if document["client_office_transfers"] and source_keys:
        document["client_office_transfer_cohorts"] = extract_client_office_transfer_cohorts(
            settings, document["client_office_transfers"],
        )
        document["readiness_blockers"].extend(client_office_transfer_cohort_blockers(
            document["client_office_transfers"], document["client_office_transfer_cohorts"],
            document["actions"],
        ))
    if any(count != 1 for count in transfer_counts.values()):
        document["readiness_blockers"].append("multiple_client_office_transfers_need_review")
    for action in document["actions"]:
        if action.get("entity_type") != "loan" or action.get("client_external_id") not in transfer_clients:
            continue
        if action["action"] == "quarantine-loan":
            document["readiness_blockers"].append("transfer_client_has_quarantined_loan")
    document["readiness_blockers"].extend(
        target_client_office_transfer_blockers(settings, document["client_office_transfers"])
    )
    document["readiness_blockers"] = sorted(set(document["readiness_blockers"]))
    if document["readiness_blockers"]:
        document["applicable"] = False
    if skip_unchanged:
        _freeze_full_resync_schedule_guards(document, target)
        _mark_unchanged_mapped_loans(document, state, settings.target.fingerprint)
        _freeze_full_resync_insurance_guards(document, contract)
    if retain_seeded:
        if skip_unchanged:
            raise ValueError("Carry-forward retention cannot use full re-sync skipping")
        previous_boundary = state.cycle_metadata().get("carry_forward_old_fineract_starts")
        if not previous_boundary or previous_boundary >= str(migration_cutover_date):
            raise ValueError("Carry-forward cycle has no valid previous accounting boundary")
        previous_document = compose_loan_plan(
            settings, contract, loans, source_products, target, blockers,
            source_keys, source_lifecycles, proof_namespace, previous_boundary,
        )
        _mark_retained_seeded_loans(
            document, previous_document, state, settings.target.fingerprint,
        )
    transfer_clients = {
        event["client_external_id"] for event in document["client_office_transfers"]
    }
    transfer_actions = [
        action for action in document["actions"]
        if action.get("entity_type") == "loan"
        and action.get("client_external_id") in transfer_clients
    ]
    zero_write = {"unchanged-loan", "retained-loan"}
    if any(action["action"] in zero_write for action in transfer_actions) and not all(
        action["action"] in zero_write for action in transfer_actions
    ):
        document["readiness_blockers"] = sorted(set(
            document["readiness_blockers"] + ["mixed_retained_and_replayed_transfer_cohort"]
        ))
        document["applicable"] = False
    document["schema_signature"] = inspections[0]["schema_signature"]
    document["target_schema_signature"] = inspections[0]["target_schema_signature"]
    plan_id = state.save_plan(
        settings.target.fingerprint, BLOCK, document["source_fingerprint"], contract.digest, document
    )
    return plan_id, document


def _freeze_full_resync_schedule_guards(document: dict[str, Any], target: dict[str, Any]) -> None:
    """Authorize schedule replacement only from an immutable full re-sync plan."""
    for action in document["actions"]:
        if action.get("entity_type") != "loan" or action.get("action") != "recover-loan":
            continue
        existing = target.get("loans", {}).get(action["external_id"])
        if existing is None or int(existing.get("status") or -1) != 300:
            continue
        replacement_rows = _source_exact_installments(action)
        current_rows = existing.get("schedule") or []
        action["full_resync_schedule_guard"] = {
            "policy": "replace-and-reprocess-v1",
            "expected_target_schedule_hash": _source_exact_schedule_hash(current_rows),
            "replacement_schedule_hash": _source_exact_schedule_hash(replacement_rows),
            "expected_non_disbursement_transaction_count": int(
                existing.get("non_disbursement_transaction_count") or 0
            ),
        }


def _mark_unchanged_mapped_loans(
    document: dict[str, Any], state: State, target_fingerprint: str,
) -> None:
    """Turn exact mapped loan matches into zero-write full-resync actions."""
    for action in document["actions"]:
        if action.get("entity_type") != "loan" or action.get("action") != "recover-loan":
            continue
        mapping = state.mapping(target_fingerprint, BLOCK, action["source_key"])
        if (
            mapping
            and mapping["source_hash"] == action["source_hash"]
            and str(mapping["target_id"]) == str(action.get("target_id"))
        ):
            action["action"] = "unchanged-loan"
    document["counts"] = dict(Counter(action["action"] for action in document["actions"]))


def _mark_retained_seeded_loans(
    document: dict[str, Any], previous_document: dict[str, Any],
    state: State, target_fingerprint: str,
) -> None:
    """Bind zero-write actions to the separately proven new-cycle seed."""
    metadata = state.cycle_metadata()
    if not all(metadata.get(key) for key in (
        "carry_forward_mapping_hash", "carry_forward_retained_proof_hash",
        "carry_forward_stage_dump_sha256", "carry_forward_classification_hash",
    )):
        raise ValueError("Carry-forward cycle has no imported retention proof")
    if (metadata["carry_forward_fineract_starts"] != document["migration_cutover_date"]
            or metadata["baseline_ref"] != metadata["carry_forward_stage_dump_sha256"]):
        raise ValueError("Carry-forward loan plan boundary or seed differs")
    mappings = {
        row["source_key"]: dict(row) for row in state.conn.execute(
            "SELECT source_key,target_id,source_hash FROM mappings "
            "WHERE target_fingerprint=? AND block='loans' AND source_key LIKE 'loan:%'",
            (target_fingerprint,),
        )
    }
    if not mappings:
        raise ValueError("Carry-forward cycle has no retained loan mappings")
    product_mappings = {
        row["source_key"]: dict(row) for row in state.conn.execute(
            "SELECT source_key,target_id,source_hash FROM mappings "
            "WHERE target_fingerprint=? AND block='loans' AND source_key LIKE 'product:%'",
            (target_fingerprint,),
        )
    }
    product_actions = {
        action["source_key"]: action for action in document["actions"]
        if action.get("entity_type") == "product"
    }
    if not product_mappings or not set(product_mappings) <= set(product_actions):
        raise ValueError("Retained loan products are missing from the fresh plan")
    for key, mapping in product_mappings.items():
        action = product_actions[key]
        if (action["action"] != "unchanged-product"
                or action["source_hash"] != mapping["source_hash"]
                or str(action["target_id"]) != str(mapping["target_id"])):
            raise ValueError(f"Retained loan product changed after seed proof: {key}")
    actions = {
        action["source_key"]: action for action in document["actions"]
        if action.get("entity_type") == "loan"
    }
    if not set(mappings) <= set(actions):
        raise ValueError("A retained loan disappeared from the fresh source plan")
    previous_actions = {
        action["source_key"]: action for action in previous_document["actions"]
        if action.get("entity_type") == "loan"
    }
    for key, mapping in mappings.items():
        action = actions[key]
        previous_action = previous_actions.get(key)
        if (action["action"] != "recover-loan"
                or previous_action is None
                or previous_action["source_hash"] != mapping["source_hash"]
                or str(action["target_id"]) != str(mapping["target_id"])):
            raise ValueError(f"Retained loan changed after seed proof: {key}")
        action["action"] = "retained-loan"
        action["retained_proof_hash"] = metadata["carry_forward_retained_proof_hash"]
        action["seed_source_hash"] = mapping["source_hash"]
    for component in _refinance_components(list(actions.values())):
        retained = [action["action"] == "retained-loan" for action in component]
        if any(retained) and not all(retained):
            raise ValueError("Carry-forward refinance component mixes retained and replayed loans")
    document["carry_forward_retention"] = {
        "mapping_hash": metadata["carry_forward_mapping_hash"],
        "classification_hash": metadata["carry_forward_classification_hash"],
        "retained_proof_hash": metadata["carry_forward_retained_proof_hash"],
        "stage_dump_sha256": metadata["carry_forward_stage_dump_sha256"],
        "loan_count": len(mappings),
        "product_count": len(product_mappings),
    }
    document["counts"] = dict(Counter(action["action"] for action in document["actions"]))


def _freeze_full_resync_insurance_guards(document: dict[str, Any], contract: LoanContract) -> None:
    """Freeze the source-owned cutover charge identity for each changed loan."""
    for action in document["actions"]:
        if action.get("entity_type") == "loan" and action.get("action") == "recover-loan":
            loan_id = str(action["source_key"]).rsplit(":", 1)[-1]
            action["full_resync_insurance_guard"] = {
                "policy": "source-snapshot-rebase-v1",
                "charge_external_id": contract.raw["identity"]["insurance_cutover_charge_external_id"].format(
                    ID_CREDITO=loan_id,
                ),
            }


def _loan_apply_guard(
    settings: Settings, state: State, contract: LoanContract, plan_id: str,
    production_confirmation: str | None,
) -> tuple[dict[str, Any], dict[str, Any]]:
    plan = state.plan(plan_id)
    if plan["block"] != BLOCK:
        raise RuntimeError("Plan is not a loans plan")
    if plan["target_fingerprint"] != settings.target.fingerprint:
        raise RuntimeError("Loans plan belongs to a different target")
    if plan["source_fingerprint"] != source_fingerprint(settings.source):
        raise RuntimeError("Loans plan source fingerprint changed")
    if plan["contract_hash"] != contract.digest:
        raise RuntimeError("Loans contract changed after planning")
    if settings.target.name == "prod" and production_confirmation != settings.target.fingerprint:
        raise RuntimeError(f"Production apply requires --confirm-production {settings.target.fingerprint}")
    document = plan["document"]
    if (document.get("component_alignment_plan_revision") != 10
            or document.get("historical_replay_policy") != HISTORICAL_REPLAY_POLICY
            or document.get("final_metric_alignment_revision") != 2
            or document.get("accrual_control_revision") != 1
            or not document.get("source_observed_at")):
        raise RuntimeError("loan_plan_predates_dated_component_and_event_guards")
    for action in document.get("actions", []):
        if action.get("entity_type") == "product" and action.get("payload", {}).get("isInterestRecalculationEnabled") is not False:
            raise RuntimeError("loan_plan_product_recalculation_not_off")
        if action.get("entity_type") == "loan" and action.get("action") != "quarantine-loan":
            lifecycle = action.get("lifecycle") or {}
            if lifecycle.get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY:
                raise RuntimeError("loan_plan_historical_policy_not_off")
            if lifecycle.get("refinance") and any(
                    settlement.get("historical_replay_policy") != HISTORICAL_REPLAY_POLICY
                    for settlement in _refinance_settlements(lifecycle["refinance"])):
                raise RuntimeError("loan_plan_refinance_policy_not_off")
    if "client_office_transfers" not in document:
        raise RuntimeError("loan_plan_predates_client_office_transfer_chronology")
    retention = document.get("carry_forward_retention")
    if retention:
        metadata = state.cycle_metadata()
        if (retention.get("mapping_hash") != metadata.get("carry_forward_mapping_hash")
                or retention.get("classification_hash") != metadata.get("carry_forward_classification_hash")
                or retention.get("retained_proof_hash") != metadata.get("carry_forward_retained_proof_hash")
                or retention.get("stage_dump_sha256") != metadata.get("carry_forward_stage_dump_sha256")):
            raise RuntimeError("Carry-forward loan proof changed after planning")
        retained_actions = [action for action in document["actions"]
                            if action.get("action") == "retained-loan"]
        if len(retained_actions) != retention["loan_count"]:
            raise RuntimeError("Carry-forward retained loan count changed")
        for action in retained_actions:
            mapping = state.mapping(settings.target.fingerprint, BLOCK, action["source_key"])
            if (mapping is None or mapping["source_hash"] != action.get("seed_source_hash")
                    or str(mapping["target_id"]) != str(action["target_id"])
                    or action.get("retained_proof_hash") != retention["retained_proof_hash"]):
                raise RuntimeError(f"Carry-forward loan mapping changed: {action['source_key']}")
    if not document.get("applicable"):
        raise RuntimeError("Loans plan is not applicable")
    if document.get("client_office_transfers") and document.get("scope", {}).get("mode") != "full-block":
        frozen_cohorts = document.get("client_office_transfer_cohorts")
        if frozen_cohorts is None:
            raise RuntimeError("scoped_loan_plan_predates_client_office_transfer_cohort_proof")
        actual_cohorts = extract_client_office_transfer_cohorts(settings, document["client_office_transfers"])
        if actual_cohorts != frozen_cohorts:
            raise RuntimeError("client_office_transfer_cohort_changed_after_plan")
        if client_office_transfer_cohort_blockers(
            document["client_office_transfers"], frozen_cohorts, document["actions"],
        ):
            raise RuntimeError("scoped_client_office_transfer_cohort_incomplete")
    if not document.get("product_writer_registered"):
        raise RuntimeError("Loans plan predates the Gate 4 product writer; create a new plan")
    if not document.get("loan_writer_registered"):
        raise RuntimeError("Loans plan predates the Gate 4 lifecycle writer; create a new plan")
    if not document.get("collateral_writer_registered"):
        raise RuntimeError("Loans plan predates the collateral writer; create a new plan")
    if any(
        action.get("entity_type") == "loan"
        and (action.get("lifecycle") or {}).get("refinance")
        and (action["lifecycle"]["refinance"] or {}).get("settlement_classifier")
        != "historical-post-payoff-state-v2"
        for action in document.get("actions", [])
    ):
        raise RuntimeError("Loans plan predates the historical refinancing classifier; create a new plan")
    requested = document.get("scope", {}).get("requested_source_keys") or None
    inspections = _plan_scope_inspections(settings, contract, requested)
    blockers = sorted({
        blocker
        for inspection in inspections
        for blocker in list(inspection["source_blockers"]) + list(inspection["target_blockers"])
    })
    if blockers:
        raise RuntimeError(f"Loans destination/source readiness changed: {blockers}")
    if any(inspection["schema_signature"] != document.get("schema_signature") for inspection in inspections):
        raise RuntimeError("Loans source schema changed after planning")
    if any(
        inspection["target_schema_signature"] != document.get("target_schema_signature")
        for inspection in inspections
    ):
        raise RuntimeError("Loans destination schema changed after planning")

    loans, source_products = extract_loan_plan_rows(settings, contract, requested)
    source_lifecycles = extract_loan_lifecycle_rows(settings, contract, loans)
    attach_loan_cutover_source_evidence(settings, loans, document["migration_cutover_date"])
    bound_active_loan_histories(loans, source_lifecycles, document["migration_cutover_date"], contract.raw["supported_transactions"])
    target = resolve_loan_product_target(settings, contract, source_products, loans, source_lifecycles)
    products_by_line = {_clean(row["line_id"]): row for row in source_products}
    loans_by_id = {str(int(row["ID_CREDITO"])): row for row in loans}
    for action in document["actions"]:
        if action["entity_type"] == "collateral-product":
            current_payload = _collateral_product_payload(contract)
            if action["source_hash"] != _stable_hash(contract.raw["collateral_contract"]):
                raise RuntimeError("Collateral contract changed after planning")
            if action["payload_hash"] != _stable_hash(_collateral_product_view(current_payload)):
                raise RuntimeError("Collateral product payload changed after planning")
            current_product = target.get("collateral_product")
            if current_product is not None and _collateral_product_view(current_product) != _collateral_product_view(current_payload):
                raise RuntimeError("Collateral product target changed after planning")
        elif action["entity_type"] == "product":
            current = products_by_line.get(action["entity_source_key"])
            if current is None or _stable_hash(current) != action["source_hash"]:
                raise RuntimeError(f"Loan product source changed after planning: {action['source_key']}")
            rebuilt = build_loan_product_payload(contract, current, target["resources"])
            if _stable_hash(loan_product_contract_view(rebuilt, planned=True)) != action["payload_hash"]:
                raise RuntimeError(f"Loan product target resources changed after planning: {action['source_key']}")
            crosswalk = target["crosswalks"].get(action["entity_source_key"])
            target_product = target["products"].get(action["entity_source_key"])
            if crosswalk is not None and (
                crosswalk["source_key"] != action["entity_source_key"]
                or crosswalk["line_id"] != action["entity_source_key"]
                or crosswalk["company_id"] != action["source_company_id"]
                or target_product is None
                or int(crosswalk["loan_product_id"]) != int(target_product["id"])
            ):
                raise RuntimeError(f"Loan product crosswalk changed after planning: {action['source_key']}")
        elif action["entity_type"] == "loan":
            current = loans_by_id.get(action["entity_source_key"])
            line_id = _clean(current.get("line_id")) if current else ""
            source_product = products_by_line.get(line_id)
            rebuilt_lifecycle = _build_loan_lifecycle_action(
                contract, current, source_lifecycles.get(int(action["entity_source_key"])), target,
                build_loan_product_payload(contract, source_product, target["resources"]),
                document.get("migration_cutover_date"),
            ) if current and source_product else None
            if rebuilt_lifecycle is not None:
                rebuilt_lifecycle = _guard_unmapped_loan_events(rebuilt_lifecycle, current)
                # Repeat the planner's final-metric completeness check before
                # comparing intrinsic reasons; a frozen quarantine is not drift.
                if (document.get("migration_cutover_date") and rebuilt_lifecycle.get("lifecycle")
                        and rebuilt_lifecycle["lifecycle"]["expected"]["source_state"] == "1"
                        and not rebuilt_lifecycle["lifecycle"].get("final_metric_alignment")):
                    rebuilt_lifecycle["quarantine_reasons"].append("missing_final_metric_source_snapshot")
            # The plan may intentionally freeze a quarantine. Chain markers are
            # added after each intrinsic lifecycle is built, so compare only the
            # intrinsic reasons here and keep the frozen disposition unchanged.
            planned_intrinsic_reasons = sorted(
                reason for reason in action.get("quarantine_reasons") or []
                if not reason.startswith("refinance_chain_quarantined:")
            )
            rebuilt_reasons = sorted(
                (rebuilt_lifecycle or {}).get("quarantine_reasons") or []
            )
            if rebuilt_reasons != planned_intrinsic_reasons:
                raise RuntimeError(
                    f"Loan target or source became inapplicable after planning:"
                    f"{action['source_key']}:{','.join(rebuilt_reasons)}"
                )
            current_hash = _stable_hash({
                "header": current,
                "lifecycle": _loan_source_hash_view(rebuilt_lifecycle["lifecycle"]),
            }) if rebuilt_lifecycle else None
            if current is None or (
                current_hash != action["source_hash"]
                and not _post_boundary_only_loan_drift(
                    action["lifecycle"], rebuilt_lifecycle["lifecycle"],
                    document.get("migration_cutover_date"),
                )
            ):
                raise RuntimeError(f"Loan source changed after planning: {action['source_key']}")
            if action.get("action") == "retained-loan":
                old_cutover = state.cycle_metadata().get("carry_forward_old_fineract_starts")
                old_lifecycle = _build_loan_lifecycle_action(
                    contract, current, source_lifecycles.get(int(action["entity_source_key"])), target,
                    build_loan_product_payload(contract, source_product, target["resources"]),
                    old_cutover,
                ) if old_cutover and source_product else None
                old_hash = _stable_hash({
                    "header": current,
                    "lifecycle": _loan_source_hash_view(old_lifecycle["lifecycle"]),
                }) if old_lifecycle else None
                if old_hash != action.get("seed_source_hash"):
                    raise RuntimeError(f"Retained loan source proof changed: {action['source_key']}")
                existing = target.get("loans", {}).get(action["external_id"])
                if (existing is None or str(existing["id"]) != str(action["target_id"])
                        or int(existing.get("status") or -1) not in {600, 601, 602, 700}):
                    raise RuntimeError(f"Retained loan target changed after planning: {action['source_key']}")
            planned_refinance = (action.get("lifecycle") or {}).get("refinance") or {}
            rebuilt_refinance = ((rebuilt_lifecycle or {}).get("lifecycle") or {}).get("refinance") or {}
            if planned_refinance.get("historical_insert_repair"):
                planned_settlements = _refinance_settlements(planned_refinance)
                rebuilt_settlements = _refinance_settlements(rebuilt_refinance)
                if rebuilt_refinance.get("historical_insert_repair"):
                    planned_evidence = {
                        row["predecessor_source_key"]: row.get("expected_later_transactions") or []
                        for row in planned_settlements
                    }
                    rebuilt_evidence = {
                        row["predecessor_source_key"]: row.get("expected_later_transactions") or []
                        for row in rebuilt_settlements
                    }
                    if planned_evidence != rebuilt_evidence:
                        raise RuntimeError(
                            f"Loan historical repair target changed after planning: {action['source_key']}"
                        )
                else:
                    successor = target.get("loans", {}).get(action["external_id"]) or {}
                    target_settlements = target.get("refinancing_settlements", {}).get(
                        action["external_id"], {}
                    )
                    already_applied = int(successor.get("status") or -1) in {300, 600, 601, 602, 700} and all(
                        _target_refinance_settlement_matches(
                            row, target_settlements.get(row["predecessor_external_id"])
                        ) for row in planned_settlements
                    )
                    if not already_applied:
                        raise RuntimeError(
                            f"Loan historical repair target changed after planning: {action['source_key']}"
                        )
            guard = action.get("full_resync_schedule_guard")
            if guard:
                current_target = target.get("loans", {}).get(action["external_id"])
                if current_target is None:
                    raise RuntimeError(f"Loan target disappeared after planning: {action['source_key']}")
                current_schedule_hash = _source_exact_schedule_hash(current_target.get("schedule") or [])
                if current_schedule_hash not in {
                    guard["expected_target_schedule_hash"], guard["replacement_schedule_hash"],
                }:
                    raise RuntimeError(f"Loan target schedule changed after planning: {action['source_key']}")
                if (
                    current_schedule_hash != guard["replacement_schedule_hash"]
                    and int(current_target.get("non_disbursement_transaction_count") or 0)
                    != int(guard["expected_non_disbursement_transaction_count"])
                ):
                    raise RuntimeError(f"Loan target transactions changed after planning: {action['source_key']}")
            _, runtime_collaterals, _ = _collateral_runtime_contract(
                contract, current, source_lifecycles.get(int(action["entity_source_key"])) or {},
            )
            proof_namespace = (document.get("scope") or {}).get("proof_namespace")
            if proof_namespace:
                runtime_collaterals = _proof_namespace_collaterals(runtime_collaterals, proof_namespace)
            action["_runtime_collaterals"] = runtime_collaterals
        else:
            raise RuntimeError(f"Unsupported loans plan action type: {action.get('entity_type')}")
    return plan, target


def _selected_loan_actions(
    actions: list[dict[str, Any]], only_keys: set[str] | None,
    *, client_office_transfers: list[dict[str, Any]] | None = None,
) -> list[dict[str, Any]]:
    """Close retry roots over prerequisites, native payoffs and transfer cohorts."""
    if only_keys is None:
        return actions
    by_key = {action["source_key"]: action for action in actions}
    known_keys = set(by_key)
    unknown = sorted(set(only_keys) - known_keys)
    if unknown:
        raise RuntimeError(f"Retry keys are absent from the loans plan: {unknown}")
    explicitly_selected = set(only_keys)
    selected = set(explicitly_selected)
    # A product explicitly selected because it failed must bring its dependent
    # loans into the retry. A healthy product added only as a prerequisite of a
    # failed loan must not expand that retry to every loan sharing the product.
    selected_products = {
        key for key in explicitly_selected if by_key[key]["entity_type"] in {"product", "collateral-product"}
    }
    selected.update(
        action["source_key"] for action in actions
        if selected_products.intersection(action.get("depends_on", []))
    )
    # Keep roots distinct from discovered prerequisites. Re-selecting the
    # expanded set would promote healthy products to explicit fan-out roots.
    # Native payoff events are created by successor disbursements, not by the
    # predecessor action. Successors can add consolidation predecessors or
    # another transfer cohort: close all relationships together to a fixed point.
    transfer_clients = {
        event["client_external_id"] for event in client_office_transfers or []
    }
    changed = True
    while changed:
        previous = set(selected)
        for key in list(selected):
            action = by_key[key]
            dependencies = set(action.get("depends_on", []))
            missing = sorted(dependencies - known_keys)
            if missing:
                raise RuntimeError(f"loan_retry_dependency_action_missing:{key}:{','.join(missing)}")
            selected.update(dependencies)
            if action["entity_type"] != "loan":
                continue
            for event in (action.get("lifecycle") or {}).get("events", []):
                if event.get("role") != "native-refinance-payoff":
                    continue
                try:
                    successor = loan_action_key(event.get("successor_source_key"))
                except ValueError as exc:
                    raise RuntimeError(f"native_refinance_payoff_invalid_successor:{key}") from exc
                successor_action = by_key.get(successor)
                if successor_action is None or successor_action.get("entity_type") != "loan":
                    raise RuntimeError(f"native_refinance_payoff_successor_action_missing:{key}:{successor}")
                if key not in successor_action.get("depends_on", []):
                    raise RuntimeError(f"native_refinance_payoff_successor_dependency_missing:{key}:{successor}")
                selected.add(successor)
        selected_transfer_clients = {
            by_key[key].get("client_external_id") for key in selected
            if by_key[key]["entity_type"] == "loan"
            and by_key[key].get("client_external_id") in transfer_clients
        }
        selected.update(
            action["source_key"] for action in actions
            if action["entity_type"] == "loan"
            and action.get("client_external_id") in selected_transfer_clients
        )
        changed = selected != previous
    return [action for action in actions if action["source_key"] in selected]


def loan_retry_keys(actions: list[dict[str, Any]], run_items: list[dict[str, Any]]) -> set[str]:
    """Select failures, crash gaps, and only their blocked dependants."""
    journal = {item["source_key"]: item["status"] for item in run_items}
    selected = {
        action["source_key"] for action in actions
        if action["source_key"] not in journal or journal[action["source_key"]] == "failed"
    }
    # Native office transfers replay as one cohort. A failure marks every other
    # cohort loan blocked even when there is no direct refinance dependency, so
    # all of those blocked actions must be included in the next attempt.
    if any(item["status"] == "failed" and str(item.get("error_code") or "").startswith(
        "client_office_transfer_"
    ) for item in run_items):
        selected.update(
            item["source_key"] for item in run_items
            if item["status"] == "blocked"
            and item.get("error_code") == "client_office_transfer_cohort_failed"
        )
    # Other blocked actions are retried only when their failed or unjournaled
    # dependency is selected, avoiding unrelated quarantine chains.
    changed = True
    while changed:
        changed = False
        for action in actions:
            key = action["source_key"]
            if journal.get(key) != "blocked" or key in selected:
                continue
            if selected.intersection(action.get("depends_on", [])):
                selected.add(key)
                changed = True
    return selected


def _resolve_or_create_loan_product(
    api: FineractApi, action: dict[str, Any], planned_existing: dict[str, Any] | None,
) -> tuple[int, bool]:
    existing = _find_loan_product(api, action["external_id"])
    if existing is None and planned_existing is not None:
        # The target changed after the guard read; never recreate a product that
        # was present under this deterministic identity when the plan ran.
        raise RuntimeError("loan_product_disappeared_after_plan")
    recovered = existing is not None and action["action"] == "create-product"
    if existing is None:
        if action["action"] != "create-product":
            raise RuntimeError("unchanged_loan_product_missing_at_apply")
        result = api.request(
            "POST", "loanproducts", action["payload"],
            idempotency_key=action["external_id"],
        )
        _resource_id(result)
        existing = _find_loan_product(api, action["external_id"])
        if existing is None:
            raise RuntimeError("created_loan_product_not_recoverable_by_external_id")
    elif action["action"] == "update-product" and loan_product_conflicts(action["payload"], existing):
        current_mapping_view = loan_product_contract_view(existing, planned=False)
        if action.get("product_before_hash") and action["product_before_hash"] != _stable_hash(current_mapping_view):
            raise RuntimeError("loan_product_changed_after_enablement_plan")
        for parameter in action.get("term_mapping_backfill") or []:
            if current_mapping_view[parameter] not in {0, int(action["payload"][parameter])}:
                raise RuntimeError("loan_product_term_mapping_changed_after_plan")
        capability_payload = {
            key: action["payload"][key]
            for key in (
                "canUseForTopup", "allowVariableInstallments", "canDefineInstallmentAmount",
                "minimumGap", "maximumGap",
                "maxInterestRatePerPeriod", "numberingCode", "name",
            )
            if key in action["payload"]
        }
        for parameter in action.get("term_mapping_backfill") or []:
            if current_mapping_view[parameter] == 0:
                capability_payload[parameter] = action["payload"][parameter]
        if action.get("mora_charge_backfill"):
            expected_insurance = int(action["payload"]["charges"][0]["id"])
            if (current_mapping_view["charges"] != [expected_insurance]
                    or current_mapping_view["penaltyToIncomeAccountMappings"]):
                raise RuntimeError("loan_product_mora_prerequisite_changed_after_plan")
            capability_payload["charges"] = action["payload"]["charges"]
            capability_payload["penaltyToIncomeAccountMappings"] = action["payload"]["penaltyToIncomeAccountMappings"]
            capability_payload["currencyCode"] = action["payload"]["currencyCode"]
        if action.get("recalculation_enablement"):
            raise RuntimeError("historical_replay_cannot_enable_product_recalculation")
        capability_payload["locale"] = action["payload"].get("locale", "en")
        api.request(
            "PUT", f"loanproducts/{int(existing['id'])}", capability_payload,
            idempotency_key=_attempt_idempotency_key(
                f"{action['external_id']}:capabilities",
                _stable_hash(capability_payload),
            ),
        )
        existing = _find_loan_product(api, action["external_id"])
        if existing is None:
            raise RuntimeError("updated_loan_product_not_recoverable_by_external_id")
    conflicts = loan_product_conflicts(action["payload"], existing)
    if conflicts:
        raise RuntimeError("loan_product_contract_changed_after_plan")
    ensure_standard_loan_product_bucket(api, int(existing["id"]), action["external_id"])
    return int(existing["id"]), recovered


def _resolve_or_create_collateral_product(
    api: FineractApi, contract: LoanContract, action: dict[str, Any], planned_existing: dict[str, Any] | None,
) -> tuple[int, bool]:
    existing = _find_collateral_product(api, contract)
    if existing is None and planned_existing is not None:
        raise RuntimeError("collateral_product_disappeared_after_plan")
    recovered = existing is not None and action["action"] == "create-collateral-product"
    if existing is None:
        if action["action"] != "create-collateral-product":
            raise RuntimeError("unchanged_collateral_product_missing_at_apply")
        api.request(
            "POST", "collateral-management", action["payload"],
            idempotency_key=_attempt_idempotency_key(action["source_key"], action["source_hash"]),
        )
        existing = _find_collateral_product(api, contract)
        if existing is None:
            raise RuntimeError("created_collateral_product_not_recoverable_by_name")
    if _collateral_product_view(existing) != _collateral_product_view(action["payload"]):
        raise RuntimeError("collateral_product_contract_changed_after_plan")
    return int(existing["id"]), recovered


def _find_client_collateral_by_asset_external_id(
    api: FineractApi, client_id: int, asset_external_id: str,
) -> tuple[int, dict[str, Any]] | None:
    for client_collateral in _api_list(api.request("GET", f"clients/{client_id}/collaterals")):
        client_collateral_id = int(client_collateral["id"])
        try:
            asset = api.request("GET", f"clients/{client_id}/collaterals/{client_collateral_id}/asset")
        except FineractError as exc:
            if "(404)" in str(exc):
                continue
            raise
        if asset.get("externalId") == asset_external_id:
            return client_collateral_id, asset
    return None


def _collateral_asset_differences(expected: dict[str, Any], actual: dict[str, Any]) -> list[str]:
    differences = []
    for field in ("externalId", "assetType", "description", "ownedByClient", "ownerRelationship", "status"):
        if actual.get(field) != expected.get(field):
            differences.append(field)
    for detail_name in ("vehicle", "property"):
        expected_detail = expected.get(detail_name)
        actual_detail = actual.get(detail_name)
        if expected_detail is None:
            if actual_detail is not None:
                differences.append(detail_name)
            continue
        if actual_detail is None:
            differences.append(detail_name)
            continue
        for field, expected_value in expected_detail.items():
            actual_value = actual_detail.get(field)
            if field == "area" and (expected_value is not None or actual_value is not None):
                if _decimal_text(actual_value) != _decimal_text(expected_value):
                    differences.append(f"{detail_name}.{field}")
            elif field.endswith("Date") and (expected_value is not None or actual_value is not None):
                if _optional_iso_date(actual_value, f"target collateral {field}") != expected_value:
                    differences.append(f"{detail_name}.{field}")
            elif actual_value != expected_value:
                differences.append(f"{detail_name}.{field}")
    return differences


def _collateral_valuation_differences(expected: dict[str, Any], actual: dict[str, Any]) -> list[str]:
    differences = []
    decimal_fields = {
        "totalValue", "landValue", "constructionValue", "marketValue", "saleValue", "appraisalCost",
    }
    for field, expected_value in expected.items():
        actual_value = actual.get(field)
        if field in decimal_fields and (expected_value is not None or actual_value is not None):
            if _decimal_text(actual_value) != _decimal_text(expected_value):
                differences.append(field)
        elif field == "valuationDate" and (expected_value is not None or actual_value is not None):
            if _optional_iso_date(actual_value, "target collateral valuation") != expected_value:
                differences.append(field)
        elif actual_value != expected_value:
            differences.append(field)
    return differences


def _ensure_loan_collaterals(
    api: FineractApi, action: dict[str, Any], collateral_product_id: int | None, attempt_key: str | None,
) -> list[dict[str, Any]]:
    runtime_collaterals = action.get("_runtime_collaterals") or []
    if not runtime_collaterals:
        return []
    if collateral_product_id is None:
        raise RuntimeError("loan_collateral_product_dependency_missing")
    lifecycle = action["lifecycle"]
    client_id = int(lifecycle["application_payload"]["clientId"])
    result = []
    for collateral in runtime_collaterals:
        resolved = _find_client_collateral_by_asset_external_id(
            api, client_id, collateral["asset_external_id"],
        )
        if resolved is None:
            create_payload = {
                "quantity": "1.00",
                "collateralId": int(collateral_product_id),
                "locale": "en",
                "asset": collateral["asset"],
                "initialValuation": collateral["valuation"],
            }
            api.request(
                "POST", f"clients/{client_id}/collaterals", create_payload,
                idempotency_key=_attempt_idempotency_key(collateral["asset_external_id"], attempt_key),
            )
            resolved = _find_client_collateral_by_asset_external_id(
                api, client_id, collateral["asset_external_id"],
            )
            if resolved is None:
                raise RuntimeError(f"created_client_collateral_not_recoverable:{collateral['source_id']}")
        client_collateral_id, asset = resolved
        asset_differences = _collateral_asset_differences(collateral["asset"], asset)
        if asset_differences:
            raise RuntimeError(f"client_collateral_asset_contract_mismatch:{collateral['source_id']}")
        valuations = _api_list(api.request(
            "GET", f"clients/{client_id}/collaterals/{client_collateral_id}/valuations",
        ))
        matching = [
            value for value in valuations
            if value.get("externalId") == collateral["valuation_external_id"]
        ]
        if len(matching) != 1:
            raise RuntimeError(f"client_collateral_valuation_identity_mismatch:{collateral['source_id']}")
        valuation = matching[0]
        if _collateral_valuation_differences(collateral["valuation"], valuation):
            raise RuntimeError(f"client_collateral_valuation_contract_mismatch:{collateral['source_id']}")
        result.append({
            "clientCollateralId": client_collateral_id,
            "quantity": "1.00",
            "valuationId": int(valuation["id"]),
        })
    return result


def _find_loan(api: FineractApi, external_id: str) -> dict[str, Any] | None:
    try:
        return api.request("GET", f"loans/external-id/{external_id}", query={"associations": "all"})
    except FineractError as exc:
        if "(404)" in str(exc):
            return None
        raise


def _loan_transactions(loan: dict[str, Any]) -> list[dict[str, Any]]:
    return list(loan.get("transactions") or [])


def _active_customer_guarantor_counts(api: FineractApi, loan_id: int) -> Counter[int]:
    rows = _api_list(api.request("GET", f"loans/{loan_id}/guarantors"))
    return Counter(
        int(row["entityId"])
        for row in rows
        if bool(row.get("status"))
        and _enum_id(row.get("guarantorType")) == 1
        and row.get("entityId") is not None
    )


def _ensure_source_exact_guarantors(
    api: FineractApi,
    loan_id: int,
    expected: list[dict[str, Any]],
    loan_external_id: str,
    attempt_key: str | None,
) -> None:
    if not expected:
        return
    desired = Counter(int(row["client_id"]) for row in expected)
    actual = _active_customer_guarantor_counts(api, loan_id)
    excess = actual - desired
    if excess:
        raise RuntimeError(
            "target_guarantor_multiplicity_exceeds_source:"
            + ",".join(f"{client_id}:{count}" for client_id, count in sorted(excess.items()))
        )
    for client_id, desired_count in sorted(desired.items()):
        for occurrence in range(actual[client_id] + 1, desired_count + 1):
            identity = f"{loan_external_id}:guarantor:{client_id}:{occurrence}"
            api.request(
                "POST",
                f"loans/{loan_id}/guarantors",
                {"guarantorTypeId": 1, "entityId": client_id},
                query={"command": "sourceExactCreate"},
                idempotency_key=_attempt_idempotency_key(identity, attempt_key),
            )
    refreshed = _active_customer_guarantor_counts(api, loan_id)
    if refreshed != desired:
        raise RuntimeError(
            f"source_exact_guarantor_multiplicity_mismatch:{dict(desired)}:{dict(refreshed)}"
        )


def _transaction_by_external_id(loan: dict[str, Any], external_id: str) -> dict[str, Any] | None:
    matches = [row for row in _loan_transactions(loan) if row.get("externalId") == external_id]
    if len(matches) > 1:
        raise RuntimeError(f"duplicate_target_loan_transaction_external_id:{external_id}")
    return matches[0] if matches else None


def _loan_charge_by_external_id(loan: dict[str, Any], external_id: str) -> dict[str, Any] | None:
    matches = [row for row in list(loan.get("charges") or []) if row.get("externalId") == external_id]
    if len(matches) > 1:
        raise RuntimeError(f"duplicate_target_loan_charge_external_id:{external_id}")
    return matches[0] if matches else None


def _transaction_fee_charge_external_ids(
    loan: dict[str, Any], transaction: dict[str, Any],
) -> set[str]:
    charge_external_ids = {
        int(charge["id"]): str(charge["externalId"])
        for charge in list(loan.get("charges") or [])
        if charge.get("id") is not None and charge.get("externalId")
    }
    return {
        charge_external_ids[int(mapping["chargeId"])]
        for mapping in list(transaction.get("loanChargePaidByList") or [])
        if mapping.get("chargeId") is not None
        and int(mapping["chargeId"]) in charge_external_ids
        and _amount(mapping.get("amount")) > 0
    }


def _full_resync_cutover_insurance_events(
    loan: dict[str, Any], action: dict[str, Any],
) -> set[str]:
    """Keep existing cutover payment ownership; new events get their own source charge."""
    insurance_guard = action.get("full_resync_insurance_guard") or {}
    if (
        action.get("action") != "recover-loan"
        or insurance_guard.get("policy") != "source-snapshot-rebase-v1"
    ):
        return set()
    lifecycle = action["lifecycle"]
    cutover_external_id = insurance_guard["charge_external_id"]
    cutover_date = lifecycle.get("migration_cutover_date")
    if not cutover_date:
        return set()
    routed: set[str] = set()
    for event in lifecycle.get("events") or []:
        if (
            event.get("role") not in {"repayment", "adjusted-repayment", "mobile-collection-repayment"}
            or bool(event.get("source_reversed"))
            or str(event.get("date") or "") < str(cutover_date)
            or _amount((event.get("allocation") or {}).get("fee")) <= 0
        ):
            continue
        transaction = _transaction_by_external_id(loan, str(event["external_id"]))
        if transaction is not None and cutover_external_id in _transaction_fee_charge_external_ids(loan, transaction):
            routed.add(str(event["external_id"]))
    return routed


def _rebase_full_resync_cutover_insurance(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    guard = action.get("full_resync_insurance_guard") or {}
    if guard.get("policy") != "source-snapshot-rebase-v1":
        return loan
    lifecycle = action["lifecycle"]
    expected = _amount(lifecycle["expected"]["fee_balance"])
    external_id = guard["charge_external_id"]
    charge = _loan_charge_by_external_id(loan, external_id)
    template = lifecycle.get("cutover_insurance_charge")
    if charge is None and expected > 0:
        if template is None or template["external_id"] != external_id:
            raise RuntimeError(f"full_resync_insurance_charge_template_missing:{external_id}")
        api.request("POST", f"loans/{int(loan['id'])}/charges", {
            "chargeId": int(template["charge_id"]), "amount": template["amount"],
            "dueDate": template["due_date"], "externalId": external_id,
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        }, query={"command": "sourceExactAddCharge"},
            idempotency_key=_attempt_idempotency_key(external_id, attempt_key))
        loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
        charge = _loan_charge_by_external_id(loan, external_id)
    if charge is None:
        if expected == 0:
            return loan
        raise RuntimeError(f"full_resync_insurance_charge_not_recoverable:{external_id}")
    if _amount(charge.get("amountOutstanding")) != expected:
        api.request("POST", f"loans/{int(loan['id'])}/charges/{int(charge['id'])}", {
            "sourceSystem": "ARISSTO", "sourceOutstanding": format(expected, "f"),
        }, query={"command": "sourceExactRebaseInsurance"},
            idempotency_key=_attempt_idempotency_key(f"{external_id}:rebase:{expected}", attempt_key))
        loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
        charge = _loan_charge_by_external_id(loan, external_id)
    if charge is None or _amount(charge.get("amountOutstanding")) != expected:
        raise RuntimeError(f"full_resync_insurance_rebase_not_verified:{external_id}")
    return loan


def _verify_transaction_fee_charge(
    loan: dict[str, Any], transaction: dict[str, Any], expected_external_id: str,
) -> None:
    actual = _transaction_fee_charge_external_ids(loan, transaction)
    if actual != {expected_external_id}:
        raise RuntimeError(
            "source_exact_fee_charge_allocation_mismatch:"
            f"{transaction.get('externalId')}:{expected_external_id}:{','.join(sorted(actual))}"
        )


def _ensure_source_penalty_charge(
    api: FineractApi, loan: dict[str, Any], event: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    external_id = event["penalty_charge_external_id"]
    existing = _loan_charge_by_external_id(loan, external_id)
    if existing is None:
        api.request("POST", f"loans/{int(loan['id'])}/charges", {
            "chargeId": int(event["penalty_charge_id"]),
            "amount": event["allocation"]["penalty"],
            "dueDate": event["date"],
            "externalId": external_id,
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        }, query={"command": "sourceExactAddCharge"}, idempotency_key=_attempt_idempotency_key(external_id, attempt_key))
        loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
        existing = _loan_charge_by_external_id(loan, external_id)
    if existing is None:
        raise RuntimeError(f"created_penalty_charge_not_recoverable:{external_id}")
    if _amount(existing.get("amount")) != _amount(event["allocation"]["penalty"]):
        raise RuntimeError(f"existing_penalty_charge_amount_mismatch:{external_id}")
    return loan


def _ensure_source_mora_opening_charge(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    lifecycle = action["lifecycle"]
    terms = lifecycle["mora_terms"]
    if int((loan.get("status") or {}).get("id") or -1) != 300:
        return loan
    target_balance = _amount(terms["source_mora_balance"])
    actual_balance = _amount((loan.get("summary") or {}).get("penaltyChargesOutstanding"))
    external_id = lifecycle.get("mora_opening_charge_external_id") or (
        f"ARISSTO:CRD-MORA-CUTOVER:{action['entity_source_key']}"
    )
    existing = _loan_charge_by_external_id(loan, external_id)
    if existing is not None:
        if actual_balance != target_balance:
            raise RuntimeError(f"source_mora_opening_charge_drift:{external_id}")
        return loan
    delta = target_balance - actual_balance
    if delta < 0:
        raise RuntimeError(f"source_mora_opening_balance_exceeds_source:{external_id}")
    if delta == 0:
        return loan
    first_fineract_day = date.fromisoformat(terms["fineract_starts_on"])
    due_date = (first_fineract_day - timedelta(days=1)).isoformat()
    api.request("POST", f"loans/{int(loan['id'])}/charges", {
        "chargeId": int(lifecycle["mora_opening_charge_id"]),
        "amount": format(delta, "f"),
        "dueDate": due_date,
        "externalId": external_id,
        "dateFormat": "yyyy-MM-dd", "locale": "en",
    }, query={"command": "sourceExactAddCharge"},
        idempotency_key=_attempt_idempotency_key(external_id, attempt_key))
    loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
    if (_loan_charge_by_external_id(loan, external_id) is None
            or _amount((loan.get("summary") or {}).get("penaltyChargesOutstanding")) != target_balance):
        raise RuntimeError(f"source_mora_opening_charge_not_reconciled:{external_id}")
    return loan


def _ensure_cutover_insurance_charge(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    lifecycle = action["lifecycle"]
    template = lifecycle["cutover_insurance_charge"]

    def provision() -> dict[str, Any]:
        return _ensure_source_insurance_charges(
            api, loan, {"historical_insurance_charges": [template]}, attempt_key,
        )

    frozen = lifecycle.get("final_metric_alignment")
    if not frozen:
        return provision()
    from .loan_metric_alignment import amounts as metric_amounts

    def refuse(reason: str) -> None:
        raise RuntimeError(f"cutover_insurance_baseline_{reason}:{template['external_id']}")

    targets = metric_amounts(frozen["targets"])
    loan_id = int(loan["id"])
    currency = (loan.get("currency") or {}).get("code")
    if (not currency or loan.get("externalId") != action["external_id"] or frozen.get("revision") != 1
            or template.get("classification") != "source_insurance_cutover_outstanding"
            or int(template["charge_id"]) != int(frozen["insuranceChargeId"])
            or _amount(template["amount"]) != _amount(targets["insuranceOutstanding"])
            or (lifecycle.get("migration_cutover_date")
                and lifecycle["migration_cutover_date"] != frozen["cutoffDate"])):
        refuse("plan_identity_mismatch")
    observation = api.request("GET", f"loans/{loan_id}/migration-metrics", query={
        key: frozen[key] for key in ("cutoffDate", "insuranceChargeId", "recurringInsuranceChargeId")
    })
    version = observation.get("alignmentVersion")
    baseline_external_id = f"ARISSTO:CRD-METRICS:INS:{loan_id}"
    baseline = _loan_charge_by_external_id(loan, baseline_external_id)
    if observation.get("loanId") != loan_id or observation.get("cutoffDate") != frozen["cutoffDate"]:
        refuse("observation_identity_mismatch")
    if type(version) is int and version == 0 and observation.get("continuationReady") is False and baseline is None:
        return provision()  # Initial migration still needs its original opening charge.
    if type(version) is not int or version <= 0 or observation.get("continuationReady") is not True:
        refuse("prior_alignment_unproven")
    try:
        observed_metrics = metric_amounts(observation["metrics"])
    except (KeyError, RuntimeError) as exc:
        raise RuntimeError(f"cutover_insurance_baseline_metrics_invalid:{template['external_id']}") from exc
    if observed_metrics != targets:
        refuse("metrics_drift")
    if baseline is None:
        refuse("active_charge_missing")

    def verify_charge(charge: dict[str, Any], external_id: str, due_date: str) -> dict[str, Decimal]:
        if (charge.get("externalId") != external_id or charge.get("loanId") != loan_id
                or charge.get("externalLoanId") != action["external_id"]
                or charge.get("chargeId") != int(frozen["insuranceChargeId"])
                or charge.get("penalty") is not False
                or (charge.get("currency") or {}).get("code") != currency
                or _enum_id(charge.get("chargeTimeType")) != 2
                or _enum_id(charge.get("chargeCalculationType")) != 1
                or not charge.get("dueDate") or _iso_date(charge["dueDate"], "insurance due date") != due_date):
            refuse("charge_identity_mismatch")
        values = {}
        for key in ("amount", "amountPaid", "amountWaived", "amountWrittenOff", "amountOutstanding"):
            if charge.get(key) is None:
                refuse("charge_amount_missing")
            try:
                value = Decimal(str(charge[key]))
            except (ArithmeticError, ValueError, TypeError) as exc:
                raise RuntimeError(f"cutover_insurance_baseline_charge_amount_invalid:{template['external_id']}") from exc
            if not value.is_finite() or value < 0 or value != value.quantize(Decimal("0.01")):
                refuse("charge_amount_invalid")
            values[key] = value
        return values

    source_day = (date.fromisoformat(frozen["cutoffDate"]) - timedelta(days=1)).isoformat()
    values = verify_charge(baseline, baseline_external_id, source_day)
    if (values["amountOutstanding"] != _amount(targets["insuranceOutstanding"])
            or values["amountPaid"] > _amount(targets["insurancePaid"])
            or values["amountWaived"] != 0 or values["amountWrittenOff"] != 0
            or values["amount"] != values["amountPaid"] + values["amountOutstanding"]):
        refuse("charge_balance_mismatch")
    original = _loan_charge_by_external_id(loan, template["external_id"])
    if original is None:
        try:
            original = api.request("GET", f"loans/{loan_id}/charges/external-id/{template['external_id']}")
        except FineractError as exc:
            if exc.status_code != 404:
                raise
        if original is None:
            refuse("original_charge_missing")
    if any(verify_charge(original, template["external_id"], template["due_date"]).values()):
        refuse("original_charge_not_zero")
    # Final alignment moved the opening debt to this canonical baseline. Recover
    # that representation read-only; restoring the old charge would duplicate it.
    return loan


def _ensure_source_insurance_charges(
    api: FineractApi, loan: dict[str, Any], event: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    for charge in event.get("historical_insurance_charges") or []:
        external_id = charge["external_id"]
        existing = _loan_charge_by_external_id(loan, external_id)
        if existing is None:
            api.request(
                "POST",
                f"loans/{int(loan['id'])}/charges",
                {
                    "chargeId": int(charge["charge_id"]),
                    "amount": charge["amount"],
                    "dueDate": charge["due_date"],
                    "externalId": external_id,
                    "dateFormat": "yyyy-MM-dd",
                    "locale": "en",
                },
                query={"command": "sourceExactAddCharge"},
                idempotency_key=_attempt_idempotency_key(external_id, attempt_key),
            )
            loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
            existing = _loan_charge_by_external_id(loan, external_id)
        if existing is None:
            raise RuntimeError(f"created_insurance_charge_not_recoverable:{external_id}")
        if charge.get("classification") == "source_insurance_cutover_outstanding":
            expected = _amount(charge["amount"])
            original = _amount(existing.get("amount"))
            outstanding = _amount(existing.get("amountOutstanding"))
            converged_at_cutover = outstanding == expected
            replay_after_servicing = original == expected and Decimal("0.00") <= outstanding <= expected
            if not (converged_at_cutover or replay_after_servicing):
                raise RuntimeError(
                    f"existing_insurance_charge_outstanding_mismatch:{external_id}"
                )
        elif _amount(existing.get("amount")) != _amount(charge["amount"]):
            raise RuntimeError(f"existing_insurance_charge_amount_mismatch:{external_id}")
    return loan


def _verify_historical_insurance_charge_settlement(
    loan: dict[str, Any], lifecycle: dict[str, Any],
    cutover_settlement_event_ids: set[str] | None = None,
    api: FineractApi | None = None,
) -> None:
    """Prove each synthetic source-payment fee landed on its declared charge.

    The aggregate fee component is insufficient evidence: a same-date cutover
    charge can absorb the payment while leaving the source-payment charge open.
    """
    charges = {
        row.get("externalId"): row
        for row in (loan.get("charges") or [])
        if row.get("externalId")
    }
    cutover_settlement_event_ids = cutover_settlement_event_ids or set()
    for event in lifecycle.get("events") or []:
        if event.get("source_reversed") or event.get("role") not in {
            "repayment", "adjusted-repayment", "mobile-collection-repayment"
        } or event.get("external_id") in cutover_settlement_event_ids:
            continue
        for expected in event.get("historical_insurance_charges") or []:
            external_id = expected["external_id"]
            actual = charges.get(external_id)
            if actual is None and api is not None:
                # The loan's charge collection contains active rows only. A paid
                # historical charge can be inactive after native recalculation.
                try:
                    actual = api.request("GET", f"loans/{int(loan['id'])}/charges/external-id/{external_id}")
                except FineractError as exc:
                    if exc.status_code != 404:
                        raise
                if actual is not None and actual.get("externalId") != external_id:
                    raise RuntimeError(f"historical_insurance_charge_identity_mismatch:{external_id}")
            if actual is None:
                raise RuntimeError(f"historical_insurance_charge_missing:{external_id}")
            if _amount(actual.get("amount")) != _amount(expected["amount"]):
                raise RuntimeError(f"historical_insurance_charge_amount_mismatch:{external_id}")
            if _amount(actual.get("amountOutstanding")) != Decimal("0.00"):
                raise RuntimeError(f"historical_insurance_charge_not_settled:{external_id}")


def _ensure_recurring_insurance_charge(
    api: FineractApi, loan: dict[str, Any], charge: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    external_id = charge["external_id"]
    existing = _loan_charge_by_external_id(loan, external_id)
    if existing is None:
        api.request(
            "POST",
            f"loans/{int(loan['id'])}/charges",
            {
                "chargeId": int(charge["charge_id"]),
                "amount": charge["amount"],
                "submittedOnDate": charge["submitted_on_date"],
                "externalId": external_id,
                "dateFormat": "yyyy-MM-dd",
                "locale": "en",
            },
            query={"command": "sourceExactAddCharge"},
            idempotency_key=_attempt_idempotency_key(external_id, attempt_key),
        )
        loan = api.request("GET", f"loans/{int(loan['id'])}", query={"associations": "all"})
        existing = _loan_charge_by_external_id(loan, external_id)
    if existing is None:
        raise RuntimeError(f"created_recurring_insurance_charge_not_recoverable:{external_id}")
    existing_percentage = existing.get("amountOrPercentage", existing.get("percentage"))
    if _amount(existing_percentage) != _amount(charge["amount"]):
        raise RuntimeError(f"existing_recurring_insurance_percentage_mismatch:{external_id}")
    if _iso_date(existing.get("submittedOnDate"), "recurring insurance submittedOnDate") != charge["submitted_on_date"]:
        raise RuntimeError(f"existing_recurring_insurance_cutover_mismatch:{external_id}")
    return loan


def _refinance_component_bridge(
    prepayment: dict[str, Any], source_allocation: dict[str, Any],
    allow_interest_shortfall: bool = False,
) -> dict[str, Decimal]:
    target_allocation = {
        "principal": _amount(prepayment.get("principalPortion")),
        "interest": _amount(prepayment.get("interestPortion")),
        "fee": _amount(prepayment.get("feeChargesPortion")),
        "penalty": _amount(prepayment.get("penaltyChargesPortion")),
    }
    bridge = {
        component: target_allocation[component] - _amount(source_allocation[component])
        for component in ("principal", "interest", "fee", "penalty")
    }
    shortfalls = {
        component: amount for component, amount in bridge.items()
        if amount < Decimal("-0.01")
    }
    if allow_interest_shortfall:
        shortfalls.pop("interest", None)
    if shortfalls:
        raise RuntimeError(f"refinance_target_components_below_source:{shortfalls}")
    return {
        component: max(amount, Decimal("0.00"))
        for component, amount in bridge.items()
    }


def _loan_outstanding_allocation(loan: dict[str, Any]) -> dict[str, Decimal]:
    summary = loan.get("summary") or {}
    allocation = {
        "principal": _amount(summary.get("principalOutstanding")),
        "interest": _amount(summary.get("interestOutstanding")),
        "fee": _amount(summary.get("feeChargesOutstanding")),
        "penalty": _amount(summary.get("penaltyChargesOutstanding")),
    }
    component_total = sum(allocation.values(), Decimal("0.00"))
    total_outstanding = _amount(summary.get("totalOutstanding"))
    if abs(component_total - total_outstanding) > Decimal("0.01"):
        raise RuntimeError(
            f"refinance_residual_components_mismatch:{component_total}:{total_outstanding}"
        )
    return allocation


def _terminal_adjustment_allocation(
    loan: dict[str, Any], expected: dict[str, Any],
) -> dict[str, Decimal]:
    target = _loan_outstanding_allocation(loan)
    source_terminal = {
        "principal": _amount(expected["principal_balance"]),
        "interest": _amount(expected["interest_balance"]),
        "fee": _amount(expected["fee_balance"]),
        "penalty": _amount(expected["penalty_balance"]),
    }
    allocation = {
        component: target[component] - source_terminal[component]
        for component in target
    }
    target_below_source = {
        component: format(amount, "f")
        for component, amount in allocation.items()
        if amount < Decimal("-0.01")
    }
    if target_below_source:
        raise RuntimeError(
            f"loan_cutover_target_components_below_source:{json.dumps(target_below_source, sort_keys=True)}"
        )
    return {
        component: max(amount, Decimal("0.00"))
        for component, amount in allocation.items()
    }


def _find_loan_transaction(
    api: FineractApi, loan: dict[str, Any], external_id: str,
) -> dict[str, Any] | None:
    transaction = _transaction_by_external_id(loan, external_id)
    if transaction is not None:
        return transaction
    try:
        return api.request(
            "GET", f"loans/{int(loan['id'])}/transactions/external-id/{external_id}"
        )
    except FineractError as exc:
        if "(404)" in str(exc):
            return None
        raise


def _find_reconciliation_transaction(
    api: FineractApi, loan: dict[str, Any], event: dict[str, Any],
) -> dict[str, Any] | None:
    external_id = str(event["external_id"])
    transaction = _transaction_by_external_id(loan, external_id)
    if transaction is not None:
        return transaction
    if event.get("role") == "disbursement":
        alias_prefix = f"{external_id}:REFINANCE:"
        aliases = []
        for candidate in _loan_transactions(loan):
            candidate_external_id = str(candidate.get("externalId") or "")
            transaction_type = candidate.get("type") or {}
            transaction_type_id = (
                transaction_type.get("id")
                if isinstance(transaction_type, dict) else transaction_type
            )
            if (
                candidate_external_id.startswith(alias_prefix)
                and int(transaction_type_id or -1) == 1
                and not _target_transaction_is_reversed(candidate)
            ):
                aliases.append(candidate)
        if len(aliases) > 1:
            raise RuntimeError(f"ambiguous_target_refinance_disbursement_alias:{external_id}")
        if aliases:
            return aliases[0]
    return _find_loan_transaction(api, loan, external_id)


def _ensure_refinance_settlement_charges(
    api: FineractApi, predecessor: dict[str, Any], refinance: dict[str, Any],
    attempt_key: str | None,
) -> dict[str, Any]:
    if refinance.get("historical_insurance_charges"):
        predecessor = _ensure_source_insurance_charges(
            api, predecessor,
            {"historical_insurance_charges": refinance["historical_insurance_charges"]},
            attempt_key,
        )
    if _amount(refinance["payoff_allocation"]["penalty"]) > 0:
        predecessor = _ensure_source_penalty_charge(api, predecessor, {
            "penalty_charge_external_id": refinance["penalty_charge_external_id"],
            "penalty_charge_id": refinance["penalty_charge_id"],
            "allocation": {"penalty": refinance["payoff_allocation"]["penalty"]},
            "date": refinance["payoff_date"],
        }, attempt_key)
    return predecessor


def _ensure_refinance_prepayment_ready(
    api: FineractApi, predecessor: dict[str, Any], refinance: dict[str, Any],
    attempt_key: str | None,
) -> dict[str, Any]:
    predecessor = _ensure_refinance_settlement_charges(
        api, predecessor, refinance, attempt_key
    )
    prepayment = api.request(
        "GET", f"loans/{int(predecessor['id'])}/transactions/template",
        query={
            "command": "prepayLoan", "transactionDate": refinance["payoff_date"],
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        },
    )
    payoff = _amount(refinance["payoff_amount"])
    source_allocation = refinance["payoff_allocation"]
    component_bridge = _refinance_component_bridge(
        prepayment, source_allocation, allow_interest_shortfall=True,
    )
    bridge = sum(component_bridge.values(), Decimal("0.00"))
    prepayment_amount = _amount(prepayment.get("amount"))
    missing_source_interest = max(
        _amount(source_allocation["interest"])
        - _amount(prepayment.get("interestPortion")),
        Decimal("0.00"),
    )
    existing_bridge = _find_loan_transaction(
        api, predecessor, refinance["adjustment_external_id"]
    )

    if existing_bridge is not None:
        if bridge > Decimal("0.01") or abs(
            prepayment_amount + missing_source_interest - payoff
        ) > Decimal("0.01"):
            raise RuntimeError(
                f"refinance_existing_component_bridge_did_not_converge:"
                f"{prepayment_amount}:{payoff}:{bridge}"
            )
        return predecessor

    if abs(
        prepayment_amount + missing_source_interest - payoff - bridge
    ) > Decimal("0.01"):
        raise RuntimeError(
            f"refinance_prepayment_component_total_mismatch:"
            f"{prepayment_amount}:{payoff}:{bridge}"
        )
    if bridge <= Decimal("0.01"):
        return predecessor

    api.request(
        "POST", f"loans/{int(predecessor['id'])}/transactions", {
            "transactionDate": refinance["payoff_date"],
            "transactionAmount": format(bridge, "f"),
            "externalId": refinance["adjustment_external_id"],
            "principalPortion": format(component_bridge["principal"], "f"),
            "interestPortion": format(component_bridge["interest"], "f"),
            "feeChargesPortion": format(component_bridge["fee"], "f"),
            "penaltyChargesPortion": format(component_bridge["penalty"], "f"),
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        }, query={"command": "sourceExactGoodwillCredit"},
        idempotency_key=_attempt_idempotency_key(
            refinance["adjustment_external_id"], attempt_key
        ),
    )
    predecessor = _find_loan(api, refinance["predecessor_external_id"])
    if predecessor is None:
        raise RuntimeError("refinance_predecessor_missing_after_component_bridge")
    existing_bridge = _find_loan_transaction(
        api, predecessor, refinance["adjustment_external_id"]
    )
    if existing_bridge is None:
        raise RuntimeError("refinance_component_bridge_not_recoverable")
    _verify_repayment_allocation(existing_bridge, {
        "allocation": {key: format(value, "f") for key, value in component_bridge.items()}
    })

    refreshed_prepayment = api.request(
        "GET", f"loans/{int(predecessor['id'])}/transactions/template",
        query={
            "command": "prepayLoan", "transactionDate": refinance["payoff_date"],
            "dateFormat": "yyyy-MM-dd", "locale": "en",
        },
    )
    remaining_bridge = _refinance_component_bridge(
        refreshed_prepayment, source_allocation, allow_interest_shortfall=True,
    )
    remaining_total = sum(remaining_bridge.values(), Decimal("0.00"))
    refreshed_amount = _amount(refreshed_prepayment.get("amount"))
    remaining_source_interest = max(
        _amount(source_allocation["interest"])
        - _amount(refreshed_prepayment.get("interestPortion")),
        Decimal("0.00"),
    )
    if remaining_total > Decimal("0.01") or abs(
        refreshed_amount + remaining_source_interest - payoff
    ) > Decimal("0.01"):
        raise RuntimeError(
            f"refinance_component_bridge_did_not_converge:"
            f"{refreshed_amount}:{payoff}:{remaining_total}"
        )
    return predecessor


def _restore_refinance_predecessor_term_selection(
    api: FineractApi, predecessor: dict[str, Any], frozen_maturity: str,
) -> dict[str, Any]:
    loan_id = int(predecessor["id"])
    current_maturity = _iso_date(
        (predecessor.get("timeline") or {}).get("expectedMaturityDate"),
        "predecessor expectedMaturityDate",
    )
    if current_maturity != frozen_maturity:
        api.request(
            "POST", f"loans/{loan_id}/source-exact-expected-maturity", {},
            query={"date": frozen_maturity},
        )
        predecessor = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
    return _ensure_loan_term_account_selection(api, predecessor)


def _prepare_refinance_predecessor(
    api: FineractApi, predecessor: dict[str, Any], refinance: dict[str, Any],
    attempt_key: str | None, *, full_close: bool, restore_selection: bool = True,
) -> dict[str, Any]:
    """Repair provisional term metadata around historical settlement mutations."""
    loan_id = int(predecessor["id"])
    selected = predecessor.get("portfolioAccountGlId") is not None
    frozen_maturity = None
    if selected:
        frozen_maturity = _iso_date(
            (predecessor.get("timeline") or {}).get("expectedMaturityDate"),
            "predecessor expectedMaturityDate",
        )
        # Charges and a component bridge can recalculate expected dates. The
        # guarded API refuses to clear a selection used by native journals.
        api.request("POST", f"loans/{loan_id}/source-exact-term-portfolio-account/reset", {})
        predecessor = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
    if full_close and refinance.get("historical_replay_policy") != HISTORICAL_REPLAY_POLICY:
        predecessor = _ensure_refinance_prepayment_ready(api, predecessor, refinance, attempt_key)
    else:
        predecessor = _ensure_refinance_settlement_charges(api, predecessor, refinance, attempt_key)
    if selected and restore_selection:
        predecessor = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        predecessor = _restore_refinance_predecessor_term_selection(
            api, predecessor, frozen_maturity,
        )
    return predecessor


def _target_transaction_is_reversed(transaction: dict[str, Any]) -> bool:
    return bool(
        transaction.get("manuallyReversed")
        or transaction.get("reversed")
        or transaction.get("reversedOnDate")
    )


def _target_reversal_date_matches(transaction: dict[str, Any], event: dict[str, Any]) -> bool:
    value = transaction.get("reversedOnDate")
    return value is not None and _iso_date(value, "loan reversal") == event["date"]


def _verify_repayment_allocation(transaction: dict[str, Any], event: dict[str, Any]) -> None:
    expected = event["allocation"]
    actual = {
        "principal": _amount(transaction.get("principalPortion")),
        "interest": _amount(transaction.get("interestPortion")),
        "penalty": _amount(transaction.get("penaltyChargesPortion")),
        "fee": _amount(transaction.get("feeChargesPortion")),
    }
    mismatches = {
        field: {"source": value, "target": format(actual[field], "f")}
        for field, value in expected.items() if _amount(value) != actual[field]
    }
    if mismatches:
        raise RuntimeError(f"loan_repayment_allocation_mismatch:{json.dumps(mismatches, sort_keys=True)}")


def _loan_schedule_differences(
    source_schedule: list[dict[str, Any]], repayment_schedule: dict[str, Any],
) -> list[dict[str, Any]]:
    differences: list[dict[str, Any]] = []
    repayment_periods = [
        period for period in repayment_schedule.get("periods", [])
        if period.get("period") not in (None, 0) and period.get("dueDate") is not None
    ]
    # Fineract can append a charge-only period when a historical penalty is
    # assessed after contractual maturity. It has no original principal or
    # interest and is not an Arissto repayment-plan installment. Penalty
    # identity, amount, paid-by allocation, and accounting are reconciled
    # independently, so including that extension here creates a false
    # contractual schedule-count mismatch.
    source_zero_installments = {
        (int(row["number"]), row["due_date"])
        for row in source_schedule
        if not _amount(row.get("principal")) and not _amount(row.get("interest"))
    }
    target_periods = [
        period for period in repayment_periods
        if _amount(period.get("principalOriginalDue", period.get("principalDue")))
        or _amount(period.get("interestOriginalDue", period.get("interestDue")))
        or (
            int(period.get("period") or 0),
            _iso_date(period.get("dueDate"), "target schedule due date"),
        ) in source_zero_installments
    ]
    if source_schedule and not repayment_schedule:
        differences.append({"kind": "schedule_missing"})
    if source_schedule and repayment_schedule and len(source_schedule) != len(target_periods):
        differences.append({
            "kind": "schedule_installment_count",
            "source": len(source_schedule),
            "target": len(target_periods),
        })
    for source_period, target_period in zip(source_schedule, target_periods):
        installment = int(source_period["number"])
        fields = {
            "schedule_installment_number": (
                installment, int(target_period.get("period") or 0)
            ),
            "schedule_due_date": (
                source_period["due_date"],
                _iso_date(target_period.get("dueDate"), "target schedule due date"),
            ),
            "schedule_principal": (
                _amount(source_period.get("principal")),
                _amount(target_period.get("principalOriginalDue", target_period.get("principalDue"))),
            ),
            "schedule_interest": (
                _amount(source_period.get("interest")),
                _amount(target_period.get("interestOriginalDue", target_period.get("interestDue"))),
            ),
        }
        for kind, (source_value, target_value) in fields.items():
            if source_value != target_value:
                differences.append({
                    "kind": kind,
                    "installment": installment,
                    "source": str(source_value),
                    "target": str(target_value),
                })
    schedule_totals = {
        "schedule_principal_total": (
            sum((_amount(row.get("principal")) for row in source_schedule), Decimal("0.00")),
            sum((
                _amount(row.get("principalOriginalDue", row.get("principalDue")))
                for row in target_periods
            ), Decimal("0.00")),
        ),
        "schedule_interest_total": (
            sum((_amount(row.get("interest")) for row in source_schedule), Decimal("0.00")),
            sum((
                _amount(row.get("interestOriginalDue", row.get("interestDue")))
                for row in target_periods
            ), Decimal("0.00")),
        ),
    }
    for kind, (source_amount, target_amount) in schedule_totals.items():
        if source_schedule and repayment_schedule and source_amount != target_amount:
            differences.append({
                "kind": kind,
                "source": format(source_amount, "f"),
                "target": format(target_amount, "f"),
            })
    return differences


def _source_exact_expected_schedule(lifecycle: dict[str, Any]) -> list[dict[str, Any]]:
    schedule = lifecycle.get("schedule") or []
    policy = lifecycle.get("source_exact_remaining_schedule_policy")
    if not policy:
        return schedule
    return [{
        "number": 1, "due_date": policy["bridge_due_date"],
        "principal": policy["bridge_principal"],
        "interest": policy["bridge_interest"],
    }, *[{**row, "number": int(row["number"]) + 1} for row in schedule]]


def _source_exact_schedule_variations(
    source_schedule: list[dict[str, Any]], repayment_schedule: dict[str, Any],
) -> dict[str, Any]:
    """Translate a native pending schedule into source-exact term variations.

    Equal-installment declining-balance products accept an installment total,
    not a principal override. Freezing source principal + interest for every
    installment except the last makes Fineract derive the source principal from
    its native interest calculation; Fineract owns the final residual period.
    The preview must prove every resulting component before anything is posted.
    """
    target_periods = [
        period for period in repayment_schedule.get("periods", [])
        if period.get("period") not in (None, 0) and period.get("dueDate") is not None
    ]
    if len(source_schedule) != len(target_periods):
        raise RuntimeError(
            "loan_source_exact_schedule_installment_count_unsupported:"
            f"{len(source_schedule)}:{len(target_periods)}"
        )
    modifications: list[dict[str, Any]] = []
    last_index = len(source_schedule) - 1
    for index, (source_period, target_period) in enumerate(zip(source_schedule, target_periods)):
        target_due_date = _iso_date(target_period.get("dueDate"), "target schedule due date")
        source_due_date = source_period["due_date"]
        modification: dict[str, Any] = {"dueDate": target_due_date}
        if source_due_date != target_due_date:
            modification["modifiedDueDate"] = source_due_date
        # Fineract forbids amount variations on the final installment because it
        # must settle the remaining principal. Strict preview validates it too.
        if index != last_index:
            installment_amount = (
                _amount(source_period.get("principal"))
                + _amount(source_period.get("interest"))
            )
            if installment_amount <= 0:
                raise RuntimeError("loan_source_exact_schedule_nonpositive_variation_unsupported")
            modification["installmentAmount"] = format(installment_amount, "f")
        if len(modification) > 1:
            modifications.append(modification)
    return {
        "locale": "en", "dateFormat": "yyyy-MM-dd",
        "exceptions": {"modifiedinstallments": modifications},
    }


def _loan_schedule_calculation_payload(payload: dict[str, Any]) -> dict[str, Any]:
    """Remove write-only Credesal metadata unsupported by Fineract's calculator."""
    return {
        key: value for key, value in payload.items()
        if key not in {"dimensions", "externalId"}
    }


def _ensure_source_exact_pending_schedule(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    lifecycle = action["lifecycle"]
    source_schedule = lifecycle.get("schedule") or []
    repayment_schedule = loan.get("repaymentSchedule") or {}
    differences = _loan_schedule_differences(source_schedule, repayment_schedule)
    if not differences:
        return loan
    status = int((loan.get("status") or {}).get("id") or -1)
    # After disbursement, replay legitimately regenerates the native schedule.
    # A retry must never overwrite that result with the original source plan.
    if (status in {300, 600, 601, 602, 700} and lifecycle.get("interest_recalculation_policy") == "daily-native-v1"
            and loan.get("isInterestRecalculationEnabled") is True):
        return loan
    guard = action.get("full_resync_schedule_guard")
    if status == 300 and guard and guard.get("policy") == "replace-and-reprocess-v1":
        return _ensure_source_exact_resync_schedule(api, loan, action, attempt_key)
    if status != 100:
        raise RuntimeError(
            "existing_loan_schedule_mismatch_before_continue:"
            f"{json.dumps(differences, sort_keys=True)}"
        )
    variations = _source_exact_schedule_variations(source_schedule, repayment_schedule)
    if not variations["exceptions"]["modifiedinstallments"]:
        raise RuntimeError(
            "loan_source_exact_schedule_has_no_supported_variations:"
            f"{json.dumps(differences, sort_keys=True)}"
        )
    loan_id = int(loan["id"])
    preview = api.calculate_variable_loan_schedule(loan_id, variations)
    preview_differences = _loan_schedule_differences(source_schedule, preview)
    if preview_differences:
        raise RuntimeError(
            "loan_source_exact_schedule_preview_mismatch:"
            f"{json.dumps(preview_differences, sort_keys=True)}"
        )
    api.add_loan_schedule_variations(
        loan_id, variations,
        _attempt_idempotency_key(f"{action['external_id']}:source-schedule", attempt_key),
    )
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_source_schedule_write")
    persisted_differences = _loan_schedule_differences(
        source_schedule, refreshed.get("repaymentSchedule") or {},
    )
    if persisted_differences:
        raise RuntimeError(
            "loan_source_exact_schedule_persisted_mismatch:"
            f"{json.dumps(persisted_differences, sort_keys=True)}"
        )
    return refreshed


def _has_native_recalculated_history(loan: dict[str, Any], lifecycle: dict[str, Any]) -> bool:
    if (lifecycle.get("interest_recalculation_policy") != "daily-native-v1"
            or loan.get("isInterestRecalculationEnabled") is not True):
        return False
    source_events = {event["external_id"] for event in lifecycle.get("events", [])
                     if event.get("role") != "disbursement"}
    return any(row.get("externalId") in source_events or _enum_id(row.get("type")) == 2
               for row in _loan_transactions(loan))


def _ensure_source_exact_active_schedule(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    lifecycle = action["lifecycle"]
    if _has_native_recalculated_history(loan, lifecycle):
        return loan
    source_schedule = lifecycle.get("schedule") or []
    differences = _loan_schedule_differences(source_schedule, loan.get("repaymentSchedule") or {})
    if not differences:
        return loan
    status = int((loan.get("status") or {}).get("id") or -1)
    if status != 300:
        raise RuntimeError(
            "existing_loan_active_schedule_mismatch_before_continue:"
            f"{json.dumps(differences, sort_keys=True)}"
        )
    installments = _source_exact_installments(action)
    payload = {
        "sourceSystem": SOURCE_SYSTEM,
        "sourceLoanExternalId": action["external_id"],
        "installments": installments,
        "allowTerminalInstallmentAggregation": bool(
            lifecycle.get("same_day_terminal_aggregation")
        ),
        "dateFormat": "yyyy-MM-dd",
        "locale": "en",
    }
    loan_id = int(loan["id"])
    api.request(
        "POST", f"loans/{loan_id}", payload,
        query={"command": "sourceExactActiveSchedule"},
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:source-exact-active-schedule", attempt_key,
        ),
    )
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_source_exact_active_schedule")
    persisted_differences = _loan_schedule_differences(
        source_schedule, refreshed.get("repaymentSchedule") or {},
    )
    if persisted_differences:
        raise RuntimeError(
            "loan_source_exact_active_schedule_persisted_mismatch:"
            f"{json.dumps(persisted_differences, sort_keys=True)}"
        )
    return refreshed


def _target_schedule_rows_for_hash(repayment_schedule: dict[str, Any]) -> list[dict[str, Any]]:
    rows = []
    for period in repayment_schedule.get("periods") or []:
        if (
            period.get("period") in (None, 0) or period.get("dueDate") is None
            or period.get("downPaymentPeriod") or period.get("isAdditional")
        ):
            continue
        rows.append({
            "installmentNumber": int(period["period"]),
            "fromDate": _iso_date(period["fromDate"], "target schedule from date"),
            "dueDate": _iso_date(period["dueDate"], "target schedule due date"),
            "principal": format(_amount(period.get("principalOriginalDue", period.get("principalDue"))), "f"),
            "interest": format(_amount(period.get("interestOriginalDue", period.get("interestDue"))), "f"),
        })
    return rows


def _validate_compatibility_projection(action: dict[str, Any]) -> None:
    """Check the frozen writer contract before target reads or mutations."""
    lifecycle = action["lifecycle"]
    projection = lifecycle.get("compatibility_projection")
    if projection is None:
        return
    rows = _source_exact_installments(action)
    if (projection.get("policy") != "dated-principal-revision-chain-v1"
            or projection.get("writer_command") != "sourceExactResyncSchedule"
            or lifecycle.get("schedule_writer") != "fineract-source-exact-remaining-schedule-v1"
            or len(rows) != projection.get("native_installment_count")
            or len(rows) != lifecycle["application_payload"]["numberOfRepayments"]
            or _source_exact_schedule_hash(rows) != projection.get("replacement_schedule_hash")
            or sum((_amount(row["principal"]) for row in rows), Decimal("0.00"))
                != _amount(lifecycle["application_payload"]["principal"])
            or projection.get("fineract_starts") != lifecycle.get("migration_cutover_date")):
        raise RuntimeError("loan_compatibility_projection_contract_changed")
    for index, row in enumerate(rows):
        if (row["installmentNumber"] != index + 1 or row["fromDate"] >= row["dueDate"]
                or (index and row["fromDate"] != rows[index - 1]["dueDate"])
                or any(_amount(row[key]) < 0 for key in ("principal", "interest"))):
            raise RuntimeError("loan_compatibility_projection_row_invalid")


def _ensure_source_exact_initial_manual_schedule(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    """Replace an unserviced native schedule with exact source components."""
    lifecycle = action["lifecycle"]
    _validate_compatibility_projection(action)
    if _has_native_recalculated_history(loan, lifecycle):
        return loan
    expected = _source_exact_expected_schedule(lifecycle)
    current = loan.get("repaymentSchedule") or {}
    if not _loan_schedule_differences(expected, current):
        return loan
    if int((loan.get("status") or {}).get("id") or -1) != 300:
        raise RuntimeError("loan_source_exact_initial_schedule_requires_active_loan")
    if not any(
        _enum_id(row.get("type")) == 1 and not _target_transaction_is_reversed(row)
        for row in _loan_transactions(loan)
    ):
        raise RuntimeError("loan_source_exact_initial_schedule_disbursement_missing")
    transactions = [row for row in _loan_transactions(loan)
                    if not _target_transaction_is_reversed(row)
                    and _enum_id(row.get("type")) != 1]
    if transactions:
        guard = action.get("full_resync_schedule_guard")
        if guard and guard.get("policy") == "replace-and-reprocess-v1":
            return _ensure_source_exact_resync_schedule(api, loan, action, attempt_key)
        raise RuntimeError("loan_source_exact_initial_schedule_servicing_already_started")
    current_rows = _target_schedule_rows_for_hash(current)
    replacement_rows = _source_exact_installments(action)
    replacement_hash = _source_exact_schedule_hash(replacement_rows)
    api.request("POST", f"loans/{int(loan['id'])}", {
        "sourceSystem": SOURCE_SYSTEM,
        "sourceLoanExternalId": action["external_id"],
        "installments": replacement_rows,
        "expectedCurrentScheduleHash": _source_exact_schedule_hash(current_rows),
        "replacementScheduleHash": replacement_hash,
        "expectedNonDisbursementTransactionCount": 0,
        "dateFormat": "yyyy-MM-dd", "locale": "en",
    }, query={"command": "sourceExactResyncSchedule"},
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:source-exact-initial:{replacement_hash}", attempt_key,
        ))
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None or _loan_schedule_differences(
        expected, refreshed.get("repaymentSchedule") or {},
    ):
        raise RuntimeError("loan_source_exact_initial_schedule_persisted_mismatch")
    return refreshed


def _ensure_source_exact_resync_schedule(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    guard = action["full_resync_schedule_guard"]
    installments = _source_exact_installments(action)
    replacement_hash = _source_exact_schedule_hash(installments)
    if replacement_hash != guard["replacement_schedule_hash"]:
        raise RuntimeError("loan_full_resync_replacement_schedule_hash_changed")
    loan_id = int(loan["id"])
    api.request(
        "POST", f"loans/{loan_id}", {
            "sourceSystem": SOURCE_SYSTEM,
            "sourceLoanExternalId": action["external_id"],
            "installments": installments,
            "expectedCurrentScheduleHash": guard["expected_target_schedule_hash"],
            "replacementScheduleHash": guard["replacement_schedule_hash"],
            "expectedNonDisbursementTransactionCount": int(
                guard["expected_non_disbursement_transaction_count"]
            ),
            "dateFormat": "yyyy-MM-dd",
            "locale": "en",
        },
        query={"command": "sourceExactResyncSchedule"},
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:source-exact-resync-schedule:{replacement_hash}", attempt_key,
        ),
    )
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_source_exact_resync_schedule")
    differences = _loan_schedule_differences(
        _source_exact_expected_schedule(action["lifecycle"]),
        refreshed.get("repaymentSchedule") or {},
    )
    if differences:
        raise RuntimeError(
            "loan_source_exact_resync_schedule_persisted_mismatch:"
            f"{json.dumps(differences, sort_keys=True)}"
        )
    return refreshed


def _ensure_source_exact_accrual_catchup(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    cutoff_date = action["lifecycle"].get("migration_cutover_date")
    if not cutoff_date:
        raise RuntimeError("loan_plan_predates_source_exact_accrual_catchup")
    loan_id = int(loan["id"])
    api.request(
        "POST",
        f"loans/{loan_id}",
        {
            "sourceSystem": SOURCE_SYSTEM,
            "sourceLoanExternalId": action["external_id"],
            "cutoffDate": cutoff_date,
            "dateFormat": "yyyy-MM-dd",
            "locale": "en",
        },
        query={"command": "sourceExactAccrualCatchup"},
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:source-exact-accrual-catchup:{cutoff_date}", attempt_key,
        ),
    )
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_source_exact_accrual_catchup")
    return refreshed


def _ensure_source_exact_freeze_history(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    """Install ordered source whole-loan restrictions after historical replay."""
    source_events = (action["lifecycle"].get("source_freeze_events") or [])
    if not source_events:
        return loan
    cutoff_date = action["lifecycle"].get("migration_cutover_date")
    if not cutoff_date:
        raise RuntimeError("loan_freeze_history_missing_cutover")
    loan_id = int(loan["id"])
    prefix = action["external_id"].split("ARISSTO:CRD:", 1)[0]
    expected = [{
        "external_id": f"{prefix}ARISSTO:AFI-BLOQUEO:{event['source_event_id']}",
        "effective_date": event["effective_date"],
        "action": "FREEZE" if event["blocked"] else "UNFREEZE",
    } for event in source_events]

    def read_history() -> list[dict[str, Any]]:
        rows = _api_list(api.request("GET", f"loans/{loan_id}/freezehistory"))
        return [{
            "external_id": row.get("sourceEventExternalId"),
            "effective_date": _iso_date(row.get("effectiveDate"), "freeze effectiveDate"),
            "action": row.get("action"),
        } for row in rows if row.get("action") in {"FREEZE", "UNFREEZE"}]

    actual = read_history()
    if actual == expected:
        return loan
    if actual:
        raise RuntimeError("loan_source_freeze_history_conflict")
    api.request("POST", f"loans/{loan_id}", {
        "sourceSystem": SOURCE_SYSTEM,
        "sourceLoanExternalId": action["external_id"],
        "cutoffDate": cutoff_date,
        "events": [{
            "sourceEventId": event["source_event_id"],
            "effectiveDate": event["effective_date"],
            "blocked": event["blocked"],
        } for event in source_events],
        "dateFormat": "yyyy-MM-dd", "locale": "en",
    }, query={"command": "sourceExactFreezeHistory"},
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:freeze-history:{cutoff_date}", attempt_key,
        ))
    if read_history() != expected:
        raise RuntimeError("loan_source_freeze_history_persisted_mismatch")
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_source_freeze_history")
    return refreshed


def _cutover_interest_external_id(action: dict[str, Any]) -> str:
    prefix = action["external_id"].split("ARISSTO:CRD:", 1)[0]
    return (
        f"{prefix}ARISSTO:CRD-OPENING-INTEREST:"
        f"{action['entity_source_key']}:{action['lifecycle']['migration_cutover_date']}"
    )


def _ensure_cutover_interest_balance(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    """Align collectible interest at the first Fineract-owned business date."""
    lifecycle = action["lifecycle"]
    # Historical predecessors can still be temporarily Active while their
    # successor is being replayed. They have no opening balance at handoff.
    if lifecycle["expected"]["source_state"] != "1":
        return loan
    if not action["external_id"].startswith("PROOF:"):
        raise RuntimeError("loan_cutover_exact_component_alignment_unproved")
    cutoff_date = lifecycle.get("migration_cutover_date")
    if not cutoff_date:
        raise RuntimeError("loan_interest_alignment_missing_cutover")
    source_balance = _amount(lifecycle["expected"]["interest_balance"])
    if source_balance < 0:
        raise RuntimeError("loan_source_interest_balance_negative")
    def target_balance(current: dict[str, Any]) -> Decimal:
        from .loan_daily_interest_canary import native_interest_as_of

        if not (current.get("repaymentSchedule") or {}).get("periods"):
            raise RuntimeError("loan_cutover_interest_schedule_missing")
        return native_interest_as_of(current, date.fromisoformat(cutoff_date))

    external_id = _cutover_interest_external_id(action)
    if _find_loan_transaction(api, loan, external_id) is not None:
        if target_balance(loan) != source_balance:
            raise RuntimeError("loan_cutover_interest_alignment_drift")
        return loan
    current_balance = target_balance(loan)
    if current_balance == source_balance:
        return loan
    if current_balance < source_balance:
        raise RuntimeError("loan_cutover_interest_below_source")
    prior_principal = _amount((loan.get("summary") or {}).get("principalOutstanding"))
    source_day = (date.fromisoformat(cutoff_date) - timedelta(days=1)).isoformat()
    api.request("POST", f"loans/{int(loan['id'])}/transactions", {
        "transactionDate": source_day,
        "transactionAmount": format(current_balance - source_balance, "f"),
        "externalId": external_id,
        "dateFormat": "yyyy-MM-dd", "locale": "en",
    }, query={"command": "sourceExactWaiveInterest"},
        idempotency_key=_attempt_idempotency_key(external_id, attempt_key))
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None or target_balance(refreshed) != source_balance:
        raise RuntimeError("loan_cutover_interest_alignment_failed")
    if _amount((refreshed.get("summary") or {}).get("principalOutstanding")) != prior_principal:
        raise RuntimeError("loan_cutover_interest_alignment_changed_principal")
    return refreshed


def _assert_active_cutover_components(loan: dict[str, Any], lifecycle: dict[str, Any]) -> None:
    """Accept an active loan only at exact source-close opening amounts."""
    if lifecycle["expected"]["source_state"] != "1":
        return
    from .loan_daily_interest_canary import native_interest_as_of

    first_day = lifecycle.get("migration_cutover_date")
    expected = lifecycle["expected"]
    if not first_day or expected.get("due_principal_balance") is None:
        raise RuntimeError("loan_cutover_component_snapshot_missing")
    periods = (loan.get("repaymentSchedule") or {}).get("periods") or []
    if not periods:
        raise RuntimeError("loan_cutover_component_schedule_missing")
    source_day = (date.fromisoformat(first_day) - timedelta(days=1)).isoformat()
    due_principal = Decimal("0.00")
    for period in periods:
        if period.get("period") in (None, 0):
            continue
        if _iso_date(period["dueDate"], "target due date") <= source_day:
            if period.get("principalOutstanding") is None:
                raise RuntimeError("loan_cutover_due_principal_projection_missing")
            due_principal += _amount(period["principalOutstanding"])
    summary = loan.get("summary") or {}
    actual = {
        "due_principal": due_principal,
        "accrued_interest": native_interest_as_of(loan, date.fromisoformat(first_day)),
        "mora": _amount(summary.get("penaltyChargesOutstanding")),
    }
    source = {
        "due_principal": _amount(expected["due_principal_balance"]),
        "accrued_interest": _amount(expected["interest_balance"]),
        "mora": _amount(expected["penalty_balance"]),
    }
    differences = [key for key in source if source[key] != actual[key]]
    if differences:
        raise RuntimeError("loan_cutover_components_mismatch:" + ",".join(differences))


def _verify_transaction_amount(transaction: dict[str, Any], event: dict[str, Any]) -> None:
    if _amount(transaction.get("amount")) != _amount(event["amount"]):
        raise RuntimeError(
            f"loan_transaction_amount_mismatch:{event['external_id']}:"
            f"{transaction.get('amount')}:{event['amount']}"
        )


def _transaction_date_matches(transaction: dict[str, Any], event: dict[str, Any]) -> bool:
    value = transaction.get("date") or transaction.get("transactionDate")
    return value is not None and _iso_date(value, "loan transaction") == event["date"]


def _validate_existing_loan(
    loan: dict[str, Any], action: dict[str, Any], product_id: int, *,
    check_expected_date: bool = False,
) -> None:
    payload = action["lifecycle"]["application_payload"]
    conflicts = []
    if (action["lifecycle"].get("interest_recalculation_policy") == "daily-native-v1"
            and loan.get("isInterestRecalculationEnabled") is not True):
        conflicts.append("interest_recalculation")
    if (action["lifecycle"].get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY
            and loan.get("isInterestRecalculationEnabled") is not False):
        conflicts.append("interest_recalculation")
    if int(loan.get("loanProductId") or (loan.get("loanProduct") or {}).get("id") or -1) != int(product_id):
        conflicts.append("product")
    if int(loan.get("clientId") or (loan.get("client") or {}).get("id") or -1) != int(payload["clientId"]):
        conflicts.append("client")
    if _amount(loan.get("principal")) != _amount(payload["principal"]):
        conflicts.append("principal")
    if check_expected_date:
        target_expected = (loan.get("timeline") or {}).get("expectedDisbursementDate")
        actual_expected = (
            _iso_date(target_expected, "target expected disbursement")
            if target_expected is not None else None
        )
        if actual_expected != payload["expectedDisbursementDate"]:
            conflicts.append("expected_disbursement_date")
    if conflicts:
        raise RuntimeError(f"existing_loan_contract_conflict:{','.join(conflicts)}")


def _verify_loan_term_account_contract(
    loan: dict[str, Any], lifecycle: dict[str, Any], *, selected: bool,
) -> None:
    """Prove the contractual dates before posting and the selected GLs after posting."""
    contract = lifecycle.get("term_account_contract")
    if not contract:
        raise RuntimeError("loan_plan_missing_frozen_term_account_contract")
    timeline = loan.get("timeline") or {}
    start_value = timeline.get("expectedDisbursementDate")
    maturity_value = timeline.get("expectedMaturityDate")
    if start_value is None:
        raise RuntimeError("loan_term_target_date_missing:expectedDisbursementDate")
    if maturity_value is None:
        raise RuntimeError("loan_term_target_date_missing:expectedMaturityDate")
    target_start = _iso_date(start_value, "expectedDisbursementDate")
    target_maturity = _iso_date(maturity_value, "expectedMaturityDate")
    if target_start != contract["expected_disbursement_date"]:
        raise RuntimeError("loan_term_target_date_mismatch:expectedDisbursementDate")
    target_days = (date.fromisoformat(target_maturity) - date.fromisoformat(target_start)).days
    if target_days <= 0:
        raise RuntimeError("loan_term_target_invalid_maturity")
    if contract.get("maturity_date_policy", "exact") == "exact":
        if target_maturity != contract["expected_maturity_date"]:
            # Fineract may provisionally derive a different maturity before the
            # reviewed source-exact active schedule is installed. The account
            # class must still match; schedule reconciliation proves the source
            # due dates after replay.
            source_exact_schedule = lifecycle.get("schedule_writer") == "fineract-source-exact-active-schedule-v1"
            if not source_exact_schedule or (target_days > 366) != (contract["term_days"] > 366):
                raise RuntimeError("loan_term_target_date_mismatch:expectedMaturityDate")
    elif contract["maturity_date_policy"] == "class-equivalent-source-schedule-variance":
        if (target_days > 366) != (contract["term_days"] > 366):
            raise RuntimeError("loan_term_target_account_classification_mismatch")
    else:
        raise RuntimeError("loan_plan_unknown_maturity_date_policy")
    if not selected:
        return
    for target_key, expected_date in (
        ("portfolioAccountExpectedDisbursementDate", target_start),
        ("portfolioAccountExpectedMaturityDate", target_maturity),
    ):
        value = loan.get(target_key)
        if value is None or _iso_date(value, target_key) != expected_date:
            raise RuntimeError(f"loan_term_selection_date_mismatch:{target_key}")
    for target_key, expected_key in (
        ("portfolioAccountGlId", "portfolio_account_id"),
        ("portfolioInterestReceivableGlId", "interest_receivable_account_id"),
    ):
        value = loan.get(target_key)
        if value is None or int(value) != int(contract[expected_key]):
            raise RuntimeError(f"loan_term_selection_mismatch:{target_key}")
    if loan.get("portfolioAccountTermDays") is None or int(loan["portfolioAccountTermDays"]) != target_days:
        raise RuntimeError("loan_term_selection_mismatch:portfolioAccountTermDays")
    if loan.get("portfolioAccountSelectionReason") != "EXPECTED_DATES_366_DAY_RULE":
        raise RuntimeError("loan_term_selection_reason_mismatch")


def _align_loan_expected_maturity(
    api: FineractApi, loan: dict[str, Any], lifecycle: dict[str, Any],
) -> dict[str, Any]:
    """Align reviewed reference-only loans to the frozen source contract."""
    contract = lifecycle.get("term_account_contract")
    if (not contract or lifecycle.get("schedule_writer") == "fineract-source-exact-active-schedule-v1"
            or contract.get("maturity_date_policy", "exact") != "exact"):
        return loan
    timeline = loan.get("timeline") or {}
    start = _iso_date(timeline.get("expectedDisbursementDate"), "expectedDisbursementDate")
    maturity = _iso_date(timeline.get("expectedMaturityDate"), "expectedMaturityDate")
    if maturity == contract["expected_maturity_date"]:
        return loan
    if start != contract["expected_disbursement_date"]:
        raise RuntimeError("loan_term_target_date_mismatch:expectedDisbursementDate")
    actual_days = (date.fromisoformat(maturity) - date.fromisoformat(start)).days
    if actual_days <= 0:
        raise RuntimeError("loan_term_target_invalid_maturity")
    # The target's provisional term may cross 366 days. The guarded API permits
    # correction only before any native loan journal has used that account.
    loan_id = int(loan["id"])
    api.request("POST", f"loans/{loan_id}/source-exact-expected-maturity", {},
                query={"date": contract["expected_maturity_date"]})
    return api.request("GET", f"loans/{loan_id}", query={"associations": "all"})


def _ensure_loan_term_account_selection(api: FineractApi, loan: dict[str, Any]) -> dict[str, Any]:
    """Recover a source-exact loan created before its term GL selection persisted."""
    if all(loan.get(key) is not None for key in (
        "portfolioAccountGlId", "portfolioInterestReceivableGlId",
        "portfolioAccountExpectedDisbursementDate", "portfolioAccountExpectedMaturityDate",
    )):
        return loan
    loan_id = int(loan["id"])
    api.request("POST", f"loans/{loan_id}/source-exact-term-portfolio-account", {})
    return api.request("GET", f"loans/{loan_id}", query={"associations": "all"})


def _validate_existing_loan_collaterals(
    loan: dict[str, Any], expected: list[dict[str, Any]],
) -> None:
    actual = [
        {
            "clientCollateralId": int(row.get("clientCollateralId") or -1),
            "valuationId": int(row.get("valuationId") or -1),
            "quantity": _decimal_text(row.get("quantity")),
        }
        for row in (loan.get("collateral") or [])
    ]
    expected_view = [
        {
            "clientCollateralId": int(row["clientCollateralId"]),
            "valuationId": int(row["valuationId"]),
            "quantity": _decimal_text(row["quantity"]),
        }
        for row in expected
    ]
    sort_key = lambda row: (row["clientCollateralId"], row["valuationId"], row["quantity"])
    if sorted(actual, key=sort_key) != sorted(expected_view, key=sort_key):
        raise RuntimeError("existing_loan_collateral_contract_conflict")


def _ensure_existing_loan_collateral_attachments(
    api: FineractApi, loan: dict[str, Any], expected: list[dict[str, Any]],
    loan_external_id: str, attempt_key: str | None,
) -> dict[str, Any]:
    """Backfill only an empty legacy loan collateral set; never merge or replace it."""
    if not expected:
        return loan
    actual = list(loan.get("collateral") or [])
    if actual:
        _validate_existing_loan_collaterals(loan, expected)
        return loan
    loan_id = int(loan["id"])
    for attachment in expected:
        identity = (
            f"{loan_external_id}:collateral:"
            f"{int(attachment['clientCollateralId'])}:{int(attachment['valuationId'])}"
        )
        api.request(
            "POST", f"loan-collateral-management/{loan_id}",
            {**attachment, "locale": "en"},
            query={"command": "sourceExactAttach"},
            idempotency_key=_attempt_idempotency_key(identity, attempt_key),
        )
    refreshed = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
    _validate_existing_loan_collaterals(refreshed, expected)
    return refreshed


def _native_creation_override_differences(
    loan: dict[str, Any], payload: dict[str, Any], override: dict[str, Any],
) -> list[str]:
    differences = []
    if override.get("interest_rate_source"):
        if Decimal(str(loan.get("interestRatePerPeriod") or 0)) != Decimal(
            str(payload["interestRatePerPeriod"])
        ):
            differences.append("interestRatePerPeriod")
    if override.get("fixed_emi_source"):
        if _amount(loan.get("fixedEmiAmount")) != _amount(payload.get("fixedEmiAmount")):
            differences.append("fixedEmiAmount")
    return differences


def _ensure_pending_native_creation_override(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
) -> dict[str, Any]:
    """Rebase mutable terms, while rejecting an incompatible fixed-EMI application."""
    lifecycle = action["lifecycle"]
    override = lifecycle.get("native_creation_override") or {}
    if not override:
        return loan
    payload = lifecycle["application_payload"]
    differences = _native_creation_override_differences(loan, payload, override)
    if not differences:
        return loan
    status = int((loan.get("status") or {}).get("id") or -1)
    if status != 100:
        raise RuntimeError(
            "existing_loan_native_creation_override_conflict:"
            + ",".join(differences)
        )
    if "fixedEmiAmount" in differences:
        raise RuntimeError(
            "existing_pending_loan_immutable_native_creation_override_conflict:fixedEmiAmount"
        )
    update_payload = {
        "locale": payload.get("locale", "en"),
        "dateFormat": payload.get("dateFormat", "yyyy-MM-dd"),
    }
    for field in differences:
        update_payload[field] = payload[field]
    loan_id = int(loan["id"])
    api.request(
        "PUT", f"loans/{loan_id}", update_payload,
        idempotency_key=_attempt_idempotency_key(
            f"{action['external_id']}:native-creation-override", attempt_key,
        ),
    )
    refreshed = _find_loan(api, action["external_id"])
    if refreshed is None:
        raise RuntimeError("loan_missing_after_native_creation_override")
    remaining = _native_creation_override_differences(refreshed, payload, override)
    if remaining:
        raise RuntimeError(
            "loan_native_creation_override_persisted_mismatch:"
            + ",".join(remaining)
        )
    return refreshed


def _generic_datatable_row(value: Any) -> dict[str, Any] | None:
    if not isinstance(value, dict):
        return None
    headers = value.get("columnHeaders") or []
    rows = value.get("data") or []
    row = rows[0].get("row") if rows and isinstance(rows[0], dict) else None
    if not headers or row is None:
        return None
    return {
        str(header.get("columnName")): row[index]
        for index, header in enumerate(headers)
        if isinstance(header, dict) and header.get("columnName") and index < len(row)
    }


def _loan_staff_assignment_differences(expected: dict[str, Any], actual: dict[str, Any] | None) -> list[str]:
    if actual is None:
        return ["row_missing"]
    differences = []
    for column, expected_value in expected.items():
        actual_value = actual.get(column)
        if column.endswith("_staff_id") or column == "client_id":
            actual_value = int(actual_value) if actual_value not in (None, "") else None
        else:
            actual_value = _clean(actual_value) or None
        if actual_value != expected_value:
            differences.append(column)
    return differences


def _loan_legacy_timeline_differences(expected: dict[str, Any], actual: dict[str, Any] | None) -> list[str]:
    if actual is None:
        return ["row_missing"]
    differences = []
    for column, expected_value in expected.items():
        actual_value = actual.get(column)
        if column.endswith("_on"):
            actual_value = _iso_date(actual_value, column) if actual_value not in (None, "") else None
        else:
            actual_value = _clean(actual_value) or None
        if actual_value != expected_value:
            differences.append(column)
    return differences


def _loan_mora_terms_differences(expected: dict[str, Any], actual: dict[str, Any] | None) -> list[str]:
    if actual is None:
        return ["row_missing"]
    differences = []
    for column, expected_value in expected.items():
        actual_value = actual.get(column)
        if column in {"monthly_rate_percent", "source_mora_balance"}:
            actual_value = _decimal_text(actual_value)
            expected_value = _decimal_text(expected_value)
        elif column == "grace_days":
            actual_value = int(actual_value or 0)
        elif column.endswith("_on"):
            actual_value = _iso_date(actual_value, column) if actual_value not in (None, "") else None
        if actual_value != expected_value:
            differences.append(column)
    return differences


def _attempt_idempotency_key(base: str, attempt_key: str | None) -> str:
    """Let a reviewed retry escape a cached failed command without weakening identity recovery."""
    if not attempt_key:
        return base if len(base) <= 50 else f"ars:{hashlib.sha256(base.encode()).hexdigest()[:46]}"
    base_digest = hashlib.sha256(base.encode()).hexdigest()[:32]
    attempt_digest = hashlib.sha256(attempt_key.encode()).hexdigest()[:12]
    return f"ars:{base_digest}:{attempt_digest}"


def _refinance_settlements(refinance: dict[str, Any] | None) -> list[dict[str, Any]]:
    if not refinance:
        return []
    if refinance.get("settlements"):
        return list(refinance["settlements"])
    return [refinance]


def _target_refinance_settlement_matches(
    source: dict[str, Any], target: dict[str, Any] | None,
) -> bool:
    if target is None or target.get("settlement_type") != source["settlement_type"]:
        return False
    if target.get("repayment_external_id") != source["payoff_external_id"]:
        return False
    if _amount(target.get("amount")) != _amount(source["payoff_amount"]):
        return False
    return all(
        _amount((target.get("allocation") or {}).get(component))
        == _amount(source["payoff_allocation"][component])
        for component in ("principal", "interest", "fee", "penalty")
    )


def _partial_refinance_status_matches(
    settlement: dict[str, Any], status: int, residual: Decimal,
    *, disbursement_already_posted: bool,
) -> bool:
    if status == 300 and residual > Decimal("0.01"):
        return True
    return (
        disbursement_already_posted
        and int(settlement.get("predecessor_source_terminal_state") or -1) == 3
        and int(settlement.get("later_posted_payment_count") or 0) > 0
        and status in {600, 601, 602, 700}
        and residual <= Decimal("0.01")
    )


def _refinance_fee_charge_external_id(settlement: dict[str, Any]) -> str | None:
    fee_allocation = _amount(settlement["payoff_allocation"]["fee"])
    if fee_allocation <= 0:
        return None
    fee_charges = settlement.get("historical_insurance_charges") or []
    if len(fee_charges) != 1:
        raise RuntimeError(
            f"refinance_fee_charge_identity_ambiguous:{settlement['payoff_external_id']}"
        )
    if _amount(fee_charges[0]["amount"]) != fee_allocation:
        raise RuntimeError(
            f"refinance_fee_charge_amount_mismatch:{settlement['payoff_external_id']}"
        )
    return str(fee_charges[0]["external_id"])


def _recover_aligned_historical_loan(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any],
) -> bool:
    """Preserve a proven final baseline instead of reinstalling its old schedule.

    An immutable replacement child plan may revisit every existing loan. Final
    alignment deliberately changes schedule rows, so only complete native
    history plus the exact frozen baseline permits a read-only recovery here.
    Ordinary unaligned or inactive loans still follow the normal replay path.
    """
    lifecycle = action["lifecycle"]
    from .loan_metric_alignment import amounts, eligible
    if (lifecycle.get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY
            or not eligible(lifecycle) or not lifecycle.get("final_metric_alignment")):
        return False
    frozen = lifecycle["final_metric_alignment"]
    observation = api.request("GET", f"loans/{int(loan['id'])}/migration-metrics", query={
        key: frozen[key] for key in ("cutoffDate", "insuranceChargeId", "recurringInsuranceChargeId")
    })
    version = observation.get("alignmentVersion")
    if type(version) is int and version == 0 and observation.get("continuationReady") is False:
        return False
    if (type(version) is not int or version <= 0 or observation.get("continuationReady") is not True
            or observation.get("loanId") != int(loan["id"])
            or loan.get("externalId") != action["external_id"]
            or loan.get("isInterestRecalculationEnabled") is not False
            or int((loan.get("status") or {}).get("id") or -1) != 300
            or frozen.get("revision") != 1
            or observation.get("cutoffDate") != frozen["cutoffDate"]
            or frozen["cutoffDate"] != lifecycle.get("migration_cutover_date")):
        raise RuntimeError("aligned_historical_recovery_identity_or_continuation_mismatch")
    if amounts(observation["metrics"]) != amounts(frozen["targets"]):
        raise RuntimeError("aligned_historical_recovery_metrics_drift")
    _verify_complete_historical_replay(api, action)
    _verify_loan_term_account_contract(loan, lifecycle, selected=True)
    if lifecycle.get("cutover_insurance_charge"):
        # This path proves the original zeroed charge and current baseline;
        # an already aligned observation cannot enter initial provisioning.
        _ensure_cutover_insurance_charge(api, loan, action, None)
    return True


def _apply_loan_lifecycle(
    api: FineractApi, action: dict[str, Any], product_id: int, attempt_key: str | None = None,
    collateral_product_id: int | None = None,
    *, events_override: list[dict[str, Any]] | None = None, finalize: bool = True,
) -> tuple[int, bool]:
    lifecycle = action.get("lifecycle")
    if not lifecycle:
        raise RuntimeError("loan_plan_missing_frozen_lifecycle")
    _validate_compatibility_projection(action)
    replay_events = lifecycle["events"] if events_override is None else events_override
    first_fineract_date = lifecycle.get("migration_cutover_date")
    defer_term_selection = bool(first_fineract_date and replay_events) and all(
        event.get("date") and event["date"] < first_fineract_date for event in replay_events
    )
    refinance = lifecycle.get("refinance")
    if refinance and refinance.get("settlement_classifier") != "historical-post-payoff-state-v2":
        raise RuntimeError("loan_plan_predates_historical_refinance_classifier")
    if (
        lifecycle.get("schedule_reconciliation_policy") == "exact-source-schedule"
        and lifecycle.get("schedule_writer") not in {
            "fineract-variable-installments-v1",
            "fineract-source-exact-active-schedule-v1",
            "fineract-source-exact-remaining-schedule-v1",
        }
    ):
        raise RuntimeError("loan_plan_predates_source_exact_schedule_writer")
    loan_collaterals = _ensure_loan_collaterals(
        api, action, collateral_product_id, attempt_key,
    )
    existing = _find_loan(api, action["external_id"])
    recovered = existing is not None
    manual_schedule_needed = lifecycle.get("schedule_writer") == "fineract-source-exact-remaining-schedule-v1"
    if (
        lifecycle.get("schedule_reconciliation_policy") == "exact-source-schedule"
        and lifecycle.get("schedule_writer") == "fineract-variable-installments-v1"
        and any(
            event["role"] == "disbursement"
            and event["date"] != lifecycle["application_payload"]["expectedDisbursementDate"]
            for event in lifecycle.get("events") or []
        )
    ):
        # Fineract may regenerate the plan at actual disbursement. Restore the
        # frozen source schedule before replaying any servicing transactions.
        manual_schedule_needed = True
    if existing is None:
        payload = {key: value for key, value in lifecycle["application_payload"].items() if value is not None}
        payload["productId"] = int(product_id)
        refinance = lifecycle.get("refinance")
        predecessors = []
        if refinance:
            for settlement in _refinance_settlements(refinance):
                predecessor = _find_loan(api, settlement["predecessor_external_id"])
                if predecessor is None:
                    raise RuntimeError(
                        f"refinance_predecessor_missing:{settlement['predecessor_external_id']}"
                    )
                predecessor_client_id = int(
                    predecessor.get("clientId") or (predecessor.get("client") or {}).get("id") or -1
                )
                cross_client = predecessor_client_id != int(payload["clientId"])
                evidence = settlement.get("legacy_cross_client_evidence")
                if cross_client and not evidence:
                    raise RuntimeError("refinance_predecessor_client_mismatch")
                if not cross_client and evidence:
                    raise RuntimeError("legacy_cross_client_evidence_owner_mismatch")
                predecessors.append((predecessor, settlement))
            closing_predecessors = [
                (predecessor, settlement) for predecessor, settlement in predecessors
                if settlement.get("settlement_type", "FULL_CLOSE") == "FULL_CLOSE"
            ]
            if not closing_predecessors:
                raise RuntimeError("refinance_without_full_close_settlement")
            if lifecycle.get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY and not any(
                settlement.get("legacy_cross_client_evidence")
                for _, settlement in closing_predecessors
            ):
                payload["loanIdsToClose"] = sorted(
                    int(predecessor["id"]) for predecessor, _ in closing_predecessors
                )
                if len(closing_predecessors) == 1:
                    payload["loanIdToClose"] = int(closing_predecessors[0][0]["id"])
            else:
                payload.pop("isTopup", None)
                payload.pop("loanIdsToClose", None)
                payload.pop("loanIdToClose", None)
                payload.pop("sourceExactRefinancingQuoteDate", None)
            # Prepare dated source charge ownership before preview/disbursement.
            # The historical-off application carries no operational top-up IDs;
            # its graph is installed atomically by guarded source-exact disbursement.
            for predecessor, settlement in closing_predecessors:
                _prepare_refinance_predecessor(
                    api, predecessor, settlement, attempt_key, full_close=True,
                )
        if (
            lifecycle.get("schedule_reconciliation_policy") == "exact-source-schedule"
            and lifecycle.get("schedule_writer") == "fineract-variable-installments-v1"
        ):
            calculated_schedule = api.calculate_loan_schedule(
                _loan_schedule_calculation_payload(payload)
            )
            schedule_differences = _loan_schedule_differences(
                lifecycle.get("schedule") or [], calculated_schedule,
            )
            if schedule_differences:
                # Amount/date variations require a persisted pending application.
                # Prove that the native base schedule has the same row cardinality
                # before creating that non-posting application.
                try:
                    _source_exact_schedule_variations(
                        lifecycle.get("schedule") or [], calculated_schedule,
                    )
                except RuntimeError as error:
                    if not lifecycle.get("source_exact_manual_fallback"):
                        raise
                    manual_schedule_needed = True
        result = api.request(
            "POST", "loans", payload,
            idempotency_key=_attempt_idempotency_key(action["external_id"], attempt_key),
        )
        loan_id = int(result.get("loanId") or result.get("resourceId"))
        existing = _find_loan(api, action["external_id"])
        if existing is None or int(existing["id"]) != loan_id:
            raise RuntimeError("created_loan_not_recoverable_by_external_id")
    loan_id = int(existing["id"])
    existing = _ensure_pending_native_creation_override(api, existing, action, attempt_key)
    _validate_existing_loan(
        existing, action, product_id,
        check_expected_date=recovered and any(
            event["role"] == "disbursement"
            and event["date"] != lifecycle["application_payload"]["expectedDisbursementDate"]
            for event in lifecycle.get("events") or []
        ),
    )
    if recovered and _recover_aligned_historical_loan(api, existing, action):
        return loan_id, True
    opening_interest_already_posted = (
        lifecycle.get("interest_recalculation_policy") != "daily-native-v1"
        and lifecycle["expected"]["source_state"] == "1"
        and _transaction_by_external_id(existing, _cutover_interest_external_id(action)) is not None
    )
    if (defer_term_selection and existing.get("portfolioAccountGlId") is not None
            and not opening_interest_already_posted):
        # A recovered partial loan may still need its source-exact schedule
        # installed. Clear provisional metadata only when Fineract proves that
        # no native loan journal has used the selected account.
        api.request("POST", f"loans/{loan_id}/source-exact-term-portfolio-account/reset", {})
        existing = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
    existing = _align_loan_expected_maturity(api, existing, lifecycle)
    existing = _ensure_existing_loan_collateral_attachments(
        api, existing, loan_collaterals, action["external_id"], attempt_key,
    )
    _validate_existing_loan_collaterals(existing, loan_collaterals)
    staff_assignment = lifecycle.get("staff_assignment")
    if staff_assignment is None:
        raise RuntimeError("loan_plan_predates_staff_assignment_writer")
    api.upsert_datatable(
        "credesal_loan_staff_assignment", str(loan_id), datatable_api_payload(staff_assignment)
    )
    mora_terms = lifecycle.get("mora_terms")
    if mora_terms is None:
        raise RuntimeError("loan_plan_predates_mora_terms_writer")
    if not mora_terms.get("fineract_starts_on"):
        raise RuntimeError("loan_mora_terms_missing_explicit_fineract_start_date")
    api.upsert_datatable("credesal_loan_mora_terms", str(loan_id), datatable_api_payload(mora_terms))
    legacy_timeline = lifecycle.get("legacy_timeline")
    if legacy_timeline is not None:
        api.upsert_datatable(
            "credesal_loan_legacy_timeline", str(loan_id), datatable_api_payload(legacy_timeline)
        )
    if lifecycle.get("schedule_writer") == "fineract-variable-installments-v1":
        try:
            existing = _ensure_source_exact_pending_schedule(api, existing, action, attempt_key)
        except RuntimeError as error:
            if not lifecycle.get("source_exact_manual_fallback") or not str(error).startswith((
                "loan_source_exact_schedule_preview_mismatch:",
                "loan_source_exact_schedule_installment_count_unsupported:",
                "loan_source_exact_schedule_has_no_supported_variations:",
                "loan_source_exact_schedule_nonpositive_variation_unsupported",
                "existing_loan_schedule_mismatch_before_continue:",
            )):
                raise
            if int((existing.get("status") or {}).get("id") or -1) == 300 and not any(
                _enum_id(transaction.get("type")) == 1
                for transaction in _loan_transactions(existing)
            ):
                raise
            manual_schedule_needed = True

    # Pending schedule variations may move Fineract's expected maturity. Prove
    # the persisted result before approval or the first accounting event.
    if lifecycle.get("source_maturity_pending") and int((existing.get("status") or {}).get("id") or -1) not in {100, 200}:
        raise RuntimeError("source_maturity_pending_loan_has_accounting")
    if int((existing.get("status") or {}).get("id") or -1) in {100, 200} and not lifecycle.get("source_maturity_pending"):
        _verify_loan_term_account_contract(existing, lifecycle, selected=False)

    _ensure_source_exact_guarantors(
        api, loan_id, lifecycle.get("guarantors") or [], action["external_id"], attempt_key
    )

    status = int((existing.get("status") or {}).get("id") or -1)
    if status == 100:
        api.request(
            "POST", f"loans/{loan_id}", {
                **lifecycle["approval_payload"],
                "expectedDisbursementDate": lifecycle["approval_payload"]["expectedDisbursementDate"],
            },
            query={"command": "approve"},
            idempotency_key=_attempt_idempotency_key(f"{action['external_id']}:approve", attempt_key),
        )

    reversed_disbursements = {
        event["original_external_id"] for event in lifecycle["events"]
        if event["role"] == "disbursement-reversal" and event.get("original_external_id")
    }
    refinance = lifecycle.get("refinance")
    loan = existing
    selection_needs_verification = False
    cutover_settlement_event_ids = _full_resync_cutover_insurance_events(loan, action)
    cutover_charge = lifecycle.get("cutover_insurance_charge")
    for event in replay_events:
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        role = event["role"]
        if (not defer_term_selection
                and int((loan.get("status") or {}).get("id") or -1) not in {100, 200}
                and lifecycle.get("schedule_writer") != "fineract-source-exact-active-schedule-v1"):
            loan = _align_loan_expected_maturity(api, loan, lifecycle)
            loan = _ensure_loan_term_account_selection(api, loan)
            _verify_loan_term_account_contract(loan, lifecycle, selected=True)
            selection_needs_verification = False
        existing_transaction = _transaction_by_external_id(loan, event["external_id"])
        if role == "disbursement" and refinance and event["external_id"] == refinance["disbursement_external_id"]:
            topup_disbursements = [
                row for row in _loan_transactions(loan)
                if _enum_id(row.get("type")) == 1 and not _target_transaction_is_reversed(row)
            ]
            if existing_transaction is None and topup_disbursements:
                existing_transaction = topup_disbursements[0]
        existing_refinance_disbursement = existing_transaction is not None
        if role == "disbursement" and event["external_id"] in reversed_disbursements:
            reversed_transaction = _find_loan_transaction(api, loan, event["external_id"])
            if reversed_transaction is not None and _target_transaction_is_reversed(reversed_transaction):
                continue
        if role == "disbursement":
            predecessor_maturities: dict[str, str] = {}
            if refinance and event["external_id"] == refinance["disbursement_external_id"]:
                for settlement in _refinance_settlements(refinance):
                    predecessor = _find_loan(api, settlement["predecessor_external_id"])
                    if predecessor is None:
                        raise RuntimeError("refinance_predecessor_missing_before_disbursement")
                    predecessor_maturities[settlement["predecessor_external_id"]] = _iso_date(
                        (predecessor.get("timeline") or {}).get("expectedMaturityDate"),
                        "predecessor expectedMaturityDate",
                    )
            if existing_transaction is None:
                loan = _align_loan_expected_maturity(api, loan, lifecycle)
                _verify_loan_term_account_contract(loan, lifecycle, selected=False)
                status = int((loan.get("status") or {}).get("id") or -1)
                if status != 200:
                    raise RuntimeError(f"loan_not_approved_before_disbursement:{status}")
                if refinance and event["external_id"] == refinance["disbursement_external_id"]:
                    for settlement in _refinance_settlements(refinance):
                        predecessor = _find_loan(api, settlement["predecessor_external_id"])
                        if predecessor is None:
                            raise RuntimeError("refinance_predecessor_missing_before_disbursement")
                        predecessor_status = int((predecessor.get("status") or {}).get("id") or -1)
                        if predecessor_status != 300:
                            raise RuntimeError(f"refinance_predecessor_not_active:{predecessor_status}")
                        if settlement.get("settlement_type", "FULL_CLOSE") == "FULL_CLOSE":
                            _prepare_refinance_predecessor(
                                api, predecessor, settlement, attempt_key,
                                full_close=True, restore_selection=False,
                            )
                        else:
                            _prepare_refinance_predecessor(
                                api, predecessor, settlement, attempt_key,
                                full_close=False, restore_selection=False,
                            )
                disbursement_payload = {
                    "actualDisbursementDate": event["date"], "transactionAmount": event["amount"],
                    "dateFormat": "yyyy-MM-dd", "locale": "en",
                }
                disbursement_command = "sourceExactDisburse"
                disbursement_payload["externalId"] = event["external_id"]
                if refinance and event["external_id"] == refinance["disbursement_external_id"]:
                    disbursement_command = (
                        "sourceExactHistoricalRefinancingDisburse"
                        if refinance.get("historical_insert_repair")
                        else "sourceExactRefinancingDisburse"
                    )
                    settlements = _refinance_settlements(refinance)
                    disbursement_payload["refinancingSettlements"] = []
                    if refinance.get("historical_insert_repair"):
                        disbursement_payload["expectedLaterTransactions"] = [
                            transaction
                            for settlement in settlements
                            for transaction in settlement.get("expected_later_transactions") or []
                        ]
                    for settlement in settlements:
                        settlement_payload = {
                            "loanIdToClose": int(_find_loan(api, settlement["predecessor_external_id"])["id"]),
                            "repaymentExternalId": settlement["payoff_external_id"],
                            "transferExternalId": settlement.get("transfer_external_id")
                            or settlement["topup_transfer_external_id"],
                            "principalPortion": settlement["payoff_allocation"]["principal"],
                            "interestPortion": settlement["payoff_allocation"]["interest"],
                            "feeChargesPortion": settlement["payoff_allocation"]["fee"],
                            "penaltyChargesPortion": settlement["payoff_allocation"]["penalty"],
                            "locale": "en",
                            "settlementType": settlement.get("settlement_type", "FULL_CLOSE"),
                        }
                        fee_charge_external_id = _refinance_fee_charge_external_id(settlement)
                        if fee_charge_external_id is not None:
                            settlement_payload["feeChargeExternalId"] = fee_charge_external_id
                        evidence = settlement.get("legacy_cross_client_evidence")
                        if evidence:
                            settlement_payload.update({
                                "legacyCrossClientSettlement": True,
                                "authorizationBasis": evidence["authorization_basis"],
                                "sourceSystem": evidence["source_system"],
                                "sourceLiquidationId": evidence["source_liquidation_id"],
                                "sourcePayoffMovementId": evidence["source_payoff_movement_id"],
                                "sourceOperatorId": evidence["source_operator_id"],
                                "sourcePayoffDate": evidence["source_payoff_date"],
                                "dateFormat": "yyyy-MM-dd",
                            })
                        disbursement_payload["refinancingSettlements"].append(settlement_payload)
                api.request("POST", f"loans/{loan_id}", disbursement_payload, query={"command": disbursement_command},
                    idempotency_key=_attempt_idempotency_key(event["external_id"], attempt_key))
                selection_needs_verification = True
            if refinance and event["external_id"] == refinance["disbursement_external_id"]:
                for settlement in _refinance_settlements(refinance):
                    predecessor = _find_loan(api, settlement["predecessor_external_id"])
                    if predecessor is None:
                        raise RuntimeError("refinance_predecessor_missing_after_disbursement")
                    predecessor_status = int((predecessor.get("status") or {}).get("id") or -1)
                    residual = _amount((predecessor.get("summary") or {}).get("totalOutstanding"))
                    if settlement.get("settlement_type", "FULL_CLOSE") == "PARTIAL_PAYDOWN":
                        partial_payment = _find_loan_transaction(
                            api, predecessor, settlement["payoff_external_id"]
                        )
                        if partial_payment is None:
                            raise RuntimeError("partial_refinance_payment_not_recoverable")
                        _verify_repayment_allocation(partial_payment, {
                            "allocation": settlement["payoff_allocation"]
                        })
                        if not _partial_refinance_status_matches(
                            settlement, predecessor_status, residual,
                            disbursement_already_posted=existing_refinance_disbursement,
                        ):
                            raise RuntimeError(
                                "partial_refinance_predecessor_not_active_after_payment:"
                                f"{predecessor_status}:{residual}"
                            )
                        continue
                    if lifecycle.get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY:
                        payment = _find_loan_transaction(api, predecessor, settlement["payoff_external_id"])
                        if payment is None or not _transaction_date_matches(payment, {"date": settlement["payoff_date"]}):
                            raise RuntimeError("historical_refinance_payment_missing_or_wrong_date")
                        _verify_transaction_amount(payment, {"external_id": settlement["payoff_external_id"], "amount": settlement["payoff_amount"]})
                        _verify_repayment_allocation(payment, {"allocation": settlement["payoff_allocation"]})
                        continue
                    final_bridge = _find_loan_transaction(
                        api, predecessor, settlement["final_adjustment_external_id"]
                    )
                    if residual > Decimal("0.01"):
                        residual_allocation = _loan_outstanding_allocation(predecessor)
                        if final_bridge is None:
                            api.request(
                                "POST", f"loans/{int(predecessor['id'])}/transactions", {
                                "transactionDate": settlement["payoff_date"],
                                "transactionAmount": format(residual, "f"),
                                "externalId": settlement["final_adjustment_external_id"],
                                "principalPortion": format(residual_allocation["principal"], "f"),
                                "interestPortion": format(residual_allocation["interest"], "f"),
                                "feeChargesPortion": format(residual_allocation["fee"], "f"),
                                "penaltyChargesPortion": format(residual_allocation["penalty"], "f"),
                                "dateFormat": "yyyy-MM-dd", "locale": "en",
                            }, query={"command": "sourceExactGoodwillCredit"},
                            idempotency_key=_attempt_idempotency_key(
                                settlement["final_adjustment_external_id"], attempt_key
                            ),
                        )
                        predecessor = _find_loan(api, settlement["predecessor_external_id"])
                        final_bridge = _find_loan_transaction(
                            api, predecessor, settlement["final_adjustment_external_id"]
                        )
                        if final_bridge is None:
                            raise RuntimeError("refinance_final_component_bridge_not_recoverable")
                        _verify_repayment_allocation(final_bridge, {
                            "allocation": {
                                key: format(value, "f") for key, value in residual_allocation.items()
                            }
                        })
                        predecessor_status = int((predecessor.get("status") or {}).get("id") or -1)
                        residual = _amount((predecessor.get("summary") or {}).get("totalOutstanding"))
                    if predecessor_status not in {600, 601, 602, 700} or residual > Decimal("0.01"):
                        raise RuntimeError(
                            f"refinance_predecessor_not_closed_after_refinancing:{predecessor_status}:{residual}"
                        )
                # The refinancing command and terminal bridge can both adjust the
                # predecessor's expected dates. Select only after all historical
                # settlement mutations have finished.
                for predecessor_external_id, frozen_maturity in predecessor_maturities.items():
                    predecessor = _find_loan(api, predecessor_external_id)
                    if predecessor is None:
                        raise RuntimeError("refinance_predecessor_missing_before_term_restoration")
                    _restore_refinance_predecessor_term_selection(
                        api, predecessor, frozen_maturity,
                    )
            if lifecycle.get("schedule_writer") == "fineract-source-exact-active-schedule-v1":
                loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
                loan = _ensure_source_exact_active_schedule(api, loan, action, attempt_key)
            elif manual_schedule_needed:
                loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
                loan = _ensure_source_exact_initial_manual_schedule(api, loan, action, attempt_key)
        elif role == "source-exact-component-reallocation":
            if existing_transaction is None:
                status = int((loan.get("status") or {}).get("id") or -1)
                if status != 300:
                    raise RuntimeError(f"loan_not_active_before_component_reallocation:{status}")
                reversal_ids = ",".join(event["source_reversal_movement_ids"])
                payload = {
                    "transactionDate": event["date"], "transactionAmount": "0.00",
                    "externalId": event["external_id"], "dateFormat": "yyyy-MM-dd", "locale": "en",
                    "principalPortion": event["allocation"]["principal"],
                    "interestPortion": event["allocation"]["interest"],
                    "feeChargesPortion": "0.00", "penaltyChargesPortion": "0.00",
                    "sourceSystem": SOURCE_SYSTEM, "sourceReversalMovementIds": reversal_ids,
                    "sourceRepaymentMovementId": event["source_repayment_movement_id"],
                    "note": (f"Arissto component reallocation: reversals {reversal_ids}; "
                             f"repayment {event['source_repayment_movement_id']}"),
                }
                api.request(
                    "POST", f"loans/{loan_id}/transactions", payload,
                    query={"command": "sourceExactComponentReallocation"},
                    idempotency_key=_attempt_idempotency_key(event["external_id"], attempt_key),
                )
                loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
                existing_transaction = _transaction_by_external_id(loan, event["external_id"])
                if existing_transaction is None:
                    raise RuntimeError(f"created_component_reallocation_not_recoverable:{event['external_id']}")
            _verify_transaction_amount(existing_transaction, event)
            if not _transaction_date_matches(existing_transaction, event):
                raise RuntimeError(f"loan_transaction_date_mismatch:{event['external_id']}")
            _verify_repayment_allocation(existing_transaction, event)
        elif role in {"repayment", "adjusted-repayment", "mobile-collection-repayment"}:
            # A reversed source repayment is posted only so its paired reversal has a native transaction to undo.
            # Creating persistent charge rows for it would leave those charges active and outstanding after the
            # transaction reversal, manufacturing a balance that does not exist in Arissto.
            source_reversed = bool(event.get("source_reversed"))
            # Charges are prerequisites for posting, not for recovering a
            # source repayment already present on this loan. Native processing
            # can leave its historical charge inactive (and absent from this
            # API collection). Recreating it would manufacture a new obligation.
            # Existing repayments still pass amount/date/allocation checks below.
            if existing_transaction is None and not source_reversed and _amount(event["allocation"]["penalty"]) > 0:
                loan = _ensure_source_penalty_charge(api, loan, event, attempt_key)
            fee_charge_external_id = None
            if not source_reversed and _amount(event["allocation"]["fee"]) > 0:
                if event["external_id"] in cutover_settlement_event_ids:
                    insurance_guard = action.get("full_resync_insurance_guard") or {}
                    fee_charge_external_id = (
                        str(cutover_charge["external_id"]) if cutover_charge is not None
                        else insurance_guard.get("charge_external_id")
                    )
                    if fee_charge_external_id is None:
                        raise RuntimeError("full_resync_cutover_insurance_plan_missing")
                    if _loan_charge_by_external_id(loan, fee_charge_external_id) is None:
                        raise RuntimeError(
                            f"full_resync_cutover_insurance_charge_missing:{fee_charge_external_id}"
                        )
                else:
                    if existing_transaction is None:
                        loan = _ensure_source_insurance_charges(api, loan, event, attempt_key)
                    # Recovery still validates the declared identity/amount here
                    # and the paid historical charge at lifecycle finalization.
                    fee_charges = event.get("historical_insurance_charges") or []
                    if len(fee_charges) != 1:
                        raise RuntimeError(f"source_exact_fee_charge_identity_ambiguous:{event['external_id']}")
                    if _amount(fee_charges[0]["amount"]) != _amount(event["allocation"]["fee"]):
                        raise RuntimeError(f"source_exact_fee_charge_amount_mismatch:{event['external_id']}")
                    fee_charge_external_id = str(fee_charges[0]["external_id"])
            if existing_transaction is None:
                status = int((loan.get("status") or {}).get("id") or -1)
                if status != 300:
                    raise RuntimeError(f"loan_not_active_before_repayment:{status}")
                payload = {
                    "transactionDate": event["date"], "transactionAmount": event["amount"],
                    "externalId": event["external_id"], "dateFormat": "yyyy-MM-dd", "locale": "en",
                    "principalPortion": event["allocation"]["principal"],
                    "interestPortion": event["allocation"]["interest"],
                    "feeChargesPortion": event["allocation"]["fee"],
                    "penaltyChargesPortion": event["allocation"]["penalty"],
                }
                if source_reversed:
                    payload["transientChargeAllocation"] = True
                if fee_charge_external_id is not None:
                    payload["feeChargeExternalId"] = fee_charge_external_id
                if event.get("payment_type_id") is not None:
                    payload["paymentTypeId"] = int(event["payment_type_id"])
                api.request(
                    "POST", f"loans/{loan_id}/transactions", payload,
                    query={"command": "sourceExactRepayment"},
                    idempotency_key=_attempt_idempotency_key(event["external_id"], attempt_key),
                )
                loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
                existing_transaction = _transaction_by_external_id(loan, event["external_id"])
                if existing_transaction is None:
                    raise RuntimeError(f"created_repayment_not_recoverable:{event['external_id']}")
            _verify_transaction_amount(existing_transaction, event)
            if not _transaction_date_matches(existing_transaction, event):
                raise RuntimeError(f"loan_transaction_date_mismatch:{event['external_id']}")
            _verify_repayment_allocation(existing_transaction, event)
            if event["external_id"] in cutover_settlement_event_ids and fee_charge_external_id is not None:
                _verify_transaction_fee_charge(loan, existing_transaction, fee_charge_external_id)
        elif role == "native-refinance-payoff":
            # The successor top-up disbursement creates this repayment
            # atomically; the predecessor action only freezes the source fact.
            continue
        elif role == "repayment-reversal":
            original = _find_loan_transaction(api, loan, event["original_external_id"])
            if original is None:
                raise RuntimeError(f"reversal_original_missing:{event['original_external_id']}")
            if not _target_transaction_is_reversed(original):
                api.request(
                    "POST",
                    f"loans/{loan_id}/transactions/{int(original['id'])}",
                    {
                        "transactionDate": event["date"],
                        "transactionAmount": "0.00",
                        "reversalExternalId": event["external_id"],
                        "dateFormat": "yyyy-MM-dd",
                        "locale": "en",
                    },
                    query={"command": "sourceExactReversal"},
                    idempotency_key=_attempt_idempotency_key(event["external_id"], attempt_key),
                )
        elif role == "disbursement-reversal":
            original = _find_loan_transaction(api, loan, event["original_external_id"])
            if original is None:
                raise RuntimeError(f"reversal_original_missing:{event['original_external_id']}")
            if not _target_transaction_is_reversed(original):
                api.request(
                    "POST", f"loans/{loan_id}", {}, query={"command": "sourceExactUndoDisbursal"},
                    idempotency_key=_attempt_idempotency_key(event["external_id"], attempt_key),
                )
        else:
            raise RuntimeError(f"unsupported_frozen_loan_event:{role}")

    if not defer_term_selection and (
            selection_needs_verification or lifecycle.get("schedule_writer") == "fineract-source-exact-active-schedule-v1"):
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        if int((loan.get("status") or {}).get("id") or -1) not in {100, 200}:
            loan = _align_loan_expected_maturity(api, loan, lifecycle)
            loan = _ensure_loan_term_account_selection(api, loan)
            _verify_loan_term_account_contract(loan, lifecycle, selected=True)

    if not finalize:
        return loan_id, recovered

    if lifecycle.get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY:
        _verify_historical_insurance_charge_settlement(loan, lifecycle, cutover_settlement_event_ids, api=api)
        return loan_id, recovered
    return _finalize_loan_history(api, loan, action, attempt_key, recovered, defer_term_selection)


def _verify_complete_historical_replay(api: FineractApi, action: dict[str, Any]) -> None:
    lifecycle = action["lifecycle"]
    loan = _find_loan(api, action["external_id"])
    if loan is None or loan.get("isInterestRecalculationEnabled") is not False:
        raise RuntimeError("historical_replay_native_loan_missing_or_recalculation_on")
    cutoff = lifecycle["migration_cutover_date"]
    reversals = {e["original_external_id"] for e in lifecycle["events"]
                 if e["role"] in {"repayment-reversal", "disbursement-reversal"}}
    refinance = lifecycle.get("refinance")
    for event in lifecycle["events"]:
        if event["date"] >= cutoff:
            raise RuntimeError("historical_replay_event_outside_source_window")
        if event["role"] in {"repayment-reversal", "disbursement-reversal"}:
            original = _find_loan_transaction(api, loan, event["original_external_id"])
            if original is None or not _target_transaction_is_reversed(original):
                raise RuntimeError("historical_replay_reversal_missing")
            if event["role"] == "repayment-reversal" and not _target_reversal_date_matches(original, event):
                raise RuntimeError("historical_replay_reversal_date_mismatch")
            continue
        is_refinance = bool(refinance and event["role"] == "disbursement"
                            and event["external_id"] == refinance["disbursement_external_id"])
        # A fully cashless refinance has no cash transaction. The generic
        # reconciliation lookup aliases a settlement disbursement in that case;
        # using it here would count that transfer twice below.
        transaction = (_find_loan_transaction(api, loan, event["external_id"]) if is_refinance
                       else _find_reconciliation_transaction(api, loan, event))
        if transaction is None and not is_refinance:
            raise RuntimeError("historical_replay_event_missing:" + event["external_id"])
        represented = _amount((transaction or {}).get("amount"))
        if transaction is not None:
            if not _transaction_date_matches(transaction, event):
                raise RuntimeError("historical_replay_event_date_mismatch:" + event["external_id"])
            if _target_transaction_is_reversed(transaction) != (event["external_id"] in reversals):
                raise RuntimeError("historical_replay_event_reversal_mismatch:" + event["external_id"])
            if event["role"] != "disbursement":
                _verify_repayment_allocation(transaction, event)
        if is_refinance:
            for settlement in _refinance_settlements(refinance):
                transfer_id = settlement.get("transfer_external_id") or settlement["topup_transfer_external_id"]
                transfer = _find_loan_transaction(api, loan, transfer_id)
                if transfer is None or not _transaction_date_matches(transfer, event):
                    raise RuntimeError("historical_refinance_transfer_missing_or_wrong_date")
                _verify_transaction_amount(transfer, {"external_id": transfer_id, "amount": settlement["payoff_amount"]})
                represented += _amount(transfer["amount"])
                predecessor = _find_loan(api, settlement["predecessor_external_id"])
                if predecessor is None:
                    raise RuntimeError("historical_refinance_predecessor_missing")
                for bridge_id in (settlement["adjustment_external_id"], settlement["final_adjustment_external_id"]):
                    if _find_loan_transaction(api, predecessor, bridge_id) is not None:
                        raise RuntimeError("historical_refinance_interim_bridge_present")
                payment = _find_loan_transaction(api, predecessor, settlement["payoff_external_id"])
                if payment is None or not _transaction_date_matches(payment, {"date": settlement["payoff_date"]}):
                    raise RuntimeError("historical_refinance_payoff_missing_or_wrong_date")
                _verify_repayment_allocation(payment, {"allocation": settlement["payoff_allocation"]})
                _verify_transaction_amount(payment, {"external_id": settlement["payoff_external_id"], "amount": settlement["payoff_amount"]})
        if represented != _amount(event["amount"]):
            raise RuntimeError("historical_replay_event_amount_mismatch:" + event["external_id"])


def _finalize_loan_history(
    api: FineractApi, loan: dict[str, Any], action: dict[str, Any], attempt_key: str | None,
    recovered: bool = True, defer_term_selection: bool = True,
) -> tuple[int, bool]:
    lifecycle = action["lifecycle"]
    loan_id = int(loan["id"])
    cutover_charge = lifecycle.get("cutover_insurance_charge")
    cutover_settlement_event_ids = _full_resync_cutover_insurance_events(loan, action)
    if cutover_charge is not None and not action.get("full_resync_insurance_guard"):
        loan = _ensure_cutover_insurance_charge(api, loan, action, attempt_key)

    if not lifecycle.get("final_metric_alignment"):
        loan = _rebase_full_resync_cutover_insurance(api, loan, action, attempt_key)

    recurring_charge = lifecycle.get("recurring_insurance_charge")
    if recurring_charge is not None:
        loan = _ensure_recurring_insurance_charge(api, loan, recurring_charge, attempt_key)

    _verify_historical_insurance_charge_settlement(
        loan, lifecycle, cutover_settlement_event_ids, api=api,
    )

    adjustment = lifecycle.get("terminal_adjustment")
    if adjustment is not None:
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        status = int((loan.get("status") or {}).get("id") or -1)
        existing_adjustment = _transaction_by_external_id(loan, adjustment["external_id"])
        if existing_adjustment is None and status in {600, 601, 602, 700}:
            existing_adjustment = _find_loan_transaction(api, loan, adjustment["external_id"])
        if existing_adjustment is None and status == 300:
            allocation = _terminal_adjustment_allocation(loan, lifecycle["expected"])
            amount = sum(allocation.values(), Decimal("0.00"))
            maximum = _amount(adjustment["maximum_amount"])
            if amount > maximum:
                raise RuntimeError(
                    f"loan_cutover_adjustment_exceeds_frozen_maximum:"
                    f"{adjustment['external_id']}:{amount}:{maximum}"
                )
            if amount > Decimal("0.00"):
                api.request(
                    "POST", f"loans/{loan_id}/transactions", {
                        "transactionDate": adjustment["date"], "transactionAmount": format(amount, "f"),
                        "externalId": adjustment["external_id"],
                        "principalPortion": format(allocation["principal"], "f"),
                        "interestPortion": format(allocation["interest"], "f"),
                        "feeChargesPortion": format(allocation["fee"], "f"),
                        "penaltyChargesPortion": format(allocation["penalty"], "f"),
                        "dateFormat": "yyyy-MM-dd", "locale": "en",
                    }, query={"command": adjustment["command"]},
                    idempotency_key=_attempt_idempotency_key(adjustment["external_id"], attempt_key),
                )
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        status = int((loan.get("status") or {}).get("id") or -1)
        terminal_deltas = _terminal_adjustment_allocation(loan, lifecycle["expected"])
        remaining = sum(terminal_deltas.values(), Decimal("0.00"))
        if status not in {600, 601, 602, 700} or remaining > Decimal("0.01"):
            raise RuntimeError(f"loan_cutover_adjustment_did_not_close:{status}:{remaining}")

    if lifecycle.get("migration_cutover_date"):
        # Event replay can change the native loan status. In particular, undoing
        # a disbursement moves an active loan back to Approved. Always decide
        # whether accrual catch-up applies from the persisted post-replay state,
        # not from the snapshot loaded before the last lifecycle mutation.
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        if int((loan.get("status") or {}).get("id") or -1) == 300:
            if not lifecycle.get("final_metric_alignment"):
                loan = _ensure_source_mora_opening_charge(api, loan, action, attempt_key)
            if loan.get("isFrozen"):
                # A completed prior attempt installed the freeze only after
                # catch-up. Revalidate its source history before skipping the
                # command, which cannot run on an already-frozen loan.
                if not lifecycle.get("source_freeze_events"):
                    raise RuntimeError("loan_frozen_without_source_history")
                loan = _ensure_source_exact_freeze_history(api, loan, action, attempt_key)
            else:
                loan = _ensure_source_exact_accrual_catchup(api, loan, action, attempt_key)
                loan = _ensure_source_exact_freeze_history(api, loan, action, attempt_key)
            if not lifecycle.get("final_metric_alignment") and lifecycle.get("interest_recalculation_policy") != "daily-native-v1":
                _assert_active_cutover_components(loan, lifecycle)
        elif (int((loan.get("status") or {}).get("id") or -1) == 600
                and lifecycle.get("source_freeze_history_mode") == "repaid-history-v2"):
            loan = _ensure_source_exact_freeze_history(api, loan, action, attempt_key)
    if defer_term_selection:
        loan = api.request("GET", f"loans/{loan_id}", query={"associations": "all"})
        if int((loan.get("status") or {}).get("id") or -1) not in {100, 200}:
            loan = _align_loan_expected_maturity(api, loan, lifecycle)
            loan = _ensure_loan_term_account_selection(api, loan)
            _verify_loan_term_account_contract(loan, lifecycle, selected=True)
    return loan_id, recovered


@dataclass(frozen=True)
class LoanApplyControls:
    workers: int = DEFAULT_LOAN_WORKERS
    pause_seconds: float = DEFAULT_FINERACT_PAUSE_SECONDS
    recovery_attempts: int = DEFAULT_FINERACT_RECOVERY_ATTEMPTS

    @classmethod
    def configured(
        cls,
        workers: int | None = None,
        pause_seconds: float | None = None,
        recovery_attempts: int | None = None,
    ) -> "LoanApplyControls":
        defaults = cls(
            workers=int(os.getenv("ARISSTO_SYNC_LOAN_WORKERS", str(DEFAULT_LOAN_WORKERS))),
            pause_seconds=float(os.getenv(
                "ARISSTO_SYNC_FINERACT_PAUSE_SECONDS", str(DEFAULT_FINERACT_PAUSE_SECONDS)
            )),
            recovery_attempts=int(os.getenv(
                "ARISSTO_SYNC_FINERACT_RECOVERY_ATTEMPTS", str(DEFAULT_FINERACT_RECOVERY_ATTEMPTS)
            )),
        )
        return cls(
            workers=defaults.workers if workers is None else workers,
            pause_seconds=defaults.pause_seconds if pause_seconds is None else pause_seconds,
            recovery_attempts=defaults.recovery_attempts if recovery_attempts is None else recovery_attempts,
        )

    def __post_init__(self) -> None:
        if not 1 <= self.workers <= MAX_LOAN_WORKERS:
            raise ValueError(f"Loan workers must be between 1 and {MAX_LOAN_WORKERS}")
        if not 0 <= self.pause_seconds <= 900:
            raise ValueError("Fineract pause seconds must be between 0 and 900")
        if not 1 <= self.recovery_attempts <= 10:
            raise ValueError("Fineract recovery attempts must be between 1 and 10")


class _FineractCircuitBreaker:
    """Pause all loan workers and admit one recovery probe after a transient failure."""

    def __init__(self, pause_seconds: float):
        self.pause_seconds = pause_seconds
        self._condition = threading.Condition()
        self._paused_until = 0.0
        self._recovery_probe_active = False

    def before_attempt(self) -> bool:
        with self._condition:
            while True:
                remaining = self._paused_until - time.monotonic()
                if remaining > 0:
                    self._condition.wait(remaining)
                    continue
                if self._paused_until:
                    if self._recovery_probe_active:
                        self._condition.wait()
                        continue
                    self._recovery_probe_active = True
                    return True
                return False

    def service_available(self, recovery_probe: bool) -> None:
        if not recovery_probe:
            return
        with self._condition:
            self._paused_until = 0.0
            self._recovery_probe_active = False
            self._condition.notify_all()

    def transient_failure(self) -> None:
        with self._condition:
            self._paused_until = max(self._paused_until, time.monotonic() + self.pause_seconds)
            self._recovery_probe_active = False
            self._condition.notify_all()


def _is_transient_fineract_error(exc: Exception) -> bool:
    if isinstance(exc, (requests.ConnectionError, requests.Timeout)):
        return True
    return isinstance(exc, FineractError) and exc.status_code in TRANSIENT_FINERACT_STATUSES


def _with_fineract_recovery(operation: Any, gate: _FineractCircuitBreaker, attempts: int) -> Any:
    last_error: Exception | None = None
    for _attempt in range(attempts):
        recovery_probe = gate.before_attempt()
        try:
            result = operation()
        except Exception as exc:
            if not _is_transient_fineract_error(exc):
                gate.service_available(recovery_probe)
                raise
            last_error = exc
            gate.transient_failure()
        else:
            gate.service_available(recovery_probe)
            return result
    if last_error is None:  # pragma: no cover - controls reject zero attempts
        raise RuntimeError("Fineract recovery exhausted without an error")
    raise last_error


class LoanComponentApplyError(RuntimeError):
    def __init__(self, source_key: str, cause: Exception):
        detail = (str(cause).splitlines() or [""])[0]
        super().__init__(f"{source_key}:{type(cause).__name__}:{detail}")
        self.source_key = source_key
        self.cause = cause


class ClientOfficeTransferLoanMismatch(RuntimeError):
    def __init__(self, source_key: str, reason: str = "client_office_transfer_active_loan_set_mismatch"):
        super().__init__(reason)
        self.source_key = source_key


def _refinance_components(actions: list[dict[str, Any]]) -> list[list[dict[str, Any]]]:
    """Group selected loans that share a native refinancing relationship."""
    by_key = {action["source_key"]: action for action in actions}
    adjacent: dict[str, set[str]] = {key: set() for key in by_key}
    for action in actions:
        for dependency in action.get("depends_on", []):
            if dependency in by_key:
                adjacent[action["source_key"]].add(dependency)
                adjacent[dependency].add(action["source_key"])
    remaining = set(by_key)
    components = []
    while remaining:
        frontier = [min(remaining)]
        keys = set()
        while frontier:
            key = frontier.pop()
            if key in keys:
                continue
            keys.add(key)
            frontier.extend(adjacent[key] - keys)
        remaining -= keys
        components.append([by_key[key] for key in sorted(keys)])
    return components


def _has_partial_refinance(component: list[dict[str, Any]]) -> bool:
    return any(
        settlement.get("settlement_type") == "PARTIAL_PAYDOWN"
        for action in component
        for settlement in _refinance_settlements(
            (action.get("lifecycle") or {}).get("refinance")
        )
    )


def _event_prefix(
    action: dict[str, Any], external_id: str, *, include_event: bool,
) -> list[dict[str, Any]]:
    events = (action.get("lifecycle") or {}).get("events") or []
    matching = [index for index, event in enumerate(events) if event["external_id"] == external_id]
    if len(matching) != 1:
        raise RuntimeError(f"loan_component_event_identity_ambiguous:{action['source_key']}:{external_id}")
    return events[:matching[0] + (1 if include_event else 0)]


def _replay_refinance_component(
    component: list[dict[str, Any]], apply_phase: Any,
) -> dict[str, tuple[int, bool]]:
    """Post dated refinance boundaries before replaying later loan events."""
    by_key = {action["source_key"]: action for action in component}
    successors = {
        action["source_key"]: action for action in component
        if (action.get("lifecycle") or {}).get("refinance")
    }
    completed_successors: set[str] = set()
    processed_counts: dict[str, int] = {}
    final_results: dict[str, tuple[int, bool]] = {}

    def phase(action: dict[str, Any], events: list[dict[str, Any]], finalize: bool) -> tuple[int, bool]:
        key = action["source_key"]
        if not finalize and processed_counts.get(key, -1) >= len(events):
            return (0, True)
        try:
            result = apply_phase(action, events, finalize)
        except Exception as exc:
            raise LoanComponentApplyError(key, exc) from exc
        processed_counts[key] = len(events)
        return result

    while len(completed_successors) < len(successors):
        ready = []
        for key, action in successors.items():
            if key in completed_successors:
                continue
            refinance = action["lifecycle"]["refinance"]
            predecessor_keys = [
                loan_action_key(settlement["predecessor_source_key"])
                for settlement in _refinance_settlements(refinance)
            ]
            if any(predecessor in successors and predecessor not in completed_successors
                   for predecessor in predecessor_keys):
                continue
            disbursement = next(
                (event for event in action["lifecycle"]["events"]
                 if event["external_id"] == refinance["disbursement_external_id"]),
                None,
            )
            if disbursement is None:
                raise LoanComponentApplyError(key, RuntimeError("refinance_disbursement_event_missing"))
            ready.append((disbursement["date"], key, action))
        if not ready:
            raise RuntimeError("loan_component_refinance_cycle_or_missing_predecessor")
        _, key, action = min(ready)
        refinance = action["lifecycle"]["refinance"]
        for settlement in _refinance_settlements(refinance):
            predecessor_key = loan_action_key(settlement["predecessor_source_key"])
            predecessor = by_key.get(predecessor_key)
            if predecessor is None:
                raise LoanComponentApplyError(key, RuntimeError(
                    f"refinance_predecessor_action_missing:{predecessor_key}"
                ))
            prefix = _event_prefix(predecessor, settlement["payoff_external_id"], include_event=False)
            phase(predecessor, prefix, False)
        prefix = _event_prefix(action, refinance["disbursement_external_id"], include_event=True)
        phase(action, prefix, False)
        completed_successors.add(key)

    remaining = dict(by_key)
    while remaining:
        ready = [
            action for action in remaining.values()
            if not any(dependency in remaining for dependency in action.get("depends_on", []))
        ]
        if not ready:
            raise RuntimeError("loan_component_finalization_dependency_cycle")
        for action in sorted(ready, key=lambda value: value["source_key"]):
            key = action["source_key"]
            final_results[key] = phase(action, action["lifecycle"]["events"], True)
            del remaining[key]
    return final_results




def _native_client_office_transfer_snapshot(
    settings: Settings, event: dict[str, Any],
) -> tuple[int, str | None, int, int, list[int]]:
    if not settings.target.pg_url:
        raise RuntimeError("client_office_transfer_requires_target_postgres")
    with postgres_connection(settings.target.pg_url) as conn:
        client = conn.execute(
            "SELECT office_id,office_joining_date FROM m_client WHERE id=%s",
            (int(event["client_id"]),),
        ).fetchone()
        if client is None:
            raise RuntimeError("client_office_transfer_target_disappeared")
        rows = conn.execute(
            "SELECT transfer_type,COUNT(*) FROM m_client_transfer_details "
            "WHERE client_id=%s AND from_office_id=%s AND to_office_id=%s "
            "AND proposed_transfer_date=%s AND transfer_type IN (1,2) "
            "GROUP BY transfer_type",
            (int(event["client_id"]), int(event["from_office_id"]),
             int(event["to_office_id"]), event["effective_date"]),
        ).fetchall()
        counts = {int(transfer_type): int(count) for transfer_type, count in rows}
        active_loan_rows = conn.execute(
            "SELECT l.id FROM m_loan l WHERE l.client_id=%s "
            "AND l.loan_status_id IN (300,700) "
            "AND EXISTS (SELECT 1 FROM m_loan_transaction t WHERE t.loan_id=l.id "
            "AND t.transaction_type_enum=1 AND t.is_reversed=false) ORDER BY l.id",
            (int(event["client_id"]),),
        ).fetchall()
    joining = client[1].isoformat() if client[1] is not None else None
    return (int(client[0]), joining, counts.get(1, 0), counts.get(2, 0),
            [int(row[0]) for row in active_loan_rows])



def _expected_native_transfer_loan_ids(
    settings: Settings, event: dict[str, Any], *, verify_pretransfer_balance: bool,
) -> list[int]:
    expected = {
        f"ARISSTO:CRD:{item['source_loan_id']}": item
        for item in event.get("active_source_loans") or []
    }
    with postgres_connection(settings.target.pg_url) as conn:
        rows = conn.execute(
            "SELECT external_id,id,loan_status_id,principal_outstanding_derived FROM m_loan "
            "WHERE client_id=%s AND (external_id=ANY(%s) OR loan_status_id IN (300,700))",
            (int(event["client_id"]), list(expected)),
        ).fetchall()
    by_external = {str(external_id): (int(loan_id), int(status), _amount(balance))
                   for external_id, loan_id, status, balance in rows}
    if not set(expected).issubset(by_external):
        raise RuntimeError("expected_client_office_transfer_loan_missing")
    if verify_pretransfer_balance:
        active = {external_id for external_id, (_, status, _) in by_external.items()
                  if status in {300, 700}}
        deferred = {row["loanExternalId"] for row in event.get("deferredClosedLoans", [])}
        if deferred & set(expected):
            raise RuntimeError("client_office_transfer_closed_active_overlap")
        if active - deferred != set(expected):
            different = (active - deferred) ^ set(expected)
            if len(different) == 1:
                external_id = next(iter(different))
                if external_id.startswith("ARISSTO:CRD:"):
                    source_loan_id = external_id.removeprefix("ARISSTO:CRD:")
                    if source_loan_id.isdigit():
                        raise ClientOfficeTransferLoanMismatch(f"loan:{int(source_loan_id)}")
            raise RuntimeError("client_office_transfer_active_loan_set_mismatch")
        for external_id, source_loan in expected.items():
            if "principal_balance" not in source_loan:
                raise RuntimeError("client_office_transfer_requires_component_snapshot_plan")
            native_principal = by_external[external_id][2]
            if abs(native_principal - _amount(source_loan["principal_balance"])) > Decimal("0.01"):
                raise ClientOfficeTransferLoanMismatch(
                    f"loan:{int(source_loan['source_loan_id'])}",
                    "client_office_transfer_pretransfer_principal_mismatch",
                )
    return sorted(by_external[key][0] for key in expected)


def _verify_native_client_office_transfer_loans(
    settings: Settings, event: dict[str, Any], active_loan_ids: list[int],
) -> None:
    if not active_loan_ids:
        return
    with postgres_connection(settings.target.pg_url) as conn:
        rows = conn.execute(
            "SELECT t.loan_id,l.external_id,t.transaction_type_enum,t.office_id,t.transaction_date,t.amount,"
            "t.principal_portion_derived,t.interest_portion_derived,t.fee_charges_portion_derived,t.penalty_charges_portion_derived "
            "FROM m_loan_transaction t JOIN m_loan l ON l.id=t.loan_id WHERE t.loan_id=ANY(%s) "
            "AND t.transaction_type_enum IN (12,13) AND t.transaction_date=%s "
            "AND t.is_reversed=false ORDER BY t.loan_id,t.transaction_type_enum",
            (active_loan_ids, event["effective_date"]),
        ).fetchall()
    by_loan: dict[int, dict[int, tuple[Any, ...]]] = defaultdict(dict)
    loan_external_ids: dict[int, str] = {}
    source_balances = {
        f"ARISSTO:CRD:{item['source_loan_id']}": _amount(item["total_balance"])
        for item in event.get("active_source_loans") or []
    }
    for loan_id, external_id, kind, office_id, txn_date, *amounts in rows:
        loan_external_ids[int(loan_id)] = str(external_id)
        if int(kind) in by_loan[int(loan_id)]:
            raise RuntimeError("duplicate_native_loan_transfer_transaction")
        by_loan[int(loan_id)][int(kind)] = (int(office_id), txn_date.isoformat(), *amounts)
    for loan_id in active_loan_ids:
        pair = by_loan.get(loan_id, {})
        if set(pair) != {12, 13}:
            raise RuntimeError("native_loan_transfer_transaction_pair_missing")
        if pair[12][0:2] != (event["from_office_id"], event["effective_date"]):
            raise RuntimeError("native_loan_transfer_initiation_office_or_date_mismatch")
        if pair[13][0:2] != (event["to_office_id"], event["effective_date"]):
            raise RuntimeError("native_loan_transfer_acceptance_office_or_date_mismatch")
        if pair[12][2:] != pair[13][2:]:
            raise RuntimeError("native_loan_transfer_balance_mismatch")
        source_balance = source_balances.get(loan_external_ids[loan_id])
        if source_balance is None or abs(_amount(pair[12][2]) - source_balance) > Decimal("0.01"):
            raise RuntimeError("native_loan_transfer_source_balance_mismatch")
        source_loan = next(item for item in event["active_source_loans"]
                           if f"ARISSTO:CRD:{item['source_loan_id']}" == loan_external_ids[loan_id])
        for actual, key in zip(pair[12][3:], ("principal_balance", "interest_balance", "other_balance", "penalty_balance")):
            if key not in source_loan or abs(_amount(actual) - _amount(source_loan[key])) > Decimal("0.01"):
                raise RuntimeError("native_loan_transfer_source_components_mismatch")


def _prepare_deferred_closed_transfer_loans(api: FineractApi, event: dict[str, Any]) -> dict[str, Any]:
    """Prove source-closed history without premature final corrections or transfers."""
    proofs = []
    for action in event.get("_deferred_closed_actions", []):
        lifecycle = action["lifecycle"]
        adjustment = lifecycle.get("terminal_adjustment") or {}
        terminal = next((row for row in reversed(lifecycle.get("events", []))
                         if row.get("role") in {"repayment", "adjusted-repayment", "mobile-collection-repayment", "native-refinance-payoff"}
                         and not row.get("source_reversed")), None)
        if (lifecycle.get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY
                or lifecycle["expected"]["source_state"] != "3"
                or _amount(lifecycle["expected"]["principal_balance"]) != 0
                or not terminal or terminal["date"] != adjustment.get("date")
                or not all(row["date"] < event["effective_date"] for row in lifecycle["events"])):
            raise RuntimeError("client_office_transfer_invalid_source_closure_proof")
        _verify_complete_historical_replay(api, action)
        native = _find_loan(api, action["external_id"])
        if int((native.get("status") or {}).get("id") or -1) not in {300, 700}:
            continue
        if (int(native["clientId"]) != int(event["client_id"])
                or abs(_amount((native.get("summary") or {}).get("principalOutstanding"))) > Decimal("0.01")):
            raise RuntimeError("client_office_transfer_closed_loan_identity_or_principal_mismatch")
        proofs.append({"loanId": int(native["id"]), "loanExternalId": action["external_id"],
                       "terminalExternalId": terminal["external_id"], "terminalDate": terminal["date"]})
    return {**event, "deferredClosedLoans": proofs} if proofs else event


def _apply_native_client_office_transfer(
    settings: Settings, api: FineractApi, event: dict[str, Any],
    gate: _FineractCircuitBreaker, controls: LoanApplyControls,
) -> None:
    event = _prepare_deferred_closed_transfer_loans(api, event)
    office_id, joining_date, proposal_count, acceptance_count, _ = (
        _native_client_office_transfer_snapshot(settings, event)
    )
    if office_id == event["to_office_id"] and proposal_count == acceptance_count == 1:
        if joining_date != event["effective_date"]:
            raise RuntimeError("client_office_joining_date_mismatch_after_transfer")
        expected_loan_ids = _expected_native_transfer_loan_ids(
            settings, event, verify_pretransfer_balance=False,
        )
        _verify_native_client_office_transfer_loans(settings, event, expected_loan_ids)
        return
    if office_id != event["from_office_id"] or proposal_count or acceptance_count:
        raise RuntimeError("client_office_transfer_target_state_conflict")
    expected_loan_ids = _expected_native_transfer_loan_ids(
        settings, event, verify_pretransfer_balance=True,
    )
    with postgres_connection(settings.target.pg_url) as conn:
        rows = conn.execute(
            "SELECT external_id,id FROM m_loan WHERE id=ANY(%s)", (expected_loan_ids,)
        ).fetchall()
    target_by_external = {str(external_id): int(loan_id) for external_id, loan_id in rows}
    transfer_balances = []
    for item in event.get("active_source_loans") or []:
        external_id = f"ARISSTO:CRD:{item['source_loan_id']}"
        if external_id not in target_by_external:
            raise RuntimeError("expected_client_office_transfer_loan_missing")
        transfer_balances.append({
            "loanId": target_by_external[external_id],
            "amount": item["total_balance"],
            "principal": item["principal_balance"],
            "interest": item["interest_balance"],
            "fee": item["other_balance"],
            "penalty": item["penalty_balance"],
        })
    try:
        _with_fineract_recovery(
            lambda: api.request(
                "POST", f"clients/{int(event['client_id'])}", {
                    "destinationOfficeId": int(event["to_office_id"]),
                    "transferDate": event["effective_date"],
                    "dateFormat": "yyyy-MM-dd", "locale": "en",
                    "loanTransferBalances": transfer_balances,
                    **({"deferredClosedLoans": event["deferredClosedLoans"]} if event.get("deferredClosedLoans") else {}),
                }, query={"command": "sourceExactProposeAndAcceptTransfer"},
                idempotency_key=(
                    f"ARISSTO:CLIENT-OFFICE:{event['source_client_id']}:"
                    f"{event['observed_date']}:{event['to_branch']}"
                ),
            ), gate, controls.recovery_attempts,
        )
    except Exception:
        # A lost response can follow a committed, atomic proposal/acceptance.
        # Recover only if the exact native history and loan pairs are present.
        current_office, current_joining, proposed, accepted, _ = (
            _native_client_office_transfer_snapshot(settings, event)
        )
        if (current_office != event["to_office_id"]
                or current_joining != event["effective_date"]
                or proposed != 1 or accepted != 1):
            raise
        _verify_native_client_office_transfer_loans(settings, event, expected_loan_ids)
        return
    office_id, joining_date, proposal_count, acceptance_count, _ = (
        _native_client_office_transfer_snapshot(settings, event)
    )
    if (office_id != event["to_office_id"] or joining_date != event["effective_date"]
            or proposal_count != 1 or acceptance_count != 1):
        raise RuntimeError("native_client_office_transfer_history_mismatch")
    _verify_native_client_office_transfer_loans(settings, event, expected_loan_ids)


def _replay_client_office_transfer_timeline(
    loan_actions: list[dict[str, Any]], transfer_events: list[dict[str, Any]],
    apply_phase: Any, transfer_client: Any,
) -> tuple[dict[str, tuple[int, bool]], set[str]]:
    """Pause refinance-connected loans before each client office boundary.

    Every pre-boundary phase excludes transactions on the effective transfer
    day. The native client transfer then sees only the balance that existed at
    that boundary; same-day and later loan events resume in the new office.
    """
    transfer_clients = {event["client_external_id"] for event in transfer_events}
    related_components = [
        component for component in _refinance_components(loan_actions)
        if any(action.get("client_external_id") in transfer_clients for action in component)
    ]
    related_keys = {
        action["source_key"] for component in related_components for action in component
    }
    related_actions = [action for component in related_components for action in component]
    by_key = {action["source_key"]: action for action in related_actions}

    def pretransfer_phase(action: dict[str, Any], events: list[dict[str, Any]], finalize: bool) -> None:
        try:
            apply_phase(action, events, finalize)
        except Exception as exc:
            raise LoanComponentApplyError(action["source_key"], exc) from exc

    ordered_events = sorted(
        transfer_events, key=lambda event: (event["effective_date"], event["client_id"])
    )
    for transfer in ordered_events:
        boundary = transfer["effective_date"]
        pending_successors = {
            action["source_key"]: action for action in related_actions
            if (action.get("lifecycle") or {}).get("refinance")
            and next(
                event["date"] for event in action["lifecycle"]["events"]
                if event["external_id"] == action["lifecycle"]["refinance"]["disbursement_external_id"]
            ) < boundary
        }
        completed_successors: set[str] = set()
        while pending_successors:
            ready = []
            for key, action in pending_successors.items():
                predecessor_keys = [
                    loan_action_key(settlement["predecessor_source_key"])
                    for settlement in _refinance_settlements(action["lifecycle"]["refinance"])
                ]
                if any(key in pending_successors for key in predecessor_keys):
                    continue
                disbursement_date = next(
                    event["date"] for event in action["lifecycle"]["events"]
                    if event["external_id"] == action["lifecycle"]["refinance"]["disbursement_external_id"]
                )
                ready.append((disbursement_date, key, action))
            if not ready:
                raise RuntimeError("client_office_transfer_refinance_dependency_cycle")
            _, key, action = min(ready)
            refinance = action["lifecycle"]["refinance"]
            for settlement in _refinance_settlements(refinance):
                predecessor_key = loan_action_key(settlement["predecessor_source_key"])
                predecessor = by_key.get(predecessor_key)
                if predecessor is None:
                    raise RuntimeError("client_office_transfer_missing_refinance_predecessor")
                prefix = _event_prefix(predecessor, settlement["payoff_external_id"], include_event=False)
                if any(event["date"] >= boundary for event in prefix):
                    raise RuntimeError("client_office_transfer_refinance_crosses_boundary")
                pretransfer_phase(predecessor, prefix, False)
            prefix = _event_prefix(action, refinance["disbursement_external_id"], include_event=True)
            if any(event["date"] >= boundary for event in prefix):
                raise RuntimeError("client_office_transfer_refinance_crosses_boundary")
            pretransfer_phase(action, prefix, False)
            completed_successors.add(key)
            del pending_successors[key]
        for action in related_actions:
            lifecycle = action.get("lifecycle") or {}
            prefix = [event for event in lifecycle.get("events") or [] if event["date"] < boundary]
            if not any(event["role"] == "disbursement" for event in prefix):
                continue
            pretransfer_phase(action, prefix, False)
            adjustment = lifecycle.get("terminal_adjustment")
            if (action.get("client_external_id") == transfer["client_external_id"]
                    and lifecycle.get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY
                    and adjustment is not None
                    and adjustment["date"] < boundary
                    and len(prefix) == len(lifecycle["events"])
                    and lifecycle.get("cutover_insurance_charge") is None
                    and lifecycle.get("recurring_insurance_charge") is None
                    and not action.get("full_resync_insurance_guard")):
                # A source-closed loan must be closed in Fineract before the
                # native transfer checks its active-loan set. Finalization is
                # safe here only after every frozen event has been replayed.
                pretransfer_phase(action, prefix, True)
        deferred = [action for action in related_actions
                    if action.get("client_external_id") == transfer["client_external_id"]
                    and (action.get("lifecycle") or {}).get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY
                    and (action["lifecycle"].get("expected") or {}).get("source_state") == "3"
                    and action["lifecycle"].get("terminal_adjustment")
                    and action["lifecycle"]["terminal_adjustment"]["date"] < boundary
                    and all(row["date"] < boundary for row in action["lifecycle"]["events"])]
        transfer_client({**transfer, "_deferred_closed_actions": deferred} if deferred else transfer)
    outcomes: dict[str, tuple[int, bool]] = {}
    for component in related_components:
        outcomes.update(_replay_refinance_component(component, apply_phase))
    return outcomes, related_keys


def _loan_worker(
    settings: Settings,
    worker_local: threading.local,
    gate: _FineractCircuitBreaker,
    controls: LoanApplyControls,
    action: dict[str, Any],
    product_id: int,
    collateral_product_id: int | None,
    run_id: str,
    *, events_override: list[dict[str, Any]] | None = None, finalize: bool = True,
) -> tuple[int, bool]:
    api = getattr(worker_local, "api", None)
    if api is None:
        api = FineractApi(settings.target)
        worker_local.api = api
    phase_options = (
        {"events_override": events_override, "finalize": finalize}
        if events_override is not None or not finalize else {}
    )
    if collateral_product_action_key() in action.get("depends_on", []):
        operation = lambda: _apply_loan_lifecycle(
            api, action, product_id, run_id, collateral_product_id,
            **phase_options,
        )
    else:
        operation = lambda: _apply_loan_lifecycle(
            api, action, product_id, run_id, **phase_options,
        )
    return _with_fineract_recovery(
        operation,
        gate,
        controls.recovery_attempts,
    )


def apply_loan_plan(
    settings: Settings, state: State, contract: LoanContract, plan_id: str,
    production_confirmation: str | None = None, only_keys: set[str] | None = None,
    controls: LoanApplyControls | None = None,
) -> tuple[str, dict[str, int]]:
    controls = controls or LoanApplyControls.configured()
    plan, current_target = _loan_apply_guard(
        settings, state, contract, plan_id, production_confirmation
    )
    document = plan["document"]
    actions = _selected_loan_actions(
        document["actions"], only_keys,
        client_office_transfers=document.get("client_office_transfers", []),
    )
    transfer_clients = {event["client_external_id"] for event in document.get("client_office_transfers", [])}
    if only_keys is not None:
        selected_transfer_clients = {
            action.get("client_external_id") for action in actions
            if action.get("entity_type") == "loan" and action.get("client_external_id") in transfer_clients
        }
        transfer_events = [event for event in document.get("client_office_transfers", [])
                           if event["client_external_id"] in selected_transfer_clients]
    else:
        transfer_events = document.get("client_office_transfers", [])
    cohort_client_keys = {event["client_external_id"] for event in transfer_events}
    if transfer_events:
        # Recheck the entire frozen transfer list even when a retry selects
        # only one client's loan chain. The full-block source guard must see
        # every planned client, then the selected subset can be replayed.
        frozen_events = document.get("client_office_transfers", [])
        actual_events = attach_pretransfer_loan_balances(
            settings, plan_client_office_transfers(
                settings, current_target["clients"],
                {event["client_external_id"] for event in frozen_events},
                require_all=document.get("scope", {}).get("mode") == "full-block",
            ),
        )
        if actual_events != frozen_events:
            raise RuntimeError("client_office_transfer_source_or_opening_date_changed_after_plan")
        transfer_blockers = target_client_office_transfer_blockers(settings, transfer_events)
        if transfer_blockers:
            raise RuntimeError(f"client_office_transfer_target_changed_after_plan:{','.join(transfer_blockers)}")
    collateral_product_actions = [action for action in actions if action["entity_type"] == "collateral-product"]
    product_actions = [action for action in actions if action["entity_type"] == "product"]
    loan_actions = [action for action in actions if action["entity_type"] == "loan"]
    if actions != collateral_product_actions + product_actions + loan_actions:
        raise RuntimeError("Loans plan is not ordered with collateral and loan products before loans")

    api = FineractApi(settings.target)
    gate = _FineractCircuitBreaker(controls.pause_seconds)
    run_id = state.start_run(plan)
    counts: Counter[str] = Counter()
    product_outcomes: dict[str, int | None] = {}
    collateral_product_id: int | None = None
    for action in collateral_product_actions:
        key = action["source_key"]
        try:
            collateral_product_id, recovered = _with_fineract_recovery(
                lambda: _resolve_or_create_collateral_product(
                    api, contract, action, current_target.get("collateral_product"),
                ),
                gate,
                controls.recovery_attempts,
            )
            state.record_item(
                run_id, key, action["action"], action["source_hash"],
                "unchanged" if action["action"] == "unchanged-collateral-product" else "succeeded",
                str(collateral_product_id),
            )
            counts["collateral_products_recovered" if recovered else "collateral_products_succeeded"] += 1
        except Exception as exc:
            state.record_item(
                run_id, key, action["action"], action["source_hash"], "failed",
                action.get("target_id"), str(exc).splitlines()[0][:240],
            )
            counts["collateral_products_failed"] += 1
    for action in product_actions:
        key = action["source_key"]
        try:
            product_id, recovered = _with_fineract_recovery(
                lambda: _resolve_or_create_loan_product(
                    api, action, current_target["products"].get(action["entity_source_key"])
                ),
                gate,
                controls.recovery_attempts,
            )
            current_crosswalk = current_target["crosswalks"].get(action["entity_source_key"])
            repair_crosswalk = action["crosswalk"]["repair_after_product_resolution"] or (
                current_crosswalk is None
                or current_crosswalk["source_hash"] != action["source_hash"]
                or current_crosswalk["contract_hash"] != contract.digest
                or current_crosswalk["mapping_status"] != "ACTIVE"
            )
            if repair_crosswalk:
                _upsert_loan_product_crosswalk(settings, contract, action, product_id)
            state.save_mapping(
                settings.target.fingerprint, BLOCK, key, str(product_id), action["source_hash"]
            )
            status = "unchanged" if action["action"] == "unchanged-product" else "succeeded"
            state.record_item(run_id, key, action["action"], action["source_hash"], status, str(product_id))
            product_outcomes[key] = product_id
            counts["products_recovered" if recovered else status] += 1
        except Exception as exc:
            safe_detail = str(exc).splitlines()[0] if isinstance(exc, RuntimeError) else ""
            error_code = f"{type(exc).__name__}:{safe_detail}".rstrip(":")[:240]
            state.record_item(
                run_id, key, action["action"], action["source_hash"], "failed",
                action.get("target_id"), error_code,
            )
            product_outcomes[key] = None
            counts["products_failed"] += 1

    loan_outcomes: dict[str, bool] = {}
    pending = {action["source_key"]: action for action in loan_actions}
    worker_local = threading.local()
    if transfer_events:
        transfer_action_keys = {
            action["source_key"] for action in loan_actions
            if action.get("client_external_id") in cohort_client_keys
        }
        zero_write = {"unchanged-loan", "retained-loan"}
        if transfer_action_keys and all(
            pending[key]["action"] in zero_write for key in transfer_action_keys
        ):
            for event in transfer_events:
                office_id, joining_date, proposals, acceptances, _ = (
                    _native_client_office_transfer_snapshot(settings, event)
                )
                if (office_id != event["to_office_id"]
                        or joining_date != event["effective_date"]
                        or proposals != 1 or acceptances != 1):
                    raise RuntimeError("retained_client_office_transfer_history_missing")
                expected_ids = _expected_native_transfer_loan_ids(
                    settings, event, verify_pretransfer_balance=False,
                )
                _verify_native_client_office_transfer_loans(settings, event, expected_ids)
            for key in sorted(transfer_action_keys):
                action = pending.pop(key)
                state.record_item(run_id, key, action["action"], action["source_hash"],
                                  "unchanged", action.get("target_id"))
                counts["loans_retained" if action["action"] == "retained-loan"
                       else "loans_unchanged"] += 1
                loan_outcomes[key] = True
            transfer_events = []
    if transfer_events:
        related_components = [
            component for component in _refinance_components(loan_actions)
            if any(action.get("client_external_id") in cohort_client_keys for action in component)
        ]
        related_keys = {
            action["source_key"] for component in related_components for action in component
        }
        missing_products = any(
            product_outcomes.get(action["product_action_key"]) is None
            for key, action in pending.items() if key in related_keys
        )
        if missing_products:
            for key in sorted(related_keys):
                action = pending.pop(key)
                state.record_item(run_id, key, action["action"], action["source_hash"],
                                  "blocked", action.get("target_id"), "product_dependency_failed")
                counts["loans_blocked"] += 1
                loan_outcomes[key] = False
        else:
            def apply_transfer_phase(
                action: dict[str, Any], events: list[dict[str, Any]], finalize: bool,
            ) -> tuple[int, bool]:
                return _loan_worker(
                    settings, worker_local, gate, controls, action,
                    int(product_outcomes[action["product_action_key"]]),
                    collateral_product_id, run_id,
                    events_override=events, finalize=finalize,
                )

            try:
                cohort_results, completed_keys = _replay_client_office_transfer_timeline(
                    loan_actions, transfer_events, apply_transfer_phase,
                    lambda event: _apply_native_client_office_transfer(
                        settings, api, event, gate, controls,
                    ),
                )
            except Exception as exc:
                failed_key = (
                    exc.source_key
                    if isinstance(exc, (LoanComponentApplyError, ClientOfficeTransferLoanMismatch))
                    and exc.source_key in related_keys else min(related_keys)
                )
                detail = str(exc).splitlines()[0][:4000]
                for key in sorted(related_keys):
                    action = pending.pop(key)
                    status = "failed" if key == failed_key else "blocked"
                    state.record_item(run_id, key, action["action"], action["source_hash"],
                                      status, action.get("target_id"),
                                      detail if status == "failed" else "client_office_transfer_cohort_failed")
                    counts[f"loans_{status}"] += 1
                    loan_outcomes[key] = False
            else:
                for key in sorted(completed_keys):
                    action = pending.pop(key)
                    loan_id, recovered = cohort_results[key]
                    state.save_mapping(
                        settings.target.fingerprint, BLOCK, key, str(loan_id), action["source_hash"]
                    )
                    status = "unchanged" if action["action"] == "unchanged-loan" else (
                        "recovered" if recovered else "succeeded"
                    )
                    state.record_item(run_id, key, action["action"], action["source_hash"],
                                      status, str(loan_id))
                    counts[f"loans_{status}"] += 1
                    loan_outcomes[key] = True
    for component in _refinance_components(list(pending.values())):
        if all(action["action"] == "retained-loan" for action in component):
            continue
        if any(action["action"] == "retained-loan" for action in component):
            raise RuntimeError("Carry-forward refinance component is no longer fully retained")
        if not _has_partial_refinance(component):
            continue
        if any(action["action"] == "quarantine-loan" for action in component):
            continue
        if any(product_outcomes.get(action["product_action_key"]) is None for action in component):
            continue
        if collateral_product_id is None and any(
            collateral_product_action_key() in action.get("depends_on", [])
            for action in component
        ):
            continue

        def apply_phase(
            action: dict[str, Any], events: list[dict[str, Any]], finalize: bool,
        ) -> tuple[int, bool]:
            return _loan_worker(
                settings, worker_local, gate, controls, action,
                int(product_outcomes[action["product_action_key"]]),
                collateral_product_id, run_id,
                events_override=events, finalize=finalize,
            )

        try:
            component_results = _replay_refinance_component(component, apply_phase)
        except Exception as exc:
            failed_key = (
                exc.source_key if isinstance(exc, LoanComponentApplyError)
                else component[0]["source_key"]
            )
            safe_detail = str(exc).splitlines()[0][:4000]
            for action in component:
                key = action["source_key"]
                status = "failed" if key == failed_key else "blocked"
                state.record_item(
                    run_id, key, action["action"], action["source_hash"], status,
                    action.get("target_id"),
                    safe_detail if status == "failed" else "loan_component_replay_failed",
                )
                counts[f"loans_{status}"] += 1
                loan_outcomes[key] = False
                del pending[key]
        else:
            for action in component:
                key = action["source_key"]
                loan_id, recovered = component_results[key]
                state.save_mapping(
                    settings.target.fingerprint, BLOCK, key, str(loan_id), action["source_hash"]
                )
                status = "unchanged" if action["action"] == "unchanged-loan" else (
                    "recovered" if recovered else "succeeded"
                )
                state.record_item(
                    run_id, key, action["action"], action["source_hash"], status, str(loan_id)
                )
                counts[f"loans_{status}"] += 1
                loan_outcomes[key] = True
                del pending[key]
    with ThreadPoolExecutor(max_workers=controls.workers, thread_name_prefix="arissto-loan") as executor:
        while pending:
            ready: list[tuple[dict[str, Any], int]] = []
            progressed = False
            for key, action in list(pending.items()):
                if action["action"] in {"unchanged-loan", "retained-loan"}:
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"],
                        "unchanged", action.get("target_id"),
                    )
                    counts["loans_retained" if action["action"] == "retained-loan"
                           else "loans_unchanged"] += 1
                    loan_outcomes[key] = True
                    del pending[key]
                    progressed = True
                    continue
                # A frozen quarantine action is itself the terminal disposition.
                # It must not be converted into a dependency failure merely
                # because another member of the same refinance component was
                # also quarantined.
                if action["action"] == "quarantine-loan":
                    reason = ",".join(action.get("quarantine_reasons") or ["loan_quarantined"])
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"],
                        "quarantined", action.get("target_id"), reason[:240],
                    )
                    counts["loans_quarantined"] += 1
                    loan_outcomes[key] = False
                    del pending[key]
                    progressed = True
                    continue
                product_id = product_outcomes.get(action["product_action_key"])
                if product_id is None:
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"],
                        "blocked", action.get("target_id"), "product_dependency_failed",
                    )
                    counts["loans_blocked"] += 1
                    loan_outcomes[key] = False
                    del pending[key]
                    progressed = True
                    continue
                if collateral_product_action_key() in action.get("depends_on", []) and collateral_product_id is None:
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"],
                        "blocked", action.get("target_id"), "collateral_product_dependency_failed",
                    )
                    counts["loans_blocked"] += 1
                    loan_outcomes[key] = False
                    del pending[key]
                    progressed = True
                    continue
                loan_dependencies = [
                    dependency for dependency in action.get("depends_on", [])
                    if dependency.startswith("loan:")
                ]
                if any(
                    dependency not in pending and loan_outcomes.get(dependency) is not True
                    for dependency in loan_dependencies
                ):
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"],
                        "blocked", action.get("target_id"), "loan_dependency_failed",
                    )
                    counts["loans_blocked"] += 1
                    loan_outcomes[key] = False
                    del pending[key]
                    progressed = True
                    continue
                if any(dependency in pending for dependency in loan_dependencies):
                    continue
                ready.append((action, int(product_id)))

            futures: dict[Future[tuple[int, bool]], dict[str, Any]] = {}
            for action, product_id in ready:
                futures[executor.submit(
                    _loan_worker, settings, worker_local, gate, controls,
                    action, product_id, collateral_product_id, run_id,
                )] = action
                del pending[action["source_key"]]
            if ready:
                progressed = True
            for future in as_completed(futures):
                action = futures[future]
                key = action["source_key"]
                try:
                    loan_id, recovered = future.result()
                    state.save_mapping(
                        settings.target.fingerprint, BLOCK, key, str(loan_id), action["source_hash"]
                    )
                    status = "recovered" if recovered else "succeeded"
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"], status, str(loan_id)
                    )
                    counts[f"loans_{status}"] += 1
                    loan_outcomes[key] = True
                except Exception as exc:
                    safe_detail = str(exc).splitlines()[0] if isinstance(exc, RuntimeError) else type(exc).__name__
                    state.record_item(
                        run_id, key, action["action"], action["source_hash"], "failed",
                        action.get("target_id"), safe_detail[:4000],
                    )
                    counts["loans_failed"] += 1
                    loan_outcomes[key] = False
            if not progressed:
                unresolved = ",".join(sorted(pending)[:10])
                raise RuntimeError(f"loan_dependency_graph_cannot_progress:{unresolved}")

    correction_ready = True
    required_actions = loan_actions
    if document.get("final_metric_alignment_revision") == 2:
        required_actions = [a for a in document["actions"]
                            if a.get("entity_type") == "loan" and a["action"] != "quarantine-loan"]
        replay_results = {row["source_key"]: row for row in state.latest_plan_run_items(plan_id)}
        replay_results.update({row["source_key"]: row for row in state.run_items(run_id)})
        successful = {"succeeded", "recovered", "unchanged", "retained", "reconciled"}
        incomplete = [a["source_key"] for a in required_actions
                      if replay_results.get(a["source_key"], {}).get("status") not in successful]
        correction_ready = (not incomplete and not counts["products_failed"] and not counts["collateral_products_failed"]
                            and not counts["loans_failed"] and not counts["loans_blocked"])
        if not correction_ready:
            counts["final_corrections_deferred"] = len(required_actions)

    if correction_ready and document.get("final_metric_alignment_revision") == 2:
        from .loan_metric_alignment import align as align_final_metrics
        final_api = FineractApi(settings.target)
        for candidate in required_actions:
            if candidate["action"] == "retained-loan" or candidate["lifecycle"].get("interest_recalculation_policy") != HISTORICAL_REPLAY_POLICY:
                continue
            try:
                _verify_complete_historical_replay(final_api, candidate)
            except Exception as exc:
                correction_ready = False
                key = candidate["source_key"]
                prior = replay_results.get(key, {})
                if loan_outcomes.get(key) is True:
                    counts["loans_" + prior.get("status", "succeeded")] -= 1
                counts["loans_failed"] += 1
                state.record_item(run_id, key, candidate["action"], candidate["source_hash"], "failed",
                                  prior.get("target_id"), "replay_barrier:" + str(exc).splitlines()[0][:3800])
        if not correction_ready:
            counts["final_corrections_deferred"] = len(required_actions)
        for action in required_actions if correction_ready else []:
            key = action["source_key"]
            if action["action"] == "retained-loan":
                continue
            previous = next((row for row in state.run_items(run_id) if row["source_key"] == key), None)
            try:
                native = _find_loan(final_api, action["external_id"])
                if native is None:
                    raise RuntimeError("final_metric_loan_missing")
                if action["lifecycle"].get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY:
                    if native.get("isInterestRecalculationEnabled") is not False:
                        raise RuntimeError("final_metric_loan_recalculation_not_off")
                    _finalize_loan_history(final_api, native, action, run_id)
                    native = _find_loan(final_api, action["external_id"])
                controls = action["lifecycle"].get("accrual_controls")
                if controls:
                    native = _ensure_source_exact_freeze_history(final_api, native, action, run_id)
                    from .loan_accrual_controls import verify as verify_accrual_controls
                    verify_accrual_controls(final_api, native, controls)
                    counts["accrual_controls_reconciled"] += 1
                from .loan_metric_alignment import eligible as metric_eligible
                if not metric_eligible(action["lifecycle"]):
                    counts["metrics_skipped_inactive"] += 1
                    continue
                if int((native.get("status") or {}).get("id") or -1) != 300:
                    raise RuntimeError("final_metrics_active_source_native_status_mismatch")
                result = align_final_metrics(final_api, int(native["id"]), action, document["source_observed_at"])
                counts["metrics_reconciled"] += 1
                counts["metrics_adjusted"] += int(result["changed"])
            except Exception as exc:
                if previous and previous["status"] in {"succeeded", "recovered", "unchanged", "retained"}:
                    counts["loans_" + previous["status"]] -= 1
                counts["loans_failed"] += 1
                loan_outcomes[key] = False
                state.record_item(run_id, key, action["action"], action["source_hash"], "failed",
                    previous.get("target_id") if previous else None, "final_metrics:" + str(exc).splitlines()[0][:3900])

    run_status = "completed-with-errors" if counts["collateral_products_failed"] or counts["products_failed"] or counts["loans_failed"] or counts["loans_blocked"] or not correction_ready else (
        "completed-with-quarantine" if counts["loans_quarantined"] else "completed"
    )
    state.finish_run(run_id, run_status, dict(counts))
    return run_id, dict(counts)


def reconcile_loans(
    settings: Settings, state: State, contract: LoanContract, run_id: str,
) -> dict[str, Any]:
    run = state.run(run_id)
    if run["block"] != BLOCK or run["target_fingerprint"] != settings.target.fingerprint:
        raise RuntimeError("Loan run belongs to a different block or target")
    plan = state.plan(run["plan_id"])
    if plan["contract_hash"] != contract.digest:
        raise RuntimeError("Loans contract changed after the run")
    plan_actions = plan["document"]["actions"]
    actions = {row["source_key"]: row for row in plan_actions}
    full_close_predecessors = _successful_full_close_predecessors(
        plan_actions, state.plan_run_items(run["plan_id"]),
    )
    items = state.run_items(run_id)
    api = FineractApi(settings.target)
    mismatches: list[dict[str, Any]] = []
    variances: list[dict[str, Any]] = []
    adjustments: list[dict[str, Any]] = []
    counts: Counter[str] = Counter()
    failed_or_quarantined = []
    if run.get("summary", {}).get("final_corrections_deferred"):
        mismatches.append({"kind": "complete_replay_barrier_not_passed",
                           "required_loans": run["summary"]["final_corrections_deferred"]})
    expected_asset_external_ids = sorted({
        collateral["asset_external_id"]
        for action in actions.values()
        if action.get("entity_type") == "loan" and action.get("lifecycle")
        for collateral in action["lifecycle"].get("collaterals") or []
    })
    collateral_loan_external_ids = sorted({
        action["external_id"]
        for action in actions.values()
        if action.get("entity_type") == "loan"
        and (action.get("lifecycle") or {}).get("collaterals")
    })
    collateral_target_rows: dict[str, list[dict[str, Any]]] = defaultdict(list)
    if expected_asset_external_ids:
        if not settings.target.pg_url:
            raise RuntimeError("Target PostgreSQL URL is required for collateral reconciliation")
        with postgres_connection(settings.target.pg_url) as conn:
            rows = conn.execute("""
                SELECT a.external_id,a.asset_type,a.status,v.external_id,l.external_id,cm.client_id,
                       lcm.quantity,lcm.valuation_id,lcm.pledged_value,lcm.eligible_value,
                       lcm.valuation_date,v.total_value,v.status
                FROM m_client_collateral_asset a
                JOIN m_client_collateral_management cm ON cm.id=a.client_collateral_id
                JOIN m_collateral_valuation v ON v.asset_id=a.id
                LEFT JOIN m_loan_collateral_management lcm ON lcm.valuation_id=v.id
                LEFT JOIN m_loan l ON l.id=lcm.loan_id
                WHERE a.external_id=ANY(%s) OR l.external_id=ANY(%s)
                ORDER BY a.external_id,v.id,lcm.id
            """, (expected_asset_external_ids, collateral_loan_external_ids)).fetchall()
        columns = (
            "asset_external_id", "asset_type", "asset_status", "valuation_external_id",
            "loan_external_id", "client_id",
            "quantity", "valuation_id", "pledged_value", "eligible_value", "valuation_date",
            "total_value", "valuation_status",
        )
        for row in rows:
            item = dict(zip(columns, row))
            collateral_target_rows[str(item["asset_external_id"])].append(item)

    from . import loan_continuation_schedule
    continuation_rows = loan_continuation_schedule.load(settings, list(actions.values()))
    from .loan_metric_reporting import build_active_metric_report, load_insurance_breakdown

    insurance_breakdown = load_insurance_breakdown(
        settings, list(actions.values()), plan["document"].get("migration_cutover_date")
    )
    metric_observations = []
    for item in items:
        action = actions.get(item["source_key"])
        if action is None:
            mismatches.append({"source_key": item["source_key"], "kind": "run_item_missing_from_plan"})
            continue
        if action["entity_type"] != "loan":
            counts["products"] += 1
            continue
        if item["status"] in {"failed", "blocked", "quarantined"}:
            failed_or_quarantined.append({
                "source_key": item["source_key"], "status": item["status"], "error_code": item.get("error_code")
            })
            counts[item["status"]] += 1
            continue
        loan = _find_loan(api, action["external_id"])
        if loan is None:
            mismatches.append({"source_key": item["source_key"], "kind": "target_loan_missing"})
            continue
        counts["loans"] += 1
        lifecycle = action["lifecycle"]
        if lifecycle.get("accrual_controls"):
            from .loan_accrual_controls import verify as verify_accrual_controls
            try:
                verify_accrual_controls(api, loan, lifecycle["accrual_controls"])
                counts["accrual_controls_reconciled"] += 1
            except RuntimeError as exc:
                mismatches.append({"source_key": item["source_key"], "kind": "accrual_control_state", "detail": str(exc),
                    "classification": "blocking_cutover_operational_state"})
        from .loan_metric_alignment import eligible as metric_eligible
        observed = None
        if not metric_eligible(lifecycle):
            counts["metrics_skipped_inactive"] += 1
        elif lifecycle.get("final_metric_alignment"):
            from .loan_metric_alignment import amounts as metric_amounts, observed_amounts
            frozen = lifecycle["final_metric_alignment"]
            try:
                observed = api.request("GET", f"loans/{int(loan['id'])}/migration-metrics", query={
                    k: frozen[k] for k in ("cutoffDate", "insuranceChargeId", "recurringInsuranceChargeId")})
                actual_metrics = observed_amounts(observed["metrics"])
                target_metrics = metric_amounts(frozen["targets"])
                metric_observations.append({
                    "source_key": item["source_key"], "target_id": int(loan["id"]),
                    "actual": actual_metrics, "insurance": insurance_breakdown.get(action["external_id"]),
                })
                for metric in target_metrics:
                    if actual_metrics[metric] != target_metrics[metric]:
                        mismatches.append({"source_key": item["source_key"], "kind": "final_metric:" + metric,
                            "source": target_metrics[metric], "target": actual_metrics[metric]})
                if observed.get("continuationReady") is not True:
                    mismatches.append({"source_key": item["source_key"], "kind": "final_metric_continuation_missing"})
            except (RuntimeError, ValueError, KeyError, ArithmeticError) as exc:
                mismatches.append({"source_key": item["source_key"], "kind": "final_metric_observation_invalid",
                    "error": type(exc).__name__, "classification": "blocking_cutover_balance"})
        if lifecycle.get("source_maturity_pending"):
            if int((loan.get("status") or {}).get("id") or -1) not in {100, 200}:
                mismatches.append({"source_key": item["source_key"], "kind": "term_account",
                                   "error": "source_maturity_pending_loan_has_accounting"})
        else:
            try:
                _verify_loan_term_account_contract(
                    loan, lifecycle,
                    selected=int((loan.get("status") or {}).get("id") or -1) not in {100, 200},
                )
            except RuntimeError as exc:
                mismatches.append({"source_key": item["source_key"], "kind": "term_account",
                                   "error": str(exc)})
        expected_guarantors = lifecycle.get("guarantors") or []
        if expected_guarantors:
            desired_guarantors = Counter(int(row["client_id"]) for row in expected_guarantors)
            actual_guarantors = _active_customer_guarantor_counts(api, int(loan["id"]))
            if actual_guarantors != desired_guarantors:
                mismatches.append({
                    "source_key": item["source_key"],
                    "kind": "guarantor_multiplicity",
                    "source": dict(desired_guarantors),
                    "target": dict(actual_guarantors),
                })
            else:
                counts["guarantor_relationships"] += sum(desired_guarantors.values())
        for expected_collateral in lifecycle.get("collaterals") or []:
            target_rows = [
                row for row in collateral_target_rows.get(expected_collateral["asset_external_id"], [])
                if row["valuation_external_id"] == expected_collateral["valuation_external_id"]
                and row["loan_external_id"] == action["external_id"]
            ]
            if len(target_rows) != 1:
                mismatches.append({
                    "source_key": item["source_key"], "kind": "loan_collateral_identity",
                    "asset_external_id": expected_collateral["asset_external_id"],
                    "target_count": len(target_rows),
                })
                continue
            target_collateral = target_rows[0]
            expected_value = _amount(expected_collateral["total_value"])
            if (
                int(target_collateral["client_id"]) != int(lifecycle["application_payload"]["clientId"])
                or target_collateral["asset_type"] != expected_collateral["asset_type"]
                or target_collateral["asset_status"] != "ACTIVE"
                or target_collateral["valuation_status"] != "FINAL"
                or _amount(target_collateral["total_value"]) != expected_value
                or _amount(target_collateral["quantity"]) != Decimal("1.00")
                or _amount(target_collateral["pledged_value"]) != expected_value
                or _amount(target_collateral["eligible_value"]) != expected_value
                or _optional_iso_date(target_collateral["valuation_date"], "loan collateral valuation")
                != expected_collateral["valuation_date"]
            ):
                mismatches.append({
                    "source_key": item["source_key"], "kind": "loan_collateral_snapshot",
                    "asset_external_id": expected_collateral["asset_external_id"],
                })
            else:
                counts["collateral_assets"] += 1
        expected_collateral_ids = Counter(
            row["asset_external_id"] for row in lifecycle.get("collaterals") or []
        )
        actual_collateral_ids = Counter(
            row["asset_external_id"]
            for rows in collateral_target_rows.values()
            for row in rows
            if row["loan_external_id"] == action["external_id"]
        )
        if actual_collateral_ids != expected_collateral_ids:
            mismatches.append({
                "source_key": item["source_key"], "kind": "loan_collateral_set",
                "source": dict(expected_collateral_ids), "target": dict(actual_collateral_ids),
            })
        expected_assignment = lifecycle.get("staff_assignment")
        assignment_row = _generic_datatable_row(
            api.datatable_data("credesal_loan_staff_assignment", str(loan["id"]))
        )
        assignment_differences = _loan_staff_assignment_differences(expected_assignment or {}, assignment_row)
        if expected_assignment is None:
            assignment_differences = ["plan_missing_staff_assignment"]
        if assignment_differences:
            mismatches.append({
                "source_key": item["source_key"], "kind": "loan_staff_assignment",
                "columns": assignment_differences,
            })
        else:
            counts["staff_assignments"] += 1
        expected_mora_terms = lifecycle.get("mora_terms")
        mora_terms_row = _generic_datatable_row(
            api.datatable_data("credesal_loan_mora_terms", str(loan["id"]))
        )
        mora_terms_differences = _loan_mora_terms_differences(expected_mora_terms or {}, mora_terms_row)
        if expected_mora_terms is None:
            mora_terms_differences = ["plan_missing_mora_terms"]
        if mora_terms_differences:
            mismatches.append({
                "source_key": item["source_key"], "kind": "loan_mora_terms",
                "columns": mora_terms_differences,
            })
        else:
            counts["mora_terms"] += 1
        expected_legacy_timeline = lifecycle.get("legacy_timeline")
        if expected_legacy_timeline is not None:
            legacy_timeline_row = _generic_datatable_row(
                api.datatable_data("credesal_loan_legacy_timeline", str(loan["id"]))
            )
            legacy_timeline_differences = _loan_legacy_timeline_differences(
                expected_legacy_timeline, legacy_timeline_row,
            )
            if legacy_timeline_differences:
                mismatches.append({
                    "source_key": item["source_key"], "kind": "loan_legacy_timeline",
                    "columns": legacy_timeline_differences,
                })
            else:
                counts["legacy_timelines"] += 1
        if (lifecycle.get("interest_recalculation_policy") == HISTORICAL_REPLAY_POLICY
                and loan.get("isInterestRecalculationEnabled") is not False):
            mismatches.append({"source_key": item["source_key"], "kind": "interest_recalculation_not_off"})
        expected = lifecycle["expected"]
        terminal_disbursement_reversal = bool(lifecycle["events"]) and (
            lifecycle["events"][-1]["role"] == "disbursement-reversal"
        )
        target_status = loan.get("status") or {}
        status_matches = _loan_status_matches(expected["source_state"], target_status)
        if action["source_key"] in full_close_predecessors:
            status_id = int(target_status.get("id") or -1)
            status_matches = bool(target_status.get("closed")) or status_id in {600, 601, 602, 700}
        if terminal_disbursement_reversal and expected["source_state"] == "3":
            status_matches = int(target_status.get("id") or -1) == 200
        if not status_matches:
            mismatches.append({
                "source_key": item["source_key"], "kind": "terminal_status",
                "source": expected["source_state"], "target": target_status.get("value"),
            })
        summary = loan.get("summary") or {}
        balance_fields = {
            "principal_balance": "principalOutstanding",
            "penalty_balance": "penaltyChargesOutstanding",
            "fee_balance": "feeChargesOutstanding",
        }
        for source_field, target_field in balance_fields.items():
            source_amount = _amount(expected[source_field])
            target_amount = _amount(summary.get(target_field))
            active_cutover_component = expected["source_state"] == "1" and source_field in {
                "principal_balance", "penalty_balance",
            }
            if (source_amount != target_amount if active_cutover_component
                    else abs(source_amount - target_amount) > Decimal("0.01")):
                difference = {
                    "source_key": item["source_key"], "kind": source_field,
                    "source": format(source_amount, "f"), "target": format(target_amount, "f"),
                }
                if active_cutover_component or (
                    source_field == "principal_balance" and expected["source_state"] != "1"
                ):
                    difference["classification"] = "blocking_cutover_balance"
                    mismatches.append(difference)
                else:
                    difference["classification"] = (
                        "accepted_native_allocation_balance_variance"
                        if source_field == "principal_balance" else "native_schedule_component_variance"
                    )
                    variances.append(difference)

        # Arissto's SALDO_INTERES includes pending interest and is the
        # collectible interest through the source close date. Fineract's
        # interestOutstanding is not comparable because it also includes every
        # future contractual installment. These two loan-summary fields are the
        # native as-of-business-date projection: already-due unpaid interest plus
        # the accrued portion of the current, not-yet-due period.
        accrued_interest_fields = (
            "totalUnpaidPayableDueInterest",
            "totalUnpaidPayableNotDueInterest",
        )
        source_accrued_interest = _amount(expected["interest_balance"])
        missing_accrued_interest_fields = [
            field for field in accrued_interest_fields if field not in summary
        ]
        approved_without_accrual_projection = (
            int(target_status.get("id") or -1) == 200
            and source_accrued_interest == Decimal("0.00")
        )
        if expected["source_state"] == "1":
            from .loan_daily_interest_canary import native_interest_as_of

            first_fineract_day = lifecycle.get("migration_cutover_date")
            if not first_fineract_day or not (loan.get("repaymentSchedule") or {}).get("periods"):
                mismatches.append({
                    "source_key": item["source_key"],
                    "kind": "cutover_interest_projection_missing",
                })
            else:
                target_accrued_interest = native_interest_as_of(
                    loan, date.fromisoformat(first_fineract_day),
                )
                if source_accrued_interest != target_accrued_interest:
                    (variances if lifecycle.get("interest_recalculation_policy") == "daily-native-v1" else mismatches).append({
                        "source_key": item["source_key"], "kind": "interest_balance",
                        "source": format(source_accrued_interest, "f"),
                        "target": format(target_accrued_interest, "f"),
                        "classification": ("native_interest_recalculation_variance"
                            if lifecycle.get("interest_recalculation_policy") == "daily-native-v1"
                            else "blocking_cutover_accrued_interest"),
                        "native_as_of": first_fineract_day,
                    })
        elif missing_accrued_interest_fields and not approved_without_accrual_projection:
            mismatches.append({
                "source_key": item["source_key"],
                "kind": "target_accrued_interest_projection_missing",
                "fields": missing_accrued_interest_fields,
            })
        elif not missing_accrued_interest_fields:
            target_accrued_interest = sum(
                (_amount(summary.get(field)) for field in accrued_interest_fields),
                Decimal("0.00"),
            )
            if abs(source_accrued_interest - target_accrued_interest) > Decimal("0.01"):
                (variances if lifecycle.get("interest_recalculation_policy") == "daily-native-v1" else mismatches).append({
                    "source_key": item["source_key"],
                    "kind": "interest_balance",
                    "source": format(source_accrued_interest, "f"),
                    "target": format(target_accrued_interest, "f"),
                    "classification": ("native_interest_recalculation_variance"
                            if lifecycle.get("interest_recalculation_policy") == "daily-native-v1"
                            else "blocking_cutover_accrued_interest"),
                    "target_components": {
                        field: format(_amount(summary.get(field)), "f")
                        for field in accrued_interest_fields
                    },
                })
        source_total = _amount(expected["total_outstanding"])
        target_total = _amount(summary.get("totalOutstanding"))
        if abs(source_total - target_total) > Decimal("0.01"):
            variances.append({
                "source_key": item["source_key"], "kind": "total_outstanding",
                "source": format(source_total, "f"), "target": format(target_total, "f"),
                "classification": "full_native_schedule_not_cutover_comparable",
            })
        overdue_fields = (
            "interestOverdue", "feeChargesOverdue", "penaltyChargesOverdue",
        )
        if any(field in summary for field in overdue_fields):
            target_cutover_total = _amount(summary.get("principalOutstanding")) + sum(
                (_amount(summary.get(field)) for field in overdue_fields), Decimal("0.00")
            )
        else:
            # Some older/test API representations omit overdue component fields.
            target_cutover_total = target_total
        if abs(source_total - target_cutover_total) > Decimal("0.01"):
            difference = {
                "source_key": item["source_key"], "kind": "cutover_total",
                "source": format(source_total, "f"), "target": format(target_cutover_total, "f"),
                "classification": (
                    "accepted_native_allocation_balance_variance"
                    if expected["source_state"] == "1" else "blocking_cutover_balance"
                ),
            }
            (variances if expected["source_state"] == "1" else mismatches).append(difference)

        repayment_schedule = loan.get("repaymentSchedule") or {}
        source_due_principal = expected.get("due_principal_balance")
        if expected["source_state"] == "1" and source_due_principal is None:
            mismatches.append({
                "source_key": item["source_key"], "kind": "cutover_due_principal_source_missing",
            })
        if source_due_principal is not None and int(target_status.get("id") or -1) == 300:
            first_fineract_day = lifecycle.get("migration_cutover_date")
            if not first_fineract_day:
                mismatches.append({
                    "source_key": item["source_key"], "kind": "cutover_due_principal_date_missing",
                })
            else:
                last_source_day = date.fromisoformat(first_fineract_day) - timedelta(days=1)
                periods = [
                    period for period in repayment_schedule.get("periods") or []
                    if period.get("period") not in (None, 0) and period.get("dueDate") is not None
                    and _iso_date(period["dueDate"], "target schedule due date") <= last_source_day.isoformat()
                ]
                if any(period.get("principalOutstanding") is None for period in periods):
                    mismatches.append({
                        "source_key": item["source_key"], "kind": "cutover_due_principal_projection_missing",
                    })
                else:
                    target_due_principal = sum(
                        (_amount(period["principalOutstanding"]) for period in periods), Decimal("0.00")
                    )
                    if _amount(source_due_principal) != target_due_principal:
                        (variances if lifecycle.get("interest_recalculation_policy") == "daily-native-v1" else mismatches).append({
                            "source_key": item["source_key"], "kind": "due_principal_balance",
                            "source": source_due_principal,
                            "target": format(target_due_principal, "f"),
                            "classification": ("native_recalculated_due_principal_variance"
                                if lifecycle.get("interest_recalculation_policy") == "daily-native-v1"
                                else "blocking_cutover_due_principal"),
                        })
        source_schedule = _source_exact_expected_schedule(lifecycle)
        schedule_differences = _loan_schedule_differences(source_schedule, repayment_schedule)
        continuation_proven = False
        if loan_continuation_schedule.required(lifecycle):
            try:
                loan_continuation_schedule.verify(loan, action, observed or {},
                    continuation_rows.get(action["external_id"], []), source_schedule)
                continuation_proven = True
                counts["continuation_schedules_reconciled"] += 1
            except (RuntimeError, ValueError, KeyError, ArithmeticError, TypeError) as exc:
                mismatches.append({"source_key": item["source_key"], "kind": "continuation_schedule",
                    "error": str(exc).splitlines()[0], "classification": "blocking_continuation_schedule"})
        schedule_reconciliation_policy = lifecycle.get("schedule_reconciliation_policy")
        native_recalculation = lifecycle.get("interest_recalculation_policy") == "daily-native-v1"
        reviewed_schedule_exception = continuation_proven or native_recalculation or schedule_reconciliation_policy in {
            "reviewed-manual-adjustment", "historical-reference-only",
            "unordered-source-schedule-dates",
        }
        for difference in schedule_differences:
            difference["source_key"] = item["source_key"]
            difference["classification"] = (
                "verified_final_continuation_schedule_variance" if continuation_proven
                else "native_recalculated_schedule_variance" if native_recalculation
                else "historical_reference_only_schedule_variance"
                if schedule_reconciliation_policy == "historical-reference-only"
                else "unordered_source_schedule_date_variance"
                if schedule_reconciliation_policy == "unordered-source-schedule-dates"
                else "reviewed_manual_adjustment_schedule_variance"
                if reviewed_schedule_exception
                else "blocking_schedule_mismatch"
            )
            (variances if reviewed_schedule_exception else mismatches).append(difference)

        if lifecycle.get("historical_schedule_balance_reference"):
            variances.append({"source_key": item["source_key"], "kind": "historical_mora_schedule_balance",
                "classification": "fully_repaid_historical_reference_variance"})
        freeze_events = lifecycle.get("source_freeze_events") or []
        if freeze_events:
            prefix = action["external_id"].split("ARISSTO:CRD:", 1)[0]
            expected_freeze_history = [{
                "sourceEventExternalId": f"{prefix}ARISSTO:AFI-BLOQUEO:{row['source_event_id']}",
                "effectiveDate": row["effective_date"],
                "action": "FREEZE" if row["blocked"] else "UNFREEZE",
            } for row in freeze_events]
            target_freeze_history = [{
                "sourceEventExternalId": row.get("sourceEventExternalId"),
                "effectiveDate": _iso_date(row.get("effectiveDate"), "freeze effectiveDate"),
                "action": row.get("action"),
            } for row in _api_list(api.request("GET", f"loans/{loan['id']}/freezehistory"))
                if row.get("action") in {"FREEZE", "UNFREEZE"}]
            if target_freeze_history != expected_freeze_history:
                mismatches.append({
                    "source_key": item["source_key"], "kind": "source_freeze_history",
                    "classification": "blocking_cutover_operational_history",
                })

        refinance = lifecycle.get("refinance")
        for event in lifecycle["events"]:
            if event["role"] in {"repayment-reversal", "disbursement-reversal"}:
                original = _find_loan_transaction(api, loan, event["original_external_id"])
                if original is None or not _target_transaction_is_reversed(original):
                    mismatches.append({
                        "source_key": item["source_key"], "kind": "reversal_state",
                        "movement": event["source_movement_id"],
                    })
                elif event["role"] == "repayment-reversal" and not _target_reversal_date_matches(original, event):
                    mismatches.append({
                        "source_key": item["source_key"], "kind": "reversal_effective_date",
                        "movement": event["source_movement_id"], "source_date": event["date"],
                        "target_date": original.get("reversedOnDate"),
                    })
                continue
            is_topup_disbursement = bool(
                refinance and event["role"] == "disbursement"
                and event["external_id"] == refinance["disbursement_external_id"]
            )
            transaction = (
                _find_loan_transaction(api, loan, event["external_id"])
                if is_topup_disbursement
                else _find_reconciliation_transaction(api, loan, event)
            )
            if transaction is None and not is_topup_disbursement:
                mismatches.append({
                    "source_key": item["source_key"], "kind": "transaction_missing",
                    "movement": event["source_movement_id"],
                })
                continue
            if (
                transaction is not None
                and (not is_topup_disbursement or transaction.get("externalId") == event["external_id"])
                and not _transaction_date_matches(transaction, event)
            ):
                mismatches.append({
                    "source_key": item["source_key"], "kind": "transaction_date",
                    "movement": event["source_movement_id"],
                    "source": event["date"],
                })
            represented_amount = _amount((transaction or {}).get("amount"))
            if is_topup_disbursement:
                target_settlements = {
                    int(row["loanId"]): row for row in loan.get("refinancingSettlements") or []
                }
                for settlement in _refinance_settlements(refinance):
                    predecessor = _find_loan(api, settlement["predecessor_external_id"])
                    target_settlement = target_settlements.get(int(predecessor["id"])) if predecessor else None
                    if target_settlement is None:
                        mismatches.append({
                            "source_key": item["source_key"],
                            "kind": "refinancing_settlement_audit_missing",
                            "predecessor_source_key": settlement["predecessor_source_key"],
                        })
                    evidence = settlement.get("legacy_cross_client_evidence")
                    if evidence and target_settlement is not None:
                        audit_differences = []
                        expected_audit = {
                            "legacyCrossClient": True,
                            "authorizationBasis": evidence["authorization_basis"],
                            "sourceSystem": evidence["source_system"],
                            "sourceLiquidationId": evidence["source_liquidation_id"],
                            "sourcePayoffMovementId": evidence["source_payoff_movement_id"],
                            "sourceOperatorId": evidence["source_operator_id"],
                            "sourcePayoffDate": evidence["source_payoff_date"],
                        }
                        for field, expected_value in expected_audit.items():
                            actual_value = target_settlement.get(field)
                            if field == "sourcePayoffDate" and actual_value not in (None, ""):
                                actual_value = _iso_date(actual_value, field)
                            if actual_value != expected_value:
                                audit_differences.append(field)
                        if audit_differences:
                            mismatches.append({
                                "source_key": item["source_key"],
                                "kind": "legacy_cross_client_settlement_audit",
                                "predecessor_source_key": settlement["predecessor_source_key"],
                                "fields": audit_differences,
                            })
                    transfer_external_id = settlement.get("transfer_external_id") or settlement.get(
                        "topup_transfer_external_id"
                    )
                    transfer = _find_loan_transaction(api, loan, transfer_external_id)
                    if transfer is None:
                        mismatches.append({
                            "source_key": item["source_key"],
                            "kind": "refinancing_transfer_transaction_missing",
                            "movement": event["source_movement_id"],
                            "predecessor_source_key": settlement["predecessor_source_key"],
                        })
                    else:
                        if not _transaction_date_matches(transfer, event):
                            mismatches.append({
                                "source_key": item["source_key"],
                                "kind": "refinancing_transfer_date",
                                "movement": event["source_movement_id"],
                                "predecessor_source_key": settlement["predecessor_source_key"],
                            })
                        represented_amount += _amount(transfer.get("amount"))
            if represented_amount != _amount(event["amount"]):
                mismatches.append({
                    "source_key": item["source_key"], "kind": "transaction_amount",
                    "movement": event["source_movement_id"],
                    "source": event["amount"], "target_represented": format(represented_amount, "f"),
                })
            if event["role"] in {
                "repayment", "adjusted-repayment", "mobile-collection-repayment",
                "native-refinance-payoff", "source-exact-component-reallocation",
            }:
                try:
                    _verify_repayment_allocation(transaction, event)
                except RuntimeError as exc:
                    mismatches.append({
                        "source_key": item["source_key"], "kind": "transaction_allocation",
                        "movement": event["source_movement_id"], "detail": str(exc),
                        "classification": "blocking_historical_allocation_mismatch",
                    })
            if event["role"] == "native-refinance-payoff":
                bridge = _find_loan_transaction(api, loan, event["adjustment_external_id"])
                final_bridge = _find_loan_transaction(api, loan, event["final_adjustment_external_id"])
                for adjustment_transaction, external_id, phase in (
                    (bridge, event["adjustment_external_id"], "dated_prepayment_quote"),
                    (final_bridge, event["final_adjustment_external_id"], "post_topup_residual"),
                ):
                    adjustments.append({
                        "source_key": item["source_key"],
                        "applied": adjustment_transaction is not None,
                        "external_id": external_id,
                        "amount": format(_amount((adjustment_transaction or {}).get("amount")), "f"),
                        "phase": phase,
                        "classification": "native_fineract_topup_with_source_exact_component_bridge",
                    })

        terminal_adjustment = lifecycle.get("terminal_adjustment")
        if terminal_adjustment is not None:
            adjustment_transaction = _find_loan_transaction(
                api, loan, terminal_adjustment["external_id"]
            )
            if adjustment_transaction is None:
                if _amount(summary.get("totalOutstanding")) > Decimal("0.01"):
                    mismatches.append({
                        "source_key": item["source_key"], "kind": "cutover_adjustment_missing",
                        "external_id": terminal_adjustment["external_id"],
                    })
                else:
                    adjustments.append({
                        "source_key": item["source_key"], "applied": False,
                        "amount": "0.00", "classification": terminal_adjustment["classification"],
                    })
            else:
                adjustment_allocation = {
                    "principal": _amount(adjustment_transaction.get("principalPortion")),
                    "interest": _amount(adjustment_transaction.get("interestPortion")),
                    "fee": _amount(adjustment_transaction.get("feeChargesPortion")),
                    "penalty": _amount(adjustment_transaction.get("penaltyChargesPortion")),
                }
                adjustment_amount = _amount(adjustment_transaction.get("amount"))
                if sum(adjustment_allocation.values(), Decimal("0.00")) != adjustment_amount:
                    mismatches.append({
                        "source_key": item["source_key"],
                        "kind": "cutover_adjustment_component_total",
                        "external_id": terminal_adjustment["external_id"],
                        "amount": format(adjustment_amount, "f"),
                        "allocation": {
                            key: format(value, "f") for key, value in adjustment_allocation.items()
                        },
                    })
                adjustments.append({
                    "source_key": item["source_key"], "applied": True,
                    "external_id": terminal_adjustment["external_id"],
                    "amount": format(adjustment_amount, "f"),
                    "allocation": {
                        key: format(value, "f") for key, value in adjustment_allocation.items()
                    },
                    "classification": terminal_adjustment["classification"],
                })

            terminal_component_fields = {
                "principal": ("principal_balance", "principalOutstanding"),
                "interest": ("interest_balance", "interestOutstanding"),
                "fee": ("fee_balance", "feeChargesOutstanding"),
                "penalty": ("penalty_balance", "penaltyChargesOutstanding"),
            }
            for component, (source_field, target_field) in terminal_component_fields.items():
                source_amount = _amount(expected[source_field])
                target_amount = _amount(summary.get(target_field))
                if abs(source_amount - target_amount) > Decimal("0.01"):
                    mismatches.append({
                        "source_key": item["source_key"],
                        "kind": "terminal_component_balance",
                        "component": component,
                        "source": format(source_amount, "f"),
                        "target": format(target_amount, "f"),
                    })

        journals = api.request("GET", "journalentries", query={"loanId": int(loan["id"]), "limit": 10000})
        journal_rows = journals.get("pageItems") or journals.get("content") or []
        debits = sum((_amount(row.get("amount")) for row in journal_rows
                      if (row.get("entryType") or {}).get("value") == "DEBIT"), Decimal("0.00"))
        credits = sum((_amount(row.get("amount")) for row in journal_rows
                       if (row.get("entryType") or {}).get("value") == "CREDIT"), Decimal("0.00"))
        if debits != credits:
            mismatches.append({
                "source_key": item["source_key"], "kind": "journal_unbalanced",
                "debits": format(debits, "f"), "credits": format(credits, "f"),
            })

    for transfer in plan["document"].get("client_office_transfers", []):
        counts["client_office_transfers_expected"] += 1
        try:
            office_id, joining_date, proposals, acceptances, _ = (
                _native_client_office_transfer_snapshot(settings, transfer)
            )
            if (office_id != transfer["to_office_id"]
                    or joining_date != transfer["effective_date"]
                    or proposals != 1 or acceptances != 1):
                raise RuntimeError("native_client_office_transfer_history_mismatch")
            expected_loan_ids = _expected_native_transfer_loan_ids(
                settings, transfer, verify_pretransfer_balance=False,
            )
            _verify_native_client_office_transfer_loans(settings, transfer, expected_loan_ids)
            counts["client_office_transfers_matched"] += 1
        except RuntimeError as exc:
            mismatches.append({
                "source_key": f"client-office:{transfer['source_client_id']}:{transfer['observed_date']}",
                "kind": str(exc).splitlines()[0],
            })

    ok = not mismatches and not any(row["status"] in {"failed", "blocked"} for row in failed_or_quarantined)
    result = {
        "run_id": run_id,
        "ok": ok,
        "counts": dict(counts),
        "failed_or_quarantined": failed_or_quarantined,
        "mismatches": mismatches,
        "variances": variances,
        "adjustments": adjustments,
    }
    result["metric_observations"] = metric_observations
    result["active_metric_report"] = build_active_metric_report(list(actions.values()), result)
    return result


def compact_loan_reconciliation_report(
    result: dict[str, Any], sample_limit: int = 3,
) -> dict[str, Any]:
    """Group a strict loan reconciliation result without discarding affected identities."""
    if sample_limit < 0:
        raise ValueError("sample_limit must be zero or greater")

    def grouped_findings(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
        groups: dict[tuple[str, str | None], list[dict[str, Any]]] = defaultdict(list)
        for row in rows:
            groups[(str(row.get("kind") or "unclassified"), row.get("classification"))].append(row)
        output = []
        for (kind, classification), findings in sorted(
            groups.items(), key=lambda item: (item[0][0], item[0][1] or "")
        ):
            source_keys = sorted({str(row["source_key"]) for row in findings if row.get("source_key")})
            output.append({
                "kind": kind,
                "classification": classification,
                "count": len(findings),
                "affected_source_key_count": len(source_keys),
                "affected_source_keys": source_keys,
                "samples": findings[:sample_limit],
            })
        return output

    failed_rows = list(result.get("failed_or_quarantined") or [])
    failed_groups: dict[tuple[str, str | None], list[dict[str, Any]]] = defaultdict(list)
    for row in failed_rows:
        failed_groups[(str(row.get("status") or "unknown"), row.get("error_code"))].append(row)
    grouped_failures = []
    for (status, error_code), findings in sorted(
        failed_groups.items(), key=lambda item: (item[0][0], item[0][1] or "")
    ):
        source_keys = sorted({str(row["source_key"]) for row in findings if row.get("source_key")})
        grouped_failures.append({
            "status": status,
            "error_code": error_code,
            "count": len(findings),
            "affected_source_keys": source_keys,
            "samples": findings[:sample_limit],
        })

    mismatches = list(result.get("mismatches") or [])
    variances = list(result.get("variances") or [])
    mismatch_source_keys = sorted({
        str(row["source_key"]) for row in mismatches if row.get("source_key")
    })
    return {
        "run_id": result.get("run_id"),
        "active_metric_report": result.get("active_metric_report"),
        "ok": bool(result.get("ok")),
        "counts": dict(result.get("counts") or {}),
        "blocking_mismatch_count": len(mismatches),
        "blocking_affected_source_key_count": len(mismatch_source_keys),
        "blocking_affected_source_keys": mismatch_source_keys,
        "mismatch_groups": grouped_findings(mismatches),
        "variance_count": len(variances),
        "variance_groups": grouped_findings(variances),
        "failed_or_quarantined_count": len(failed_rows),
        "failed_or_quarantined_groups": grouped_failures,
        "adjustments": list(result.get("adjustments") or []),
    }


def inspect_loans(
    source_config: SourceConfig,
    contract: LoanContract,
    source_key: str | int | None = None,
    target_pg_url: str | None = None,
) -> dict[str, Any]:
    key = canonical_source_key(source_key)
    source = contract.raw["source"]
    schema: list[dict[str, Any]] = []
    source_blockers: list[str] = []
    params: tuple[Any, ...] = () if key is None else (key,)
    loan_filter = "" if key is None else " WHERE c.ID_CREDITO=?"
    movement_filter = "" if key is None else " WHERE m.ID_CREDITO=?"
    schedule_filter = "" if key is None else " WHERE p.ID_CREDITO=?"
    collateral_filter = "" if key is None else " WHERE c.ID_CREDITO=?"

    with source_connection(source_config) as conn:
        for role, required in REQUIRED_COLUMNS.items():
            table = source[role]
            columns = select_rows(
                conn,
                "SELECT COLUMN_NAME AS column_name, DATA_TYPE AS data_type FROM INFORMATION_SCHEMA.COLUMNS "
                "WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION",
                ("dbo", table),
            )
            available = {str(row["column_name"]) for row in columns}
            missing = sorted(required - available)
            schema.append({"role": role, "table": table, "column_count": len(columns), "missing_required_columns": missing})
            if not columns:
                source_blockers.append(f"missing_source_table:{table}")
            source_blockers.extend(f"missing_source_column:{table}:{column}" for column in missing)

        loan_identity = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS loan_count,
                   SUM(CASE WHEN c.ID_CREDITO IS NULL THEN 1 ELSE 0 END) AS null_loan_keys,
                   COUNT_BIG(DISTINCT c.ID_CREDITO) AS distinct_loan_keys,
                   SUM(CASE WHEN NULLIF(RTRIM(c.NO_PRESTAMO),'') IS NULL THEN 1 ELSE 0 END) AS blank_account_numbers,
                   COUNT_BIG(DISTINCT NULLIF(RTRIM(c.NO_PRESTAMO),'')) AS distinct_account_numbers
            FROM [dbo].[{source['loan_table']}] c{loan_filter}
        """, params)[0]
        product_filter = "" if key is None else " WHERE c.ID_CREDITO=?"
        products = select_rows(conn, f"""
            SELECT RTRIM(l.ID_EMPRESA) AS company_id,RTRIM(l.ID_LINEA_CREDITO) AS line_id,
                   RTRIM(l.CODIGO_LINEA_CREDITO) AS line_code,RTRIM(l.NOMBRE_LINEA) AS line_name,
                   RTRIM(l.ID_TIPO_LINEA) AS line_type,RTRIM(l.ESTADO_LINEA) AS line_state,
                   l.MONTO_INI AS minimum_principal,l.MONTO_FIN AS maximum_principal,
                   l.TASA_INTERES AS default_interest_rate,l.TASA_INTERES_INI AS minimum_interest_rate,
                   l.TASA_INTERES_FIN AS maximum_interest_rate,l.PLAZO_INI AS minimum_term,l.PLAZO_FIN AS maximum_term,
                   l.ID_TIPO_PLAN_PAGO AS schedule_type,l.PRIORIDAD_MORA AS penalty_priority,
                   l.PRIORIDAD_INTERES AS interest_priority,l.PRIORIDAD_CAPITAL AS principal_priority,
                   l.COBRO_MOVIL AS mobile_collection_enabled,l.PROVI_INT_NORMAL AS provision_interest,
                   RTRIM(l.ID_CUENTA_CARGO_PROVI) AS interest_receivable_source_account,COUNT(c.ID_CREDITO) AS loan_count
            FROM [dbo].[{source['product_table']}] l
            LEFT JOIN [dbo].[{source['loan_table']}] c
              ON c.ID_EMPRESA=l.ID_EMPRESA AND c.ID_LINEA_CREDITO=l.ID_LINEA_CREDITO{product_filter}
            GROUP BY l.ID_EMPRESA,l.ID_LINEA_CREDITO,l.CODIGO_LINEA_CREDITO,l.NOMBRE_LINEA,l.ID_TIPO_LINEA,
                     l.ESTADO_LINEA,l.MONTO_INI,l.MONTO_FIN,l.TASA_INTERES,l.TASA_INTERES_INI,l.TASA_INTERES_FIN,
                     l.PLAZO_INI,l.PLAZO_FIN,l.ID_TIPO_PLAN_PAGO,l.PRIORIDAD_MORA,l.PRIORIDAD_INTERES,
                     l.PRIORIDAD_CAPITAL,l.COBRO_MOVIL,l.PROVI_INT_NORMAL,l.ID_CUENTA_CARGO_PROVI
            ORDER BY l.ID_EMPRESA,l.ID_LINEA_CREDITO
        """, params)
        lifecycle = select_rows(conn, f"""
            SELECT RTRIM(c.ID_ESTADO_CARTERA) AS loan_state,RTRIM(c.ID_TIPO_CREDITO) AS loan_type,
                   COUNT_BIG(*) AS loan_count
            FROM [dbo].[{source['loan_table']}] c{loan_filter}
            GROUP BY c.ID_ESTADO_CARTERA,c.ID_TIPO_CREDITO ORDER BY c.ID_ESTADO_CARTERA,c.ID_TIPO_CREDITO
        """, params)
        application = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS loan_count,
                   SUM(CASE WHEN s.ID_SOLICITUD_CREDITO IS NULL THEN 1 ELSE 0 END) AS missing_application_count
            FROM [dbo].[{source['loan_table']}] c
            LEFT JOIN [dbo].[{source['application_table']}] s
              ON s.ID_EMPRESA=c.ID_EMPRESA AND s.ID_SUCURSAL=c.ID_SUCURSAL
             AND s.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND s.ID_SOCIO=c.ID_SOCIO
             AND s.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO{loan_filter}
        """, params)[0]
        collateral_inventory = select_rows(conn, f"""
            SELECT COUNT_BIG(g.ID_SOLICITUD_GARANTIA) AS collateral_count,
                   COUNT_BIG(DISTINCT CASE WHEN g.ID_SOLICITUD_GARANTIA IS NOT NULL THEN c.ID_CREDITO END)
                       AS loans_with_collateral,
                   SUM(CASE WHEN g.ID_SOLICITUD_GARANTIA IS NOT NULL AND g.FECHA_VALUO IS NULL THEN 1 ELSE 0 END)
                       AS missing_valuation_dates,
                   SUM(CASE WHEN g.ID_SOLICITUD_GARANTIA IS NOT NULL
                                 AND COALESCE(g.VALUO_TOTAL,g.VALOR_ESTIMADO,0)<=0 THEN 1 ELSE 0 END)
                       AS invalid_valuation_totals,
                   SUM(CASE WHEN g.ID_SOLICITUD_GARANTIA IS NOT NULL
                                 AND RTRIM(g.ID_TIPO_GARANTIA) NOT IN ('002','004') THEN 1 ELSE 0 END)
                       AS unsupported_types
            FROM [dbo].[{source['loan_table']}] c
            LEFT JOIN [dbo].[{source['collateral_table']}] g
              ON g.ID_EMPRESA=c.ID_EMPRESA AND g.ID_SUCURSAL=c.ID_SUCURSAL
             AND g.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND g.ID_SOCIO=c.ID_SOCIO
             AND g.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO{collateral_filter}
        """, params)[0]
        collateral_history = select_rows(conn, f"""
            SELECT COUNT_BIG(DISTINCT v.ID_GARANTIA_VALUO) AS valuation_history_count,
                   COUNT_BIG(DISTINCT r.ID_GARANTIA_INSCRIPCION) AS registration_history_count
            FROM [dbo].[{source['loan_table']}] c
            JOIN [dbo].[{source['collateral_table']}] g
              ON g.ID_EMPRESA=c.ID_EMPRESA AND g.ID_SUCURSAL=c.ID_SUCURSAL
             AND g.ID_LINEA_CREDITO=c.ID_LINEA_CREDITO AND g.ID_SOCIO=c.ID_SOCIO
             AND g.ID_SOLICITUD_CREDITO=c.ID_SOLICITUD_CREDITO
            LEFT JOIN [dbo].[{source['collateral_valuation_table']}] v
              ON v.ID_SOLICITUD_GARANTIA=g.ID_SOLICITUD_GARANTIA
            LEFT JOIN [dbo].[{source['collateral_registration_table']}] r
              ON r.ID_SOLICITUD_GARANTIA=g.ID_SOLICITUD_GARANTIA{collateral_filter}
        """, params)[0]
        schedule = select_rows(conn, f"""
            WITH schedule AS (
                SELECT p.ID_CREDITO,COUNT_BIG(*) AS installment_count,MIN(p.FECHA_PAGO) AS first_due_date,
                       MAX(p.FECHA_PAGO) AS last_due_date,
                       SUM(CASE WHEN p.FECHA_PAGO IS NULL THEN 1 ELSE 0 END) AS null_due_dates
                FROM [dbo].[{source['schedule_table']}] p{schedule_filter}
                GROUP BY p.ID_CREDITO
            )
            SELECT COUNT_BIG(c.ID_CREDITO) AS loan_count,COUNT_BIG(s.ID_CREDITO) AS loans_with_schedule,
                   SUM(CASE WHEN s.ID_CREDITO IS NULL THEN 1 ELSE 0 END) AS loans_without_schedule,
                   SUM(COALESCE(s.installment_count,0)) AS installment_count,
                   SUM(COALESCE(s.null_due_dates,0)) AS null_due_dates,
                   SUM(CASE WHEN s.first_due_date IS NOT NULL AND CAST(s.first_due_date AS date)
                                      <>CAST(c.FECHA_PRIMER_PAGO AS date) THEN 1 ELSE 0 END) AS first_due_date_mismatches
            FROM [dbo].[{source['loan_table']}] c LEFT JOIN schedule s ON s.ID_CREDITO=c.ID_CREDITO{loan_filter}
        """, params + params)[0] if key is not None else select_rows(conn, f"""
            WITH schedule AS (
                SELECT p.ID_CREDITO,COUNT_BIG(*) AS installment_count,MIN(p.FECHA_PAGO) AS first_due_date,
                       SUM(CASE WHEN p.FECHA_PAGO IS NULL THEN 1 ELSE 0 END) AS null_due_dates
                FROM [dbo].[{source['schedule_table']}] p WHERE p.ID_CREDITO IS NOT NULL GROUP BY p.ID_CREDITO
            )
            SELECT COUNT_BIG(c.ID_CREDITO) AS loan_count,COUNT_BIG(s.ID_CREDITO) AS loans_with_schedule,
                   SUM(CASE WHEN s.ID_CREDITO IS NULL THEN 1 ELSE 0 END) AS loans_without_schedule,
                   SUM(COALESCE(s.installment_count,0)) AS installment_count,
                   SUM(COALESCE(s.null_due_dates,0)) AS null_due_dates,
                   SUM(CASE WHEN s.first_due_date IS NOT NULL AND CAST(s.first_due_date AS date)
                                      <>CAST(c.FECHA_PRIMER_PAGO AS date) THEN 1 ELSE 0 END) AS first_due_date_mismatches
            FROM [dbo].[{source['loan_table']}] c LEFT JOIN schedule s ON s.ID_CREDITO=c.ID_CREDITO
        """)[0]
        movement_identity = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS movement_count,
                   SUM(CASE WHEN NULLIF(RTRIM(m.ID_MOVIMIENTO_CARTERA),'') IS NULL THEN 1 ELSE 0 END) AS blank_movement_keys,
                   COUNT_BIG(DISTINCT NULLIF(RTRIM(m.ID_MOVIMIENTO_CARTERA),'')) AS distinct_movement_keys,
                   SUM(CASE WHEN m.ID_CREDITO IS NULL THEN 1 ELSE 0 END) AS missing_loan_keys,
                   COUNT_BIG(DISTINCT m.ID_CREDITO) AS loans_with_movements
            FROM [dbo].[{source['movement_table']}] m{movement_filter}
        """, params)[0]
        transactions = select_rows(conn, f"""
            SELECT CONVERT(varchar(10),m.CODIGO_SISTEMA) AS system_code,RTRIM(m.ID_TRANSACCION) AS transaction_code,
                   RTRIM(t.TRANSACCION) AS transaction_name,
                   CASE WHEN COALESCE(RTRIM(m.REVERSION),'')='1' THEN 1 ELSE 0 END AS reversed,
                   COUNT_BIG(*) AS movement_count
            FROM [dbo].[{source['movement_table']}] m
            LEFT JOIN [dbo].[{source['transaction_catalog_table']}] t
              ON t.CODIGO_SISTEMA=m.CODIGO_SISTEMA AND t.ID_TRANSACCION=m.ID_TRANSACCION{movement_filter}
            GROUP BY m.CODIGO_SISTEMA,m.ID_TRANSACCION,t.TRANSACCION,
                     CASE WHEN COALESCE(RTRIM(m.REVERSION),'')='1' THEN 1 ELSE 0 END
            ORDER BY m.CODIGO_SISTEMA,m.ID_TRANSACCION,reversed
        """, params)
        timestamp_coverage = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS movement_count,
                   SUM(CASE WHEN m.FECHA_OPERACION IS NULL THEN 1 ELSE 0 END) AS null_fecha_operacion,
                   SUM(CASE WHEN m.FECHA_VALOR IS NULL THEN 1 ELSE 0 END) AS null_fecha_valor,
                   SUM(CASE WHEN m.FECHA_PAGO IS NULL THEN 1 ELSE 0 END) AS null_fecha_pago,
                   SUM(CASE WHEN m.DT_MOVIMIENTO IS NULL THEN 1 ELSE 0 END) AS null_dt_movimiento,
                   SUM(CASE WHEN m.DT_CREO IS NULL THEN 1 ELSE 0 END) AS null_dt_creo,
                   SUM(CASE WHEN COALESCE(m.FECHA_OPERACION,m.FECHA_VALOR,m.FECHA_PAGO,m.DT_MOVIMIENTO,m.DT_CREO)
                                      IS NULL THEN 1 ELSE 0 END) AS movements_without_timestamp
            FROM [dbo].[{source['movement_table']}] m{movement_filter}
        """, params)[0]
        components = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS movement_count,
                   SUM(CASE WHEN COALESCE(m.MONTO_AHORRO,0)<>0 THEN 1 ELSE 0 END) AS savings_component_count,
                   SUM(CASE WHEN COALESCE(m.MONTO_APORTACION,0)<>0 THEN 1 ELSE 0 END) AS contribution_component_count,
                   SUM(CASE WHEN COALESCE(m.MONTO_OTROS,0)<>0 AND COALESCE(m.MONTO_SEGURO,0)<>0 THEN 1 ELSE 0 END)
                       AS overlapping_other_and_insurance_count,
                   SUM(CASE WHEN ABS(COALESCE(m.MONTO,0) - (
                        COALESCE(m.MONTO_CAPITAL,0)+COALESCE(m.MONTO_INTERES,0)+COALESCE(m.MONTO_INT_PENDIENTES,0)
                       +COALESCE(m.MONTO_MORA,0)+COALESCE(m.MONTO_SEGURO,0)+COALESCE(m.MONTO_RECARGOS,0)
                       +COALESCE(m.MONTO_CXC,0)+COALESCE(m.MONTO_AHORRO,0)+COALESCE(m.MONTO_APORTACION,0)
                       +COALESCE(m.MONTO_IVA_INTERES,0)+COALESCE(m.MONTO_IVA_MORA,0)
                       +COALESCE(m.MONTO_IVA_INTERES_PEND,0)+COALESCE(m.MONTO_IVA_OTROS,0)))>0.01
                       THEN 1 ELSE 0 END) AS component_residual_count
            FROM [dbo].[{source['movement_table']}] m{movement_filter}
        """, params)[0]
        refinance_links = select_rows(conn, f"""
            WITH links AS (
                SELECT DISTINCT old.ID_CREDITO AS predecessor_id,newc.ID_CREDITO AS successor_id,
                       CASE WHEN COALESCE(RTRIM(old.REVERSION),'')='1' THEN 1 ELSE 0 END AS source_reversed,
                       CASE WHEN oldc.ID_SOCIO=newc.ID_SOCIO THEN 1 ELSE 0 END AS same_owner
                FROM [dbo].[{source['movement_table']}] old
                JOIN [dbo].[{source['loan_table']}] oldc ON oldc.ID_CREDITO=old.ID_CREDITO
                JOIN [dbo].[{source['liquidation_detail_table']}] d
                  ON d.ID_CRD_MOVIMIENTO=old.ID_CRD_MOVIMIENTO
                JOIN [dbo].[{source['liquidation_header_table']}] h
                  ON h.ID_LIQUIDACION=d.ID_LIQUIDACION AND h.ID_EMPRESA=d.ID_EMPRESA
                 AND h.ID_SUCURSAL=d.ID_SUCURSAL AND h.ID_SOLICITUD_CREDITO=d.ID_SOLICITUD_CREDITO
                 AND h.ID_LINEA_CREDITO=d.ID_LINEA_CREDITO AND h.ID_SOCIO=d.ID_SOCIO
                 AND h.ID_PRESTAMO_NO=d.ID_PRESTAMO_NO
                JOIN [dbo].[{source['loan_table']}] newc
                  ON newc.ID_EMPRESA=h.ID_EMPRESA AND newc.ID_SUCURSAL=h.ID_SUCURSAL
                 AND newc.ID_SOLICITUD_CREDITO=h.ID_SOLICITUD_CREDITO
                 AND newc.ID_LINEA_CREDITO=h.ID_LINEA_CREDITO AND newc.ID_SOCIO=h.ID_SOCIO
                 AND newc.ID_PRESTAMO_NO=h.ID_PRESTAMO_NO
                WHERE old.CODIGO_SISTEMA=4 AND RTRIM(old.ID_TRANSACCION)='00019'
                  AND h.CLASE_LIQ=2
            ), predecessor_counts AS (
                SELECT successor_id,COUNT(*) AS predecessor_count FROM links GROUP BY successor_id
            ), successor_counts AS (
                SELECT predecessor_id,COUNT(*) AS successor_count FROM links GROUP BY predecessor_id
            ), multi_owner AS (
                SELECT l.successor_id,
                       SUM(CASE WHEN l.same_owner=0 THEN 1 ELSE 0 END) AS cross_owner_predecessor_count
                FROM links l
                JOIN predecessor_counts p ON p.successor_id=l.successor_id AND p.predecessor_count>1
                WHERE l.source_reversed=0
                GROUP BY l.successor_id
            )
            SELECT
                (SELECT COUNT(*) FROM links) AS link_count,
                (SELECT COUNT(DISTINCT predecessor_id) FROM links) AS predecessor_count,
                (SELECT COUNT(DISTINCT successor_id) FROM links) AS successor_count,
                (SELECT COUNT(*) FROM links WHERE source_reversed=0) AS active_link_count,
                (SELECT COUNT(*) FROM links WHERE source_reversed=1) AS reversed_link_count,
                (SELECT COUNT(*) FROM predecessor_counts WHERE predecessor_count>1)
                    AS multi_predecessor_successor_count,
                (SELECT COUNT(*) FROM multi_owner WHERE cross_owner_predecessor_count=0)
                    AS same_client_multi_predecessor_successor_count,
                (SELECT COUNT(*) FROM multi_owner WHERE cross_owner_predecessor_count>0)
                    AS cross_client_multi_predecessor_successor_count,
                (SELECT COUNT(*) FROM successor_counts WHERE successor_count>1)
                    AS ambiguous_successor_predecessor_count
        """)[0]
        restructure_scope = " AND r.ID_CREDITO=?" if key is not None else ""
        restructure_population = select_rows(conn, f"""
            SELECT COUNT_BIG(*) AS tagged_schedule_rows,
                   COUNT_BIG(DISTINCT p.ID_REESTRUCTURACION) AS restructure_snapshot_count,
                   COUNT_BIG(DISTINCT r.ID_CREDITO) AS linked_loan_count,
                   SUM(CASE WHEN p.ID_CREDITO IS NULL THEN 1 ELSE 0 END) AS archival_unlinked_rows,
                   SUM(CASE WHEN p.ID_CREDITO IS NOT NULL THEN 1 ELSE 0 END) AS linked_schedule_rows,
                   COUNT_BIG(DISTINCT CASE WHEN r.ID_CREDITO IS NULL
                       THEN p.ID_REESTRUCTURACION END) AS unresolved_revision_count
            FROM [dbo].[{source['schedule_table']}] p
            LEFT JOIN [dbo].[{source['schedule_adjustment_table']}] r
              ON r.ID_REESTRUCTURACION=p.ID_REESTRUCTURACION
            WHERE p.ID_REESTRUCTURACION IS NOT NULL{restructure_scope}
        """, (key,) if key is not None else ())[0]
        reversal_scope = "" if key is None else " AND m.ID_CREDITO=?"
        reversal_rows = select_rows(conn, f"""
            SELECT m.ID_CREDITO,m.ID_MOVIMIENTO_CARTERA,m.CODIGO_SISTEMA,m.ID_TRANSACCION,m.REVERSION,
                   m.FECHA_OPERACION,m.MONTO,m.MONTO_CAPITAL,m.MONTO_INTERES,m.MONTO_INT_PENDIENTES,
                   m.MONTO_MORA,m.MONTO_OTROS,m.MONTO_SEGURO,m.MONTO_RECARGOS,m.MONTO_CXC,
                   m.MONTO_AHORRO,m.MONTO_APORTACION,m.MONTO_IVA,m.MONTO_IVA_INTERES,m.MONTO_IVA_MORA,
                   m.MONTO_IVA_INTERES_PEND,m.MONTO_IVA_OTROS
            FROM [dbo].[{source['movement_table']}] m
            WHERE ((m.CODIGO_SISTEMA=4 AND RTRIM(m.ID_TRANSACCION) IN ('00002','00004','00030'))
               OR (COALESCE(RTRIM(m.REVERSION),'')='1' AND
                  ((m.CODIGO_SISTEMA=4 AND RTRIM(m.ID_TRANSACCION) IN ('00001','00013','00019'))
                    OR (m.CODIGO_SISTEMA=14 AND RTRIM(m.ID_TRANSACCION)='00011')))){reversal_scope}
            ORDER BY m.ID_CREDITO,m.FECHA_OPERACION,m.ID_MOVIMIENTO_CARTERA
        """, params)

    reversal_pairing = pair_loan_reversals(reversal_rows)

    loan_count = int(loan_identity.get("loan_count") or 0)
    movement_count = int(movement_identity.get("movement_count") or 0)
    if key is not None and loan_count == 0:
        source_blockers.append("source_loan_not_found")
    if int(loan_identity.get("null_loan_keys") or 0) or int(loan_identity.get("distinct_loan_keys") or 0) != loan_count:
        source_blockers.append("loan_identity_not_unique")
    if int(loan_identity.get("blank_account_numbers") or 0) or int(loan_identity.get("distinct_account_numbers") or 0) != loan_count:
        source_blockers.append("loan_account_number_not_unique")
    if int(application.get("missing_application_count") or 0):
        source_blockers.append("loan_application_link_missing")
    if int(collateral_history.get("valuation_history_count") or 0):
        source_blockers.append("collateral_valuation_history_chronology_not_reviewed")
    if int(collateral_history.get("registration_history_count") or 0):
        source_blockers.append("collateral_registration_history_chronology_not_reviewed")
    if int(movement_identity.get("blank_movement_keys") or 0) or int(movement_identity.get("distinct_movement_keys") or 0) != movement_count:
        source_blockers.append("movement_identity_not_unique")
    if int(movement_identity.get("missing_loan_keys") or 0):
        source_blockers.append("movement_loan_link_missing")
    if int(timestamp_coverage.get("movements_without_timestamp") or 0):
        source_blockers.append("movement_timestamp_missing")
    product_companies = {str(row.get("company_id") or "").strip() for row in products}
    product_companies.discard("")
    if len(product_companies) != 1:
        source_blockers.append("loan_product_source_must_have_exactly_one_company")

    supported = contract.raw["supported_transactions"]
    transaction_inventory: list[dict[str, Any]] = []
    for row in transactions:
        code = f"{str(row.get('system_code')).strip()}:{str(row.get('transaction_code') or '').strip()}"
        item = dict(row)
        item["contract_role"] = supported.get(code)
        item["supported"] = code in supported
        transaction_inventory.append(item)
        if code not in supported:
            source_blockers.append(f"unmapped_loan_transaction:{code}")

    implementation_blockers = [f"implementation_gate:{gate}" for gate in contract.raw["implementation_gates"]]
    line_00001_exception = contract.raw["historical_schedule_exceptions"]["00001"]
    schedule_exception_report = {
        "line_id": "00001",
        "classification": line_00001_exception["classification"],
        "plan_behavior": line_00001_exception["plan_behavior"],
        "blocking": line_00001_exception["blocking"],
        "reviewed_source_loan_ids": line_00001_exception["source_loan_ids"],
        "scope_applies": key in line_00001_exception["source_loan_ids"] if key is not None else None,
        "required_reconciliation": line_00001_exception["required_reconciliation"],
    }
    source_blockers = sorted(set(source_blockers))
    target_schema: dict[str, dict[str, str]] = {table: {} for table in REQUIRED_TARGET_COLUMNS}
    target_blockers: list[str] = []
    target: dict[str, Any] = {"postgres_inspection": "not-requested"}
    if target_pg_url:
        with postgres_connection(target_pg_url) as conn:
            target_schema = postgres_schema(conn, list(REQUIRED_TARGET_COLUMNS))
            counts: dict[str, int] = {}
            for table in REQUIRED_TARGET_COLUMNS:
                available = set(target_schema.get(table, {}))
                missing = sorted(REQUIRED_TARGET_COLUMNS[table] - available)
                if not available:
                    target_blockers.append(f"missing_target_table:{table}")
                else:
                    target_blockers.extend(f"missing_target_column:{table}:{column}" for column in missing)
                    counts[table] = int(conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0])
            native_products = []
            if target_schema.get("m_product_loan"):
                rows = conn.execute("""
                    SELECT id,name,short_name,external_id,currency_code,accounting_type,id_tipo_linea,
                           loan_transaction_strategy_code
                    FROM m_product_loan ORDER BY id
                """).fetchall()
                columns = (
                    "id", "name", "short_name", "external_id", "currency_code", "accounting_type",
                    "id_tipo_linea", "transaction_strategy",
                )
                native_products = [dict(zip(columns, row)) for row in rows]
            required_permissions = {
                "SOURCEEXACTPROPOSEANDACCEPTTRANSFER_CLIENT",
                "SOURCEEXACTREPAYMENT_LOAN", "SOURCEEXACTGOODWILLCREDIT_LOAN",
                "SOURCEEXACTTOPUPDISBURSE_LOAN", "SOURCEEXACTCOMPONENTREALLOCATION_LOAN",
                "SOURCEEXACTREFINANCINGDISBURSE_LOAN",
                "SOURCEEXACTCREATE_GUARANTOR",
                "SOURCEEXACTATTACH_LOAN_COLLATERAL_PRODUCT",
                "CREATE_COLLATERAL_PRODUCT", "CREATE_CLIENT_COLLATERAL_PRODUCT",
                "READ_COLLATERAL_DETAILS", "MANAGE_COLLATERAL_DETAILS",
                "READ_credesal_loan_staff_assignment", "CREATE_credesal_loan_staff_assignment",
                "UPDATE_credesal_loan_staff_assignment",
                "READ_credesal_loan_legacy_timeline", "CREATE_credesal_loan_legacy_timeline",
                "UPDATE_credesal_loan_legacy_timeline",
                "READ_credesal_loan_mora_terms", "CREATE_credesal_loan_mora_terms",
                "UPDATE_credesal_loan_mora_terms",
            }
            available_permissions = set()
            if target_schema.get("m_permission"):
                available_permissions = {
                    str(row[0]) for row in conn.execute(
                        "SELECT code FROM m_permission WHERE code = ANY(%s)",
                        (list(required_permissions),),
                    ).fetchall()
                }
            target_blockers.extend(
                f"missing_target_permission:{code}"
                for code in sorted(required_permissions - available_permissions)
            )
            for datatable in ("credesal_loan_staff_assignment", "credesal_loan_legacy_timeline",
                              "credesal_loan_mora_terms"):
                registration = conn.execute(
                    "SELECT application_table_name FROM x_registered_table WHERE registered_table_name=%s",
                    (datatable,),
                ).fetchone()
                if not registration or registration[0] != "m_loan":
                    target_blockers.append(f"missing_target_datatable_registration:{datatable}")
            target = {
                "postgres_inspection": "configured", "counts": counts, "loan_products": native_products,
                "source_exact_permissions": sorted(available_permissions),
            }
    target_blockers = sorted(set(target_blockers))
    return {
        "block": BLOCK,
        "scope": {"kind": "loan" if key is not None else "all", "source_key": key},
        "read_ready": not source_blockers,
        "target_ready": bool(target_pg_url) and not target_blockers,
        "ready": not source_blockers and not target_blockers and not implementation_blockers,
        "contract_hash": contract.digest,
        "schema_signature": _schema_signature(schema),
        "target_schema_signature": _schema_signature(target_schema) if target_pg_url else None,
        "source_fingerprint": source_fingerprint(source_config),
        "source_schema": schema,
        "source": {
            "identity": loan_identity,
            "products": products,
            "application_links": application,
            "collateral": {**collateral_inventory, **collateral_history},
            "lifecycle": lifecycle,
            "schedule": schedule,
            "movement_identity": movement_identity,
            "transactions": transaction_inventory,
            "timestamp_coverage": timestamp_coverage,
            "component_audit": components,
            "refinance_graph": {
                **refinance_links,
                "supported_native_path": "fineract_refinancing_settlement_transfers",
                "multi_predecessor_policy": "same_client_operational_cross_client_source_exact_legacy_evidence",
            },
            "restructure_population": {
                **restructure_population,
                "classification": "historical_revisions_linked_via_revision_pending_import"
                if int(restructure_population.get("linked_loan_count") or 0) > 0
                else "no_resolved_revisions",
                "future_linked_row_policy": "whole_loan_quarantine",
            },
            "reversal_pairing": reversal_pairing,
            "historical_schedule_exception": schedule_exception_report,
        },
        "source_blockers": source_blockers,
        "target": target,
        "target_blockers": target_blockers,
        "implementation_blockers": implementation_blockers,
        "blockers": source_blockers + target_blockers + implementation_blockers,
        "note": "The native loan lifecycle writer and Gate 5 reconciliation are registered for reviewed local runs.",
    }
