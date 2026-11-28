#!/usr/bin/env python3
"""Verify balloon report semantics in a fresh, private PostgreSQL cluster; never uses an existing database."""
from pathlib import Path
import os
import random
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT=Path(__file__).resolve().parents[1]
BIN=Path(os.environ.get('BALLOON_POSTGRES_BIN', '/Applications/Postgres.app/Contents/Versions/14/bin'))
DDL='''
CREATE TABLE m_loan(id BIGINT PRIMARY KEY, disbursedon_date DATE,last_closed_business_date DATE,
 principal_repaid_derived NUMERIC,principal_outstanding_derived NUMERIC,interest_repaid_derived NUMERIC,fee_charges_outstanding_derived NUMERIC);
CREATE TABLE m_loan_repayment_schedule(id BIGINT PRIMARY KEY,loan_id BIGINT,installment INT,fromdate DATE,duedate DATE,
 principal_amount NUMERIC,principal_completed_derived NUMERIC DEFAULT 0,principal_writtenoff_derived NUMERIC DEFAULT 0,
 interest_amount NUMERIC,interest_completed_derived NUMERIC DEFAULT 0,interest_waived_derived NUMERIC DEFAULT 0,interest_writtenoff_derived NUMERIC DEFAULT 0,
 fee_charges_amount NUMERIC DEFAULT 0,fee_charges_completed_derived NUMERIC DEFAULT 0,
 penalty_charges_amount NUMERIC DEFAULT 0,penalty_charges_completed_derived NUMERIC DEFAULT 0,
 migration_metric_baseline BOOLEAN DEFAULT FALSE,balloon_operation_id BIGINT);
CREATE TABLE m_loan_transaction(loan_id BIGINT,transaction_date DATE,reversed_on_date DATE);
CREATE TABLE m_charge(id BIGINT PRIMARY KEY,charge_calculation_enum INT,name TEXT);
CREATE TABLE m_loan_charge(id BIGINT PRIMARY KEY,loan_id BIGINT,charge_id BIGINT,is_active BOOLEAN,is_penalty BOOLEAN,
 charge_time_enum INT,due_for_collection_as_of_date DATE,amount_outstanding_derived NUMERIC,amount_paid_derived NUMERIC,balloon_deferred_amount NUMERIC DEFAULT 0);
CREATE TABLE m_loan_installment_charge(loan_charge_id BIGINT,loan_schedule_id BIGINT,amount_outstanding_derived NUMERIC,balloon_deferred_amount NUMERIC DEFAULT 0);
CREATE TABLE m_loan_balloon_operation(id BIGINT PRIMARY KEY,loan_id BIGINT,status TEXT,effective_date DATE,due_date DATE,
 last_modified_on_utc TIMESTAMPTZ,charge_portions_json TEXT);
'''
FIXTURE='''
INSERT INTO m_loan VALUES(1,'2026-10-01','2026-11-23',0,1000,0,5);
INSERT INTO m_loan_repayment_schedule(id,loan_id,installment,fromdate,duedate,principal_amount,interest_amount)
 VALUES(1,1,1,'2026-09-01','2026-10-01',0,0),(2,1,2,'2026-11-01','2026-12-01',800,0);
INSERT INTO m_loan_repayment_schedule(id,loan_id,installment,fromdate,duedate,principal_amount,interest_amount,fee_charges_amount,penalty_charges_amount,balloon_operation_id)
 VALUES(3,1,3,'2026-11-24','2027-01-01',200,30,5,10,7);
INSERT INTO m_charge VALUES(1,8,'Synthetic insurance'),(2,1,'Synthetic mora');
INSERT INTO m_loan_charge VALUES(11,1,1,true,false,2,'2026-10-01',5,0,5),(12,1,2,true,true,2,'2026-10-01',10,0,10);
INSERT INTO m_loan_balloon_operation VALUES(7,1,'EXECUTED','2026-11-24','2027-01-01','2026-11-24T12:00:00Z',
 '[{"chargeId":11,"amount":5,"penalty":false},{"chargeId":12,"amount":10,"penalty":true}]');
DO $$ DECLARE x RECORD; BEGIN
 SELECT * INTO x FROM credesal_native_loan_metrics(1,'2026-11-24');
 IF NOT x.projection_available OR x.outstanding_principal<>1000 OR x.due_principal<>0 OR x.accrued_interest<>30
    OR x.mora<>0 OR x.insurance_owed<>0 OR x.future_insurance<>5 OR x.scheduled_fee_outstanding<>5 THEN
   RAISE EXCEPTION 'Creation conservation, recognized interest or deferred-charge aging failed: %',row_to_json(x); END IF;
 SELECT * INTO x FROM credesal_native_loan_metrics(1,'2026-11-23');
 IF x.projection_available OR x.outstanding_principal IS NOT NULL THEN RAISE EXCEPTION 'Historical current-state projection was incorrectly presented as available'; END IF;
 SELECT * INTO x FROM credesal_native_loan_metrics(1,'2027-01-02');
 IF x.due_principal<>1000 OR x.mora<>10 OR x.insurance_owed<>5 OR x.future_insurance<>0 THEN
   RAISE EXCEPTION 'Balloon maturity aging failed: %',row_to_json(x); END IF;
END $$;
-- A real 100 collection pays 10 penalty, 5 fee, 30 interest and 55 principal.
UPDATE m_loan SET principal_repaid_derived=55,principal_outstanding_derived=945,interest_repaid_derived=30,fee_charges_outstanding_derived=0;
UPDATE m_loan_repayment_schedule SET principal_completed_derived=55,interest_completed_derived=30,
 fee_charges_completed_derived=5,penalty_charges_completed_derived=10 WHERE id=3;
UPDATE m_loan_charge SET amount_paid_derived=amount_outstanding_derived,amount_outstanding_derived=0,balloon_deferred_amount=0;
INSERT INTO m_loan_transaction VALUES(1,'2026-11-25',NULL);
DO $$ DECLARE x RECORD; BEGIN
 SELECT * INTO x FROM credesal_native_loan_metrics(1,'2026-11-25');
 IF x.outstanding_principal<>945 OR x.paid_principal<>55 OR x.accrued_interest<>0 OR x.future_insurance<>0
   OR x.insurance_owed<>0 OR x.mora<>0 OR x.scheduled_fee_outstanding<>0 THEN
   RAISE EXCEPTION 'Partial balloon collection duplicated debt or earned income: %',row_to_json(x); END IF;
END $$;
SELECT 'Balloon report creation, historical availability, maturity and partial collection checks passed.';
'''

def run(command,**kwargs):
 return subprocess.run([str(x) for x in command],check=True,text=True,capture_output=True,**kwargs)

def main():
 if not (BIN/'initdb').exists(): raise SystemExit('Local PostgreSQL binaries are required; no existing database is used as a fallback.')
 reference=ROOT/'fineract-provider/src/main/resources/db/changelog/tenant/parts/0438_native_loan_report_metrics.xml'
 text=reference.read_text();start=text.index('CREATE OR REPLACE FUNCTION credesal_currency_amount');end=text.index('$money$;',start)+len('$money$;')
 money=text[start:end]
 migration=ROOT/'fineract-provider/src/main/resources/db/changelog/tenant/parts/0450_balloon_native_report_metrics.xml'
 sql=next(n.text for n in ET.parse(migration).iter() if n.tag.endswith('sql'))
 env={k:v for k,v in os.environ.items() if not k.startswith('PG')}
 with tempfile.TemporaryDirectory(prefix='credesal-balloon-sql-',dir='/tmp') as temporary:
  directory=Path(temporary);data=directory/'data';socket=directory/'socket';socket.mkdir(mode=0o700)
  port=random.randrange(25000,35000)
  run([BIN/'initdb','-D',data,'--auth=trust','--username=balloon_test','--encoding=UTF8','--no-locale'],env=env)
  started=False
  try:
   run([BIN/'pg_ctl','-D',data,'-l',directory/'server.log','-o',f"-h '' -k {socket} -p {port}",'-w','start'],env=env);started=True
   connection={**env,'PGHOST':str(socket),'PGPORT':str(port),'PGUSER':'balloon_test','PGDATABASE':'postgres'}
   result=run([BIN/'psql','-X','-v','ON_ERROR_STOP=1','--quiet'],input=DDL+'\n'+money+'\n'+sql+'\n'+FIXTURE,env=connection)
   print(result.stdout.strip())
  finally:
   if started: run([BIN/'pg_ctl','-D',data,'-m','fast','-w','stop'],env=env)
 print('Private PostgreSQL cluster stopped and removed; existing databases were never contacted.')
if __name__=='__main__':
 try:main()
 except subprocess.CalledProcessError as error:
  print(error.stderr)
  raise SystemExit(error.returncode)
