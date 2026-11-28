from api_test import *
from decimal import Decimal
x=json.loads((base/'cob-ids.json').read_text());loan=x['loan'];op=x['operation'];ids=json.loads((base/'lifecycle-ids.json').read_text())
def artifact(name,v): (base/('cob-'+name+'.json')).write_text(json.dumps(v,indent=2))
def date(t,d):api('/businessdate',{'type':t,'date':d,'dateFormat':'yyyy-MM-dd','locale':'en'})
def event():return next(e for e in api(f'/loans/{loan}/balloons')['operations'] if e['id']==op)
def cob(d):
 day=(datetime.date.fromisoformat(d)-datetime.timedelta(days=1)).isoformat();date('BUSINESS_DATE',d);date('COB_DATE',day)
 api('/jobs/LOAN_COB/inline',{'loanIds':[loan]})
def payment(amount,d):
 preview=api(f'/loans/{loan}/balloons/{op}/payment-preview',{'transactionDate':d,'amount':amount});artifact('payment-preview-'+d,preview)
 body={'transactionDate':d,'transactionAmount':amount,'dateFormat':'yyyy-MM-dd','locale':'en','balloonId':op,'balloonQuoteHash':preview['quoteHash']}
 result=api(f'/loans/{loan}/transactions?command=repayment',body);artifact('payment-'+d,result)
 return preview,body,result
original=event();cob('2026-11-25');after=event();artifact('after-first-cob',after)
assert after['outstanding']==original['outstanding'],(after['outstanding'],original['outstanding'])
print('Post-restructure COB preserves every carried component')
preview,body,paid=payment(50,'2026-11-25')
assert preview['components']=={'principal':24.81,'interest':10.19,'fee':5.0,'penalty':10.0},preview['components']
after=event();artifact('after-four-component-payment',after)
assert round(after['outstanding']['principal'],2)==221.19
assert all(after['outstanding'][k]==0 for k in ['interest','fee','penalty'])
try:api(f'/loans/{loan}/transactions?command=repayment',body)
except urllib.error.HTTPError as e:assert e.code in [400,403,409]
else:raise AssertionError('Stale payment preview created a second cash transaction')
entries=api(f'/journalentries?transactionId=L{paid["resourceId"]}');artifact('four-component-payment-journals',entries)
lines=entries['pageItems'];credits=[l for l in lines if l['entryType']['value']=='CREDIT'];debits=[l for l in lines if l['entryType']['value']=='DEBIT']
assert sum(Decimal(str(l['amount'])) for l in credits)==50
assert all(l['glAccountId']==ids['cxcGl'] for l in credits),credits
assert sum(Decimal(str(l['amount'])) for l in debits)==50
assert all(l['glAccountId']==ids['cashGl'] for l in debits),debits
print('Four-component collection and exact CxC routing passed; stale duplicate rejected')
cob('2026-12-02');after=event();artifact('before-maturity',after)
assert round(after['outstanding']['principal'],2)==221.19 and all(after['outstanding'][k]==0 for k in ['interest','fee','penalty'])
try:api(f'/loans/{loan}/balloons/{op}/payment-preview',{'transactionDate':'2026-12-02','amount':10})
except urllib.error.HTTPError as e:assert e.code in [400,403,409]
else:raise AssertionError('Early voluntary balloon payment bypassed regular arrears')
cob('2027-03-02');after=event();artifact('after-maturity-cob',after)
assert round(after['outstanding']['principal'],2)==221.19 and all(after['outstanding'][k]==0 for k in ['interest','fee','penalty'])
loanData=api(f'/loans/{loan}?associations=repaymentSchedule,transactions');artifact('native-after-maturity',loanData)
row=next(r for r in loanData['repaymentSchedule']['periods'] if r.get('balloonOperationId')==op)
assert row['dueDate']==[2027,3,1] and not row['complete']
preview,_,_=payment(10,'2027-03-02');assert preview['before']['delinquentDays']>0
assert round(event()['outstanding']['principal'],2)==211.19
print('Maturity/default COB preserved zero balloon interest and mora; matured targeted collection passed')
# Prove that loan journal filtering includes noncash CxC events as well as native cash.
entries=api(f'/journalentries?loanId={loan}');artifact('loan-journal-history',entries)
assert any(l['transactionId']==f'BLN{op}' for l in entries['pageItems'])
print('Loan journal history includes the noncash restructuring posting')

# Even an administrative generic rebuild must not silently discard the native balloon row.
try:api(f'/internal/cob/loan-reprocess/{loan}', {})
except urllib.error.HTTPError as e:assert e.code in [400,403,409]
else:raise AssertionError('Generic regeneration discarded the executed balloon')
assert event()['outstanding']['principal']==211.19
print('Unsupported generic schedule regeneration is blocked before mutation')
client=api(f'/clients/{ids["client"]}/balloons')
assert any(e['id']==op and e['loanId']==loan for e in client['operations'])
print('Client CxC summary includes the correct native loan and balloon')
