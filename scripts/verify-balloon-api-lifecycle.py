#!/usr/bin/env python3
"""Build and exercise balloon APIs against a new, private PostgreSQL cluster and Fineract process.

Never reads a configured tenant or uses a running application. All clients, staff,
loans, dates and journals are synthetic; temporary services are stopped on exit.
"""
import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / 'scripts/balloon-qa'

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--postgres-bin', default=os.environ.get('BALLOON_POSTGRES_BIN', '/Applications/Postgres.app/Contents/Versions/14/bin'))
    parser.add_argument('--classpath-file', type=Path, help='Use an already compiled runtime classpath instead of invoking Gradle')
    parser.add_argument('--output', type=Path, help='Write synthetic financial evidence as JSON')
    args = parser.parse_args()
    pg = Path(args.postgres_bin)
    if not all((pg / n).is_file() for n in ['postgres', 'initdb', 'pg_ctl', 'createdb']):
        raise SystemExit('Complete local PostgreSQL server binaries are required. No existing database is used as a fallback.')
    java = Path(os.environ['JAVA_HOME']) / 'bin/java' if os.environ.get('JAVA_HOME') else Path(shutil.which('java') or '')
    if not java.is_file():
        raise SystemExit('Set JAVA_HOME to JDK 21.')
    with tempfile.TemporaryDirectory(prefix='bln-api-', dir='/tmp') as temporary:
        work = Path(temporary)
        if args.classpath_file:
            shutil.copyfile(args.classpath_file, work / 'runtime-classpath.txt')
        else:
            subprocess.run([str(ROOT / 'gradlew'), ':fineract-provider:classes', ':fineract-provider:balloonTestRuntimeClasspath',
                            '-I', str(FIXTURES / 'runtime-classpath.gradle'), '-PballoonQaDir=' + str(work),
                            '-x', 'spotlessJavaCheck', '-x', 'spotlessJavaApply', '-x', 'checkstyleMain', '--console=plain'], cwd=ROOT, check=True)
        env = {**os.environ, 'BALLOON_QA_DIR': str(work), 'BALLOON_POSTGRES_BIN': str(pg), 'BALLOON_JAVA': str(java)}
        runtime = subprocess.Popen([sys.executable, str(FIXTURES / 'runtime.py')], env=env)
        try:
            ready = False
            for attempt in range(120):
                if runtime.poll() is not None:
                    logs = list(work.rglob('postgres.log')) + ([work / 'runtime.log'] if (work / 'runtime.log').exists() else [])
                    raise RuntimeError('Private Fineract failed to start: ' + '\n'.join(p.read_text()[-4000:] for p in logs))
                if (work / 'runtime-state.json').exists():
                    state = json.loads((work / 'runtime-state.json').read_text())
                    try:
                        urllib.request.urlopen(f"http://127.0.0.1:{state['port']}/fineract-provider/actuator/health", timeout=1).close()
                        ready = True
                        break
                    except (OSError, urllib.error.URLError):
                        pass
                if attempt % 10 == 0:
                    print('Waiting for the private Fineract instance...', flush=True)
                time.sleep(2)
            if not ready:
                raise RuntimeError('Timed out waiting for the private Fineract instance')
            for fixture in ['api_test.py', 'seed_runtime.py', 'lifecycle_runtime.py', 'collect_runtime.py',
                            'cob_runtime.py', 'cob_finish.py', 'cob_undo.py']:
                print('Running ' + fixture, flush=True)
                subprocess.run([sys.executable, str(FIXTURES / fixture)], env=env, check=True)
            evidence = {'verifiedAtUtc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
                        'environment': 'Fresh private PostgreSQL and loopback-only Fineract; synthetic records only',
                        'cases': ['native migration/startup', 'separate validation and idempotent execution', 'same-maturity loan version invalidation',
                                  'principal collection, undo and controlled reversal', 'four recognized components',
                                  'post-creation COB', 'component collection and CxC journals', 'stale cash preview rejection',
                                  'early regular-arrears guard', 'maturity/default COB with zero balloon interest/mora',
                                  'matured targeted collection', 'native post-COB replay/undo', 'loan journal visibility', 'generic regeneration guard', 'client CxC summary']}
            for name in ['lifecycle-version-check', 'lifecycle-quote', 'lifecycle-after-payment', 'lifecycle-after-undo', 'lifecycle-reversed',
                         'lifecycle-creation-journals', 'lifecycle-all-journals', 'cob-quote', 'cob-executed',
                         'cob-after-first-cob', 'cob-after-four-component-payment', 'cob-four-component-payment-journals',
                         'cob-after-maturity-cob', 'cob-after-undo']:
                evidence[name] = json.loads((work / (name + '.json')).read_text())
            if args.output:
                args.output.parent.mkdir(parents=True, exist_ok=True)
                args.output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n')
            print('All balloon API lifecycle checks passed.', flush=True)
        finally:
            (work / 'runtime-stop').write_text('stop')
            runtime.wait(timeout=60)
        print('Private application and PostgreSQL stopped; temporary data removed on exit.', flush=True)

if __name__ == '__main__':
    main()
