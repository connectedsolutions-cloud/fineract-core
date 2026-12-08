from pathlib import Path
root = Path(__file__).resolve().parents[2]
pkg = Path(__file__).resolve().parent
query = (pkg / "report.sql").read_text().strip()
registration = """INSERT INTO stretchy_report (report_name, report_type, report_category, report_sql, description, core_report, use_report, self_service_user_report)
VALUES ('SavingsTransactionExport', 'Table', 'Savings', $report$\n""" + query + """\n$report$, '130.4.8 native savings transaction history with stored source and reversal state', FALSE, TRUE, FALSE)
ON CONFLICT (report_name) DO UPDATE SET report_type=EXCLUDED.report_type, report_category=EXCLUDED.report_category, report_sql=EXCLUDED.report_sql, description=EXCLUDED.description, use_report=TRUE, self_service_user_report=FALSE;
INSERT INTO stretchy_parameter (parameter_name, parameter_variable, parameter_label, \"parameter_displayType\", \"parameter_FormatType\", parameter_default)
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
"""
(pkg / 'install.sql').write_text('-- Development artifact only; deploy with tenant Liquibase.\n' + registration)
xml = '''<?xml version="1.0" encoding="UTF-8"?>
<databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog https://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-4.9.xsd">
  <changeSet id="0465-savings-transaction-export" author="credesal" dbms="postgresql">
    <comment>130.4.8: generated from reports/savings-transaction-export/report.sql; no role grants.</comment>
    <sql splitStatements="false" stripComments="false"><![CDATA[
''' + registration + ''']]></sql>
  </changeSet>
</databaseChangeLog>
'''
(root / 'fineract-provider/src/main/resources/db/changelog/tenant/parts/0465_savings_transaction_export.xml').write_text(xml)
