#!/usr/bin/env python3
"""Exercise the real Java HTTP bridge and SDK against a loopback printer."""
import concurrent.futures
import http.client
import json
import os
from pathlib import Path
import socket
import socketserver
import subprocess
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
STATUS = (b'\x02030,0,0,0200,000,0,0,0,000,0,0,0\x03\r\n'
          b'\x02000,0,0,0,0,0,0,0,00000000,1,000\x03\r\n'
          b'\x021234,0\x03\r\n')


class Printer(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(5)
        data = self.request.recv(1024 * 1024)
        if b'~HS' in data or b'\x10HS' in data:
            entered.set()
            release.wait(3)
            self.request.sendall(STATUS)
        else:
            received.append(data)


class Smoke(unittest.TestCase):
    def request(self, path, method='GET', body=None, token='test-token', content_type='application/json'):
        connection = http.client.HTTPConnection('127.0.0.1', port, timeout=10)
        headers = {'Authorization': 'Bearer ' + token, 'Content-Type': content_type}
        if path == '/api/config' and method == 'PUT':
            headers['Origin'] = f'http://127.0.0.1:{port}'
        connection.request(method, path, body, headers)
        response = connection.getresponse()
        result = (response.status, json.loads(response.read()))
        connection.close()
        return result

    def test_bridge(self):
        self.assertEqual(self.request('/health')[0], 200)
        status, mqtt = self.request('/api/mqtt')
        self.assertEqual(status, 200)
        self.assertFalse(mqtt['data']['enabled'])
        status, result = self.request('/api/mqtt', 'PUT', json.dumps({k:v for k,v in dict(mqtt['data'], password='').items() if k != 'passwordConfigured'}))
        self.assertEqual(status, 200, result)
        self.assertFalse(result['data']['restartRequired'])
        self.assertEqual(self.request('/api/mqtt', 'PUT', json.dumps({k:v for k,v in dict(mqtt['data'], password='').items() if k != 'passwordConfigured'}))[0], 409)
        fresh = self.request('/api/mqtt')[1]['data']
        fresh.pop('passwordConfigured')
        fresh['password'] = ''
        fresh['broker'] = 'http://invalid:1883'
        self.assertEqual(self.request('/api/mqtt', 'PUT', json.dumps(fresh))[0], 400)
        self.assertEqual(self.request('/api/mqtt', token='wrong')[0], 401)
        self.assertEqual(self.request('/health', token='wrong')[0], 401)
        self.assertEqual(self.request('/missing')[0], 404)
        self.assertEqual(self.request('/printers/missing/status')[0], 404)
        self.assertEqual(self.request('/printers/label/jobs')[0], 405)
        for body in ['{', '{}', '{"zpl":12}', '{"zpl":"bad"}', '{"zpl":"^XA^XZ"} {}']:
            self.assertEqual(self.request('/printers/label/jobs', 'POST', body)[0], 400)
        self.assertEqual(self.request('/printers/label/jobs', 'POST', '{}', content_type='text/plain')[0], 415)
        self.assertEqual(self.request('/printers/label/jobs', 'POST', 'x' * (1024 * 1024 + 1))[0], 413)
        zpl = '^XA^FO30,30^A0N,30,30^FDNova Test^FS^XZ'
        status, data = self.request('/printers/label/jobs', 'POST', json.dumps({'zpl': zpl}))
        self.assertEqual(status, 200)
        self.assertEqual(data['data']['state'], 'sent')
        self.assertFalse(data['data']['completionConfirmed'])
        for _ in range(50):
            if received:
                break
            time.sleep(0.02)
        self.assertEqual(received, [zpl.encode()])
        with concurrent.futures.ThreadPoolExecutor() as executor:
            pending = executor.submit(self.request, '/printers/label/status')
            self.assertTrue(entered.wait(5))
            current = self.request('/api/config')[1]['data']
            current.pop('server')
            self.assertEqual(self.request('/api/config', 'PUT', json.dumps(current))[0], 409)
            self.assertEqual(self.request('/printers/alias/jobs', 'POST', json.dumps({'zpl': zpl}))[0], 409)
            release.set()
            status, data = pending.result()
            self.assertEqual(status, 200, data)
            self.assertTrue(data['data']['ready'])
        self.assertEqual(self.request('/printers/offline/status')[0], 502)
        status, data = self.request('/printers/offline/jobs', 'POST', json.dumps({'zpl': zpl}))
        self.assertEqual(status, 502)
        self.assertEqual(data['code'], 'print_result_unknown')
        self.assertEqual(self.request('/api/config', token='wrong')[0], 401)
        current = self.request('/api/config')[1]['data']
        current.pop('server')
        invalid = dict(current, timeoutMs=99)
        self.assertEqual(self.request('/api/config', 'PUT', json.dumps(invalid))[0], 400)
        invalid = dict(current, printers=[current['printers'][0], current['printers'][0]])
        self.assertEqual(self.request('/api/config', 'PUT', json.dumps(invalid))[0], 400)
        status, saved = self.request('/api/config', 'PUT', json.dumps(dict(current, timeoutMs=2000)))
        self.assertEqual(status, 200, saved)
        self.assertEqual(self.request('/api/config', 'PUT', json.dumps(current))[0], 409)
        config_path = Path(process.args[1])
        self.assertIn('printer.timeout-ms=2000', config_path.read_text())
        current = saved['data']
        current.pop('server')
        current['printers'] = []
        status, saved = self.request('/api/config', 'PUT', json.dumps(current))
        self.assertEqual(status, 200, saved)
        self.assertEqual(self.request('/printers/label/status')[0], 404)
        current = saved['data']
        current.pop('server')
        current['printers'] = [{'id': 'new-label', 'host': '127.0.0.1', 'port': printer.server_address[1]}]
        status, saved = self.request('/api/config', 'PUT', json.dumps(current))
        self.assertEqual(status, 200, saved)
        self.assertEqual(self.request('/printers/new-label/status')[0], 200)
        config_path.write_text(config_path.read_text() + '\n# external edit\n')
        current = saved['data']
        current.pop('server')
        self.assertEqual(self.request('/api/config', 'PUT', json.dumps(current))[0], 409)
        connection = http.client.HTTPConnection('127.0.0.1', port)
        connection.request('GET', '/')
        response = connection.getresponse()
        self.assertEqual(response.status, 200)
        self.assertIn('打印机配置', response.read().decode())
        connection.close()
        connection = http.client.HTTPConnection('127.0.0.1', port)
        connection.request('PUT', '/api/config', json.dumps(current), {
            'Content-Type': 'application/json', 'Authorization': 'Bearer test-token', 'Origin': 'http://foreign.example'})
        response = connection.getresponse()
        self.assertEqual(response.status, 403)
        response.read()
        connection.close()


if __name__ == '__main__':
    received = []
    entered = threading.Event()
    release = threading.Event()
    with socketserver.ThreadingTCPServer(('127.0.0.1', 0), Printer) as printer:
        threading.Thread(target=printer.serve_forever, daemon=True).start()
        with socket.socket() as available:
            available.bind(('127.0.0.1', 0))
            port = available.getsockname()[1]
        with socket.socket() as offline:
            offline.bind(('127.0.0.1', 0))
            offline_port = offline.getsockname()[1]
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / 'bridge.properties'
            config.write_text(f'server.port={port}\nprinters=label,alias,offline\n'
                              f'printer.label.host=127.0.0.1\nprinter.label.port={printer.server_address[1]}\n'
                              f'printer.alias.host=127.0.0.1\nprinter.alias.port={printer.server_address[1]}\n'
                              f'printer.offline.host=127.0.0.1\nprinter.offline.port={offline_port}\n'
                              'printer.timeout-ms=1000\n')
            environment = dict(os.environ, ZEBRA_BRIDGE_TOKEN='test-token')
            process = subprocess.Popen([str(ROOT / 'run.sh'), str(config)], env=environment,
                                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            try:
                for _ in range(100):
                    if process.poll() is not None:
                        raise RuntimeError(process.stdout.read())
                    try:
                        with socket.create_connection(('127.0.0.1', port), timeout=0.1):
                            break
                    except OSError:
                        time.sleep(0.05)
                result = unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(Smoke))
            finally:
                release.set()
                process.terminate()
                output, _ = process.communicate(timeout=15)
                print(output.strip())
                printer.shutdown()
            raise SystemExit(0 if result.wasSuccessful() else 1)
