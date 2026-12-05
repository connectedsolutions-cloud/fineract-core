#!/usr/bin/env python3
"""Synthetic local-only native acceptance for the canonical cashier flow document.

Creates fixtures through native APIs; SQL is read-only except temporary SELECT
row locks for the close race. Does not reset tenants or operate sync/COB.
"""
import argparse, importlib.util, traceback, concurrent.futures, time
from pathlib import Path
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--confirm-local-sandbox', action='store_true', required=True)
p.add_argument('--output-dir', type=Path, required=True)
p.add_argument('--savings-bridge-only', action='store_true')
p.add_argument('--loan-settlements-only', action='store_true', help='Run only native loan refund/recovery settlement acceptance')
a = p.parse_args()
loan_settlements_only = a.loan_settlements_only
savings_bridge_only = a.savings_bridge_only
output = a.output_dir.resolve()
output.mkdir(parents=True, exist_ok=True)
from pathlib import Path
import json, shlex, secrets, datetime, urllib.parse
from decimal import Decimal
from zoneinfo import ZoneInfo
import requests, urllib3, psycopg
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
base = cfg['FINERACT_LOCAL_API_URL'].rstrip('/')
assert urllib.parse.urlsplit(base).hostname in ('localhost', '127.0.0.1') and cfg['FINERACT_LOCAL_TENANT'] == 'sandbox'
db = psycopg.connect(cfg['FINERACT_LOCAL_PG_URL'], row_factory=dict_row)
db.read_only = True
assert db.execute('SELECT current_database() AS name').fetchone()['name'] == 'fineract_sandbox'
today = datetime.datetime.now(ZoneInfo('America/El_Salvador')).date().isoformat()
loc = {'locale': 'en', 'dateFormat': 'yyyy-MM-dd'}
tag = 'PMD-' + secrets.token_hex(4)
report = {'tag': tag, 'tenant': 'sandbox', 'cases': {}, 'ids': {}}
credentials = {}
users = []

def api(path, body=None, method=None, actor='root', tenant='sandbox', expected=None):
    s = requests.Session()
    s.verify = False
    s.headers.update({'Fineract-Platform-TenantId': tenant, 'Content-Type': 'application/json'})
    s.auth = (cfg['FINERACT_LOCAL_API_USER'], cfg['FINERACT_LOCAL_API_PASSWORD']) if actor == 'root' else (credentials[actor]['username'], credentials[actor]['password'])
    r = s.request(method or ('GET' if body is None else 'POST'), base + '/' + path, json=body, timeout=90)
    if expected is not None:
        assert r.status_code == expected, (path, r.status_code)
        return None
    if not r.ok:
        try:
            d = r.json()
        except ValueError:
            d = {}
        raise RuntimeError(json.dumps({'path': path, 'status': r.status_code, 'errors': [{'code': e.get('userMessageGlobalisationCode'), 'message': e.get('defaultUserMessage'), 'parameter': e.get('parameterName')} for e in d.get('errors', [])]}))
    return r.json() if r.content else {}

def make(key, path, body, actor='root'):
    response = api(path, body, actor=actor)
    identifier = response.get('resourceId') or response.get('savingsId')
    assert identifier, (key, response)
    report['ids'][key] = identifier
    save()
    return identifier

def case(name, **details):
    report['cases'][name] = {'result': 'passed', **details}
    save()
    print('PASS', name, flush=True)

def user(actor, office, staff=None, roles=None):
    password = 'Qa7!'
    while len(password) < 28:
        char = secrets.choice('abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#%')
        if char != password[-1]:
            password += char
    credentials[actor] = {'username': tag.lower() + '-' + actor, 'password': password}
    c = credentials[actor]
    body = {'username': c['username'], 'firstname': 'Synthetic', 'lastname': 'PaymentDefaultQA', 'email': c['username'] + '@example.invalid', 'officeId': office, 'roles': roles or [1], 'sendPasswordToEmail': False, 'password': password, 'repeatPassword': password}
    if staff:
        body['staffId'] = staff
    uid = make('user_' + actor, 'users', body)
    users.append(uid)
    return uid

def setdefault(operation, payment, product=None):
    return api('paymenttypedefaults' + (f'?productId={product}' if product else ''), {'operation': operation, 'paymentTypeId': payment}, 'PUT')

def native(account, command, body):
    return api(f'savingsaccounts/{account}/transactions?command={command}', {**body, **loc}, actor='cashier')

def latest(account, kind):
    row = db.execute('SELECT tx.id,tx.amount,tx.payment_detail_id,pd.receipt_number,pt.id AS method_id,pt.is_cash_payment FROM m_savings_account_transaction tx LEFT JOIN m_payment_detail pd ON pd.id=tx.payment_detail_id LEFT JOIN m_payment_type pt ON pt.id=pd.payment_type_id WHERE tx.savings_account_id=%s AND tx.transaction_type_enum=%s AND tx.is_reversed=FALSE ORDER BY tx.transaction_date DESC, tx.id DESC LIMIT 1', (account, kind)).fetchone()
    assert row and row['payment_detail_id']
    return row

def gl(tx):
    rows = db.execute('SELECT type_enum,SUM(amount) AS n FROM acc_gl_journal_entry WHERE savings_transaction_id=%s GROUP BY type_enum', (tx,)).fetchall()
    totals = {x['type_enum']: x['n'] for x in rows}
    assert totals.get(1) == totals.get(2) and totals.get(1, 0) > 0
    return True

def net():
    s = api(f"tellers/{report['ids']['teller']}/cashiers/{report['ids']['cashier']}/summaryandtransactions?currencyCode=USD")
    return Decimal(str(s['netCash']))

def state():
    summary = api(f"tellers/{report['ids']['teller']}/cashiers/{report['ids']['cashier']}/summaryandtransactions?currencyCode=USD")
    audit = api(f"tellers/{report['ids']['teller']}/cashiers/{report['ids']['cashier']}/cash-audit?currencyCode=USD")
    assert Decimal(str(audit['expectedCash'])) == Decimal(str(audit['legacyExpectedCash'])), {'physical': audit['expectedCash'], 'legacy': audit['legacyExpectedCash']}
    assert audit['unverifiedEvents'] == 0 and audit['unattributedCandidates'] == 0, (audit['unverifiedEvents'], audit['unattributedCandidates'])
    return (Decimal(str(audit['expectedCash'])), summary, audit)

def snapshot(tx, actor='cashier', instrument='CASH', direction='IN', source='savings'):
    row = db.execute('SELECT * FROM m_' + source + '_cashier_movement WHERE transaction_id=%s', (tx,)).fetchone()
    assert row
    assert row['cashier_id'] == report['ids']['cashier'] and row['session_staff_id'] == report['ids']['staff']
    assert row['confirmed_by_user_id'] == report['ids']['user_' + actor] and row['confirmed_by_other_operator'] == (actor != 'cashier')
    assert row['instrument'] == instrument and row['direction'] == direction
    (cash, summary, audit) = state()
    kind = 'savings' if source == 'savings' else 'client'
    entries = [x for x in summary['cashierTransactions']['pageItems'] if x.get('entityType') == kind and x.get('id') == tx]
    assert len(entries) == 1, (source, tx, len(entries))
    entry = entries[0]
    assert entry['confirmedByUserId'] == row['confirmed_by_user_id'] and entry['sessionStaffId'] == row['session_staff_id']
    assert entry['paymentInstrument'] == instrument and entry['confirmedByOtherOperator'] == row['confirmed_by_other_operator']
    return row

def reject(path, body, actor='delegate', method=None):
    try:
        api(path, body, method, actor)
    except RuntimeError as e:
        result = json.loads(str(e))
        assert result['status'] in [400, 403, 409, 422], result
        return result
    raise AssertionError('Expected rejection: ' + path)

def account(product, actor='root', opening=0):
    a = make('account_' + str(len(report['ids'])), 'savingsaccounts', {'clientId': report['ids']['client'], 'productId': product, 'submittedOnDate': today, 'minRequiredOpeningBalance': opening, **loc})
    api(f'savingsaccounts/{a}?command=approve', {'approvedOnDate': today, **loc})
    api(f'savingsaccounts/{a}?command=activate', {'activatedOnDate': today, **loc}, actor=actor)
    return a

def tx(account, command, amount, actor='cashier', method=None, selected=None):
    payload = {'transactionDate': today, 'transactionAmount': amount, **loc}
    if method is not None:
        payload['paymentTypeId'] = method
    if selected is not None:
        payload['cashierId'] = selected
    return api(f'savingsaccounts/{account}/transactions?command={command}', payload, actor=actor)
tag = 'CFR-' + secrets.token_hex(4)
report = {'tag': tag, 'tenant': 'sandbox', 'cases': {}, 'ids': {}}
users = []
credentials = {}
spec = importlib.util.spec_from_file_location('contract', root / 'scripts/cashier-routing/validate_document.py')
contract = importlib.util.module_from_spec(spec)
spec.loader.exec_module(contract)
result_path = output / 'results.json'
results = {}
results.update(contract_sha256=contract.digest(contract.contract()), tenant='sandbox', tag=tag)
results.setdefault('checks', {})

def save():
    (output / 'native.json').write_text(json.dumps(report, indent=2, default=str) + '\n')
    result_path.write_text(json.dumps(results, indent=2, default=str) + '\n')

def passed(name, **details):
    assert name in {c for r in contract.contract() for c in r['checks']}, name
    results['checks'][name] = {'result': 'passed', 'tag': tag, **details}
    save()
    print('PASS', name, flush=True)

def check(name, fn):
    try:
        fn()
        passed(name)
    except Exception as e:
        results['checks'][name] = {'result': 'failed', 'tag': tag, 'error': str(e)}
        save()
        print('FAIL', name, str(e), flush=True)
        traceback.print_exc()

def scalar(sql, args=()):
    return next(iter(db.execute(sql, args).fetchone().values()))

def newgl(key, kind=1):
    return make(key, 'glaccounts', {'name': tag + key, 'glCode': tag + key, 'type': kind, 'usage': 1, 'manualEntriesAllowed': True, 'description': 'Synthetic focused routing acceptance'})

def new_account(product=None, opening=0, method=None, date=None, activate=True, group=None):
    date = date or today
    body = {'clientId': ids['client'], 'productId': product or ids['product'], 'submittedOnDate': date, 'minRequiredOpeningBalance': opening, **loc}
    if group:
        body.update(group)
    a = make('a' + str(len(ids)), 'savingsaccounts', body)
    api(f'savingsaccounts/{a}?command=approve', {'approvedOnDate': date, **loc})
    if activate:
        body = {'activatedOnDate': date, **loc}
        if method:
            body['paymentTypeId'] = method
        if opening:
            body['cashierId'] = ids['cashier'] if method != bank_method else None
        api(f'savingsaccounts/{a}?command=activate', body, actor='cashier')
    return a

def transact(a, command, amount, method=None, selected=True, actor='root', kind='savings', date=None):
    body = {'transactionDate': date or today, 'transactionAmount': amount, 'paymentTypeId': method or cash, **loc}
    if selected and (method or cash) != bank_method:
        body['cashierId'] = ids['cashier']
    api(f'{kind}accounts/{a}/transactions?command={command}', body, actor=actor)
    return latest(a, 1 if command == 'deposit' else 2)

def source(txid, bank=None, internal=False):
    r = db.execute('SELECT * FROM m_savings_account_transaction WHERE id=%s', (txid,)).fetchone()
    assert r['cashier_routing_evaluated']
    assert r['internal_settlement'] == internal, r
    assert r['funding_bank_account_id'] == bank, (r['funding_bank_account_id'], bank)
    if bank is not None or internal:
        assert r['cashier_id'] is None and scalar('SELECT count(*) FROM m_savings_cashier_movement WHERE transaction_id=%s', (txid,)) == 0
    gl(txid)
    return r

def bank_link(txid, bank=None, direction=None):
    r = db.execute('SELECT m.*,ml.bank_account_id,ml.direction FROM m_treasury_movement_link l JOIN m_treasury_movement m ON m.id=l.movement_id JOIN m_treasury_movement_line ml ON ml.movement_id=m.id WHERE l.link_type=%s AND l.entity_id=%s', ('savings_transaction', txid)).fetchone()
    if not r:
        r = db.execute('SELECT m.*,ml.bank_account_id,ml.direction FROM m_treasury_movement_link l JOIN m_treasury_movement m ON m.id=l.movement_id JOIN m_treasury_movement_line ml ON ml.movement_id=m.id WHERE l.link_type=%s AND l.entity_id=%s', ('savings', txid)).fetchone()
    assert r, ('missing bank link', txid)
    if bank is not None:
        assert r['bank_account_id'] == bank, (r['bank_account_id'], bank)
    if direction is not None:
        assert r['direction'] == direction, r
    return r

def cash_action(a, command, amount, actor='root', kind='savings'):
    before = state()[0]
    r = transact(a, command, amount, actor=actor, kind=kind)
    snapshot(r['id'], actor=actor, direction='IN' if command == 'deposit' else 'OUT')
    source(r['id'])
    assert state()[0] == before + (r['amount'] if command == 'deposit' else -r['amount'])
    return r

def bank_action(a, command, amount, kind='savings'):
    before = state()[0]
    r = transact(a, command, amount, method=bank_method, kind=kind)
    source(r['id'], ids['bank'])
    bank_link(r['id'], ids['bank'], 'debit' if command == 'deposit' else 'credit')
    assert state()[0] == before
    return r

def term(kind, method=None, mature=False, period=None, linked=None, activate=True, instruction=None):
    date = yesterday if mature else today
    body = {'clientId': ids['client'], 'productId': ids['fd_product' if kind == 'fixeddeposit' else 'rd_product'], 'submittedOnDate': date, 'depositPeriod': period or (1 if mature else 30), 'depositPeriodFrequencyId': 0, **loc}
    if kind == 'fixeddeposit':
        body['depositAmount'] = 100
    else:
        body.update(mandatoryRecommendedDepositAmount=10, isMandatoryDeposit=False, allowWithdrawal=True, isCalendarInherited=False, recurringFrequency=1, recurringFrequencyType=0, expectedFirstDepositOnDate=date)
    if linked:
        body['linkAccountId'] = linked
    if instruction:
        body['maturityInstructionId'] = instruction
    a = make('term' + str(len(ids)), kind + 'accounts', body)
    api(f'{kind}accounts/{a}?command=approve', {'approvedOnDate': date, **loc})
    if activate:
        payload = {'activatedOnDate': date, **loc}
        if method:
            payload['paymentTypeId'] = method
        if not mature and (not linked) and (method != bank_method):
            payload['cashierId'] = ids['cashier']
        api(f'{kind}accounts/{a}?command=activate', payload, actor='cashier')
    return a

def termclose(kind, mature, bank):
    a = term(kind, method=bank_method, mature=mature)
    if kind == 'recurringdeposit':
        transact(a, 'deposit', 20, method=bank_method, kind=kind, date=yesterday if mature else today)
    if mature and kind == 'fixeddeposit':
        api(f'{kind}accounts/{a}?command=processMaturity', {'applyMaturityInstruction': False})
    if kind == 'fixeddeposit':
        destination=new_account()
        before=state()[0]
        api(f'{kind}accounts/{a}?command='+('close' if mature else 'prematureClose'),dict(closedOnDate=today,onAccountClosureId=200,toSavingsAccountId=destination,**loc))
        source(latest(a,2)['id'],internal=True);credit=latest(destination,1);source(credit['id'],internal=True);assert state()[0]==before
        r=transact(destination,'withdrawal',float(credit['amount']),method=bank_method if bank else cash)
        source(r['id'],ids['bank'] if bank else None)
        if bank:bank_link(r['id'],ids['bank'],'credit');assert state()[0]==before
        else:snapshot(r['id'],'root',direction='OUT');assert state()[0]==before-r['amount']
        return
    body = {'closedOnDate': today, 'onAccountClosureId': 100, 'paymentTypeId': bank_method if bank else cash, **loc}
    if not bank:
        body['cashierId'] = ids['cashier']
    before = state()[0]
    api(f'{kind}accounts/{a}?command=' + ('close' if mature else 'prematureClose'), body)
    r = latest(a, 2)
    source(r['id'], ids['bank'] if bank else None)
    if bank:
        bank_link(r['id'], ids['bank'], 'credit')
        assert state()[0] == before
    else:
        snapshot(r['id'], 'root', direction='OUT')
        assert state()[0] == before - r['amount']

def setup():
    global ids, cash, internal, bank_method, yesterday, product_body
    ids = report['ids']
    cash = next((x['paymentTypeId'] for x in api('paymenttypedefaults') if x['operation'] == 'DEPOSIT'))
    internal = next((x['paymentTypeId'] for x in api('paymenttypedefaults') if x['operation'] == 'INTEREST_POSTING'))
    yesterday = (datetime.date.fromisoformat(today) - datetime.timedelta(days=1)).isoformat()
    office = make('office', 'offices', {'name': tag, 'externalId': tag, 'parentId': 1, 'openingDate': '2026-01-01', **loc})
    staff = make('staff', 'staff', {'officeId': office, 'firstname': 'Synthetic', 'lastname': tag, 'isLoanOfficer': False, 'isActive': True, 'joiningDate': '2026-01-01', **loc})
    user('cashier', office, staff)
    user('delegate', office)
    ids['user_root'] = scalar('SELECT id FROM m_appuser WHERE username=%s', (cfg['FINERACT_LOCAL_API_USER'],))
    make('client', 'clients', {'officeId': office, 'legalFormId': 1, 'firstname': 'Synthetic', 'lastname': tag, 'externalId': tag, 'active': True, 'activationDate': '2026-01-01', **loc})
    gls = {}
    for r in db.execute('SELECT id,classification_enum FROM acc_gl_account WHERE disabled=FALSE AND account_usage=1 ORDER BY id'):
        gls.setdefault(r['classification_enum'], r['id'])
    report['gls'] = gls
    ids['source_gl'] = newgl('cashsource')
    ids['bank_gl'] = newgl('bankgl')
    ids['bank2_gl'] = newgl('bank2gl')
    if not scalar('SELECT count(*) FROM acc_gl_financial_activity_account WHERE financial_activity_type=300'):
        ids['temporaryOpeningMapping'] = make('temporaryOpeningMapping', 'financialactivityaccounts', {'financialActivityId': 300, 'glAccountId': gls[3]})
    for (key, glid) in [('bank', ids['bank_gl']), ('bank2', ids['bank2_gl'])]:
        r = api('treasury/bankaccounts', {'name': tag + key, 'glAccountId': glid, 'currencyCode': 'USD', 'officeId': office, 'externalAccountReference': tag + key})
        ids[key] = r['id']
        save()
        api('treasury/movements', {'type': 'opening_balance', 'businessDate': today, 'officeId': office, 'bankAccountId': r['id'], 'counterGlAccountId': gls[3], 'amount': 10000, 'direction': 'debit', **loc})
    bank_method = make('bank_method', 'paymenttypes', {'name': tag + 'Bank', 'description': 'Synthetic mapped bank method deliberately flagged cash', 'isCashPayment': True, 'position': 99})
    product_body = {'name': tag, 'shortName': tag[-4:], 'description': tag, 'currencyCode': 'USD', 'digitsAfterDecimal': 2, 'inMultiplesOf': 1, 'nominalAnnualInterestRate': 12, 'interestCompoundingPeriodType': 1, 'interestPostingPeriodType': 4, 'interestCalculationType': 1, 'interestCalculationDaysInYearType': 365, 'accountingRule': 2, 'savingsControlAccountId': gls[2], 'savingsReferenceAccountId': ids['source_gl'], 'transfersInSuspenseAccountId': gls[2], 'interestOnSavingsAccountId': gls[5], 'incomeFromFeeAccountId': gls[4], 'incomeFromPenaltyAccountId': gls[4], 'overdraftPortfolioControlId': gls[1], 'incomeFromInterestId': gls[4], 'writeOffAccountId': gls[5], 'locale': 'en', 'paymentChannelToFundSourceMappings': [{'paymentTypeId': bank_method, 'fundSourceAccountId': ids['bank_gl']}]}
    make('product', 'savingsproducts', product_body)
    a = new_account()
    transact(a, 'deposit', 5, selected=False, actor='delegate')
    unlinked = latest(a, 1)
    assert source(unlinked['id'])['cashier_id'] is None
    teller = make('teller', 'tellers', {'officeId': office, 'name': tag, 'description': 'Synthetic document acceptance', 'startDate': today, 'status': 300, **loc})
    api(f'tellers/{teller}/cashiers', {'staffId': staff, 'description': tag, 'startDate': today, 'isFullDay': True, 'openingBalance': 1000, 'hourStartTime': '0', 'minStartTime': '0', **loc}, actor='cashier')
    ids['cashier'] = api('cashiers/session', actor='cashier')['id']
    save()
    assert state()[0] == 1000
    assert not any((x.get('entityType') == 'savings' and x.get('id') == unlinked['id'] for x in state()[1]['cashierTransactions']['pageItems']))
    passed('live.no_session_then_open', transactionId=unlinked['id'])
    ids['savings'] = new_account()
    save()
    common = {k: v for (k, v) in product_body.items() if k not in ['overdraftPortfolioControlId', 'incomeFromInterestId', 'writeOffAccountId']}
    common.update(name=tag + 'FD', shortName='F' + tag[-3:], nominalAnnualInterestRate=1, minDepositTerm=1, minDepositTermTypeId=0, depositAmount=100, preClosurePenalApplicable=False, charts=[{'name': tag, 'fromDate': '2026-01-01', 'dateFormat': 'yyyy-MM-dd', 'locale': 'en', 'isPrimaryGroupingByAmount': False, 'chartSlabs': [{'periodType': 0, 'fromPeriod': 1, 'annualInterestRate': 1, 'currencyCode': 'USD'}]}])
    make('fd_product', 'fixeddepositproducts', common)
    common.update(name=tag + 'RD', shortName='R' + tag[-3:], depositAmount=10, mandatoryRecommendedDepositAmount=10, isMandatoryDeposit=False, allowWithdrawal=True, adjustAdvanceTowardsFuturePayments=False, isCalendarInherited=False, recurringFrequency=1, recurringFrequencyType=0)
    make('rd_product', 'recurringdepositproducts', common)

def run():
    setup()
    a = ids['savings']
    check('live.savings_cash_deposit', lambda : cash_action(a, 'deposit', 50))
    check('live.savings_cash_withdrawal', lambda : cash_action(a, 'withdrawal', 10))
    check('live.savings_bank_deposit', lambda : bank_action(a, 'deposit', 50))
    check('live.savings_bank_withdrawal', lambda : bank_action(a, 'withdrawal', 10))

    def own():
        before = state()[0]
        r = transact(a, 'deposit', 5, selected=False, actor='cashier')
        snapshot(r['id'], 'cashier')
        assert state()[0] == before + 5
    check('live.own_preference', own)

    def delegated():
        before = state()[0]
        count = scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (a,))
        e = reject(f'savingsaccounts/{a}/transactions?command=deposit', {'transactionDate': today, 'transactionAmount': 5, 'paymentTypeId': cash, **loc})
        assert any(('session.required' in x['code'] for x in e['errors'])), e
        assert state()[0] == before
        assert scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (a,)) == count
    check('live.delegation_required', delegated)
    for bank in [False, True]:

        def activation(bank=bank):
            before = state()[0]
            n = new_account(opening=8, method=bank_method if bank else cash)
            r = latest(n, 1)
            source(r['id'], ids['bank'] if bank else None)
            if bank:
                bank_link(r['id'], ids['bank'])
                assert state()[0] == before
            else:
                snapshot(r['id'], 'cashier')
                assert state()[0] == before + 8
        check('live.savings_activation_' + ('bank' if bank else 'cash'), activation)

        def close(bank=bank):
            n = new_account()
            transact(n, 'deposit', 7, method=bank_method)
            before = state()[0]
            body = {'closedOnDate': today, 'withdrawBalance': True, 'paymentTypeId': bank_method if bank else cash, **loc}
            if not bank:
                body['cashierId'] = ids['cashier']
            api(f'savingsaccounts/{n}?command=close', body)
            r = latest(n, 2)
            source(r['id'], ids['bank'] if bank else None)
            if bank:
                bank_link(r['id'], ids['bank'])
                assert state()[0] == before
            else:
                snapshot(r['id'], 'root', direction='OUT')
                assert state()[0] == before - 7
        check('live.savings_close_' + ('bank' if bank else 'cash'), close)

    def zero():
        before = state()[0]
        n = new_account()
        assert scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (n,)) == 0
        assert state()[0] == before
    check('live.zero_activation', zero)

    def empty():
        n = new_account()
        before = state()[0]
        api(f'savingsaccounts/{n}?command=close', {'closedOnDate': today, 'withdrawBalance': True, **loc})
        assert state()[0] == before
        assert scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (n,)) == 0
    check('live.empty_close', empty)
    for bank in [False, True]:

        def fdact(bank=bank):
            before = state()[0]
            n = term('fixeddeposit', method=bank_method if bank else cash)
            ids['fd_ui'] = n
            r = latest(n, 1)
            source(r['id'], ids['bank'] if bank else None)
            if bank:
                bank_link(r['id'], ids['bank'])
                assert state()[0] == before
            else:
                snapshot(r['id'], 'cashier')
                assert state()[0] == before + 100
        check('live.fd_activation_' + ('bank' if bank else 'cash'), fdact)
        for mature in [False, True]:
            check('live.fd_' + ('maturity' if mature else 'premature') + '_' + ('bank' if bank else 'cash'), lambda m=mature, b=bank: termclose('fixeddeposit', m, b))
            check('live.rd_' + ('maturity' if mature else 'premature') + '_' + ('bank' if bank else 'cash'), lambda m=mature, b=bank: termclose('recurringdeposit', m, b))

    def rdact():
        before = state()[0]
        ids['rd_ui'] = term('recurringdeposit')
        assert state()[0] == before
        assert scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (ids['rd_ui'],)) == 0
    check('live.rd_activation', rdact)
    r = ids.get('rd_ui')
    if r:
        check('live.rd_contribution_cash', lambda : cash_action(r, 'deposit', 20, kind='recurringdeposit'))
        check('live.rd_contribution_bank', lambda : bank_action(r, 'deposit', 20, kind='recurringdeposit'))
        check('live.rd_withdraw_cash', lambda : cash_action(r, 'withdrawal', 5, kind='recurringdeposit'))
        check('live.rd_withdraw_bank', lambda : bank_action(r, 'withdrawal', 5, kind='recurringdeposit'))

    def adjust():
        original = cash_action(a, 'deposit', 15)
        before = state()[0]
        api(f"savingsaccounts/{a}/transactions/{original['id']}?command=modify", {'transactionDate': today, 'transactionAmount': 12, **loc}, actor='cashier')
        replacement = latest(a, 1)
        snapshot(replacement['id'], 'root')
        assert state()[0] == before - 3
        source(replacement['id'])
    check('live.adjust_cash', adjust)

    def undo():
        original = cash_action(a, 'withdrawal', 3)
        before = state()[0]
        api(f"savingsaccounts/{a}/transactions/{original['id']}?command=undo", {})
        assert state()[0] == before + 3
    check('live.undo_cash', undo)

    def bankundo():
        original = bank_action(a, 'deposit', 8)
        before = state()[0]
        api(f"savingsaccounts/{a}/transactions/{original['id']}?command=undo", {})
        assert bank_link(original['id'])['status'] == 'reversed'
        assert state()[0] == before
    check('live.undo_bank', bankundo)

    def adjustbank():
        original = bank_action(a, 'deposit', 9)
        before = state()[0]
        api(f"savingsproducts/{ids['product']}", {'paymentChannelToFundSourceMappings': [{'paymentTypeId': bank_method, 'fundSourceAccountId': ids['bank2_gl']}], 'locale': 'en'}, 'PUT')
        try:
            api(f"savingsaccounts/{a}/transactions/{original['id']}?command=modify", {'transactionDate': today, 'transactionAmount': 6, **loc})
            replacement = latest(a, 1)
            saved = source(replacement['id'], ids['bank'])
            assert saved['funding_source_gl_account_id'] == ids['bank_gl']
            bank_link(replacement['id'], ids['bank'])
            assert bank_link(original['id'])['status'] == 'reversed'
            assert state()[0] == before
            refs = db.execute('SELECT account_id FROM acc_gl_journal_entry WHERE savings_transaction_id=%s AND account_id IN (%s,%s)', (replacement['id'], ids['bank_gl'], ids['bank2_gl'])).fetchall()
            assert refs and all((x['account_id'] == ids['bank_gl'] for x in refs))
        finally:
            api(f"savingsproducts/{ids['product']}", {'paymentChannelToFundSourceMappings': [{'paymentTypeId': bank_method, 'fundSourceAccountId': ids['bank_gl']}], 'locale': 'en'}, 'PUT')
    check('live.adjust_bank_mapping', adjustbank)

    def rdadjust():
        original = bank_action(r, 'deposit', 11, kind='recurringdeposit')
        before = state()[0]
        api(f"recurringdepositaccounts/{r}/transactions/{original['id']}?command=modify", {'transactionDate': today, 'transactionAmount': 10, **loc})
        replacement = latest(r, 1)
        source(replacement['id'], ids['bank'])
        bank_link(replacement['id'], ids['bank'])
        assert state()[0] == before
    check('live.rd_adjust', rdadjust)

    def insufficient():
        transact(a, 'deposit', 5000, method=internal, selected=False)
        before = state()[0]
        e = reject(f'savingsaccounts/{a}/transactions?command=withdrawal', {'transactionDate': today, 'transactionAmount': 2000, 'cashierId': ids['cashier'], 'paymentTypeId': cash, **loc})
        assert any(('cash.insufficient' in x['code'] for x in e['errors'])), e
        assert state()[0] == before
    check('live.insufficient_cash', insufficient)
    report['result'] = 'finished'
    save()

def run_extra():

    def adjustbank():
        original = bank_action(ids['savings'], 'deposit', 9)
        before = state()[0]
        api(f"savingsproducts/{ids['product']}", {'paymentChannelToFundSourceMappings': [{'paymentTypeId': bank_method, 'fundSourceAccountId': ids['bank2_gl']}], 'locale': 'en'}, 'PUT')
        try:
            api(f"savingsaccounts/{ids['savings']}/transactions/{original['id']}?command=modify", {'transactionDate': today, 'transactionAmount': 6, **loc})
            replacement = latest(ids['savings'], 1)
            saved = source(replacement['id'], ids['bank'])
            assert saved['funding_source_gl_account_id'] == ids['bank_gl']
            bank_link(replacement['id'], ids['bank'])
            assert bank_link(original['id'])['status'] == 'reversed'
            assert state()[0] == before
            refs = db.execute('SELECT account_id FROM acc_gl_journal_entry WHERE savings_transaction_id=%s AND account_id IN (%s,%s)', (replacement['id'], ids['bank_gl'], ids['bank2_gl'])).fetchall()
            assert refs and all((x['account_id'] == ids['bank_gl'] for x in refs))
        finally:
            api(f"savingsproducts/{ids['product']}", {'paymentChannelToFundSourceMappings': [{'paymentTypeId': bank_method, 'fundSourceAccountId': ids['bank_gl']}], 'locale': 'en'}, 'PUT')
    check('live.adjust_bank_mapping', adjustbank)

    def internal_transfer():
        a = new_account()
        b = new_account()
        transact(a, 'deposit', 20, method=bank_method)
        before = state()[0]
        api('accounttransfers', {'fromOfficeId': ids['office'], 'fromClientId': ids['client'], 'fromAccountType': 2, 'fromAccountId': a, 'toOfficeId': ids['office'], 'toClientId': ids['client'], 'toAccountType': 2, 'toAccountId': b, 'transferDate': today, 'transferAmount': 7, 'transferDescription': tag + ' internal', **loc})
        for row in [latest(a, 2), latest(b, 1)]:
            source(row['id'], internal=True)
            assert scalar('SELECT count(*) FROM m_treasury_movement_link WHERE link_type=%s AND entity_id=%s', ('savings_transaction', row['id'])) == 0
        assert state()[0] == before
    check('live.internal_transfer', internal_transfer)

    def linked():
        a = new_account()
        transact(a, 'deposit', 200, method=bank_method)
        balance=scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(a,))
        before=state()[0];n=term('fixeddeposit',linked=a)
        r=latest(n,1);source(r['id']);snapshot(r['id'],'cashier',direction='IN')
        assert state()[0]==before+100 and scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(a,))==balance
    check('live.fd_direct_funding', linked)

    def generated():
        a = new_account(date=yesterday)
        transact(a, 'deposit', 1000, method=bank_method, date=yesterday)
        before = state()[0]
        api(f'savingsaccounts/{a}/transactions?command=postInterestAsOn', {'transactionDate': today, 'isPostInterestAsOn': True, **loc})
        r = latest(a, 3)
        assert r['method_id'] == internal
        source(r['id'])
        assert scalar('SELECT count(*) FROM m_savings_cashier_movement WHERE transaction_id=%s', (r['id'],)) == 0
        assert state()[0] == before
    check('live.generated_noncash', generated)

    def fees():
        api(f"offices/{ids['office']}", {'mhCodEstable': '9901', 'mhCodPuntoVenta': '9901'}, 'PUT')
        temporary = None
        if not scalar('SELECT count(*) FROM acc_gl_financial_activity_account WHERE financial_activity_type=103'):
            temporary = make('temporaryFeeMapping', 'financialactivityaccounts', {'financialActivityId': 103, 'glAccountId': ids['source_gl']})
        try:
            definition = make('client_charge_definition', 'charges', {'name': tag + 'AccountingFee' + secrets.token_hex(2), 'amount': 10, 'currencyCode': 'USD', 'chargeAppliesTo': 3, 'chargeTimeType': 2, 'chargeCalculationType': 1, 'chargePaymentMode': 0, 'penalty': False, 'active': True, 'incomeAccountId': int(report['gls'].get(4) or report['gls']['4']), 'locale': 'en'})
            charge = make('ui_client_charge', f"clients/{ids['client']}/charges", {'chargeId': definition, 'amount': 10, 'dueDate': today, **loc})
            before = state()[0]
            banks = scalar('SELECT count(*) FROM m_treasury_movement_link')
            response = api(f"clients/{ids['client']}/charges/{charge}?command=paycharge", {'amount': 5, 'transactionDate': today, 'paymentTypeId': cash, **loc}, actor='cashier')
            paid = int(response.get('subResourceId') or response.get('transactionId'))
            api(f"clients/{ids['client']}/charges/{charge}?command=waive", {}, actor='cashier')
            for r in db.execute('SELECT * FROM m_client_transaction WHERE client_id=%s', (ids['client'],)):
                assert r['cashier_routing_evaluated'] and r['cashier_id'] is None and r['payment_detail_id']
                assert scalar('SELECT count(*) FROM m_client_cashier_movement WHERE transaction_id=%s', (r['id'],)) == 0
            totals = db.execute('SELECT type_enum,sum(amount) n FROM acc_gl_journal_entry WHERE client_transaction_id=%s GROUP BY type_enum', (paid,)).fetchall()
            totals = {r['type_enum']: r['n'] for r in totals}
            assert totals[1] == totals[2] and totals[1] > 0
            assert state()[0] == before and scalar('SELECT count(*) FROM m_treasury_movement_link') == banks
        finally:
            if temporary:
                api('financialactivityaccounts/' + str(temporary), method='DELETE')
                report['feeMappingRestored'] = True
                save()
    check('live.accounting_fee_no_duplicate', fees)

    def gsim_prepare():
        other = make('gsim_client', 'clients', {'officeId': ids['office'], 'legalFormId': 1, 'firstname': 'Synthetic', 'lastname': tag + 'GSIM', 'active': True, 'activationDate': today, **loc})
        group = make('gsim_group', 'groups', {'name': tag + 'GSIM', 'officeId': ids['office'], 'active': True, 'activationDate': today, 'clientMembers': [ids['client'], other], **loc})
        data = []
        for (i, client) in enumerate([ids['client'], other]):
            data.append({'clientId': client, 'groupId': group, 'productId': ids['product'], 'submittedOnDate': today, 'isGSIM': True, 'isParentAccount': i == 0, 'lastApplication': i == 1, **loc})
        api('savingsaccounts/gsim', {'clientArray': data})
        g = scalar('SELECT id FROM gsim_accounts WHERE group_id=%s', (group,))
        children = [r['id'] for r in db.execute('SELECT id FROM m_savings_account WHERE gsim_id=%s ORDER BY id', (g,))]
        assert len(children) == 2
        for a in children:
            api(f'savingsaccounts/{a}?command=approve', {'approvedOnDate': today, **loc})
            api(f'savingsaccounts/{a}?command=activate', {'activatedOnDate': today, **loc})
        ids['gsim'] = g
        report['gsim_children'] = children
        save()

    def gsim_batch():
        gsim_prepare()
        before = state()[0]
        children = report['gsim_children']
        api(f"savingsaccounts/{ids['gsim']}/transactions?command=gsimDeposit", {'cashierId': ids['cashier'], 'savingsArray': [{'childAccountId': a, 'transactionDate': today, 'transactionAmount': 3, 'paymentTypeId': cash, **loc} for a in children]})
        for a in children:
            snapshot(latest(a, 1)['id'], 'root')
            gl(latest(a, 1)['id'])
        assert state()[0] == before + 6
    check('live.gsim_batch', gsim_batch)

    def gsim_rollback():
        children = report['gsim_children']
        before = state()[0]
        count = scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=ANY(%s)', (children,))
        e = reject(f"savingsaccounts/{ids['gsim']}/transactions?command=gsimDeposit", {'cashierId': ids['cashier'], 'savingsArray': [{'childAccountId': a, 'transactionDate': today, 'transactionAmount': 3 if i == 0 else -1, 'paymentTypeId': cash, **loc} for (i, a) in enumerate(children)]}, actor='root')
        assert any(('greater.than.zero' in x['code'] for x in e['errors'])), e
        assert state()[0] == before and scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=ANY(%s)', (children,)) == count
    check('live.gsim_rollback', gsim_rollback)

    def reinvest(auto):
        p = ids['fd_product']
        setdefault('REINVESTMENT', cash, p)
        try:
            a = term('fixeddeposit', method=bank_method, mature=True, instruction=300 if auto else None)
            before = state()[0]
            count = scalar('SELECT count(*) FROM m_treasury_movement_link')
            if auto:
                response = api(f'fixeddepositaccounts/{a}?command=processMaturity', {'applyMaturityInstruction': True})
                n = response.get('changes', {}).get('reinvestedDepositId') or response.get('subResourceId')
            else:
                api(f'fixeddepositaccounts/{a}?command=processMaturity', {'applyMaturityInstruction': False})
                api(f'fixeddepositaccounts/{a}?command=close', {'closedOnDate': today, 'onAccountClosureId': 300, 'paymentTypeId': cash, **loc})
                n = scalar('SELECT id FROM m_savings_account WHERE reinvestment_source_account_id=%s', (a,))
                api(f'fixeddepositaccounts/{n}?command=approve', {'approvedOnDate': today, **loc})
                api(f'fixeddepositaccounts/{n}?command=activate', {'activatedOnDate': today, **loc})
            assert n
            withdraw = latest(a, 2)
            deposit = latest(n, 1)
            one = source(withdraw['id'], internal=True)
            two = source(deposit['id'], internal=True)
            assert one['funding_source_gl_account_id'] == two['funding_source_gl_account_id']
            assert state()[0] == before
            assert scalar('SELECT count(*) FROM m_treasury_movement_link') == count
        finally:
            setdefault('REINVESTMENT', None, p)
    check('live.manual_reinvestment', lambda : reinvest(False))
    check('live.automatic_reinvestment', lambda : reinvest(True))

    def officeguard():
        other = make('other_office', 'offices', {'name': tag + 'Other', 'parentId': 1, 'openingDate': today, **loc})
        user('other', other)
        before = state()[0]
        e = reject(f"savingsaccounts/{ids['savings']}/transactions?command=deposit", {'transactionDate': today, 'transactionAmount': 1, 'paymentTypeId': cash, 'cashierId': ids['cashier'], **loc}, actor='other')
        assert any(('office' in x['code'] or 'permission' in x['code'] for x in e['errors'])), e
        assert state()[0] == before
    check('live.other_office_rejected', officeguard)
    report['extendedResult'] = 'finished'
    save()

def cases():

    def cheque():
        opts = api(f"cashier-session-options?accountId={ids['savings']}")
        method = next((m['id'] for m in opts['paymentMethods'] if m.get('instrument') == 'CHEQUE'))
        before = state()[0]
        r = transact(ids['savings'], 'deposit', 4, method=method)
        snapshot(r['id'], 'root', instrument='CHEQUE')
        source(r['id'])
        assert state()[0] == before
    check('live.cheque_custody', cheque)

    def principal():
        p = ids['fd_product']
        setdefault('REINVESTMENT', cash, p)
        try:
            a = term('fixeddeposit', method=bank_method, mature=True, instruction=400)
            before = state()[0]
            links = scalar('SELECT count(*) FROM m_treasury_movement_link')
            response = api(f'fixeddepositaccounts/{a}?command=processMaturity', {'applyMaturityInstruction': True})
            n = response.get('changes', {}).get('reinvestedDepositId') or response.get('subResourceId')
            assert n
            one = source(latest(a, 2)['id'], internal=True)
            two = source(latest(n, 1)['id'], internal=True)
            assert one['amount'] == 100 and two['amount'] == 100
            assert state()[0] == before and scalar('SELECT count(*) FROM m_treasury_movement_link') == links
        finally:
            setdefault('REINVESTMENT', None, p)
    check('live.principal_reinvestment', principal)

    def rdrenew():
        p = ids['rd_product']
        setdefault('REINVESTMENT', cash, p)
        try:
            a = term('recurringdeposit', mature=True)
            transact(a, 'deposit', 20, method=bank_method, kind='recurringdeposit', date=yesterday)
            before = state()[0]
            links = scalar('SELECT count(*) FROM m_treasury_movement_link')
            api(f'recurringdepositaccounts/{a}?command=close', {'closedOnDate': today, 'onAccountClosureId': 300, 'paymentTypeId': cash, **loc})
            n = scalar('SELECT id FROM m_savings_account WHERE reinvestment_source_account_id=%s', (a,))
            assert n
            source(latest(a, 2)['id'], internal=True)
            assert state()[0] == before and scalar('SELECT count(*) FROM m_treasury_movement_link') == links
        finally:
            setdefault('REINVESTMENT', None, p)
    check('live.rd_reinvestment', rdrenew)
    ids['savings_activation_ui'] = new_account(opening=8, activate=False)
    ids['fd_activation_ui'] = term('fixeddeposit', activate=False)
    ids['rd_activation_ui'] = term('recurringdeposit', activate=False)
    linked = new_account()
    transact(linked, 'deposit', 200, method=bank_method)
    ids['linked_activation_ui'] = term('fixeddeposit', linked=linked, activate=False)
    save()

def race():
    original = dict(ids)
    staff = make('race_staff', 'staff', {'officeId': ids['office'], 'firstname': 'Synthetic', 'lastname': tag + 'Race' + secrets.token_hex(2), 'isLoanOfficer': False, 'isActive': True, 'joiningDate': today, **loc})
    teller = make('race_teller', 'tellers', {'officeId': ids['office'], 'name': tag + 'Race' + secrets.token_hex(2), 'description': 'Synthetic close race', 'startDate': today, 'status': 300, **loc})
    api(f'tellers/{teller}/cashiers', {'staffId': staff, 'startDate': today, 'isFullDay': True, 'openingBalance': 100, 'hourStartTime': '0', 'minStartTime': '0', **loc})
    cashier = scalar('SELECT id FROM m_cashiers WHERE teller_id=%s AND staff_id=%s', (teller, staff))
    a = ids['savings']
    payload = {'transactionDate': today, 'transactionAmount': 2, 'paymentTypeId': cash, 'cashierId': cashier, **loc}
    api(f'savingsaccounts/{a}/transactions?command=deposit', payload)
    receipt = latest(a, 1)
    close = {'staffId': staff, 'startDate': today, 'endDate': today, 'isFullDay': True, 'closingBalance': 102, 'expectedClosingBalance': 102, 'closingNote': 'Synthetic close race', **loc}
    gate = psycopg.connect(cfg['FINERACT_LOCAL_PG_URL'], row_factory=dict_row)
    gate.execute('SELECT id FROM m_cashiers WHERE id=%s FOR UPDATE', (cashier,))
    before = scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (a,))

    def waiting(n):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            db.commit()
            count = scalar("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND wait_event_type='Lock' AND query ILIKE '%%m_cashiers%%'")
            if count >= n:
                return
            time.sleep(0.1)
        raise AssertionError('Expected observed cashier lock waiters: ' + str(n))
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        closing = pool.submit(api, f'tellers/{teller}/cashiers/{cashier}', close, 'PUT')
        try:
            waiting(1)
            paying = pool.submit(reject, f'savingsaccounts/{a}/transactions?command=deposit', payload, 'root')
            waiting(2)
        finally:
            gate.rollback()
            gate.close()
        closing.result(timeout=90)
        error = paying.result(timeout=90)
        assert any(('session.invalid' in x['code'] or 'session.closed' in x['code'] for x in error['errors'])), error
    assert scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s', (a,)) == before
    passed('live.close_race', cashierId=cashier, observedLockQueue=True, rejectedAfterClosure=True)
    error = reject(f"savingsaccounts/{a}/transactions/{receipt['id']}?command=undo", {}, actor='root')
    assert any(('session.closed' in x['code'] for x in error['errors'])), error
    assert not scalar('SELECT is_reversed FROM m_savings_account_transaction WHERE id=%s', (receipt['id'],))
    passed('live.closed_original_session', transactionId=receipt['id'])
    report['raceResult'] = 'passed'
    save()
def loan_settlement_cases():
    """Native loan owners: no synthetic cashier or GL postings are created by this driver."""
    g=report['gls']
    body=dict(name=tag+'Loan',shortName='L'+tag[-3:],description=tag,currencyCode='USD',digitsAfterDecimal=2,inMultiplesOf=1,principal=100,numberOfRepayments=1,repaymentEvery=1,repaymentFrequencyType=2,interestRatePerPeriod=0,interestRateFrequencyType=2,amortizationType=1,interestType=0,interestCalculationPeriodType=1,transactionProcessingStrategyCode='mifos-standard-strategy',daysInYearType=365,daysInMonthType=30,isInterestRecalculationEnabled=False,accountingRule=2,fundSourceAccountId=ids['source_gl'],loanPortfolioAccountId=g[1],transfersInSuspenseAccountId=g[1],interestOnLoanAccountId=g[4],incomeFromFeeAccountId=g[4],incomeFromPenaltyAccountId=g[4],incomeFromRecoveryAccountId=g[4],writeOffAccountId=g[5],overpaymentLiabilityAccountId=g[2],paymentChannelToFundSourceMappings=[dict(paymentTypeId=bank_method,fundSourceAccountId=ids['bank_gl'])],locale='en')
    product=make('settlement_loan_product','loanproducts',body)
    cheque=next(x['id'] for x in api('paymenttypes') if x.get('codeName')=='CREDESAL_CHEQUE_AJENO')
    def loan(client=None):
        n=make('loan_'+str(len(ids)),'loans',dict(clientId=client or ids['client'],productId=product,loanType='individual',principal=100,loanTermFrequency=1,loanTermFrequencyType=2,numberOfRepayments=1,repaymentEvery=1,repaymentFrequencyType=2,interestRatePerPeriod=0,interestType=0,interestCalculationPeriodType=1,amortizationType=1,transactionProcessingStrategyCode='mifos-standard-strategy',expectedDisbursementDate=today,submittedOnDate=today,disbursalMethodPaymentTypeId=internal,charges=[],**loc))
        api(f'loans/{n}?command=approve',dict(approvedOnDate=today,approvedLoanAmount=100,**loc))
        api(f'loans/{n}?command=disburse',dict(actualDisbursementDate=today,transactionAmount=100,paymentTypeId=internal,**loc))
        return n
    def post(n,command,amount,method,actor='cashier',selected=None):
        payload=dict(transactionDate=today,transactionAmount=amount,paymentTypeId=method,**loc)
        if selected is not None:payload['cashierId']=selected
        r=api(f'loans/{n}/transactions?command={command}',payload,actor=actor)
        t=r.get('subResourceId') or r['resourceId']
        row=db.execute('SELECT * FROM m_loan_transaction WHERE id=%s',(t,)).fetchone()
        assert row and row['payment_detail_id'] and row['cashier_routing_evaluated']
        totals=db.execute('SELECT type_enum,sum(amount) n FROM acc_gl_journal_entry WHERE loan_transaction_id=%s GROUP BY type_enum',(t,)).fetchall()
        d={x['type_enum']:x['n'] for x in totals};assert d.get(1)==d.get(2) and d.get(1,0)>0
        return t
    def overpaid(client=None):
        n=loan(client);post(n,'repayment',110,internal,actor='root');return n
    def linked(t,actor,instrument,direction):
        row=db.execute('SELECT * FROM m_loan_cashier_movement WHERE transaction_id=%s',(t,)).fetchone()
        assert row and row['cashier_id']==ids['cashier'] and row['session_staff_id']==ids['staff']
        assert row['confirmed_by_user_id']==ids['user_'+actor] and row['confirmed_by_other_operator']==(actor!='cashier')
        assert row['instrument']==instrument
        entries=[x for x in state()[1]['cashierTransactions']['pageItems'] if x.get('entityType')=='loans' and x.get('id')==t]
        assert len(entries)==1 and entries[0]['confirmedByOtherOperator']==(actor!='cashier')
        return row
    for method,instrument,name in [(cash,'CASH','cash'),(cheque,'CHEQUE','cheque')]:
        n=overpaid();before=state()[0];t=post(n,'creditBalanceRefund',10,method);linked(t,'cashier',instrument,'OUT');assert state()[0]==before-(10 if instrument=='CASH' else 0)
        passed('live.loan_refund_'+name,transactionId=t)
        if instrument=='CASH':
            before=state()[0]
            api(f'loans/{n}/transactions/{t}',dict(transactionDate=today,transactionAmount=0,**loc),actor='cashier')
            assert scalar('SELECT is_reversed FROM m_loan_transaction WHERE id=%s',(t,)) and state()[0]==before+10
            passed('live.loan_refund_undo',transactionId=t)
    n=overpaid();before=state()[0];t=post(n,'creditBalanceRefund',10,cash,'delegate',ids['cashier']);linked(t,'delegate','CASH','OUT');assert state()[0]==before-10
    passed('live.loan_refund_delegation',transactionId=t)
    n=overpaid();before=state()[0];bank_before=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));t=post(n,'creditBalanceRefund',10,bank_method,'root');row=db.execute('SELECT * FROM m_loan_transaction WHERE id=%s',(t,)).fetchone();assert row['funding_bank_account_id']==ids['bank'] and row['cashier_id'] is None and state()[0]==before
    assert scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==bank_before-10
    assert scalar("SELECT count(*) FROM m_treasury_movement_link WHERE link_type='loan_transaction' AND entity_id=%s",(t,))==1
    passed('live.loan_refund_noncash',transactionId=t)
    api('loanproducts/'+str(product),dict(paymentChannelToFundSourceMappings=[dict(paymentTypeId=bank_method,fundSourceAccountId=ids['bank2_gl'])],locale='en'),'PUT')
    api(f'loans/{n}/transactions/{t}',dict(transactionDate=today,transactionAmount=0,**loc))
    assert scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==bank_before
    assert scalar('SELECT count(*) FROM acc_gl_journal_entry WHERE loan_transaction_id=%s AND account_id=%s',(t,ids['bank2_gl']))==0
    passed('live.loan_refund_mapping_change',transactionId=t)
    n=loan();api(f'loans/{n}/transactions?command=writeoff',dict(transactionDate=today,**loc));before=state()[0];t=post(n,'recoverypayment',10,cash,'delegate',ids['cashier']);linked(t,'delegate','CASH','IN');assert state()[0]==before+10
    passed('live.recovery_delegated',transactionId=t)
    # Isolated office with no session proves the original allow-without-custody policy.
    office=make('settlement_no_session_office','offices',dict(name=tag+'NoTill',parentId=1,openingDate=today,**loc))
    client=make('settlement_no_session_client','clients',dict(officeId=office,legalFormId=1,firstname='Synthetic',lastname=tag,active=True,activationDate=today,**loc))
    for kind in ['refund','recovery']:
        n=overpaid(client) if kind=='refund' else loan(client)
        if kind=='recovery':api(f'loans/{n}/transactions?command=writeoff',dict(transactionDate=today,**loc))
        before=state()[0];t=post(n,'creditBalanceRefund' if kind=='refund' else 'recoverypayment',10,cash,'root')
        assert not scalar('SELECT count(*) FROM m_loan_cashier_movement WHERE transaction_id=%s',(t,)) and state()[0]==before
        passed('live.loan_refund_no_session' if kind=='refund' else 'live.recovery_no_session',transactionId=t)

    # Broader variants use the same native owner but distinct accounting directions.
    n=loan();post(n,'repayment',20,internal,'root');before=state()[0]
    t=post(n,'refundByCash',5,cash);linked(t,'cashier','CASH','OUT');assert state()[0]==before-5
    case('active_loan_cash_refund',transactionId=t)
    before=state()[0];savings_before=scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(ids['savings'],))
    api('accounttransfers/refundByTransfer',dict(fromOfficeId=ids['office'],fromClientId=ids['client'],fromAccountType=1,fromAccountId=n,toOfficeId=ids['office'],toClientId=ids['client'],toAccountType=2,toAccountId=ids['savings'],transferDate=today,transferAmount=5,transferDescription=tag+' internal refund',**loc))
    r=db.execute('SELECT * FROM m_loan_transaction WHERE loan_id=%s AND transaction_type_enum=18 AND internal_settlement=TRUE ORDER BY id DESC LIMIT 1',(n,)).fetchone()
    assert r and r['payment_detail_id'] and r['cashier_id'] is None and r['funding_bank_account_id'] is None and state()[0]==before
    assert scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(ids['savings'],))==savings_before+5
    case('active_refund_to_savings',transactionId=r['id'])
    n=loan();api(f'loans/{n}/transactions?command=writeoff',dict(transactionDate=today,**loc));before=state()[0]
    bank_before=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank2'],))
    t=post(n,'recoverypayment',7,bank_method,'root');assert state()[0]==before and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank2'],))==bank_before+7
    assert scalar('SELECT funding_bank_account_id FROM m_loan_transaction WHERE id=%s',(t,))==ids['bank2']
    assert scalar("SELECT count(*) FROM m_treasury_movement_link WHERE link_type='loan_transaction' AND entity_id=%s",(t,))==1
    case('recovery_bank_receipt',transactionId=t)
    for command in ['merchantIssuedRefund','payoutRefund']:
        n=loan();before=state()[0];t=post(n,command,5,cash);linked(t,'cashier','CASH','IN');assert state()[0]==before+5
        case('returned_funds_'+command,transactionId=t)
    for actor,grant in [('recovery_only','RECOVERYPAYMENT_LOAN'),('repayment_only','REPAYMENT_LOAN')]:
        role=make('role_'+actor,'roles',dict(name=tag+actor,description='Synthetic native recovery permission proof'))
        api(f'roles/{role}/permissions',dict(permissions={grant:True,'READ_LOAN':True,'READ_CLIENT':True}),'PUT')
        user(actor,ids['office'],roles=[role])
    n=loan();api(f'loans/{n}/transactions?command=writeoff',dict(transactionDate=today,**loc))
    denied=reject(f'loans/{n}/transactions?command=recoverypayment',dict(transactionDate=today,transactionAmount=5,paymentTypeId=cash,cashierId=ids['cashier'],**loc),actor='repayment_only');assert denied['status']==403
    t=post(n,'recoverypayment',5,cash,'recovery_only',ids['cashier']);linked(t,'recovery_only','CASH','IN')
    case('native_recovery_permission_scope',transactionId=t,recoveryOnlyAccepted=True,repaymentOnlyRejected=True)
    ids['ui_refund_loan']=overpaid()
    ids['ui_recovery_loan']=loan()
    api(f"loans/{ids['ui_recovery_loan']}/transactions?command=writeoff",dict(transactionDate=today,**loc))
    save()

def share_bridge_cases():
    g=report['gls']
    receipt_method=make('share_receipt_method','paymenttypes',dict(name=tag+'VaultReceipt',isCashPayment=False,position=98))
    product=make('share_product','products/share',dict(name=tag+'Shares',shortName='S'+tag[-3:],description=tag,currencyCode='USD',digitsAfterDecimal=2,inMultiplesOf=1,totalShares=10000,sharesIssued=10000,unitPrice=10,minimumShares=1,nominalShares=10,maximumShares=1000,allowDividendCalculationForInactiveClients=False,accountingRule=2,minimumActivePeriodForDividends=1,minimumactiveperiodFrequencyType=0,shareReferenceId=ids['source_gl'],shareSuspenseId=g[2],shareEquityId=g[3],incomeFromFeeAccountId=g[4],locale='en'))
    def shares(fee=None):
        destination=new_account()
        body=dict(clientId=ids['client'],productId=product,savingsAccountId=destination,submittedDate=today,applicationDate=today,requestedShares=10,externalId=tag+'Share'+str(len(ids)),**loc)
        if fee:body['charges']=[dict(chargeId=fee,amount=5)]
        a=make('share_'+str(len(ids)),'accounts/share',body)
        api(f'accounts/share/{a}?command=approve',dict(approvedDate=today,**loc))
        before=scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(destination,))
        api(f'accounts/share/{a}?command=markaspaid',dict(transactionDate=today,paymentTypeId=receipt_method,receiptNumber=tag+' receipt',**loc))
        assert scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(destination,))==before
        return a,destination
    def redeem(a,destination,actor='delegate',units=4):
        before=state()[0];balance=scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(destination,));bank_before=scalar('SELECT sum(balance) FROM m_treasury_bank_account WHERE id IN (%s,%s)',(ids['bank'],ids['bank2']))
        api(f'accounts/share/{a}?command=redeemshares',dict(requestedDate=today,requestedShares=units,**loc),actor=actor)
        row=db.execute('SELECT * FROM m_share_account_transactions WHERE account_id=%s AND redemption_savings_transaction_id IS NOT NULL ORDER BY id DESC LIMIT 1',(a,)).fetchone();assert row
        credit=db.execute('SELECT * FROM m_savings_account_transaction WHERE id=%s',(row['redemption_savings_transaction_id'],)).fetchone()
        view=api(f'accounts/share/{a}');item=next(t for t in view['purchasedShares'] if t['id']==row['id']);assert item['redemptionSavingsTransactionId']==row['redemption_savings_transaction_id'] and item['redemptionSavingsAccountId']==destination and item['redemptionConfirmedByUserId']==ids['user_'+actor]
        assert credit['savings_account_id']==destination and credit['amount']==row['amount'] and credit['payment_detail_id'] and credit['internal_settlement'] and credit['cashier_routing_evaluated'] and credit['cashier_id'] is None and credit['funding_bank_account_id'] is None
        assert row['redemption_confirmed_by_user_id']==ids['user_'+actor] and row['payment_detail_id'] is not None
        assert scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(destination,))==balance+row['amount']
        assert state()[0]==before and scalar('SELECT sum(balance) FROM m_treasury_bank_account WHERE id IN (%s,%s)',(ids['bank'],ids['bank2']))==bank_before
        assert scalar('SELECT count(*) FROM m_savings_cashier_movement WHERE transaction_id=%s',(credit['id'],))==0
        totals=db.execute('SELECT type_enum,sum(amount) n FROM acc_gl_journal_entry WHERE share_transaction_id=%s OR savings_transaction_id=%s GROUP BY type_enum',(row['id'],credit['id'])).fetchall();tot={x['type_enum']:x['n'] for x in totals};assert tot.get(1)==tot.get(2) and tot.get(1,0)>0
        assert scalar('SELECT sum(CASE type_enum WHEN 1 THEN amount ELSE -amount END) FROM acc_gl_journal_entry WHERE (share_transaction_id=%s OR savings_transaction_id=%s) AND account_id=%s',(row['id'],credit['id'],row['redemption_clearing_gl_account_id']))==0
        return row,credit
    a,destination=shares();row,credit=redeem(a,destination)
    before=state()[0];r=transact(destination,'withdrawal',10,method=cash,actor='delegate');snapshot(r['id'],'delegate',direction='OUT');assert state()[0]==before-10
    passed('live.share_redemption_cash',shareId=a,redemptionId=row['id'],savingsTransactionId=credit['id'],deliveryTransactionId=r['id'])
    passed('live.share_redemption_delegation',redemptionConfirmer=ids['user_delegate'],deliveryConfirmer=ids['user_delegate'],sessionEmployee=ids['staff'])
    error=reject(f'savingsaccounts/{destination}/transactions/{credit["id"]}?command=undo',{},actor='root');assert any('share.redemption.correction' in e['code'] for e in error['errors'])
    assert not scalar('SELECT is_reversed FROM m_savings_account_transaction WHERE id=%s',(credit['id'],))
    api(f'savingsaccounts/{destination}/transactions/{r["id"]}?command=undo',{},actor='root');assert state()[0]==before
    passed('live.share_redemption_undo',independentBridgeUndoRejected=True,deliveryUndoRestoresCash=True)
    a,destination=shares();row,credit=redeem(a,destination)
    before=state()[0];bank_before=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));r=transact(destination,'withdrawal',10,method=bank_method);source(r['id'],ids['bank']);bank_link(r['id'],ids['bank'],'credit');assert state()[0]==before and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==bank_before-10
    passed('live.share_redemption_noncash',redemptionId=row['id'],deliveryTransactionId=r['id'])
    fee=make('share_redemption_fee','charges',dict(name=tag+'RedeemFee',currencyCode='USD',amount=5,chargeAppliesTo=4,chargeTimeType=15,chargeCalculationType=1,active=True,locale='en'))
    a,destination=shares(fee);row,credit=redeem(a,destination,units=10);assert row['amount']==95 and row['charge_amount']==5 and credit['amount']==95
    case('share_net_fee_credit',redemptionId=row['id'],netAmount='95',fee='5')
    a,destination=shares();api(f'savingsaccounts/{destination}?command=close',dict(closedOnDate=today,**loc));count=scalar('SELECT count(*) FROM m_share_account_transactions WHERE account_id=%s',(a,));error=reject(f'accounts/share/{a}?command=redeemshares',dict(requestedDate=today,requestedShares=1,**loc),actor='root');assert scalar('SELECT count(*) FROM m_share_account_transactions WHERE account_id=%s',(a,))==count
    case('share_invalid_destination_rollback',shareId=a)
    n=term('fixeddeposit',method=bank_method)
    count=scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s',(n,));before=state()[0]
    error=reject(f'fixeddepositaccounts/{n}?command=prematureClose',dict(closedOnDate=today,onAccountClosureId=100,paymentTypeId=cash,cashierId=ids['cashier'],**loc),actor='root')
    assert any('payout.savings.required' in e['code'] for e in error['errors']) and state()[0]==before and scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s',(n,))==count
    passed('live.fd_direct_payout_rejected',accountId=n)
    a,destination=shares();before=state()[0]
    api(f'accounts/share/{a}?command=close',dict(closedDate=today,**loc))
    credit=latest(destination,1);source(credit['id'],internal=True);assert credit['amount']==100 and state()[0]==before
    assert scalar('SELECT count(*) FROM m_share_account_transactions WHERE account_id=%s AND redemption_savings_transaction_id=%s',(a,credit['id']))==1
    case('share_close_savings_credit',savingsTransactionId=credit['id'])
    ids['share_ui'],ids['share_ui_savings']=shares();ui_row,ui_credit=redeem(ids['share_ui'],ids['share_ui_savings'],actor='root',units=1);ids['share_ui_credit']=ui_credit['id'];save()

try:
    if savings_bridge_only:
        setup()
        share_bridge_cases()
        for mature in (False,True):
            for bank in (False,True):
                termclose('fixeddeposit',mature,bank)
                passed('live.fd_'+('maturity' if mature else 'premature')+'_'+('bank' if bank else 'cash'))
    elif loan_settlements_only:
        setup()
        loan_settlement_cases()
    else:
        run()
        run_extra()
        cases()
        loan_settlement_cases()
        share_bridge_cases()
        race()
    report['result'] = 'passed' if all((v['result'] == 'passed' for (k, v) in results['checks'].items() if k.startswith('live.'))) else 'failed'
except Exception as e:
    report['result'] = 'failed'
    report['failure'] = str(e)
    raise
finally:
    if report['ids'].get('temporaryOpeningMapping'):
        api('financialactivityaccounts/' + str(report['ids']['temporaryOpeningMapping']), method='DELETE')
        report['openingMappingRestored'] = True
    for uid in users:
        try:
            api(f'users/{uid}', method='DELETE')
        except Exception:
            report.setdefault('cleanupErrors', []).append(uid)
    report['temporaryUsersDisabled'] = not report.get('cleanupErrors')
    save()
    db.close()
raise SystemExit(0 if report['result'] == 'passed' and report['temporaryUsersDisabled'] else 1)
