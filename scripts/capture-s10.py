"""Record only the demo listener ports inside the Docker LB namespace, with no TLS keys."""
import http.client
from pathlib import Path
import ssl
import subprocess
import time


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True, timeout=90).strip()


def main():
    folder = Path('reports/stage3')
    folder.mkdir(parents=True, exist_ok=True)
    dest = folder / 's10.pcap'
    context = ssl.create_default_context(cafile='.tls/server.pem')
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    cid = docker('run', '-d', '--rm', '--network', 'container:ltm-lb',
                 '--entrypoint', 'sleep', 'alpine/socat:latest', '300')
    try:
        docker('exec', cid, 'apk', 'add', '--no-cache', 'tcpdump')
        docker('exec', '-d', cid, 'tcpdump', '-p', '-i', 'any', '--immediate-mode', '-U', '-s', '0',
               '-w', '/tmp/s10.pcap', 'tcp and (port 8080 or port 8443)')
        for _ in range(30):
            if docker('exec', cid, 'sh', '-c', 'test -s /tmp/s10.pcap && echo ready || true'):
                break
            time.sleep(.1)
        else:
            raise RuntimeError('tcpdump not ready')
        for client in (http.client.HTTPConnection('127.0.0.1', 18880, timeout=5),
                       http.client.HTTPSConnection('127.0.0.1', 18443, timeout=5, context=context)):
            try:
                client.request('GET', '/api/info', headers={'X-Request-Id': 'demo-s10'})
                response = client.getresponse()
                body = response.read()
                if response.status != 200 or b'demo-s10' not in body:
                    raise RuntimeError(body)
                print(client.port, response.status, body)
            finally:
                client.close()
        time.sleep(1.5)
        docker('exec', cid, 'killall', '-INT', 'tcpdump')
        time.sleep(.3)
        docker('cp', cid + ':/tmp/s10.pcap', str(dest))
        for port in (8080, 8443):
            raw = subprocess.check_output(['docker', 'exec', cid, 'tcpdump', '-nn', '-A', '-r',
                                           '/tmp/s10.pcap', 'tcp', 'port', str(port)])
            if not raw or any((x in raw) != (port == 8080)
                              for x in [b'GET /api/info', b'demo-s10', b'"requestCount"']):
                raise RuntimeError(f'Unexpected capture on port {port}')
        print(dest, dest.stat().st_size, 'bytes, cleartext checks passed')
    finally:
        docker('stop', '-t', '1', cid)


if __name__ == '__main__':
    main()
