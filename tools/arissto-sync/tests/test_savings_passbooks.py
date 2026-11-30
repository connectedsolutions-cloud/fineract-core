import json
import tempfile
import unittest
from contextlib import ExitStack
from copy import deepcopy
from datetime import date
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from arissto_sync import savings_passbooks as pb
from arissto_sync.config import ROOT
from arissto_sync.state import State
from arissto_sync.workflow_definitions import load_workflow, inspect_workflow, select_workflow_services
from arissto_sync.service_registry import load_registry


class PassbookTests(unittest.TestCase):
    def setUp(self):
        self.contract = pb.SavingsPassbookContract.load(ROOT / 'config/savings_passbooks.json')
        self.settings = SimpleNamespace(source=object(), target=SimpleNamespace(
            name='local', tenant='sandbox', fingerprint='target', pg_url='unused', api_user='test'))
        self.row = dict(company_id='001', branch_id='002', passbook_id='0000000001', account_branch_id='003',
                        account_id='0000000100', number='002', assigned_date=date(2023, 3, 14), status_raw=None,
                        type_raw='T', print_line=Decimal('29'), daily_close_id=None, account_type='001')
        with patch.object(pb, 'extract', return_value=[self.row]):
            self.source = pb.source_records(self.settings, '2026-10-30')
        self.key, self.value = next(iter(self.source.items()))
        self.snapshot = {'accounts': {self.value['accountKey']: {'id':12, 'status':300, 'deposit_type':100,
                                                              'enabled': True, 'numbering_code':'4V1'}}, 'books':[]}
        self.report = {'ready':True, 'schema_signature':'schema'}
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state = State(Path(self.tmp.name) / 'state.sqlite3')
        self.addCleanup(self.state.conn.close)
        self.state.set_accounting_source_through('2026-10-30')

    def patches(self):
        stack = ExitStack()
        stack.enter_context(patch.object(pb, 'inspect_savings_passbooks', return_value=self.report))
        stack.enter_context(patch.object(pb, 'source_records', return_value=self.source))
        stack.enter_context(patch.object(pb, 'target_snapshot', side_effect=lambda _: deepcopy(self.snapshot)))
        stack.enter_context(patch.object(pb, 'source_fingerprint', return_value='source'))
        return stack

    def book(self, value=None, **changes):
        value = value or self.value
        book = dict(pb.expected(value, 12), id=91, status_enum=0, active_savings_account_id=None,
                    import_status=100 if value['sourceStatusRaw']=='1' else 200 if value['sourceStatusRaw']=='0' else 0,
                    import_count=1)
        book.update(changes)
        return book

    def test_exact_composite_account_branch_and_null_status(self):
        self.assertEqual(self.key, 'AHO_LIBRETA|001|002|0000000001')
        self.assertEqual(self.value['accountKey'], 'AHO_CUENTA_AHORRO|001|003|0000000100')
        self.assertEqual(self.value['passbookNumber'], '002')
        self.assertEqual(self.value['sourcePrintLine'], '29')
        self.assertIsNone(self.value['sourceStatusRaw'])
        self.assertNotIn('nextLineInPage', self.value)
        self.assertIn('a.ID_SUCURSAL=b.ID_SUCURSAL_CUENTA', pb.SOURCE_SQL)

    def test_future_assignment_excluded_initially_and_included_in_delta_scope(self):
        row = dict(self.row, assigned_date=date(2026, 10, 31))
        with patch.object(pb, 'extract', return_value=[row]):
            self.assertEqual(pb.source_records(self.settings, '2026-10-30'), {})
            self.assertEqual(len(pb.source_records(self.settings, None)), 1)

    def test_bad_source_status_duplicates_and_dpf_are_quarantined(self):
        for changes, issue in [({'status_raw':'Y'}, 'unknown_source_status'),
                               ({'account_type':'003'}, 'non_vista_or_missing_source_account'),
                               ({'number':None}, 'invalid_passbook_number')]:
            with self.subTest(issue=issue), patch.object(pb, 'extract', return_value=[dict(self.row, **changes)]):
                self.assertEqual(next(iter(pb.source_records(self.settings, None).values()))['issue'], issue)
        with patch.object(pb, 'extract', return_value=[self.row, dict(self.row, passbook_id='2')]):
            self.assertTrue(all(v['issue']=='duplicate_source_passbook_number' for v in pb.source_records(self.settings,None).values()))
        with patch.object(pb, 'extract', return_value=[self.row, self.row]):
            self.assertRaisesRegex(RuntimeError, 'duplicate_source', pb.source_records, self.settings, None)

    def test_native_lifecycle_and_print_state_are_preserved_by_unchanged_detection(self):
        self.snapshot['books'] = [self.book(status_enum=400, next_page_number=3, next_line_in_page=2)]
        self.assertEqual(pb.disposition(self.value, self.snapshot), ('unchanged',91,None))
        self.snapshot['books'][0]['source_print_line'] = Decimal('28')
        self.assertEqual(pb.disposition(self.value, self.snapshot)[2], 'immutable_import_conflict')

    def test_target_number_and_active_collisions_fail_closed(self):
        self.snapshot['books'] = [self.book(source_external_id='another')]
        self.assertEqual(pb.disposition(self.value,self.snapshot)[2], 'target_passbook_number_conflict')
        value = dict(self.value, sourceStatusRaw='1')
        self.snapshot['books'] = [self.book(source_external_id='another',passbook_number='003',active_savings_account_id=12)]
        self.assertEqual(pb.disposition(value,self.snapshot)[2], 'target_active_passbook_conflict')

    def test_plan_contains_hashes_and_ids_but_no_payload_or_print_cursor(self):
        with self.patches():
            _, plan = pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
        self.assertEqual(plan['counts'], {'import':1})
        self.assertNotIn('passbookNumber', json.dumps(plan))
        self.assertEqual(plan['accounting_cutoff']['source_through_date'],'2026-10-30')
        self.assertEqual(plan['accounting_cutoff']['date'],'2026-10-31')
        self.assertNotIn('nextPageNumber', json.dumps(plan))

    def test_api_payload_and_interrupted_create_recovery(self):
        api = Mock()
        def imported(*args, **kwargs):
            self.snapshot['books'] = [self.book()]
            return {'resourceId':91}
        api.request.side_effect = imported
        with self.patches(), patch.object(pb,'FineractApi',return_value=api):
            plan_id,_ = pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            run_id,counts = pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id)
            self.assertEqual(counts, {'succeeded':1})
            self.assertTrue(pb.reconcile_savings_passbooks(self.settings,self.state,self.contract,run_id)['ok'])
            _, recovered = pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id)
            self.assertEqual(recovered, {'recovered':1})
            _, next_plan = pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            self.assertEqual(next_plan['counts'], {'unchanged':1})
        api.request.assert_called_once()
        payload = api.request.call_args.args[2]
        self.assertEqual(payload['passbookNumber'],'002')
        self.assertEqual(len(payload['idempotencyKey']), 50)
        self.assertEqual(api.request.call_args.kwargs['idempotency_key'], payload['idempotencyKey'])
        self.assertIsNone(payload['sourceStatusRaw'])
        self.assertEqual(payload['sourcePrintLine'],'29')
        self.assertNotIn('nextLineInPage', payload)
        self.assertNotIn('transactionIds', payload)

    def test_failed_only_retry_reconciles_complete_plan(self):
        second = dict(self.value, sourceExternalId='AHO_LIBRETA|001|002|2', passbookNumber='003',sourceHash='second')
        self.source[second['sourceExternalId']] = second
        api=Mock()
        def first_attempt(method,path,payload,**kwargs):
            if payload['passbookNumber']=='003':
                raise TimeoutError('sensitive response must not be persisted')
            self.snapshot['books'].append(self.book())
            return {'resourceId':91}
        api.request.side_effect=first_attempt
        with self.patches(), patch.object(pb,'FineractApi',return_value=api):
            plan_id,_=pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            run_id,counts=pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id)
            self.assertEqual(counts, {'succeeded':1,'failed':1})
            self.assertFalse(pb.reconcile_savings_passbooks(self.settings,self.state,self.contract,run_id)['ok'])
            self.assertNotIn('sensitive', self.state.run_items(run_id)[1]['error_code'])
            def retry(*args,**kwargs):
                self.snapshot['books'].append(self.book(second,id=92))
                return {'resourceId':92}
            api.request.side_effect=retry
            retried,_=pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id,only_keys={second['sourceExternalId']})
            self.assertTrue(pb.reconcile_savings_passbooks(self.settings,self.state,self.contract,retried)['ok'])
            self.assertEqual(api.request.call_count,3)

    def test_source_or_target_mapping_drift_is_not_written(self):
        with self.patches(), patch.object(pb,'FineractApi') as api:
            plan_id,_=pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            self.snapshot['accounts'][self.value['accountKey']]['id']=22
            _,counts=pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id)
            self.assertEqual(counts,{'failed':1})
            api.return_value.request.assert_not_called()

    def test_no_empty_retry_false_success_and_local_sandbox_guard(self):
        with self.patches(), patch.object(pb,'FineractApi'):
            plan_id,_=pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            run_id,_=pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id,only_keys=set())
            self.assertFalse(pb.reconcile_savings_passbooks(self.settings,self.state,self.contract,run_id)['ok'])
            self.settings.target.tenant='default'
            self.assertRaisesRegex(RuntimeError,'sandbox',pb.apply_savings_passbook_plan,self.settings,self.state,self.contract,plan_id)

    def test_bulk_snapshot_uses_two_queries_for_many_accounts(self):
        conn=Mock()
        conn.execute.return_value.fetchall.side_effect=[[
            (f'account-{i}',i,300,100,True,'4V1') for i in range(100)], []]
        with patch.object(pb,'postgres_connection') as pg:
            pg.return_value.__enter__.return_value=conn
            snapshot=pb.target_snapshot(self.settings)
        self.assertEqual(len(snapshot['accounts']),100)
        self.assertEqual(conn.execute.call_count,2)

    def test_cli_and_runtime_route_the_new_service_and_delta_scope(self):
        from arissto_sync.cli import parser
        from arissto_sync.service_runtime import ServiceRuntime
        for command in ('inspect','plan','status'):
            parsed = parser().parse_args([command, '--block', pb.BLOCK, '--target','local'])
            self.assertEqual(parsed.block,pb.BLOCK)
        runtime = ServiceRuntime.__new__(ServiceRuntime)
        runtime.settings=self.settings
        runtime.state=self.state
        runtime.contracts={pb.BLOCK:self.contract}
        runtime.run_mode='full-resync'
        with patch('arissto_sync.service_runtime.build_savings_passbook_plan', return_value=('plan',{})) as build:
            runtime.plan(pb.BLOCK)
            self.assertFalse(build.call_args.kwargs['source_boundary'])
        with self.patches():
            _,document=pb.build_savings_passbook_plan(self.settings,self.state,self.contract,source_boundary=False)
            self.assertIsNone(document['scope']['source_through_date'])
            self.assertEqual(document['accounting_cutoff']['date'],'2026-10-31')

    def test_source_drift_even_on_unchanged_action_fails(self):
        self.snapshot['books']=[self.book()]
        with self.patches(), patch.object(pb,'FineractApi') as api:
            plan_id,_=pb.build_savings_passbook_plan(self.settings,self.state,self.contract)
            self.value['sourceHash']='changed'
            _,counts=pb.apply_savings_passbook_plan(self.settings,self.state,self.contract,plan_id)
            self.assertEqual(counts,{'failed':1})
            api.return_value.request.assert_not_called()

    def test_workflow_templates_and_dependency_closure(self):
        registry=load_registry()
        service=next(s for s in registry['services'] if s['id']==pb.BLOCK)
        self.assertEqual(service['status'],'testing')
        self.assertTrue(service['executable'])
        for name,mode in [('local-full-sync','fresh-clean'),('local-full-resync','full-resync'),('carry-forward-rebuild','carry-forward')]:
            default=load_workflow(name)
            self.assertTrue(inspect_workflow(default,target='local',run_mode=mode)['ready'])
            self.assertNotIn(pb.BLOCK,default.services)
            definition=select_workflow_services(default,[pb.BLOCK])
            self.assertEqual(set(definition.services),{'clients','savings-deposits',pb.BLOCK})
            report=inspect_workflow(definition,target='local',run_mode=mode)
            self.assertTrue(report['ready'],report)
            self.assertIn({'service_id':pb.BLOCK, 'code':'service-unavailable',
                           'status':'testing', 'allowed_by':'allow-executable'}, report['warnings'])
            # Explicit local test enablement still respects the non-executable guard.
            disabled=deepcopy(registry)
            next(s for s in disabled['services'] if s['id']==pb.BLOCK)['executable']=False
            self.assertFalse(inspect_workflow(definition,registry=disabled,target='local',run_mode=mode)['ready'])
            self.assertLess(report['ordered_services'].index('savings-deposits'),report['ordered_services'].index(pb.BLOCK))
        self.assertNotIn(pb.BLOCK,load_workflow('prod-full-resync').services)


if __name__=='__main__':
    unittest.main()
