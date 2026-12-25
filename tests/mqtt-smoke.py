"""Real MQTT broker + SDK integration. Requires amqtt and paho-mqtt."""
import asyncio, json, os, socket, socketserver, subprocess, tempfile, threading, time
from pathlib import Path
from amqtt.broker import Broker
import paho.mqtt.client as mqtt

ROOT = Path(__file__).resolve().parents[1]
def port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0)); return sock.getsockname()[1]
def wait(test, seconds=20):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if test(): return
        time.sleep(.05)
    raise AssertionError('Timed out waiting for expected MQTT behavior')
received=[]; messages=[]
class Printer(socketserver.BaseRequestHandler):
    def handle(self):
        data=self.request.recv(65536)
        if b'\x10HS' in data:
            self.request.sendall(b'\x02030,0,0,0200,000,0,0,0,000,0,0,0\x03\r\n\x02000,0,0,0,0,0,0,0,00000000,1,000\x03\r\n\x021234,0\x03\r\n')
        else: received.append(data)
async def main():
    broker_port=port(); http_port=port()
    broker=Broker({'listeners':{'default':{'type':'tcp','bind':f'127.0.0.1:{broker_port}'}},
                   'plugins':{'amqtt.plugins.authentication.AnonymousAuthPlugin':{'allow_anonymous':True}}})
    await broker.start()
    loop = asyncio.get_running_loop()
    def checks():
        with socketserver.ThreadingTCPServer(('127.0.0.1',0),Printer) as printer, tempfile.TemporaryDirectory() as directory:
            threading.Thread(target=printer.serve_forever,daemon=True).start()
            config=Path(directory)/'bridge.properties'
            config.write_text(f'server.port={http_port}\nprinters=label\nprinter.label.host=127.0.0.1\nprinter.label.port={printer.server_address[1]}\nmqtt.enabled=true\nmqtt.broker=tcp://127.0.0.1:{broker_port}\nmqtt.interval-seconds=1\n')
            client=mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
            client.on_message=lambda c,u,m: messages.append((m.topic,m.payload))
            client.on_connect=lambda c,u,f,r,p: c.subscribe('nova/zebra/#',1)
            client.connect('127.0.0.1',broker_port);client.loop_start()
            process=None
            def start(): return subprocess.Popen([str(ROOT/'run.sh'),str(config)],env=os.environ.copy(),stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            def stop():
                process.terminate(); process.wait(timeout=20)
            def send(job,expires=None,retained=False):
                command={'jobId':job,'zpl':'^XA^FDTest^FS^XZ','expiresAt':expires or int(time.time()*1000)+60000}
                client.publish('nova/zebra/label/command',json.dumps(command),qos=1,retain=retained).wait_for_publish()
            def result(job,state):
                return any(t.endswith('/result') and json.loads(p).get('jobId')==job and json.loads(p).get('state')==state for t,p in messages)
            try:
                process=start()
                wait(lambda:any(t.endswith('/status') and json.loads(p).get('ready') for t,p in messages))
                send('one');wait(lambda:result('one','sent'));assert len(received)==1
                send('one');time.sleep(2);assert len(received)==1
                send('expired',1);wait(lambda:result('expired','rejected'));assert len(received)==1
                stop();process=start();time.sleep(2);send('one');time.sleep(2);assert len(received)==1
                stop()
                journal=Path(directory)/'runtime/jobs'
                (journal/'label--crash.json').write_text(json.dumps({'printerId':'label','jobId':'crash','zpl':'^XA^XZ','expiresAt':int(time.time()*1000)+60000,'state':'sending','updatedAt':0}))
                process=start();wait(lambda:result('crash','unknown'));assert len(received)==1
                previous = len([1 for t,p in messages if t.endswith('/status')])
                asyncio.run_coroutine_threadsafe(broker.shutdown(), loop).result(10)
                time.sleep(2)
                asyncio.run_coroutine_threadsafe(broker.start(), loop).result(10)
                wait(lambda:len([1 for t,p in messages if t.endswith('/status')]) > previous, 30)
                send('retained',retained=True);time.sleep(2)
                # A retained publication can be delivered live with retained=False; never use retained commands.
                client.publish('nova/zebra/label/command',b'',1,True).wait_for_publish()
                print('MQTT status, print, duplicate, expiry, restart dedupe crash recovery and broker reconnect passed')
            finally:
                if process and process.poll() is None: stop()
                client.disconnect();client.loop_stop();printer.shutdown()
    try: await asyncio.to_thread(checks)
    finally: await broker.shutdown()
asyncio.run(main())
