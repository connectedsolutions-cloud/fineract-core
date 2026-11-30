"""Durable, local project tracking. Never connects to Arissto or Fineract."""
from __future__ import annotations

import argparse
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

LEGACY_TABLES = ('loan_sync_changes', 'loan_sync_change_loans', 'loan_sync_change_decisions')
PROJECT_TABLES = (
    'work_items', 'pull_requests', 'work_item_pull_requests', 'commits',
    'work_item_commits', 'decisions', 'verification_requirements',
    'verification_dependencies', 'events', 'verification_contexts',
    'verification_attempts', 'evidence', 'activity_events',
)
VIEWS = ('pending_verifications', 'waiting_for_event', 'failed_verifications',
         'merged_awaiting_verification', 'work_item_summary')
SCHEMA_VERSION = 1
DOMAIN = "domain TEXT NOT NULL DEFAULT 'code_updates' CHECK(length(trim(domain)) > 0)"
STAMP = "TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))"

PROJECT_SCHEMA = f"""
CREATE TABLE work_items (
 id INTEGER PRIMARY KEY, {DOMAIN}, reference TEXT NOT NULL UNIQUE,
 title TEXT NOT NULL CHECK(length(trim(title)) > 0), description TEXT NOT NULL DEFAULT '',
 work_completed TEXT NOT NULL DEFAULT '', remaining_work TEXT NOT NULL DEFAULT '',
 owner TEXT, priority TEXT NOT NULL DEFAULT 'normal',
 delivery_status TEXT NOT NULL DEFAULT 'planned'
 CHECK(delivery_status IN ('planned','in_progress','merged','released','superseded','rejected')),
 created_at {STAMP}, updated_at {STAMP}
);
CREATE TABLE pull_requests (
 id INTEGER PRIMARY KEY, {DOMAIN}, repository TEXT NOT NULL, number INTEGER NOT NULL CHECK(number > 0),
 url TEXT NOT NULL, title TEXT NOT NULL, branch TEXT,
 status TEXT NOT NULL DEFAULT 'open' CHECK(status IN ('draft','open','merged','closed')),
 merge_commit_sha TEXT CHECK(merge_commit_sha IS NULL OR
 (length(merge_commit_sha)=40 AND merge_commit_sha NOT GLOB '*[^0-9a-fA-F]*')),
 merged_at TEXT, created_at {STAMP}, UNIQUE(repository, number)
);
CREATE TABLE work_item_pull_requests (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER NOT NULL REFERENCES work_items(id),
 pull_request_id INTEGER NOT NULL REFERENCES pull_requests(id), created_at {STAMP},
 UNIQUE(work_item_id, pull_request_id)
);
CREATE TABLE commits (
 id INTEGER PRIMARY KEY, {DOMAIN}, repository TEXT NOT NULL,
 sha TEXT NOT NULL CHECK(length(sha)=40 AND sha NOT GLOB '*[^0-9a-fA-F]*'),
 description TEXT NOT NULL, committed_at TEXT, created_at {STAMP}, UNIQUE(repository, sha)
);
CREATE TABLE work_item_commits (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER NOT NULL REFERENCES work_items(id),
 commit_id INTEGER NOT NULL REFERENCES commits(id), created_at {STAMP}, UNIQUE(work_item_id, commit_id)
);
CREATE TABLE decisions (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER NOT NULL REFERENCES work_items(id),
 decision TEXT NOT NULL, rationale TEXT NOT NULL, created_at {STAMP}
);
CREATE TABLE verification_contexts (
 id INTEGER PRIMARY KEY, {DOMAIN}, reference TEXT NOT NULL UNIQUE,
 environment TEXT NOT NULL, tenant TEXT NOT NULL,
 target_lifetime TEXT NOT NULL CHECK(length(trim(target_lifetime)) > 0),
 backend_commit_sha TEXT CHECK(backend_commit_sha IS NULL OR
 (length(backend_commit_sha)=40 AND backend_commit_sha NOT GLOB '*[^0-9a-fA-F]*')),
 frontend_commit_sha TEXT CHECK(frontend_commit_sha IS NULL OR
 (length(frontend_commit_sha)=40 AND frontend_commit_sha NOT GLOB '*[^0-9a-fA-F]*')),
 sync_cycle_id TEXT, sync_run_id TEXT, source_through_date TEXT, fineract_starts_date TEXT,
 observed_at {STAMP}, notes TEXT,
 CHECK((source_through_date IS NULL AND fineract_starts_date IS NULL) OR
 (source_through_date IS NOT NULL AND fineract_starts_date IS NOT NULL AND
 date(source_through_date) IS NOT NULL AND date(fineract_starts_date) IS NOT NULL AND
 source_through_date = date(source_through_date) AND fineract_starts_date = date(fineract_starts_date) AND
 fineract_starts_date = date(source_through_date, '+1 day')))
);
CREATE TABLE events (
 id INTEGER PRIMARY KEY, {DOMAIN}, reference TEXT NOT NULL UNIQUE,
 event_type TEXT NOT NULL, system TEXT NOT NULL, environment TEXT NOT NULL, tenant TEXT,
 target_lifetime TEXT, business_date TEXT, execution_reference TEXT,
 outcome TEXT NOT NULL, occurred_at TEXT, observed_at {STAMP}, summary TEXT NOT NULL,
 CHECK(business_date IS NULL OR (date(business_date) IS NOT NULL AND business_date=date(business_date)))
);
CREATE TABLE verification_requirements (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER NOT NULL REFERENCES work_items(id),
 reference TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
 procedure TEXT NOT NULL, expected_result TEXT NOT NULL,
 kind TEXT NOT NULL DEFAULT 'manual', recurring INTEGER NOT NULL DEFAULT 0 CHECK(recurring IN (0,1)),
 recurrence_description TEXT,
 status TEXT NOT NULL DEFAULT 'active' CHECK(status IN ('active','waiting_event','blocked','retired')),
 required_context_id INTEGER REFERENCES verification_contexts(id),
 created_at {STAMP}, updated_at {STAMP},
 CHECK(recurring=0 OR length(trim(coalesce(recurrence_description,''))) > 0)
);
CREATE TABLE verification_dependencies (
 id INTEGER PRIMARY KEY, {DOMAIN}, requirement_id INTEGER NOT NULL REFERENCES verification_requirements(id),
 dependency_type TEXT NOT NULL CHECK(dependency_type IN ('verification','event','deployment','business_date')),
 depends_on_requirement_id INTEGER REFERENCES verification_requirements(id),
 event_type TEXT, system TEXT, environment TEXT, tenant TEXT, target_lifetime TEXT,
 business_date TEXT, required_commit_sha TEXT, description TEXT NOT NULL,
 created_at {STAMP}, CHECK(depends_on_requirement_id IS NULL OR depends_on_requirement_id != requirement_id),
 CHECK(dependency_type != 'verification' OR depends_on_requirement_id IS NOT NULL),
 CHECK(dependency_type != 'event' OR length(trim(coalesce(event_type,''))) > 0),
 CHECK(dependency_type != 'business_date' OR business_date IS NOT NULL),
 CHECK(business_date IS NULL OR (date(business_date) IS NOT NULL AND business_date=date(business_date))),
 CHECK(dependency_type != 'deployment' OR required_commit_sha IS NOT NULL),
 CHECK(required_commit_sha IS NULL OR
 (length(required_commit_sha)=40 AND required_commit_sha NOT GLOB '*[^0-9a-fA-F]*'))
);
CREATE TABLE verification_attempts (
 id INTEGER PRIMARY KEY, {DOMAIN}, requirement_id INTEGER NOT NULL REFERENCES verification_requirements(id),
 context_id INTEGER NOT NULL REFERENCES verification_contexts(id), event_id INTEGER REFERENCES events(id),
 result TEXT NOT NULL CHECK(result IN ('passed','failed','blocked','inconclusive','skipped')),
 observations TEXT NOT NULL CHECK(length(trim(observations)) > 0), executor TEXT NOT NULL,
 performed_at {STAMP}, recorded_at {STAMP}, supersedes_attempt_id INTEGER REFERENCES verification_attempts(id)
);
CREATE TABLE evidence (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER REFERENCES work_items(id),
 attempt_id INTEGER REFERENCES verification_attempts(id), event_id INTEGER REFERENCES events(id),
 decision_id INTEGER REFERENCES decisions(id),
 kind TEXT NOT NULL, location TEXT NOT NULL, summary TEXT NOT NULL, sha256 TEXT,
 created_at {STAMP}, CHECK(work_item_id IS NOT NULL OR attempt_id IS NOT NULL OR
 event_id IS NOT NULL OR decision_id IS NOT NULL),
 CHECK(sha256 IS NULL OR (length(sha256)=64 AND sha256 NOT GLOB '*[^0-9a-fA-F]*'))
);
CREATE TABLE activity_events (
 id INTEGER PRIMARY KEY, {DOMAIN}, work_item_id INTEGER REFERENCES work_items(id),
 entity_table TEXT NOT NULL, entity_id INTEGER NOT NULL, action TEXT NOT NULL,
 note TEXT NOT NULL, actor TEXT NOT NULL, created_at {STAMP}
);
CREATE INDEX verification_attempts_latest_idx ON verification_attempts(requirement_id, performed_at DESC, id DESC);
CREATE INDEX events_lookup_idx ON events(event_type, system, environment, tenant, business_date);
CREATE INDEX requirements_work_item_idx ON verification_requirements(work_item_id);
CREATE INDEX dependencies_requirement_idx ON verification_dependencies(requirement_id);
CREATE INDEX evidence_attempt_idx ON evidence(attempt_id);
CREATE VIEW pending_verifications AS
 SELECT r.*, a.id AS latest_attempt_id, a.result AS latest_result, a.context_id AS latest_context_id
 FROM verification_requirements r LEFT JOIN verification_attempts a ON a.id=(
 SELECT x.id FROM verification_attempts x WHERE x.requirement_id=r.id
 AND (r.required_context_id IS NULL OR x.context_id=r.required_context_id)
 ORDER BY x.performed_at DESC, x.id DESC LIMIT 1)
 WHERE r.status != 'retired' AND (r.recurring=1 OR coalesce(a.result,'pending') != 'passed');
CREATE VIEW waiting_for_event AS
 SELECT * FROM pending_verifications WHERE status='waiting_event' OR EXISTS (
 SELECT 1 FROM verification_dependencies d WHERE d.requirement_id=pending_verifications.id AND d.dependency_type='event');
CREATE VIEW failed_verifications AS
 SELECT * FROM pending_verifications WHERE latest_result='failed';
CREATE VIEW merged_awaiting_verification AS
 SELECT w.* FROM work_items w WHERE (w.delivery_status IN ('merged','released') OR EXISTS (
 SELECT 1 FROM work_item_pull_requests l JOIN pull_requests p ON p.id=l.pull_request_id
 WHERE l.work_item_id=w.id AND p.status='merged')) AND (
 EXISTS (SELECT 1 FROM pending_verifications v WHERE v.work_item_id=w.id) OR NOT EXISTS (
 SELECT 1 FROM verification_requirements r WHERE r.work_item_id=w.id AND r.status!='retired'));
CREATE VIEW work_item_summary AS
 SELECT w.*,
 (SELECT count(*) FROM work_item_pull_requests p WHERE p.work_item_id=w.id) AS pr_count,
 (SELECT count(*) FROM verification_requirements r WHERE r.work_item_id=w.id AND r.status!='retired') AS active_checks,
 (SELECT count(*) FROM pending_verifications p WHERE p.work_item_id=w.id) AS pending_checks,
 (SELECT count(*) FROM failed_verifications f WHERE f.work_item_id=w.id) AS failed_checks
 FROM work_items w;
"""


def initialize_tracking(conn: sqlite3.Connection, legacy_schema: str, path: Path) -> Path | None:
    """Back up an existing tracker, then migrate all tables in one transaction."""
    version = conn.execute('PRAGMA user_version').fetchone()[0]
    if version > SCHEMA_VERSION:
        raise ValueError(f'Tracker schema {version} is newer than supported {SCHEMA_VERSION}')
    if version == SCHEMA_VERSION:
        return None
    existing = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    backup = None
    if existing:
        stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        backup = path.with_name(f'{path.stem}.pre-project-v1-{stamp}.sqlite3')
        with sqlite3.connect(backup) as destination:
            conn.backup(destination)
    # executescript commits an outstanding transaction, so BEGIN belongs inside it.
    try:
        conn.executescript('BEGIN IMMEDIATE;\n' + legacy_schema)
        for table in LEGACY_TABLES:
            columns = {r[1] for r in conn.execute(f'PRAGMA table_info({table})')}
            if table == 'loan_sync_changes':
                for name in ('notes', 'commit_sha', 'pr_reference'):
                    if name not in columns:
                        conn.execute(f'ALTER TABLE {table} ADD COLUMN {name} TEXT')
            if 'domain' not in columns:
                conn.execute(f"ALTER TABLE {table} ADD COLUMN domain TEXT NOT NULL DEFAULT 'sync' CHECK(length(trim(domain)) > 0)")
        # Execute complete statements individually: a second executescript would commit early.
        statement = ''
        for line in PROJECT_SCHEMA.splitlines(keepends=True):
            statement += line
            if sqlite3.complete_statement(statement):
                conn.execute(statement)
                statement = ''
        conn.execute('ALTER TABLE loan_sync_changes ADD COLUMN work_item_id INTEGER REFERENCES work_items(id)')
        for table in (*LEGACY_TABLES, *PROJECT_TABLES):
            conn.execute(f'CREATE INDEX {table}_domain_idx ON {table}(domain)')
        for table in ('verification_attempts', 'verification_contexts', 'events', 'evidence', 'activity_events'):
            for action in ('UPDATE', 'DELETE'):
                conn.execute(f"CREATE TRIGGER {table}_no_{action.lower()} BEFORE {action} ON {table} "
                             f"BEGIN SELECT RAISE(ABORT, '{table} is append-only'); END")
        conn.execute(f'PRAGMA user_version={SCHEMA_VERSION}')
        conn.commit()
    except BaseException:
        conn.rollback()
        raise
    return backup


class ProjectTracker:
    """Small explicit CRUD surface; verification observations are append-only."""

    def __init__(self, path: Path):
        from .change_tracker import ChangeTracker
        if path.name != 'change-tracker.sqlite3':
            raise ValueError('Use a database named change-tracker.sqlite3 in its own directory')
        self.tracker = ChangeTracker(path.parent / 'state.sqlite3')
        self.conn = self.tracker.conn
        self.path = self.tracker.path

    def close(self) -> None:
        self.tracker.close()

    def _table(self, table: str, *, writable: bool = False) -> None:
        allowed = PROJECT_TABLES if writable else (*PROJECT_TABLES, *LEGACY_TABLES, *VIEWS)
        if table not in allowed:
            raise ValueError(f'Unknown {"writable " if writable else ""}table: {table}')

    def add(self, table: str, values: dict[str, Any], actor: str = 'operator') -> int:
        self._table(table, writable=True)
        values = dict(values)
        columns = {r[1] for r in self.conn.execute(f'PRAGMA table_info({table})')}
        if not values or set(values) - (columns - {'id', 'recorded_at', 'created_at', 'updated_at'}):
            raise ValueError('Provide known writable columns; IDs and recording timestamps are generated')
        if 'domain' not in values:
            parent = None
            if values.get('work_item_id') is not None:
                parent = ('work_items', values['work_item_id'])
            elif values.get('requirement_id') is not None:
                parent = ('verification_requirements', values['requirement_id'])
            elif values.get('attempt_id') is not None:
                parent = ('verification_attempts', values['attempt_id'])
            elif values.get('event_id') is not None:
                parent = ('events', values['event_id'])
            elif values.get('decision_id') is not None:
                parent = ('decisions', values['decision_id'])
            if parent:
                row = self.conn.execute(f'SELECT domain FROM {parent[0]} WHERE id=?', (parent[1],)).fetchone()
                if row is None:
                    raise ValueError('Unknown parent record')
                values['domain'] = row['domain']
        self._normalize_times(values)
        if table == 'verification_attempts':
            self._validate_attempt(values)
        with self.conn:
            cursor = self.conn.execute(
                f'INSERT INTO {table} ({",".join(values)}) VALUES ({",".join("?" for _ in values)})',
                tuple(values.values()),
            )
            record_id = int(cursor.lastrowid)
            if table != 'activity_events':
                domain = self.conn.execute(f'SELECT domain FROM {table} WHERE id=?', (record_id,)).fetchone()[0]
                self._activity(table, record_id, domain, values.get('work_item_id'), 'created', 'Record created', actor)
        return record_id

    @staticmethod
    def _normalize_times(values: dict[str, Any]) -> None:
        for key, value in values.items():
            if value is not None and key.endswith('_at'):
                parsed = datetime.fromisoformat(str(value).replace('Z', '+00:00'))
                if parsed.tzinfo is None:
                    raise ValueError(f'{key} requires an explicit UTC offset')
                values[key] = parsed.astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%fZ')

    def _validate_attempt(self, values: dict[str, Any]) -> None:
        if not values.get('context_id'):
            raise ValueError('A verification attempt requires its actual context')
        if values.get('event_id'):
            row = self.conn.execute(
                'SELECT e.system,e.environment AS ee,e.tenant AS et,e.target_lifetime AS el,'
                'c.environment AS ce,c.tenant AS ct,c.target_lifetime AS cl '
                'FROM events e CROSS JOIN verification_contexts c WHERE e.id=? AND c.id=?',
                (values['event_id'], values['context_id']),
            ).fetchone()
            if row is None or (row['system'].lower() == 'fineract' and (
                row['ee'] != row['ce'] or (row['et'] is not None and row['et'] != row['ct']) or (
                    row['el'] is not None and row['el'] != row['cl'])
            )):
                raise ValueError('Event and verification context must describe the same environment and target lifetime')
        if values.get('supersedes_attempt_id'):
            row = self.conn.execute('SELECT requirement_id FROM verification_attempts WHERE id=?',
                                    (values['supersedes_attempt_id'],)).fetchone()
            if row is None or row[0] != values.get('requirement_id'):
                raise ValueError('A correction must refer to the same verification requirement')

    def _activity(self, table: str, record_id: int, domain: str, work_item_id: int | None,
                  action: str, note: str, actor: str) -> None:
        self.conn.execute(
            'INSERT INTO activity_events(domain,work_item_id,entity_table,entity_id,action,note,actor) VALUES(?,?,?,?,?,?,?)',
            (domain, work_item_id, table, record_id, action, note, actor),
        )

    def update(self, table: str, record_id: int, values: dict[str, Any], note: str, actor: str = 'operator') -> None:
        allowed = {
            'work_items': {'title','description','work_completed','remaining_work','owner','priority','delivery_status'},
            'pull_requests': {'title','branch','status','merge_commit_sha','merged_at'},
            'verification_requirements': {'title','procedure','expected_result','kind','recurring',
                                            'recurrence_description','status','required_context_id'},
        }
        if table not in allowed or not values or set(values) - allowed[table]:
            raise ValueError('Only work items, PRs and verification requirements support these updates')
        values = dict(values)
        self._normalize_times(values)
        if not note.strip():
            raise ValueError('A progress note is required')
        with self.conn:
            row = self.conn.execute(f'SELECT * FROM {table} WHERE id=?', (record_id,)).fetchone()
            if row is None:
                raise ValueError('Unknown record')
            assignments = ','.join(f'{k}=?' for k in values)
            if table != 'pull_requests':
                assignments += ",updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')"
            self.conn.execute(f'UPDATE {table} SET {assignments} WHERE id=?', (*values.values(), record_id))
            before_after = {k: {'before': row[k], 'after': v} for k,v in values.items()}
            work_id = record_id if table == 'work_items' else (row['work_item_id'] if table == 'verification_requirements' else None)
            self._activity(table, record_id, row['domain'], work_id, 'updated',
                           note + '\n' + json.dumps(before_after, sort_keys=True), actor)

    def list(self, table: str, domain: str | None = None) -> list[dict[str, Any]]:
        self._table(table)
        where = ' WHERE domain=?' if domain else ''
        order = 'change_id,source_loan_id' if table == 'loan_sync_change_loans' else 'id'
        return [dict(r) for r in self.conn.execute(f'SELECT * FROM {table}{where} ORDER BY {order}', (domain,) if domain else ())]

    def backup(self, destination: Path) -> None:
        if destination.exists():
            raise ValueError('Backup destination already exists')
        with sqlite3.connect(destination) as target:
            self.conn.backup(target)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    default = Path(__file__).resolve().parents[1] / '.arissto-sync' / 'change-tracker.sqlite3'
    parser.add_argument('--db', type=Path, default=default)
    sub = parser.add_subparsers(dest='command', required=True)
    sub.add_parser('init')
    listing = sub.add_parser('list')
    listing.add_argument('table', choices=(*PROJECT_TABLES, *LEGACY_TABLES, *VIEWS))
    listing.add_argument('--domain')
    add = sub.add_parser('add')
    add.add_argument('table', choices=PROJECT_TABLES)
    add.add_argument('--file', required=True, type=Path, help='JSON object containing column values')
    add.add_argument('--actor', default='operator')
    update = sub.add_parser('update')
    update.add_argument('table', choices=('work_items','pull_requests','verification_requirements'))
    update.add_argument('id', type=int)
    update.add_argument('--file', required=True, type=Path)
    update.add_argument('--note', required=True)
    update.add_argument('--actor', default='operator')
    backup = sub.add_parser('backup')
    backup.add_argument('destination', type=Path)
    export = sub.add_parser('export')
    export.add_argument('destination', type=Path)
    args = parser.parse_args()
    tracker = None
    try:
        tracker = ProjectTracker(args.db)
        if args.command == 'init':
            result = {'path': str(tracker.path), 'schema_version': SCHEMA_VERSION,
                      'tables': list((*LEGACY_TABLES, *PROJECT_TABLES)), 'views': list(VIEWS)}
        elif args.command == 'list':
            result = tracker.list(args.table, args.domain)
        elif args.command in ('add','update'):
            values = json.loads(args.file.read_text())
            if not isinstance(values, dict):
                raise ValueError('Input file must contain a JSON object')
            if args.command == 'add':
                result = {'id': tracker.add(args.table, values, args.actor)}
            else:
                tracker.update(args.table, args.id, values, args.note, args.actor)
                result = {'updated': args.id}
        elif args.command == 'backup':
            tracker.backup(args.destination)
            result = {'backup': str(args.destination)}
        else:
            # One read transaction gives all tables the same snapshot, including concurrent writes.
            with tracker.conn:
                tracker.conn.execute('BEGIN')
                result = {t: tracker.list(t) for t in (*LEGACY_TABLES, *PROJECT_TABLES)}
            with args.destination.open('x') as out:
                json.dump(result, out, indent=2)
                out.write('\n')
            result = {'export': str(args.destination)}
        print(json.dumps(result, indent=2))
    except (ValueError, sqlite3.Error, OSError) as exc:
        parser.exit(1, f'Tracker error: {exc}\n')
    finally:
        if tracker is not None:
            tracker.close()


if __name__ == '__main__':
    main()
