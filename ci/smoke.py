"""Run in a disposable Android emulator with the CI debug build installed."""
import collections
import http.server
import json
import os
from pathlib import Path
import re
import subprocess
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET

PKG = 'app.sxcu'
COMPONENT = f'{PKG}/.MainActivity'
PORT = 18765
ORIGIN = f'http://127.0.0.1:{PORT}'
COUNTS = collections.Counter()
DEST = Path('screens')
DEST.mkdir(exist_ok=True)

class Fixture(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        COUNTS[self.path] += 1
        received = self.rfile.read(int(self.headers['Content-Length']))
        assert json.loads(received) == {'text': 'sxcu-smoke-test'}, received
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'{"url":"https://cdn.example.org/abc"}')

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path)
        COUNTS[path.path] += 1
        assert urllib.parse.parse_qs(path.query) == {'url': ['https://cdn.example.org/abc']}
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'https://s.example.org/z')

def adb(*args, data=None):
    return subprocess.run(('adb', *args), input=data, capture_output=True, check=True, timeout=30).stdout

def nodes():
    # A dump fails while the window is settling. Report nothing so the caller polls again.
    adb('shell', 'rm', '-f', '/sdcard/sxcu.xml')
    try:
        adb('shell', 'uiautomator', 'dump', '/sdcard/sxcu.xml')
        return list(ET.fromstring(adb('exec-out', 'cat', '/sdcard/sxcu.xml')).iter('node'))
    except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
        return []

def node(label):
    deadline = time.monotonic() + 45
    available = []
    while time.monotonic() < deadline:
        available = nodes()
        for n in available:
            if label in (n.get('text'), n.get('content-desc')):
                return n
        # A freshly booted emulator can raise an unrelated "isn't responding" dialog.
        if any("isn't responding" in (n.get('text') or '') for n in available):
            for n in available:
                if n.get('text') == 'Wait':
                    x1, y1, x2, y2 = (int(i) for i in re.findall(r'\d+', n.get('bounds')))
                    adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
        time.sleep(.5)
    screenshot('failure')
    print(adb('logcat', '-d', '-b', 'crash', '-t', '200').decode(errors='replace'), flush=True)
    print(adb('logcat', '-d', '-t', '300', 'AndroidRuntime:E', 'ActivityTaskManager:I', 'ActivityManager:I', '*:S').decode(errors='replace'), flush=True)
    raise AssertionError(f'{label!r} not visible: {[n.get("text") for n in available if n.get("text")]}')

def tap(label):
    # A tap during a scroll is swallowed or misses, so wait for the target to stop moving.
    before, after = None, node(label).get('bounds')
    while before != after:
        time.sleep(.5)
        before, after = after, node(label).get('bounds')
    bounds = [int(i) for i in re.findall(r'\d+', after)]
    x1, y1, x2, y2 = bounds
    adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))

def screenshot(name):
    png = adb('exec-out', 'screencap', '-p')
    assert png.startswith(b'\x89PNG')
    (DEST / f'{name}.png').write_bytes(png)

def prefs():
    # Seed only dummy import results. The picker/sandbox import path is separate.
    upload = {'Version': '21.0.0', 'Name': 'Local fixture', 'DestinationType': 'TextUploader',
              'RequestURL': ORIGIN + '/upload', 'Body': 'JSON', 'Data': '{"text":"{input}"}', 'URL': '{json:url}'}
    shorten = {'Version': '21.0.0', 'Name': 'Local shortener', 'DestinationType': 'URLShortener',
               'RequestURL': ORIGIN + '/shorten', 'RequestMethod': 'GET', 'Parameters': {'url': '{input}'}}
    root = ET.Element('map')
    for name, value in {'profiles': json.dumps({'fixture': json.dumps(upload), 'short': json.dumps(shorten)}),
                        'dest_TEXT': 'fixture', 'dest_SHORTEN': 'short'}.items():
        ET.SubElement(root, 'string', name=name).text = value
    ET.SubElement(root, 'boolean', name='shorten', value='true')
    ET.SubElement(root, 'string', name='follow_up').text = 'QR'
    cmd = f"run-as {PKG} sh -c 'mkdir -p shared_prefs && cat > shared_prefs/uploaders.xml'"
    adb('shell', cmd, data=ET.tostring(root, encoding='utf-8', xml_declaration=True))

server = http.server.ThreadingHTTPServer(('127.0.0.1', PORT), Fixture)
threading.Thread(target=server.serve_forever, daemon=True).start()
adb('install', '-r', 'app/build/outputs/apk/debug/app-debug.apk')
adb('shell', 'pm', 'clear', PKG)
adb('shell', 'wm', 'size', '1080x2160')
adb('shell', 'wm', 'density', '420')
adb('reverse', f'tcp:{PORT}', f'tcp:{PORT}')
try:
    print(adb('shell', 'am', 'start', '-W', '-n', COMPONENT).decode(errors='replace'), flush=True)
    node('After upload tasks')
    node('Import SXCU')
    screenshot('01-empty-home')
    tap('Manage SXCU')
    node('Only import SXCU files you trust.')
    screenshot('02-empty-profiles')
    adb('shell', 'am', 'force-stop', PKG)
    prefs()
    adb('shell', 'am', 'start', '-n', COMPONENT)
    tap('Manage SXCU')
    node('Local shortener')
    screenshot('03-profiles')
    adb('shell', 'am', 'start', '-n', COMPONENT, '-a', 'android.intent.action.SEND', '-t', 'text/plain',
        '--es', 'android.intent.extra.TEXT', 'sxcu-smoke-test')
    node('Shared to SXCU')
    screenshot('04-shared-input')
    assert not COUNTS, COUNTS
    tap('Upload')
    node('Send over unencrypted HTTP?')
    tap('Send')
    node('Send over unencrypted HTTP?')
    tap('Send')
    node('QR code for the result URL')
    screenshot('05-qr')
    tap('Back')
    node('https://s.example.org/z')
    screenshot('06-result')
    assert COUNTS == {'/upload': 1, '/shorten': 1}, COUNTS
    print('Emulator smoke passed: incoming text waits for user, uploads once, shortens once, automatic QR and result link.')
finally:
    server.shutdown()
    adb('reverse', '--remove', f'tcp:{PORT}')
