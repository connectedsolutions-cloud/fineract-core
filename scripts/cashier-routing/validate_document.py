#!/usr/bin/env python3
"""Validate observed check results against the canonical cashier flow document."""
from pathlib import Path
import argparse, hashlib, json, re
PROJECT_DOC = Path(__file__).resolve().parents[3] / 'docs/cashier-session-routing-checklist.md'
REPOSITORY_DOC = Path(__file__).resolve().parents[2] / 'docs/project/cashier-session-routing-checklist.md'
DEFAULT_DOC = PROJECT_DOC if PROJECT_DOC.is_file() else REPOSITORY_DOC

def contract(path=DEFAULT_DOC):
    rows = []
    for line in Path(path).read_text().splitlines():
        if not line.startswith('| '):
            continue
        cells = [c.strip() for c in line.strip().strip('|').split('|')]
        if len(cells) != 6 or not re.fullmatch('[A-Z]+-[A-Z0-9]+', cells[0]):
            continue
        checks = re.findall('`([a-z][a-z0-9_.]+)`', cells[4])
        if not checks:
            raise ValueError('Missing validation checks for ' + cells[0])
        rows.append(dict(id=cells[0], flow=cells[1], mechanism=cells[2], expected=cells[3], checks=checks))
    if not rows or len({r['id'] for r in rows}) != len(rows):
        raise ValueError('Flow contract is absent or duplicated')
    return rows

def digest(rows):
    return hashlib.sha256(json.dumps(rows, sort_keys=True, separators=(',', ':')).encode()).hexdigest()

def validate(doc, results, update=False):
    rows = contract(doc)
    data = json.loads(Path(results).read_text())
    assert data['contract_sha256'] == digest(rows), 'Results target a different flow contract'
    context = data.get('context', {})
    assert context.get('environment') == 'local' and context.get('tenant') == 'sandbox', 'Missing local sandbox observation context'
    assert context.get('evidence_directory') and context.get('workspace_source_identity'), 'Missing evidence or tested-source identity'
    checks = data.get('checks', {})
    summary = []
    for row in rows:
        missing = [name for name in row['checks'] if checks.get(name, {}).get('result') != 'passed']
        summary.append(dict(id=row['id'], result='passed' if not missing else 'pending', missing=missing))
    if update:
        text = Path(doc).read_text()
        status = {r['id']: r for r in summary}
        lines = []
        for line in text.splitlines():
            cells = [c.strip() for c in line.strip().strip('|').split('|')] if line.startswith('| ') else []
            if len(cells) == 6 and cells[0] in status:
                row = status[cells[0]]
                cells[-1] = '[x] Verified' if row['result'] == 'passed' else '[ ] Pending (' + str(len(row['missing'])) + ' checks)'
                line = '| ' + ' | '.join(cells) + ' |'
            lines.append(line)
        Path(doc).write_text('\n'.join(lines) + '\n')
    return {'contract_sha256': digest(rows), 'flows': summary, 'passed': sum((r['result'] == 'passed' for r in summary)), 'total': len(summary)}
if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--doc', type=Path, default=DEFAULT_DOC)
    p.add_argument('--results', type=Path, required=True)
    p.add_argument('--update-status', action='store_true')
    a = p.parse_args()
    report = validate(a.doc, a.results, a.update_status)
    print(json.dumps(report, indent=2))
    raise SystemExit(0 if report['passed'] == report['total'] else 1)
