from api_test import *
ids=json.loads((base/'lifecycle-ids.json').read_text());loan=ids['loan'];op=ids['operation']
def save(): (base/'lifecycle-ids.json').write_text(json.dumps(ids,indent=2))
def artifact(name,value): (base/('lifecycle-'+name+'.json')).write_text(json.dumps(value,indent=2))
def getop(): return next(x for x in api(f'/loans/{loan}/balloons')['operations'] if x['id']==op)
if 'payment' not in ids:
 preview=api(f'/loans/{loan}/balloons/{op}/payment-preview',{'transactionDate':'2026-11-24','amount':100})
 paid=api(f'/loans/{loan}/transactions?command=repayment',{'transactionDate':'2026-11-24','transactionAmount':100,'dateFormat':'yyyy-MM-dd','locale':'en','balloonId':op,'balloonQuoteHash':preview['quoteHash']})
 ids['payment']=paid['resourceId'];save();artifact('payment-result',paid)
after=getop();artifact('after-payment',after);assert after['outstanding']['principal']==150,after
assert after['repayments'][0]['components']['principal']==100
current=api(f'/loans/{loan}?associations=repaymentSchedule,transactions');artifact('native-after-payment',current)
assert current['timeline']['expectedMaturityDate']==[2027,2,1],current['timeline']
entries=api(f'/journalentries?transactionId=BLN{op}');artifact('creation-journals',entries)
paymentEntries=api(f'/journalentries?loanId={loan}');artifact('all-journals',paymentEntries)
print('COLLECTION PASSED',ids['payment'],'outstanding',after['outstanding'],'maturity',current['timeline']['expectedMaturityDate'])
try:api(f'/loans/{loan}/balloons/{op}?command=reverse',{'reason':'Must fail while payment exists'})
except urllib.error.HTTPError as e:assert e.code in [400,403,409]
else:raise AssertionError('Reversal with dependent cash was allowed')
if 'undone' not in ids:
 result=api(f'/loans/{loan}/transactions/{ids["payment"]}',{'transactionDate':'2026-11-24','transactionAmount':0,'dateFormat':'yyyy-MM-dd','locale':'en','note':'Synthetic undo check'})
 artifact('undo-result',result);ids['undone']=True;save()
afterUndo=getop();artifact('after-undo',afterUndo);assert afterUndo['outstanding']['principal']==250,afterUndo
assert not afterUndo['repayments'],afterUndo
versions=json.loads((base/'lifecycle-version-check.json').read_text())
versions['beforeReversal']=api(f'/loans/{loan}/balloons')['loanVersion']
reversedOperation=api(f'/loans/{loan}/balloons/{op}?command=reverse',{'reason':'Synthetic controlled reversal check'});artifact('reversed',reversedOperation)
versions['afterReversal']=api(f'/loans/{loan}/balloons')['loanVersion']
assert versions['afterReversal'] > versions['beforeReversal'], 'Same-maturity reversal must advance the native loan version'
artifact('version-check',versions)

assert reversedOperation['status']=='REVERSED'
current=api(f'/loans/{loan}?associations=repaymentSchedule,transactions');artifact('native-after-reversal',current)
assert not any(x.get('balloonOperationId')==op for x in current['repaymentSchedule']['periods'])
assert current['timeline']['expectedMaturityDate']==[2027,2,1],current['timeline']
print('UNDO AND OPERATION REVERSAL PASSED')
