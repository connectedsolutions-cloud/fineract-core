from __future__ import annotations

import io
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from arissto_sync.change_tracker import CHANGE_TRACKER_SCHEMA, ChangeTracker
from arissto_sync.project_tracker import (
    LEGACY_TABLES, PROJECT_TABLES, PROJECT_SCHEMA, ProjectTracker, initialize_tracking,
)


class ProjectTrackerTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.path = Path(self.directory.name) / 'change-tracker.sqlite3'
        self.tracker = ProjectTracker(self.path)

    def tearDown(self):
        self.tracker.close()
        self.directory.cleanup()

    def work(self, **kw):
        return self.tracker.add('work_items', {'reference': 'TEST-1', 'title': 'Check accrual repair', **kw})

    def context(self, reference='sandbox-day-1', **kw):
        return self.tracker.add('verification_contexts', {
            'reference': reference, 'environment': 'local', 'tenant': 'sandbox',
            'target_lifetime': reference, 'backend_commit_sha': 'a'*40, **kw,
        })

    def requirement(self, work_id, **kw):
        return self.tracker.add('verification_requirements', {
            'work_item_id': work_id, 'reference': 'VERIFY-1', 'title': 'Check journal totals',
            'procedure': 'Compare report and GL after COB', 'expected_result': 'Totals agree', **kw,
        })

    def attempt(self, requirement, context, result, **kw):
        return self.tracker.add('verification_attempts', {
            'requirement_id': requirement, 'context_id': context, 'result': result,
            'observations': f'Observed {result}', 'executor': 'test', **kw,
        })

    def test_all_sixteen_tables_have_nonempty_domain(self):
        for table in (*LEGACY_TABLES, *PROJECT_TABLES):
            info = {r['name']: r for r in self.tracker.conn.execute(f'PRAGMA table_info({table})')}
            self.assertEqual(info['domain']['notnull'], 1)
        with self.assertRaises(sqlite3.IntegrityError):
            self.work(domain='  ')
        self.assertEqual(self.tracker.list('activity_events'), [])

    def test_migration_preserves_legacy_rows_and_backs_up_once(self):
        root = Path(self.directory.name) / 'old'
        root.mkdir()
        path = root / 'change-tracker.sqlite3'
        with sqlite3.connect(path) as c:
            c.executescript(CHANGE_TRACKER_SCHEMA)
            c.execute("INSERT INTO loan_sync_changes(change_reference,description,created_at) VALUES('old','old fix','2026-01-01')")
            c.execute("INSERT INTO loan_sync_change_loans VALUES(1,'889','42','fixed',NULL)")
        old = ChangeTracker(root / 'state.sqlite3')
        backup = old.migration_backup
        self.assertTrue(backup.is_file())
        self.assertEqual(old.conn.execute('SELECT domain FROM loan_sync_changes').fetchone()[0], 'sync')
        self.assertEqual(old.conn.execute('SELECT source_loan_id FROM loan_sync_change_loans').fetchone()[0], '889')
        old.close()
        with sqlite3.connect(backup) as c:
            self.assertEqual(c.execute('SELECT count(*) FROM loan_sync_changes').fetchone()[0], 1)
            self.assertEqual(c.execute('PRAGMA user_version').fetchone()[0], 0)
        old = ChangeTracker(root / 'state.sqlite3')
        self.assertIsNone(old.migration_backup)
        old.close()
        self.assertEqual(len(list(root.glob('*.pre-project-v1-*.sqlite3'))), 1)

    def test_migration_rolls_back_all_schema_changes_on_failure(self):
        path = Path(self.directory.name) / 'rollback.sqlite3'
        with sqlite3.connect(path) as c:
            c.executescript(CHANGE_TRACKER_SCHEMA)
            with patch('arissto_sync.project_tracker.PROJECT_SCHEMA', PROJECT_SCHEMA + '\nINVALID SQL;\n'):
                with self.assertRaises(sqlite3.OperationalError):
                    initialize_tracking(c, CHANGE_TRACKER_SCHEMA, path)
            self.assertEqual(c.execute('PRAGMA user_version').fetchone()[0], 0)
            self.assertNotIn('domain', [r[1] for r in c.execute('PRAGMA table_info(loan_sync_changes)')])
            self.assertEqual(c.execute("SELECT count(*) FROM sqlite_master WHERE name='work_items'").fetchone()[0], 0)

    def test_cross_day_fail_then_pass_keeps_both_and_merge_is_separate(self):
        work = self.work(delivery_status='merged')
        requirement = self.requirement(work)
        context = self.context()
        first = self.attempt(requirement, context, 'failed', performed_at='2026-11-26T10:00:00-06:00')
        self.assertEqual(len(self.tracker.list('failed_verifications')), 1)
        self.assertEqual(len(self.tracker.list('merged_awaiting_verification')), 1)
        self.attempt(requirement, context, 'passed', performed_at='2026-11-27T10:00:00-06:00')
        self.assertEqual(len(self.tracker.list('verification_attempts')), 2)
        self.assertEqual(self.tracker.list('pending_verifications'), [])
        self.assertEqual(self.tracker.list('merged_awaiting_verification'), [])
        with self.assertRaises(sqlite3.IntegrityError):
            self.tracker.conn.execute('UPDATE verification_attempts SET result=? WHERE id=?', ('passed', first))
        self.tracker.conn.rollback()

    def test_recurring_pass_still_remains_visible(self):
        req = self.requirement(self.work(), recurring=1, recurrence_description='After each daily COB')
        self.attempt(req, self.context(), 'passed')
        self.assertEqual(len(self.tracker.list('pending_verifications')), 1)
        self.assertEqual(self.tracker.list('pending_verifications')[0]['latest_result'], 'passed')

    def test_new_target_lifetime_requires_new_evidence(self):
        work = self.work()
        old = self.context()
        req = self.requirement(work, required_context_id=old)
        self.attempt(req, old, 'passed')
        self.assertEqual(self.tracker.list('pending_verifications'), [])
        new = self.context('sandbox-reset')
        self.tracker.update('verification_requirements', req, {'required_context_id': new}, 'Tenant rebuilt')
        self.assertEqual(len(self.tracker.list('pending_verifications')), 1)
        self.assertEqual(len(self.tracker.list('verification_attempts')), 1)
        self.attempt(req, new, 'passed')
        self.assertEqual(self.tracker.list('pending_verifications'), [])

    def test_events_cover_deployments_and_source_cob(self):
        work = self.work(domain='sync')
        req = self.requirement(work, status='waiting_event')
        self.tracker.add('verification_dependencies', {
            'requirement_id': req, 'dependency_type': 'event', 'event_type': 'arissto.cob.completed',
            'system': 'arissto', 'business_date': '2026-11-27', 'description': 'Observe source day close',
        })
        event = self.tracker.add('events', {
            'reference': 'source-cob-1', 'event_type': 'arissto.cob.completed', 'system': 'arissto',
            'environment': 'prod', 'outcome': 'completed', 'summary': 'Source close observed',
        })
        self.attempt(req, self.context(), 'passed', event_id=event)
        self.assertEqual(self.tracker.list('verification_attempts')[0]['domain'], 'sync')
        self.assertEqual(self.tracker.list('pending_verifications'), [])

    def test_wrong_fineract_tenant_event_is_rejected(self):
        req = self.requirement(self.work())
        context = self.context()
        event = self.tracker.add('events', {
            'reference': 'wrong-tenant', 'event_type': 'deployment', 'system': 'fineract',
            'environment': 'local', 'tenant': 'default', 'outcome': 'completed', 'summary': 'Different tenant',
        })
        with self.assertRaises(ValueError):
            self.attempt(req, context, 'passed', event_id=event)

    def test_constraints_reject_orphans_dates_and_partial_commits(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.tracker.add('work_item_commits', {'work_item_id': 999, 'commit_id': 999, 'domain':'sync'})
        with self.assertRaises(sqlite3.IntegrityError):
            self.context(source_through_date='2026-11-26', fineract_starts_date='2026-11-26')
        with self.assertRaises(sqlite3.IntegrityError):
            self.tracker.add('commits', {'repository':'repo', 'sha':'abcd', 'description':'short SHA'})
        with self.assertRaises(ValueError):
            self.tracker.add('events', {'reference':'x', 'occurred_at':'2026-11-27T12:00:00'})

    def test_status_history_and_domain_filters(self):
        work = self.work(domain='sync')
        self.tracker.update('work_items', work, {'delivery_status':'merged'}, 'PR merged', actor='codex')
        self.assertEqual(self.tracker.list('work_items', 'code_updates'), [])
        self.assertEqual(len(self.tracker.list('work_items', 'sync')), 1)
        history = self.tracker.list('activity_events', 'sync')
        self.assertEqual(len(history), 2)
        self.assertIn('planned', history[-1]['note'])
        self.assertIn('merged', history[-1]['note'])
        with self.assertRaises(sqlite3.IntegrityError):
            self.tracker.conn.execute('DELETE FROM activity_events')
        self.tracker.conn.rollback()

    def test_missing_verification_plan_is_not_treated_as_verified(self):
        self.work(delivery_status='merged')
        self.assertEqual(len(self.tracker.list('merged_awaiting_verification')), 1)

    def test_cli_export_includes_legacy_composite_key_table(self):
        from arissto_sync.project_tracker import main
        change = self.tracker.tracker.record_change('export-fix', 'Export compatibility')
        self.tracker.tracker.add_loan(change, '889', 'verified')
        self.work()
        destination = Path(self.directory.name) / 'export.json'
        with patch('sys.argv', ['tracker', '--db', str(self.path), 'export', str(destination)]):
            with patch('sys.stdout', new_callable=io.StringIO):
                main()
        data = json.loads(destination.read_text())
        self.assertEqual(len(data), 16)
        self.assertEqual(data['loan_sync_change_loans'][0]['source_loan_id'], '889')
        self.assertEqual(data['work_items'][0]['reference'], 'TEST-1')

    def test_backup_captures_wal_and_full_history(self):
        self.work()
        destination = Path(self.directory.name) / 'backup.sqlite3'
        self.tracker.backup(destination)
        with sqlite3.connect(destination) as c:
            self.assertEqual(c.execute('SELECT count(*) FROM work_items').fetchone()[0], 1)
            self.assertEqual(c.execute('PRAGMA integrity_check').fetchone()[0], 'ok')
        with self.assertRaises(ValueError):
            self.tracker.backup(destination)


if __name__ == '__main__':
    unittest.main()
