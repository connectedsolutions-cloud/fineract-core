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
