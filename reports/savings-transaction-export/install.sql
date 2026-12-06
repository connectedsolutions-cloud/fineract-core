-- Development artifact only; deploy with tenant Liquibase.
INSERT INTO stretchy_report (report_name, report_type, report_category, report_sql, description, core_report, use_report, self_service_user_report)
VALUES ('SavingsTransactionExport', 'Table', 'Savings', $report$
SELECT account.account_no AS "Account",
       tx.id AS "Transaction",
       tx.transaction_date AS "Date",
       tx.transaction_type_enum AS "Type",
       tx.amount AS "Amount",
       account.currency_code AS "Currency",
       COALESCE(method.value, 'Not recorded') AS "Payment method",
       CASE WHEN tx.internal_settlement THEN 'Internal settlement'
            WHEN tx.cashier_id IS NOT NULL OR tx.funding_bank_account_id IS NOT NULL
                 OR tx.funding_source_gl_account_id IS NOT NULL
            THEN CONCAT_WS(' / ',
                   CASE WHEN tx.cashier_id IS NOT NULL THEN 'Cashier #' || tx.cashier_id END,
                   CASE WHEN tx.funding_bank_account_id IS NOT NULL THEN 'Bank #' || tx.funding_bank_account_id END,
                   CASE WHEN tx.funding_source_gl_account_id IS NOT NULL THEN 'GL #' || tx.funding_source_gl_account_id END)
            WHEN tx.cashier_routing_evaluated THEN 'No cashier selected'
            ELSE 'Not recorded' END AS "Stored source",
       CASE WHEN tx.is_reversed THEN 'Reversed'
            WHEN tx.is_reversal THEN 'Reversal' ELSE 'Posted' END AS "State",
       CONCAT_WS(' / ',
         CASE WHEN tx.original_transaction_id IS NOT NULL THEN 'Original #' || tx.original_transaction_id END,
         CASE WHEN tx.cashier_original_transaction_id IS NOT NULL THEN 'Cashier original #' || tx.cashier_original_transaction_id END)
         AS "Original reference"
  FROM m_savings_account account
  LEFT JOIN m_client client ON client.id = account.client_id
  LEFT JOIN m_group client_group ON client_group.id = account.group_id
  JOIN m_office office ON office.id = COALESCE(client.office_id, client_group.office_id)
  JOIN m_savings_account_transaction tx ON tx.savings_account_id = account.id
  LEFT JOIN m_payment_detail payment ON payment.id = tx.payment_detail_id
  LEFT JOIN m_payment_type method ON method.id = payment.payment_type_id
 WHERE account.account_no = '${accountNo}'
   AND account.deposit_type_enum = 100
   AND office.hierarchy LIKE '${currentUserHierarchy}' || '%'
   AND tx.transaction_date BETWEEN CAST('${startDate}' AS DATE) AND CAST('${endDate}' AS DATE)
 ORDER BY tx.transaction_date, tx.id
$report$, '130.4.8 native savings transaction history with stored source and reversal state', FALSE, TRUE, FALSE)
ON CONFLICT (report_name) DO UPDATE SET report_type=EXCLUDED.report_type, report_category=EXCLUDED.report_category, report_sql=EXCLUDED.report_sql, description=EXCLUDED.description, use_report=TRUE, self_service_user_report=FALSE;
INSERT INTO stretchy_parameter (parameter_name, parameter_variable, parameter_label, "parameter_displayType", "parameter_FormatType", parameter_default)
SELECT 'SavingsExportAccountNo', 'accountNo', 'Account number', 'text', 'text', ''
WHERE NOT EXISTS (SELECT 1 FROM stretchy_parameter WHERE parameter_name='SavingsExportAccountNo');
DELETE FROM stretchy_report_parameter WHERE report_id=(SELECT id FROM stretchy_report WHERE report_name='SavingsTransactionExport');
INSERT INTO stretchy_report_parameter (report_id,parameter_id,report_parameter_name)
SELECT r.id,p.id,p.parameter_variable FROM stretchy_report r CROSS JOIN stretchy_parameter p
WHERE r.report_name='SavingsTransactionExport' AND p.parameter_name IN ('SavingsExportAccountNo','startDateSelect','endDateSelect');
DO $validation$ BEGIN
 IF (SELECT COUNT(*) FROM stretchy_report_parameter rp JOIN stretchy_report r ON r.id=rp.report_id WHERE r.report_name='SavingsTransactionExport') <> 3 THEN
 RAISE EXCEPTION 'SavingsTransactionExport requires accountNo, startDate and endDate';
 END IF; END $validation$;
INSERT INTO m_permission (grouping,code,entity_name,action_name,can_maker_checker)
SELECT 'report','READ_SavingsTransactionExport','SavingsTransactionExport','READ',FALSE
WHERE NOT EXISTS (SELECT 1 FROM m_permission WHERE code='READ_SavingsTransactionExport');
