"""S10: compare fresh connections separately from HTTP/1.1 keep-alive."""
import argparse
import csv
import http.client
import json
from pathlib import Path
import ssl
import subprocess
import tempfile
import time
import urllib.request

from benchmark import write

COMPOSE = ['docker', 'compose', '-f', 'docker-compose.yml', '-f', 'docker-compose.local.yml',
           '-f', 'docker-compose.tls.yml']
URLS = {'http': 'http://127.0.0.1:18880/api/info', 'https': 'https://127.0.0.1:18443/api/info'}
CERT = '.tls/server.pem'


def ready():
    for _ in range(60):
        time.sleep(.5)
        try:
            with urllib.request.urlopen('http://127.0.0.1:8081/api/snapshot', timeout=2) as r:
                snapshot = json.load(r)
            if (len(snapshot['backends']) == 3 and all(b['status'] == 'UP' for b in snapshot['backends'])
                    and snapshot['scoring']['selection'] == 'P2C'):
                return
        except OSError:
            continue
    raise RuntimeError('Demo stack not ready')


def fresh(root):
    ctx = ssl.create_default_context(cafile=CERT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    rows = []
    for i in range(110):
        for scheme in (list(URLS) if i % 2 == 0 else reversed(URLS)):
            client = (http.client.HTTPConnection('127.0.0.1', 18880, timeout=5) if scheme == 'http'
                      else http.client.HTTPSConnection('127.0.0.1', 18443, timeout=5, context=ctx))
            try:
                t0 = time.perf_counter_ns()
                client.connect()
                t1 = time.perf_counter_ns()
                if scheme == 'https' and client.sock.session_reused:
                    raise RuntimeError('Expected a fresh TLS session')
                client.request('GET', '/api/info', headers={'Connection': 'close'})
                response = client.getresponse()
                body = response.read()
                t2 = time.perf_counter_ns()
                if response.status != 200 or json.loads(body)['id'] not in ('A', 'B', 'C'):
                    raise RuntimeError('Invalid response')
                if i >= 10:
                    rows.append(dict(pair=i - 9, scheme=scheme, connectMs=(t1-t0)/1e6, totalMs=(t2-t0)/1e6))
            finally:
                client.close()
    write(root / 'fresh.csv', rows)


def steady(root):
    rows = []
    for i in range(5):
        for scheme in (list(URLS) if i % 2 == 0 else reversed(URLS)):
            print('Block', i+1, scheme, flush=True)
            time.sleep(5)
            with tempfile.TemporaryDirectory() as folder:
                cmd = ['java', '-jar', 'loadgen/target/loadgen.jar', 'experiment',
                       '--url', URLS[scheme], '--admin', 'ws://127.0.0.1:8081/ws/admin',
                       '--algorithms', 'DYNAMIC_WEIGHTED_SCORING', '--selection', 'P2C',
                       '--scenario', 'S10', '--label', scheme, '--concurrency', '16',
                       '--duration-s', '60', '--warmup-s', '15', '--repeats', '1', '--out', folder]
                if scheme == 'https':
                    cmd.extend(['--ca-cert', CERT])
                subprocess.run(cmd, check=True, timeout=150, stdout=subprocess.DEVNULL)
                path, = Path(folder).glob('*.csv')
                with path.open(encoding='utf8', newline='') as f:
                    row, = csv.DictReader(f)
                if not (60 <= float(row['durationS']) <= 72 and int(row['lbCpuSamples']) >= 100):
                    raise RuntimeError(f'Interrupted measurement: {row}')
                row['repeat'] = i+1
                rows.append(row)
                write(root / 'keepalive.csv', rows)
                print(row['throughput'], 'RPS, p95', row['p95'], 'ms, errors', row['errors'], flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--out', type=Path, default=Path('reports/stage3'))
    root = p.parse_args().out
    root.mkdir(parents=True, exist_ok=True)
    if any((root / f).exists() for f in ['keepalive.csv', 'fresh.csv']):
        p.error('Choose a fresh --out directory')
    config = json.loads(Path('config/lb-docker.json').read_text())
    config['logging']['accessLog'] = False
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        cfg = Path(tmp) / 'lb.json'
        cfg.write_text(json.dumps(config))
        override = {'services': {'lb': {'volumes': [{'type': 'bind', 'source': cfg.resolve().as_posix(),
                                                   'target': '/app/config/lb-docker.json', 'read_only': True}]}}}
        try:
            subprocess.run(COMPOSE + ['stop', 'console'], check=True)
            subprocess.run(COMPOSE + ['-f', '-', 'up', '-d', 'lb', 'admin-proxy'],
                           text=True, input=json.dumps(override), check=True)
            ready()
            fresh(root)
            steady(root)
        finally:
            subprocess.run(COMPOSE + ['up', '-d'], check=True)
            ready()


if __name__ == '__main__':
    main()
