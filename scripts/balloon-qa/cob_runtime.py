from api_test import *
ids=json.loads((base/'lifecycle-ids.json').read_text()); extra=base/'cob-ids.json'; x=json.loads(extra.read_text()) if extra.exists() else {}
def save():extra.write_text(json.dumps(x,indent=2))
def make(key,path,body):
 if key not in x:x[key]=api(path,body)['resourceId'];save()
 return x[key]
def artifact(name,value): (base/('cob-'+name+'.json')).write_text(json.dumps(value,indent=2))
def date(t,d):api('/businessdate',{'type':t,'date':d,'dateFormat':'yyyy-MM-dd','locale':'en'})
date('BUSINESS_DATE','2026-10-01');date('COB_DATE','2026-09-30')
if 'product' not in x:
 product=json.loads((base/'seed-loanproducts-template.json').read_text());a=product['accountingMappingOptions']
 choose=lambda k: next(v['id'] for v in a[k+'AccountOptions'] if v.get('usage',{}).get('id')==1 and not v['disabled'])
 p={'name':'Synthetic Balloon Accrued','shortName':'BLNA','currencyCode':'USD','digitsAfterDecimal':2,'inMultiplesOf':0,'principal':1000,'numberOfRepayments':4,'repaymentEvery':1,'repaymentFrequencyType':2,'interestRatePerPeriod':1,'interestRateFrequencyType':2,'amortizationType':1,'interestType':0,'interestCalculationPeriodType':0,'transactionProcessingStrategyCode':'credesal-accrued-interest-first-strategy','accountingRule':3,'locale':'en','isInterestRecalculationEnabled':False,'delinquencyBucketId':ids['bucket'],'loanScheduleType':'CUMULATIVE','loanScheduleProcessingType':'HORIZONTAL','daysInYearType':1,'daysInMonthType':1,'fundSourceAccountId':ids['cashGl'],'loanPortfolioAccountId':ids['sourceGl'],'transfersInSuspenseAccountId':ids['sourceGl'],'receivableInterestAccountId':ids['sourceGl'],'receivableFeeAccountId':ids['sourceGl'],'receivablePenaltyAccountId':ids['sourceGl'],'overpaymentLiabilityAccountId':choose('liability')}
 for k in ['interestOnLoan','incomeFromFee','incomeFromPenalty','incomeFromRecovery','incomeFromChargeOffInterest','incomeFromChargeOffFees','incomeFromChargeOffPenalty','incomeFromGoodwillCreditInterest','incomeFromGoodwillCreditFees','incomeFromGoodwillCreditPenalty']:p[k+'AccountId']=choose('income')
 for k in ['writeOff','goodwillCredit','chargeOffExpense','chargeOffFraudExpense']:p[k+'AccountId']=choose('expense')
 make('product','/loanproducts',p)
p=x['product']
config=api(f'/loanproducts/{p}/balloon-configuration');api(f'/loanproducts/{p}/balloon-configuration',{'version':config.get('version'),'enabled':True,'receivableAccountId':ids['cxcGl'],'maximumExtensionDays':90},'PUT')
for key,amount,penalty in [('fee',5,False),('penalty',10,True)]:
 make(key,'/charges',{'name':'Synthetic balloon '+key,'amount':amount,'currencyCode':'USD','chargeAppliesTo':1,'chargeTimeType':2,'chargeCalculationType':1,'chargePaymentMode':0,'penalty':penalty,'active':True,'locale':'en'})
loan=make('loan','/loans',{'clientId':ids['client'],'productId':p,'loanType':'individual','principal':1000,'loanTermFrequency':4,'loanTermFrequencyType':2,'numberOfRepayments':4,'repaymentEvery':1,'repaymentFrequencyType':2,'interestRatePerPeriod':1,'amortizationType':1,'interestType':0,'interestCalculationPeriodType':0,'transactionProcessingStrategyCode':'credesal-accrued-interest-first-strategy','expectedDisbursementDate':'2026-10-01','submittedOnDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en','charges':[{'chargeId':x['fee'],'amount':5,'dueDate':'2026-11-01'},{'chargeId':x['penalty'],'amount':10,'dueDate':'2026-11-01'}]})
if 'disbursed' not in x:
 api(f'/loans/{loan}?command=approve',{'approvedOnDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'})
 api(f'/loans/{loan}?command=disburse',{'actualDisbursementDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'});x['disbursed']=True;save()
date('BUSINESS_DATE','2026-11-24');date('COB_DATE','2026-11-23')
result=api('/jobs/LOAN_COB/inline',{'loanIds':[loan]});artifact('before-execution',result)
available=api(f'/loans/{loan}/balloons');artifact('before',available)
print('COB completed. Eligibility',available['blockers'],'Recognized overdue',available['availableOverdue'])
if 'operation' not in x:
 request={'name':'Synthetic four-component relief','reason':'Synthetic COB integration test','repaymentSource':'Synthetic seasonal proceeds','dueDate':'2027-03-01','components':available['availableOverdue']}
 quote=api(f'/loans/{loan}/balloons/quote',request);artifact('quote',quote);request['quoteHash']=quote['quoteHash']
 operation=api(f'/loans/{loan}/balloons',request);x['operation']=operation['id'];save()
 operation=api(f'/loans/{loan}/balloons/{x["operation"]}?command=validate',{'quoteHash':operation['quoteHash'],'idempotencyKey':'synthetic-cob-'+str(operation['id'])},actor='balloon_checker');artifact('executed',operation)
print('COB balloon created',x)
