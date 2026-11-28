from api_test import *
checkpoint=base/'lifecycle-ids.json'
ids=json.loads(checkpoint.read_text()) if checkpoint.exists() else {}
def save():checkpoint.write_text(json.dumps(ids,indent=2))
def make(key,path,body):
 if key not in ids:ids[key]=api(path,body)['resourceId'];save()
 return ids[key]
api('/configurations/44',{'enabled':True},'PUT')
for i in [7,8]:api('/configurations/'+str(i),{'enabled':True},'PUT')
api('/businessdate',{'type':'COB_DATE','date':'2026-09-30','dateFormat':'yyyy-MM-dd','locale':'en'})
api('/businessdate',{'type':'BUSINESS_DATE','date':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'})
r=make('range','/delinquency/ranges',{'classification':'Synthetic overdue','minimumAgeDays':1,'maximumAgeDays':9999,'locale':'en'})
b=make('bucket','/delinquency/buckets',{'name':'Synthetic balloon bucket','ranges':[r]})
t=json.loads((base/'seed-loanproducts-template.json').read_text())
a=t['accountingMappingOptions'];chosen={}
for key in ['asset','income','expense','liability']:
 chosen[key]=[x['id'] for x in a[key+'AccountOptions'] if x.get('usage',{}).get('id')==1 and not x['disabled']]
ids['sourceGl']=chosen['asset'][0];ids['cashGl']=chosen['asset'][1];ids['cxcGl']=chosen['asset'][2];save()
product={'name':'Synthetic Balloon Lifecycle','shortName':'BLNT','currencyCode':'USD','digitsAfterDecimal':2,'inMultiplesOf':0,'principal':1000,
 'numberOfRepayments':4,'repaymentEvery':1,'repaymentFrequencyType':2,'interestRatePerPeriod':0,'interestRateFrequencyType':2,'amortizationType':1,'interestType':0,'interestCalculationPeriodType':0,
 'transactionProcessingStrategyCode':'credesal-penalties-fees-interest-principal-strategy','accountingRule':3,'locale':'en','isInterestRecalculationEnabled':False,'delinquencyBucketId':b,
 'loanScheduleType':'CUMULATIVE','loanScheduleProcessingType':'HORIZONTAL','daysInYearType':1,'daysInMonthType':1,'fundSourceAccountId':ids['cashGl'],'loanPortfolioAccountId':ids['sourceGl'],'transfersInSuspenseAccountId':ids['sourceGl'],
 'receivableInterestAccountId':ids['sourceGl'],'receivableFeeAccountId':ids['sourceGl'],'receivablePenaltyAccountId':ids['sourceGl'],'overpaymentLiabilityAccountId':chosen['liability'][0]}
for key in ['interestOnLoan','incomeFromFee','incomeFromPenalty','incomeFromRecovery','incomeFromChargeOffInterest','incomeFromChargeOffFees','incomeFromChargeOffPenalty','incomeFromGoodwillCreditInterest','incomeFromGoodwillCreditFees','incomeFromGoodwillCreditPenalty']:product[key+'AccountId']=chosen['income'][0]
for key in ['writeOff','goodwillCredit','chargeOffExpense','chargeOffFraudExpense']:product[key+'AccountId']=chosen['expense'][0]
p=make('product','/loanproducts',product)
c=api(f'/loanproducts/{p}/balloon-configuration');api(f'/loanproducts/{p}/balloon-configuration',{'version':c.get('version'),'enabled':True,'receivableAccountId':ids['cxcGl'],'maximumExtensionDays':90},'PUT')
client=make('client','/clients',{'officeId':1,'legalFormId':1,'firstname':'Synthetic','lastname':'Balloon','active':True,'activationDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'})
loan=make('loan','/loans',{'clientId':client,'productId':p,'loanType':'individual','principal':1000,'loanTermFrequency':4,'loanTermFrequencyType':2,'numberOfRepayments':4,'repaymentEvery':1,'repaymentFrequencyType':2,'interestRatePerPeriod':0,'amortizationType':1,'interestType':0,'interestCalculationPeriodType':0,'transactionProcessingStrategyCode':product['transactionProcessingStrategyCode'],'expectedDisbursementDate':'2026-10-01','submittedOnDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'})
if 'approved' not in ids:api(f'/loans/{loan}?command=approve',{'approvedOnDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'});ids['approved']=True;save()
if 'disbursed' not in ids:api(f'/loans/{loan}?command=disburse',{'actualDisbursementDate':'2026-10-01','dateFormat':'yyyy-MM-dd','locale':'en'});ids['disbursed']=True;save()
if 'checker' not in ids:
 ids['checker']=api('/users',{'username':'balloon_checker','firstname':'Synthetic','lastname':'Validator','email':'balloon-checker@example.invalid','officeId':1,'roles':[1],'password':'TestBalon7!Ab','repeatPassword':'TestBalon7!Ab','sendPasswordToEmail':False,'passwordNeverExpires':True})['resourceId'];save()
api('/businessdate',{'type':'BUSINESS_DATE','date':'2026-11-24','dateFormat':'yyyy-MM-dd','locale':'en'})
d=api(f'/loans/{loan}/balloons');print('Eligibility',d['blockers'],'Available',d['availableOverdue']); (base/'lifecycle-loan-before.json').write_text(json.dumps(d,indent=2))
print('Synthetic lifecycle IDs',ids)
