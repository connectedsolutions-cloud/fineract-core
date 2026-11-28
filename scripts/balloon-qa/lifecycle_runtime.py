from api_test import *
import uuid
ids=json.loads((base/'lifecycle-ids.json').read_text());loan=ids['loan']
def save(): (base/'lifecycle-ids.json').write_text(json.dumps(ids,indent=2))
def artifact(name,value): (base/('lifecycle-'+name+'.json')).write_text(json.dumps(value,indent=2))
if 'operation' not in ids:
 request={'name':'Synthetic arrears relief','reason':'Synthetic integration test','repaymentSource':'Synthetic seasonal proceeds','dueDate':'2027-02-01','components':{'principal':250,'interest':0,'fee':0,'penalty':0}}
 quote=api(f'/loans/{loan}/balloons/quote',request);artifact('quote',quote)
 assert quote['before']['delinquentDays']==23,quote['before'];assert quote['after']['delinquentDays']==0,quote['after']
 assert quote['recognizedDebtBefore']==quote['recognizedDebtAfter']==1000
 request['quoteHash']=quote['quoteHash'];operation=api(f'/loans/{loan}/balloons',request);ids['operation']=operation['id'];save()
operation=api(f'/loans/{loan}/balloons')['operations'][0]
if operation['status']=='SUBMITTED':
 try:api(f'/loans/{loan}/balloons/{operation["id"]}?command=validate',{'quoteHash':operation['quoteHash'],'idempotencyKey':'same-actor-attempt'})
 except urllib.error.HTTPError as e:assert e.code in [400,403,409]
 else:raise AssertionError('Self-validation was allowed')
 validation={'quoteHash':operation['quoteHash'],'idempotencyKey':'synthetic-lifecycle-'+str(operation['id'])}
 operation=api(f'/loans/{loan}/balloons/{operation["id"]}?command=validate',validation,actor='balloon_checker');artifact('executed',operation)
 again=api(f'/loans/{loan}/balloons/{operation["id"]}?command=validate',validation,actor='balloon_checker');assert again['id']==operation['id']
assert operation['status']=='EXECUTED',operation
versions={'beforeExecution':json.loads((base/'lifecycle-quote.json').read_text())['loanVersion'],
          'afterExecution':api(f'/loans/{loan}/balloons')['loanVersion']}
assert versions['afterExecution'] > versions['beforeExecution'], 'Same-maturity execution must advance the native loan version'
artifact('version-check',versions)
assert operation['outstanding']['principal']==250
current=api(f'/loans/{loan}?associations=repaymentSchedule,transactions');artifact('native-schedule',current)
assert len([x for x in current['repaymentSchedule']['periods'] if x.get('balloonOperationId')==operation['id']])==1
paymentRequest={'transactionDate':'2026-11-24','amount':100}
preview=api(f'/loans/{loan}/balloons/{operation["id"]}/payment-preview',paymentRequest);artifact('payment-preview',preview)
print('CREATED',operation['id'],'journal',operation['journalTransactionId'],'Preview',preview)
