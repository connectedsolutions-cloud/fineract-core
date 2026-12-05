from pathlib import Path
import os, shlex, subprocess
import argparse
p = argparse.ArgumentParser()
p.add_argument('--output-dir', type=Path, required=True)
p.add_argument('--loan-settlements-only', action='store_true')
a = p.parse_args()
review_script = 'review_loan_forms.cjs' if a.loan_settlements_only else 'review_forms.cjs'
output = a.output_dir.resolve()
b = Path(__file__).resolve().parents[2]
cfg = {}
for p in [b / '.env', b / 'tools/arissto-sync/.env']:
    for raw in p.read_text().splitlines():
        line = raw.strip().removeprefix('export ')
        if not line or line.startswith('#') or '=' not in line:
            continue
        (k, v) = line.split('=', 1)
        a = shlex.split(v)
        cfg[k.strip()] = a[0] if a else ''
import urllib.parse
assert urllib.parse.urlsplit(cfg['FINERACT_LOCAL_API_URL']).hostname in ('localhost', '127.0.0.1') and cfg['FINERACT_LOCAL_TENANT'] == 'sandbox'
env = {**os.environ, 'CASHIER_VALIDATION_DIR': str(output), 'PMD_UI_API': cfg['FINERACT_LOCAL_API_URL'].rstrip('/'), 'PMD_UI_USER': cfg['FINERACT_LOCAL_API_USER'], 'PMD_UI_PASSWORD': cfg['FINERACT_LOCAL_API_PASSWORD']}
raise SystemExit(subprocess.call(['node', str(b / 'scripts/cashier-routing' / review_script)], cwd=b.parent / 'mifos-core', env=env))
