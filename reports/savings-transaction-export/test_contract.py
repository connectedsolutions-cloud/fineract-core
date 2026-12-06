from pathlib import Path
import unittest, xml.etree.ElementTree as ET
class ExportContract(unittest.TestCase):
 def test_generated_sql_parity_and_registration(self):
  root=Path(__file__).resolve().parents[2];pkg=Path(__file__).resolve().parent
  sql=(pkg/'report.sql').read_text().strip()
  migration=root/'fineract-provider/src/main/resources/db/changelog/tenant/parts/0465_savings_transaction_export.xml'
  text=migration.read_text();ET.fromstring(text)
  self.assertEqual(text.split('$report$')[1].strip(),sql)
  self.assertEqual((pkg/'install.sql').read_text().split('$report$')[1].strip(),sql)
  self.assertIn('0465_savings_transaction_export.xml',(migration.parent.parent/'changelog-tenant.xml').read_text())
  self.assertIn('READ_SavingsTransactionExport',text)
  self.assertIn('${currentUserHierarchy}',sql)
  self.assertNotIn('m_role_permission',text)
if __name__=='__main__':unittest.main()
