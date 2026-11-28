from api_test import *
x=json.loads((base/'cob-ids.json').read_text());loan=x['loan'];op=x['operation']
def event():return next(e for e in api(f'/loans/{loan}/balloons')['operations'] if e['id']==op)
for d in ['2027-03-02','2026-11-25']:
 payment=json.loads((base/('cob-payment-'+d+'.json')).read_text())['resourceId']
 result=api(f'/loans/{loan}/transactions/{payment}',{'transactionDate':d,'transactionAmount':0,'dateFormat':'yyyy-MM-dd','locale':'en','note':'Synthetic post-COB undo'})
 (base/('cob-undo-'+d+'.json')).write_text(json.dumps(result,indent=2))
after=event();(base/'cob-after-undo.json').write_text(json.dumps(after,indent=2))
assert after['outstanding']==after['components'],after
assert not after['repayments'],after
print('Accrued-interest native replay restores all four carried components after both payment undos')
