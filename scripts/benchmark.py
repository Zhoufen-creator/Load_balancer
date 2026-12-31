"""Stage 2. Run from repo root after packaging loadgen and building the demo image."""
import argparse
import csv
import json
import math
import os
import statistics
import subprocess
import tempfile
import time
import urllib.request
from pathlib import Path

BASE = ['docker', 'compose', '-f', 'docker-compose.yml', '-f', 'docker-compose.local.yml']
FILES = ['docker-compose.s4.yml', 'docker-compose.s5.yml', 'docker-compose.monitoring.yml']
TASK = {'S4': 'prime', 'S5': 'resize', 'S6': 'mixed'}
DWS = 'DYNAMIC_WEIGHTED_SCORING'
FULL = [35, 15, 30, 20]
VARIANTS = {'RR': None, 'LAR': None, 'P2C': FULL, 'BEST': FULL,
            'noCPU': [0, 15, 30, 20], 'noMem': [35, 0, 30, 20],
            'noLoad': [35, 15, 0, 20], 'noLatency': [35, 15, 30, 0],
            'onlyLoad': [0, 0, 1, 0]}
ALGORITHM = {'RR': 'ROUND_ROBIN', 'LAR': 'LEAST_ACTIVE_REQUESTS'}
JAR = 'loadgen/target/loadgen.jar'


def compose(*args, override=None):
    cmd = BASE.copy()
    if override:
        for name in FILES + ['-']:
            cmd.extend(['-f', name])
    p = subprocess.run(cmd + list(args), text=True, capture_output=True, timeout=100,
                       input=json.dumps(override) if override else None,
                       env=dict(os.environ, MEMORY_GUARD_ENABLED='false', LB_PARALLELISM='10'))
    if p.returncode:
        raise RuntimeError(p.stderr or p.stdout)


def setup(scenario, config):
    services = {'lb': {'volumes': [{'type': 'bind', 'source': config.resolve().as_posix(),
                                    'target': '/app/config/lb-docker.json', 'read_only': True}]}}
    if scenario == 'S4':
        for node in 'ac':
            services['backend-' + node] = {'mem_limit': '768m', 'environment': {
                'JAVA_TOOL_OPTIONS': '-Xmx480m -Xlog:gc'}}
    if scenario == 'S5':
        for node in 'abc':
            services['backend-' + node] = {'cpus': 1.0}
    return {'services': services}


def ready(scenario):
    deadline = time.monotonic() + 60
    last = None
    while time.monotonic() < deadline:
        time.sleep(0.5)
        try:
            with urllib.request.urlopen('http://127.0.0.1:8081/api/snapshot', timeout=2) as r:
                last = json.load(r)
            nodes = {n['id']: n for n in last['backends']}
            if last['scoring']['memoryGuardEnabled'] is not False or last['totals']['requests']:
                raise RuntimeError('Memory guard active or LB not reset')
            for node in 'ABC':
                n = nodes[node]
                m = n['metrics']
                size = 480 if scenario == 'S4' else dict(A=640, B=480, C=320)[node]
                if not (n['status'] == 'UP' and m['ageMs'] < 3000 and m['inFlight'] == 0
                        and m['capacity'] == 8 and m['imageMaxConcurrent'] == 3
                        and size * .9 <= m['memMaxBytes'] / 2**20 <= size * 1.01):
                    break
            else:
                return
        except (OSError, KeyError, TypeError, ValueError):
            continue
    raise RuntimeError(f'Cluster not ready: {last}')


def write(path, rows):
    temp = path.with_suffix('.tmp')
    with temp.open('w', newline='', encoding='utf8') as stream:
        writer = csv.DictWriter(stream, list(dict.fromkeys(k for r in rows for k in r)))
        writer.writeheader()
        writer.writerows(rows)
    temp.replace(path)


def measure(folder, scenario, name, warm, duration):
    cmd = ['java', '-Duser.language=en', '-Duser.country=US', '-jar', JAR, 'experiment',
           '--url', 'http://127.0.0.1:18880', '--admin', 'ws://127.0.0.1:8081/ws/admin',
           '--algorithms', ALGORITHM.get(name, DWS), '--scenario', scenario, '--label', name,
           '--task', TASK[scenario], '--mode', 'heavy', '--seed', '42', '--concurrency', '16',
           '--duration-s', str(duration), '--warmup-s', str(warm), '--timeout-ms', '60000',
           '--repeats', '1', '--pause-s', '0', '--out', folder]
    if VARIANTS[name]:
        cmd.extend(['--weights', ','.join(str(v / 100) for v in VARIANTS[name]),
                    '--selection', 'BEST' if name == 'BEST' else 'P2C'])
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, timeout=duration + warm + 180)
    path, = Path(folder).glob('*.csv')
    with path.open(newline='', encoding='utf8') as f:
        row, = csv.DictReader(f)
    return row


def validate(row, scenario, name, duration):
    if (row['scenario'], row['label'], row['algorithm'], row['concurrency']) != (
            scenario, name, ALGORITHM.get(name, DWS), '16'):
        raise ValueError(row)
    for k, v in row.items():
        if k not in ('scenario', 'label', 'algorithm', 'selection', 'weights', 'mode'):
            if k is None or not math.isfinite(float(v)):
                raise ValueError((k, v))
    if VARIANTS[name]:
        weights = VARIANTS[name]
        actual = list(map(float, row['weights'].split(';')))
        if (row['selection'] != ('BEST' if name == 'BEST' else 'P2C') or len(actual) != 4
                # The admin acknowledgement rounds each normalized weight to 3 decimals.
                or any(abs(x / sum(weights) - y) > .000501 for x, y in zip(weights, actual))):
            raise ValueError(row)
    if (int(row['memoryGuardEnabled']) or int(row['memoryGuardExclusions'])
            or float(row['durationS']) < duration - .01 or int(row['lbCpuSamples']) < 1
            or int(row['requests']) <= 0):
        raise ValueError(row)
    if scenario == 'S6':
        tasks = ('info', 'prime', 'resize', 'sleep')
        if (row['mode'] != 'heavy' or row['seed'] != '42'
                or sum(int(row['requests_' + t]) for t in tasks) != int(row['requests'])
                or any(float(row['p95_' + t]) < 0 for t in tasks)):
            raise ValueError(row)
    for key in ['gcCount', 'gcTimeMs', 'successRps', 'p95', 'retries', 'readTimeouts',
                'downTransitions', 'staleTransitions', 'lbHeapAvgMiB', 'lbCpuAvg'] + [
                    k + n for k in ('cpuAvg_', 'memAvg_') for n in 'ABC']:
        float(row[key])


def summarize(root, rows):
    write(root / 'runs.csv', rows)
    summary = []
    for scenario in TASK:
        for name in VARIANTS:
            group = [r for r in rows if r['scenario'] == scenario and r['label'] == name]
            if not group:
                continue
            item = dict(scenario=scenario, label=name, n=len(group))
            for key in ('requests', 'errors', 'downTransitions', 'staleTransitions', 'retries',
                        'readTimeouts', 'memoryGuardExclusions'):
                item[key] = sum(int(r[key]) for r in group)
            for key in ['successRps', 'p95', 'gcTimeMs', 'lbCpuAvg'] + (
                    ['p95_info', 'p95_prime', 'p95_resize', 'p95_sleep'] if scenario == 'S6' else []):
                values = [float(r[key]) for r in group]
                item[key] = round(statistics.mean(values), 3)
                if len(group) > 1:
                    item[key + 'SD'] = round(statistics.stdev(values), 3)
            summary.append(item)
    write(root / 'summary.csv', summary)


def interrupted(row, duration):
    # Allow the client timeout (60 s) for draining. A machine suspension also
    # leaves a large gap in the 500 ms admin samples. Do not filter on errors.
    return float(row['durationS']) > duration + 65 and int(row['lbCpuSamples']) < duration


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--mode', choices=['Smoke', 'Full'], type=str.title, required=True)
    p.add_argument('--resume', action='store_true')
    p.add_argument('--out', default='reports/stage2')
    p.add_argument('--repeats', type=int, choices=[3, 5], default=5)
    args = p.parse_args()
    warm, duration, count = (5, 10, 1) if args.mode == 'Smoke' else (15, 60, args.repeats)
    root = Path(args.out) / args.mode
    root.mkdir(parents=True, exist_ok=True)
    if not Path(JAR).is_file():
        p.error('Package loadgen first')
    config = json.loads(Path('config/lb-docker.json').read_text())
    config['timeouts']['backendReadMs'] = 45000
    config['logging']['accessLog'] = False
    manifest = dict(warmup=warm, seconds=duration, repeats=count, variants=VARIANTS, config=config,
                    seed=42, concurrency=16, parallelism=10, memoryGuardEnabled=False)
    plan = root / 'plan.json'
    if plan.exists():
        if not args.resume or manifest != json.loads(plan.read_text()):
            p.error('Existing run: use -Resume with identical options or a different -Out')
    else:
        plan.write_text(json.dumps(manifest, indent=2))
    checkpoint = root / 'runs.csv'
    rows = []
    if checkpoint.exists():
        with checkpoint.open(newline='', encoding='utf8') as f:
            rows = list(csv.DictReader(f))
        for r in rows:
            if None in r or None in r.values() or not 1 <= int(r['repeat']) <= count:
                raise ValueError('Invalid checkpoint row')
            validate({k: v for k, v in r.items() if v != ''}, r['scenario'], r['label'], duration)
    done = {(r['scenario'], int(r['repeat']), r['label']) for r in rows}
    if len(done) != len(rows):
        p.error('Duplicate rows in checkpoint')
    gaps = [r for r in rows if interrupted(r, duration)]
    if gaps:
        archive = root / ('interrupted-' + str(time.time_ns()) + '.csv')
        write(archive, gaps)
        print(f'Archived {len(gaps)} interrupted runs to {archive}, retrying')
        rows = [r for r in rows if r not in gaps]
        done = {(r['scenario'], int(r['repeat']), r['label']) for r in rows}
    if rows:
        summarize(root, rows)
    total = len(TASK) * count * len(VARIANTS)
    print(f'{args.mode}: {len(done)}/{total} saved')
    if len(done) == total:
        return
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        cfg = Path(tmp) / 'lb.json'
        cfg.write_text(json.dumps(config))
        try:
            compose('stop', 'console')
            current = None
            for repeat in range(1, count + 1):
                offset = 2 * (repeat - 1)
                names = list(VARIANTS)
                for scenario in TASK:
                    override = setup(scenario, cfg)
                    for name in names[offset:] + names[:offset]:
                        if (scenario, repeat, name) in done:
                            continue
                        print(f'[{len(rows)+1}/{total}] {scenario} block {repeat} {name}', flush=True)
                        if current is not None:
                            time.sleep(5)
                        if current != scenario:
                            compose('up', '-d', '--force-recreate', 'lb', 'admin-proxy', override=override)
                            current = scenario
                        else:
                            compose('up', '-d', '--force-recreate', '--no-deps', 'lb', 'admin-proxy', override=override)
                        ready(scenario)
                        with tempfile.TemporaryDirectory(dir=root) as folder:
                            row = measure(folder, scenario, name, warm, duration)
                        validate(row, scenario, name, duration)
                        row.update(repeat=str(repeat), mode='heavy', seed='42')
                        rows.append(row)
                        summarize(root, rows)
                        if interrupted(row, duration):
                            raise RuntimeError('Time and sampling gap detected. Run again with -Resume.')
                        print(f"  {float(row['successRps']):.2f} ok/s p95={row['p95']} ms errors={row['errors']}")
        finally:
            compose('up', '-d')


if __name__ == '__main__':
    main()
