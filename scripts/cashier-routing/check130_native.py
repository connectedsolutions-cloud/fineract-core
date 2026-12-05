from pathlib import Path
import ast,sys,json,datetime,hashlib,traceback,shutil
import argparse
runner_parser=argparse.ArgumentParser(description='Check130 valid native configuration acceptance; synthetic local sandbox only.')
runner_parser.add_argument('--confirm-local-sandbox',action='store_true',required=True)
runner_parser.add_argument('--output-dir',type=Path,required=True)
runner_args=runner_parser.parse_args()
ROOT=Path(__file__).resolve().parents[2]
OUT=runner_args.output_dir.resolve()
if (OUT/'matrix.json').exists():raise FileExistsError('Preserve existing evidence; use a new output directory')
OUT.mkdir(parents=True,exist_ok=True)
sys.argv=['native_acceptance.py','--confirm-local-sandbox','--output-dir',str(OUT)]
source=(ROOT/'scripts/cashier-routing/native_acceptance.py').read_text();tree=ast.parse(source)
# Reuse reviewed fixture/API/read-only helpers; do not execute its broad acceptance workflow.
tree.body=[n for n in tree.body if not isinstance(n,(ast.Try,ast.Raise))]
for n in tree.body:
 if isinstance(n,ast.FunctionDef) and n.name=='setup':
  cut=next(i for i,st in enumerate(n.body) if isinstance(st,ast.Assign) and any(isinstance(t,ast.Name) and t.id=='common' for t in st.targets));n.body=n.body[:cut]
# Use a valid noncash BANK_TRANSFER method, not the earlier conflicting cash flag.
for n in ast.walk(tree):
 if isinstance(n,ast.Dict):
  values={k.value:i for i,k in enumerate(n.keys) if isinstance(k,ast.Constant) and isinstance(k.value,str)}
  if 'description' in values and isinstance(n.values[values['description']],ast.Constant) and n.values[values['description']].value=='Synthetic mapped bank method deliberately flagged cash':
   n.values[values['description']]=ast.Constant('Synthetic noncash bank method for native configuration acceptance');n.values[values['isCashPayment']]=ast.Constant(False)
ns={'__file__':str(ROOT/'scripts/cashier-routing/native_acceptance.py'),'__name__':'c130_native_helpers'};exec(compile(ast.fix_missing_locations(tree),str(ROOT/'scripts/cashier-routing/native_acceptance.py'),'exec'),ns)
api=ns['api'];db=ns['db'];scalar=ns['scalar'];loc=ns['loc'];today=ns['today'];D=ns['Decimal'];report={'observedAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'scope':'Synthetic local sandbox native API acceptance; read-only SQL observations. Product overrides only on owned synthetic product. No tenant reset, production, sync or COB.','cases':{},'configurations':{},'failures':[],'harness':'Reused reviewed fixture helpers without broad workflow; bank method is noncash.'}
def save():
 (OUT/'matrix.json').write_text(json.dumps(report,indent=2,default=str)+'\n')
def check(name,fn):
 print('RUN',name,flush=True)
 try:r=fn();report['cases'][name]={'result':'passed','observations':r};print('PASS',name,flush=True)
 except Exception as e:db.rollback();report['cases'][name]={'result':'failed','error':str(e)};report['failures'].append(name);traceback.print_exc();print('FAIL',name,str(e),flush=True)
 save()
def counts(a):return scalar('SELECT count(*) FROM m_savings_account_transaction WHERE savings_account_id=%s',(a,))
def balance(a):return scalar('SELECT account_balance_derived FROM m_savings_account WHERE id=%s',(a,))
def inspect(txid):
 r=db.execute('SELECT t.id,t.savings_account_id,t.transaction_type_enum,t.amount,t.payment_detail_id,t.cashier_routing_evaluated,t.cashier_id,t.internal_settlement,t.funding_source_gl_account_id,t.funding_bank_account_id,t.cashier_original_transaction_id,t.is_reversed,p.is_cash_payment,p.code_name FROM m_savings_account_transaction t LEFT JOIN m_payment_detail d ON d.id=t.payment_detail_id LEFT JOIN m_payment_type p ON p.id=d.payment_type_id WHERE t.id=%s',(txid,)).fetchone();assert r and r['payment_detail_id']
 j=db.execute('SELECT account_id AS gl_account_id,type_enum,amount FROM acc_gl_journal_entry WHERE savings_transaction_id=%s ORDER BY id',(txid,)).fetchall();assert j or r['transaction_type_enum']==6;debits=sum(x['amount'] for x in j if x['type_enum']==2);credits=sum(x['amount'] for x in j if x['type_enum']==1);assert debits==credits and (debits>0 or r['transaction_type_enum']==6)
 custody=db.execute('SELECT cashier_id,session_staff_id,confirmed_by_user_id,confirmed_by_other_operator,instrument,direction,amount FROM m_savings_cashier_movement WHERE transaction_id=%s',(txid,)).fetchall()
 links=db.execute("SELECT l.entity_id,m.id,ml.bank_account_id,ml.direction,ml.amount FROM m_treasury_movement_link l JOIN m_treasury_movement m ON m.id=l.movement_id JOIN m_treasury_movement_line ml ON ml.movement_id=m.id WHERE l.link_type='savings_transaction' AND l.entity_id=%s",(txid,)).fetchall()
 return {'transaction':dict(r),'journal':[dict(x) for x in j],'custody':[dict(x) for x in custody],'bankLinks':[dict(x) for x in links]}
def book_assert(txid,expected_method):
 x=inspect(txid);r=x['transaction'];assert r['cashier_routing_evaluated'] and r['cashier_id'] is None and not x['custody'] and not x['bankLinks'];assert scalar('SELECT payment_type_id FROM m_payment_detail WHERE id=%s',(r['payment_detail_id'],))==expected_method;return x
try:
 # Reachability and tenant identity precede any fixture creation.
 report['businessDate']=api('businessdate');report['database']=dict(db.execute("SELECT current_database() AS database,current_setting('transaction_read_only') AS read_only,(SELECT oid FROM pg_database WHERE datname=current_database()) AS database_oid").fetchone());assert report['database']['database']=='fineract_sandbox' and report['database']['read_only']=='on';save()
 ns['setup']();ids=ns['ids'];bank=ns['bank_method'];cash=ns['cash'];internal=ns['internal'];yesterday=ns['yesterday'];tag=ns['tag'];report['cohort']=tag;report['ids']=ids;report['configurations']['paymentMethods']=[dict(x) for x in db.execute('SELECT id,code_name,is_cash_payment FROM m_payment_type WHERE id=ANY(%s)',([cash,bank,internal],))];assert next(x for x in report['configurations']['paymentMethods'] if x['id']==bank)['is_cash_payment'] is False
 # All six generated defaults are explicitly book-only on the owned product.
 ops=['INTEREST_POSTING','WITHDRAWAL_FEE','ANNUAL_FEE','WAIVE_CHARGES','PAY_CHARGE','OVERDRAFT_INTEREST']
 for op in ops:ns['setdefault'](op,internal,ids['product'])
 report['configurations']['generatedDefaults']={'product':ids['product'],'operations':ops,'method':internal};report['configurations']['productMappings']=[dict(x) for x in db.execute('SELECT financial_account_type,payment_type,gl_account_id FROM acc_product_mapping WHERE product_id=%s AND product_type=2',(ids['product'],))];save()
 def interest(method=internal):
  ns['setdefault']('INTEREST_POSTING',method,ids['product']);a=ns['new_account'](date=yesterday);ns['transact'](a,'deposit',1000,method=bank,date=yesterday);before=ns['state']()[0];prior=balance(a);api(f'savingsaccounts/{a}/transactions?command=postInterestAsOn',{'transactionDate':today,'isPostInterestAsOn':True,**loc},actor='cashier');r=ns['latest'](a,3);x=book_assert(r['id'],method);assert ns['state']()[0]==before and balance(a)==prior+r['amount'];ns['setdefault']('INTEREST_POSTING',internal,ids['product']);return a,x
 report['accounts']={}
 def generated_interest():
  a,x=interest();report['accounts']['interest']=a;return x
 check('noncash_generated_interest',generated_interest)
 def banklabel_book():
  a,x=interest(bank);return {'classification':'Native interest is savings bookkeeping; noncash bank-labelled method does not make its unused funding mapping a bank payout.','observation':x}
 check('noncash_bank_method_on_book_interest',banklabel_book)
 # Actual bank settlement uses applicable native withdrawal funding role.
 def deliver(method,label,actor='cashier',selected=False):
  a,x=interest();before=ns['state']()[0];prior=balance(a);amount=x['transaction']['amount'];payload={'transactionDate':today,'transactionAmount':str(amount),'paymentTypeId':method,**loc}
  if selected:payload['cashierId']=ids['cashier']
  api(f'savingsaccounts/{a}/transactions?command=withdrawal',payload,actor=actor);r=ns['latest'](a,2);out=inspect(r['id']);assert balance(a)==prior-amount
  if label=='bank':
   assert not out['custody'] and out['transaction']['funding_bank_account_id']==ids['bank'] and out['bankLinks'];assert all(z['bank_account_id']==ids['bank'] and z['direction']=='credit' for z in out['bankLinks']);assert ns['state']()[0]==before;assert any(z['gl_account_id']==ids['bank_gl'] and z['type_enum']==1 and z['amount']==amount for z in out['journal'])
  else:
   c=ns['snapshot'](r['id'],actor,instrument='CHEQUE' if label=='cheque' else 'CASH',direction='OUT');assert not out['bankLinks'];assert ns['state']()[0]==before-(amount if label=='cash' else 0);assert any(z['gl_account_id']==(ids['cheque_gl'] if label=='cheque' else ids['source_gl']) and z['type_enum']==1 and z['amount']==amount for z in out['journal'])
  return {'interest':x,'delivery':out,'cashBefore':before,'cashAfter':ns['state']()[0]}
 check('native_bank_delivery_after_book_interest',lambda:deliver(bank,'bank'))
 check('native_cash_delivery_own_session',lambda:deliver(cash,'cash'))
 check('native_cash_delivery_delegated_session',lambda:deliver(cash,'cash','delegate',True))
 # Cheque is configured as noncash with a recognized cheque instrument name.
 cheque=ns['make']('cheque_method','paymenttypes',{'name':'Cheque','description':tag+' synthetic cheque','isCashPayment':False,'position':98})
 ids['cheque_gl']=ns['newgl']('cheque_clearing')
 api(f"savingsproducts/{ids['product']}",{'paymentChannelToFundSourceMappings':[{'paymentTypeId':bank,'fundSourceAccountId':ids['bank_gl']},{'paymentTypeId':cheque,'fundSourceAccountId':ids['cheque_gl']}],'locale':'en'},'PUT')
 check('native_cheque_delivery',lambda:deliver(cheque,'cheque','delegate',True))
 def undo_source():
  a,x=interest();before=ns['state']()[0];ns['transact'](a,'withdrawal',1,method=cash,actor='cashier');r=ns['latest'](a,2);api(f"savingsaccounts/{a}/transactions/{r['id']}?command=undo",{},actor='delegate');out=inspect(r['id']);assert out['transaction']['is_reversed'] and ns['state']()[0]==before;return out
 check('cash_delivery_undo_original_session',undo_source)
 def transfer():
  a,x=interest();b=ns['new_account']();before=ns['state']()[0];api('accounttransfers',{'fromOfficeId':ids['office'],'fromClientId':ids['client'],'fromAccountType':2,'fromAccountId':a,'toOfficeId':ids['office'],'toClientId':ids['client'],'toAccountType':2,'toAccountId':b,'transferDate':today,'transferAmount':'1','transferDescription':tag+' internal',**loc},actor='cashier');rows=[ns['latest'](a,2),ns['latest'](b,1)];out=[inspect(r['id']) for r in rows];assert all(z['transaction']['internal_settlement'] and not z['custody'] and not z['bankLinks'] for z in out);assert ns['state']()[0]==before;return out
 check('internal_transfer_after_book_interest',transfer)
 def repost():
  a,x=interest();before=ns['state']()[0];n=counts(a);api(f'savingsaccounts/{a}/transactions?command=postInterestAsOn',{'transactionDate':today,'isPostInterestAsOn':True,**loc},actor='delegate');assert counts(a)==n and ns['state']()[0]==before;return {'originalTransaction':x['transaction']['id'],'transactionCountUnchanged':True}
 check('same_interest_repost_no_duplicate',repost)

 def fee_definition(time_type):
  return ns['make']('fee_def_'+str(len(ids)),'charges',{'name':tag+'Fee'+str(len(ids)),'amount':5,'currencyCode':'USD','chargeAppliesTo':2,'chargeTimeType':time_type,'chargeCalculationType':1,'chargePaymentMode':0,'penalty':False,'active':True,'incomeAccountId':ns['report']['gls'][4],'locale':'en',**({'feeOnMonthDay':today[5:],'monthDayFormat':'MM-dd'} if time_type==6 else {})})
 def attach(a,time_type):
  d=fee_definition(time_type);body={'chargeId':d,'amount':5,**loc}
  if time_type==2:body['dueDate']=today
  if time_type==6:body.update(feeOnMonthDay=today[5:],monthDayFormat='MM-dd')
  return ns['make']('fee_'+str(len(ids)),f'savingsaccounts/{a}/charges',body)
 def charge_case(waive=False,annual=False):
  a=ns['new_account']();ns['transact'](a,'deposit',100,method=bank);cid=attach(a,6 if annual else 2);before=ns['state']()[0];prior=balance(a)
  api(f'savingsaccounts/{a}/charges/{cid}?command='+('waive' if waive else 'paycharge'),{} if waive else {'amount':5,'dueDate':today,**loc},actor='cashier')
  r=ns['latest'](a,6 if waive else 5 if annual else 7);x=book_assert(r['id'],internal);assert ns['state']()[0]==before;assert balance(a)==prior if waive else balance(a)==prior-5
  return {'event':x,'balanceBefore':prior,'balanceAfter':balance(a)}
 check('noncash_generated_paid_charge',lambda:charge_case())
 check('noncash_generated_charge_waiver',lambda:charge_case(waive=True))
 check('noncash_generated_annual_fee',lambda:charge_case(annual=True))
 def withdrawal_fee():
  a=ns['new_account']();ns['transact'](a,'deposit',100,method=bank);attach(a,5);before=ns['state']()[0];prior=balance(a);ns['transact'](a,'withdrawal',1,method=cash,actor='cashier');r=ns['latest'](a,4);x=book_assert(r['id'],internal);assert ns['state']()[0]==before-1 and balance(a)==prior-6;return x
 check('noncash_withdrawal_fee_does_not_collect_again',withdrawal_fee)
 def overdraft_interest():
  odgl=ns['newgl']('overdraft_receivable');ids['overdraft_gl']=odgl
  api(f"savingsproducts/{ids['product']}",{'allowOverdraft':True,'overdraftLimit':1000,'nominalAnnualInterestRateOverdraft':12,'minOverdraftForInterestCalculation':1,'overdraftPortfolioControlId':odgl,'paymentChannelToFundSourceMappings':[{'paymentTypeId':bank,'fundSourceAccountId':ids['bank_gl']},{'paymentTypeId':cheque,'fundSourceAccountId':ids['cheque_gl']},{'paymentTypeId':internal,'fundSourceAccountId':odgl}],'locale':'en'},'PUT')
  a=ns['new_account'](date=yesterday);bankBefore=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));ns['transact'](a,'withdrawal',100,method=bank,date=yesterday);w=ns['latest'](a,2);wp=inspect(w['id']);assert len(wp['bankLinks'])==1 and not wp['custody'] and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==bankBefore-100;before=ns['state']()[0];prior=balance(a);api(f'savingsaccounts/{a}/transactions?command=postInterestAsOn',{'transactionDate':today,'isPostInterestAsOn':True,**loc},actor='cashier');r=ns['latest'](a,17);x=book_assert(r['id'],internal);assert ns['state']()[0]==before and balance(a)==prior-r['amount'];assert any(z['gl_account_id']==odgl and z['type_enum']==2 for z in x['journal']);return {'configuration':'Noncash internal method maps its applicable reference role to overdraft receivable, not physical till/bank.','event':x}
 check('noncash_overdraft_interest_with_receivable_mapping',overdraft_interest)


 def bank_undo_mapping():
  a,x=interest();prior=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));other=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank2'],));before=ns['state']()[0];ns['transact'](a,'withdrawal',1,method=bank);r=ns['latest'](a,2)
  api(f"savingsproducts/{ids['product']}",{'paymentChannelToFundSourceMappings':[{'paymentTypeId':bank,'fundSourceAccountId':ids['bank2_gl']},{'paymentTypeId':cheque,'fundSourceAccountId':ids['cheque_gl']},{'paymentTypeId':internal,'fundSourceAccountId':ids['overdraft_gl']}],'locale':'en'},'PUT')
  try:
   api(f"savingsaccounts/{a}/transactions/{r['id']}?command=undo",{},actor='delegate');out=inspect(r['id']);assert out['transaction']['is_reversed'] and out['transaction']['funding_bank_account_id']==ids['bank'];assert scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==prior and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank2'],))==other and ns['state']()[0]==before;return out
  finally:api(f"savingsproducts/{ids['product']}",{'paymentChannelToFundSourceMappings':[{'paymentTypeId':bank,'fundSourceAccountId':ids['bank_gl']},{'paymentTypeId':cheque,'fundSourceAccountId':ids['cheque_gl']},{'paymentTypeId':internal,'fundSourceAccountId':ids['overdraft_gl']}],'locale':'en'},'PUT')
 check('bank_delivery_undo_keeps_original_after_mapping_change',bank_undo_mapping)
 def recalc():
  a,x=interest();original=x['transaction'];cashBefore=ns['state']()[0];bankBefore=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));ns['setdefault']('INTEREST_POSTING',bank,ids['product'])
  try:
   ns['transact'](a,'deposit',100,method=bank,date=yesterday,actor='delegate');api(f'savingsaccounts/{a}/transactions?command=postInterestAsOn',{'transactionDate':today,'isPostInterestAsOn':True,**loc},actor='delegate');new=ns['latest'](a,3);out=book_assert(new['id'],internal if new['id']==original['id'] else bank);assert new['amount']>=original['amount'];assert (new['id']==original['id']) or scalar('SELECT is_reversed FROM m_savings_account_transaction WHERE id=%s',(original['id'],));assert ns['state']()[0]==cashBefore and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==bankBefore+100;return {'originalBookPosting':original,'replacementBookPosting':out,'expectation':'Original native posting may remain unchanged; if replaced, new method is still noncash. No cashier acquired on actor/default change; only actual bank deposit changes bank custody. Amount-changing recalculation is not claimed when native retains original posting.'}
  finally:ns['setdefault']('INTEREST_POSTING',internal,ids['product'])
 check('noncash_interest_recalculation_after_default_and_actor_change',recalc)

 def overdraft_receipt_undo():
  a=report['cases']['noncash_overdraft_interest_with_receivable_mapping']['observations']['event']['transaction']['savings_account_id'];before=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));cashBefore=ns['state']()[0];ns['transact'](a,'deposit',30,method=bank,actor='cashier');r=ns['latest'](a,1);x=inspect(r['id']);assert len(x['bankLinks'])==1 and not x['custody'] and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==before+30;api(f"savingsaccounts/{a}/transactions/{r['id']}?command=undo",{},actor='delegate');assert scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==before and ns['state']()[0]==cashBefore;return x
 check('bank_receipt_reducing_overdraft_and_undo',overdraft_receipt_undo)
 def overdraft_payout_undo():
  a=report['cases']['noncash_overdraft_interest_with_receivable_mapping']['observations']['event']['transaction']['savings_account_id'];before=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],));cashBefore=ns['state']()[0];ns['transact'](a,'withdrawal',20,method=bank,actor='cashier');r=ns['latest'](a,2);x=inspect(r['id']);assert len(x['bankLinks'])==1 and not x['custody'] and scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==before-20;api(f"savingsaccounts/{a}/transactions/{r['id']}?command=undo",{},actor='delegate');assert scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(ids['bank'],))==before and ns['state']()[0]==cashBefore;return x
 check('bank_payout_extending_overdraft_and_undo',overdraft_payout_undo)

 def bank_reconciliation():
  result=[]
  for bid in [ids['bank'],ids['bank2']]:
   running=D('0');lines=db.execute('SELECT direction,amount,balance_after FROM m_treasury_movement_line WHERE bank_account_id=%s ORDER BY id',(bid,)).fetchall()
   for row in lines:running+=row['amount'] if row['direction']=='debit' else -row['amount'];assert running==row['balance_after']
   actual=scalar('SELECT balance FROM m_treasury_bank_account WHERE id=%s',(bid,));assert running==actual;gid=ids['bank_gl'] if bid==ids['bank'] else ids['bank2_gl'];glvalue=scalar('SELECT coalesce(sum(CASE WHEN type_enum=2 THEN amount ELSE -amount END),0) FROM acc_gl_journal_entry WHERE account_id=%s',(gid,));assert glvalue==actual;result.append({'bankId':bid,'runningAndFinalBalance':actual,'nativeGlBalance':glvalue,'lineCount':len(lines)})
  return result
 check('bank_running_final_and_gl_balances_reconcile',bank_reconciliation)

 report['cashAudit']=ns['state']()[2]
except Exception as e:
 report['fatalError']=str(e);traceback.print_exc()
finally:
 if ns['report']['ids'].get('product'):
  for op in ['INTEREST_POSTING','WITHDRAWAL_FEE','ANNUAL_FEE','WAIVE_CHARGES','PAY_CHARGE','OVERDRAFT_INTEREST']:
   try:ns['setdefault'](op,None,ns['report']['ids']['product'])
   except Exception as e:report.setdefault('cleanupErrors',[]).append('override '+op+': '+str(e))
 if ns['report']['ids'].get('temporaryOpeningMapping'):
  try:api('financialactivityaccounts/'+str(ns['report']['ids']['temporaryOpeningMapping']),method='DELETE');report['openingMappingRestored']=True
  except Exception as e:report.setdefault('cleanupErrors',[]).append('opening mapping: '+str(e))
 for uid in ns['users']:
  try:api(f'users/{uid}',method='DELETE')
  except Exception as e:report.setdefault('cleanupErrors',[]).append('user cleanup '+str(uid))
 report['temporaryUsersDisabled']=not report.get('cleanupErrors');report['completedAt']=datetime.datetime.now(datetime.timezone.utc).isoformat();report['result']='failed' if report.get('fatalError') or report['failures'] or report.get('cleanupErrors') else 'passed';save();db.close()
 print('RESULT',report['result'],str(OUT),flush=True)
raise SystemExit(0 if report['result']=='passed' else 1)
