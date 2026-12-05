#!/usr/bin/env python3
"""Collect actual native, database, JUnit and rendered evidence for the flow contract."""
import argparse, hashlib, xml.etree.ElementTree as ET, shutil, subprocess, datetime
import validate_document as contract
from pathlib import Path
p = argparse.ArgumentParser()
p.add_argument('--output-dir', type=Path, required=True)
a = p.parse_args()
output = a.output_dir.resolve()
from pathlib import Path
import shlex, json, urllib.parse, requests, psycopg, urllib3
from psycopg.rows import dict_row
urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)
root = Path(__file__).resolve().parents[2]
cfg = {}
for p in [root / '.env', root / 'tools/arissto-sync/.env']:
    for raw in p.read_text().splitlines():
        line = raw.strip().removeprefix('export ')
        if not line or line.startswith('#') or '=' not in line:
            continue
        (k, v) = line.split('=', 1)
        a = shlex.split(v)
        cfg[k.strip()] = a[0] if a else ''
url = urllib.parse.urlsplit(cfg['FINERACT_LOCAL_PG_URL'])
assert url.hostname in ('localhost', '127.0.0.1')

def connect(name):
    d = psycopg.connect(urllib.parse.urlunsplit(url._replace(path='/' + name)), row_factory=dict_row, autocommit=False, connect_timeout=5)
    d.read_only = True
    return d
with connect('fineract_tenants') as d:
    tenants = [dict(r) for r in d.execute('SELECT t.identifier,c.schema_name FROM tenants t JOIN tenant_server_connections c ON c.id=t.oltp_id ORDER BY t.identifier')]
assert {r['identifier'] for r in tenants} == {'default', 'sandbox'}, tenants
out = []
fixture = json.loads((output / 'native.json').read_text())
assert fixture['result'] == 'passed' and fixture['temporaryUsersDisabled'], 'Native acceptance or fixture cleanup failed'
for tenant in tenants:
    with connect(tenant['schema_name']) as d:

        def n(sql, args=()):
            return next(iter(d.execute(sql, args).fetchone().values()))
        migrations = {r['id']: r['n'] for r in d.execute("SELECT id,count(*) n FROM databasechangelog WHERE id IN ('0459-product-cashier-movement','0460-savings-funding-source-snapshot','0461-loan-refund-funding-source','0462-loan-refund-projection-catalog','0463-align-native-loan-refund-enums','0464-share-redemption-savings-bridge') GROUP BY id")}
        assert len(migrations) == 6 and set(migrations.values()) == {1}
        assert n("SELECT count(*) FROM pg_constraint WHERE contype='f' AND conrelid='m_loan_transaction'::regclass AND pg_get_constraintdef(oid) ~ '(funding_bank_account_id|funding_source_gl_account_id)'") == 2
        assert n("SELECT count(*) FROM r_enum_value WHERE enum_name='loan_transaction_type_enum' AND (enum_id,enum_value) IN ((20,'CREDIT_BALANCE_REFUND'),(21,'MERCHANT_ISSUED_REFUND'),(22,'PAYOUT_REFUND'))") == 3
        assert n("SELECT count(*) FROM r_enum_value WHERE enum_name='loan_transaction_type_enum' AND (enum_id,enum_value) IN ((23,'MERCHANT_ISSUED_REFUND'),(24,'PAYOUT_REFUND'))") == 0
        assert n("SELECT count(*) FROM pg_constraint WHERE contype='f' AND conrelid='m_share_account_transactions'::regclass AND pg_get_constraintdef(oid) ~ '(redemption_savings_transaction_id|redemption_clearing_gl_account_id|redemption_confirmed_by_user_id)'") == 3
        assert n('SELECT count(*) FROM m_share_account_transactions sh JOIN m_savings_account_transaction tx ON tx.id=sh.redemption_savings_transaction_id WHERE NOT tx.internal_settlement OR NOT tx.cashier_routing_evaluated OR tx.cashier_id IS NOT NULL OR tx.funding_bank_account_id IS NOT NULL OR tx.amount<>sh.amount') == 0
        assert n("SELECT count(*) FROM m_share_account_transactions sh WHERE sh.redemption_savings_transaction_id IS NOT NULL AND sh.redemption_clearing_gl_account_id IS NOT NULL AND (SELECT COALESCE(sum(je.amount),0) FROM acc_gl_journal_entry je WHERE je.type_enum=1 AND (je.share_transaction_id=sh.id OR je.savings_transaction_id=sh.redemption_savings_transaction_id))<>2*sh.amount+COALESCE(sh.charge_amount,0)") == 0

        assert n('SELECT count(*) FROM m_loan_cashier_movement m JOIN m_loan_transaction tx ON tx.id=m.transaction_id WHERE NOT tx.cashier_routing_evaluated OR tx.cashier_id IS DISTINCT FROM m.cashier_id OR tx.funding_bank_account_id IS NOT NULL OR tx.internal_settlement') == 0
        assert n("SELECT count(*) FROM pg_constraint WHERE contype='f' AND conrelid='m_savings_account_transaction'::regclass AND pg_get_constraintdef(oid) ~ '(funding_bank_account_id|funding_source_gl_account_id|cashier_original_transaction_id)'") == 3
        assert n('SELECT count(*) FROM m_savings_cashier_movement m JOIN m_savings_account_transaction tx ON tx.id=m.transaction_id WHERE NOT tx.cashier_routing_evaluated OR tx.cashier_id IS DISTINCT FROM m.cashier_id OR tx.funding_bank_account_id IS NOT NULL OR tx.internal_settlement') == 0
        assert n('SELECT count(*) FROM m_savings_account_transaction tx WHERE tx.funding_bank_account_id IS NOT NULL AND (NOT tx.cashier_routing_evaluated OR tx.cashier_id IS NOT NULL OR tx.internal_settlement OR tx.funding_source_gl_account_id IS NULL)') == 0
        assert n("SELECT count(*) FROM m_treasury_movement_link l JOIN m_savings_account_transaction tx ON tx.id=l.entity_id WHERE l.link_type='savings_transaction' AND tx.cashier_routing_evaluated AND tx.internal_settlement") == 0
        balances = []
        if tenant['identifier'] == 'sandbox':
            for bank_id in [fixture['ids']['bank'], fixture['ids']['bank2']]:
                running = 0
                for line in d.execute('SELECT direction,amount,balance_after FROM m_treasury_movement_line WHERE bank_account_id=%s ORDER BY id', (bank_id,)):
                    running += line['amount'] if line['direction']=='debit' else -line['amount']
                    assert running == line['balance_after'], 'Incorrect running bank balance'
                assert running == n('SELECT balance FROM m_treasury_bank_account WHERE id=%s', (bank_id,))
                assert n("SELECT count(*) FROM m_treasury_movement_link l JOIN m_savings_account_transaction tx ON tx.id=l.entity_id JOIN m_treasury_movement m ON m.id=l.movement_id JOIN m_treasury_movement_line ml ON ml.movement_id=m.id WHERE l.link_type='savings_transaction' AND ml.bank_account_id=%s AND tx.cashier_routing_evaluated AND (m.amount<>tx.amount OR ml.amount<>tx.amount OR ml.bank_account_id<>tx.funding_bank_account_id)", (bank_id,)) == 0
                balances.append({'bankId':bank_id,'balance':str(running),'allRunningBalances':'passed','nativeAmounts':'passed'})
        out.append({**tenant, 'migrations': migrations, 'sourceIntegrity': 'passed', 'bankBalances':balances})
result = output / 'results.json'
data = json.loads(result.read_text())
data['checks'].update({'db.registered_tenants': {'result': 'passed', 'tenants': out}, 'db.source_fk_consistency': {'result': 'passed', 'validatedForeignKeys': 8, 'duplicateCustody': 0, 'internalBankLinks': 0}})
ui = json.loads((output / 'ui.json').read_text())
assert ui['result'] == 'passed' and (not ui['errors']) and (ui['tag'] == data['tag']), 'Rendered and native evidence must use the same synthetic cohort'
data['checks'].update({k: v for (k, v) in ui['checks'].items() if k in {c for r in contract.contract() for c in r['checks']}})
if all(data['checks'].get(name,{}).get('result')=='passed' for name in ['live.share_redemption_cash','live.share_redemption_noncash','live.share_redemption_undo','live.share_redemption_delegation']): data['checks']['review.share_settlement_owner']={'result':'passed','authority':'User decision December 5: share/FD payouts credit savings; funding stays direct; recurring unchanged','mechanism':'Native internal share credit and ordinary savings delivery owners verified in this cohort'}
loan_ui_path = output / 'loan-ui.json'
if loan_ui_path.is_file():
    loan_ui = json.loads(loan_ui_path.read_text())
    assert loan_ui['result'] == 'passed' and not loan_ui['errors'] and loan_ui['tag'] == data['tag']
    data['checks'].update(loan_ui['checks'])
jest_path = output / 'frontend-jest.json'
if jest_path.is_file():
    jest = json.loads(jest_path.read_text())
    assert jest['success']
    tests = [t for suite in jest['testResults'] for t in suite['assertionResults'] if t['status'] == 'passed' and 'preserves delegated selection, native recovery command and refreshes after success' in t['fullName']]
    assert len(tests) == 1
    data['checks']['ui.recovery_refresh'] = {'result':'passed','test':tests[0]['fullName'],'evidence':str(jest_path),'scope':'Component submission test; no extra financial posting'}
mapping = {'unit.generated_methods': ('portfolio.savings.domain.PaymentDefaultsTest', 'generatedInterestAndFeesResolveNoncashDetails'), 'unit.accounting_fee_owner': ('organisation.teller.service.ProductCashierMovementServiceTest', 'accountingFeeCannotCollectAgainEvenWithCashDetails'), 'unit.legacy_correction_guard': ('organisation.teller.service.ProductCashierMovementServiceTest', 'ambiguousLegacyCustodyCannotSilentlyMoveToTheCorrectingUser'), 'unit.source_exact_snapshot': ('organisation.teller.service.ProductCashierMovementServiceTest', 'sourceExactImportDoesNotInventOrEvaluateCustody'), 'unit.source_exact_bank': ('portfolio.treasury.service.TreasuryProductRoutingTest', 'sourceExactImportDoesNotInventBankCustody')}
mapping['unit.loan_refund_projection'] = ('organisation.teller.service.LoanSettlementMovementServiceTest','refundProjectionKeepsDirectionsAndChequeSeparation')
(output / 'junit').mkdir(exist_ok=True)
for (name, (klass, test)) in mapping.items():
    path = root / 'fineract-provider/build/test-results/test' / ('TEST-org.apache.fineract.' + klass + '.xml')
    suite = ET.parse(path).getroot()
    assert int(suite.attrib['failures']) == 0 and int(suite.attrib['errors']) == 0
    cases = [x for x in suite.findall('testcase') if x.attrib['name'].startswith(test + '(')]
    assert len(cases) == 1 and (not list(cases[0])), name
    target = output / 'junit' / path.name
    shutil.copy2(path, target)
    data['checks'][name] = {'result': 'passed', 'suite': klass, 'test': test, 'evidence': str(target), 'sha256': hashlib.sha256(target.read_bytes()).hexdigest()}
scope = json.loads((root / 'scripts/cashier-routing/scope.json').read_text())
identity = {}
for (repo, base) in [('backend', root), ('frontend', root.parent / 'mifos-core')]:
    identity[repo] = {'base_commit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=base, text=True).strip(), 'files': {f: hashlib.sha256((base / f).read_bytes()).hexdigest() for f in scope[repo]}}
(output / 'workspace-source.json').write_text(json.dumps(identity, indent=2) + '\n')
data['context'] = {'environment': 'local', 'tenant': 'sandbox', 'synthetic_tag': data['tag'], 'observed_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'evidence_directory': str(output), 'workspace_source_identity': str(output / 'workspace-source.json'), 'tenant_upgrade_observations': out}
result.write_text(json.dumps(data, indent=2) + '\n')
print(json.dumps(contract.validate(contract.DEFAULT_DOC, result)))
