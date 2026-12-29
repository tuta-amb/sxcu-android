"""Run in a disposable Android emulator with the minified CI smoke build installed."""
import collections
import http.server
import json
from pathlib import Path
import re
import subprocess
import struct
import zlib
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET

PKG = 'app.sxcu'
COMPONENT = f'{PKG}/.MainActivity'
PORT = 18765
ORIGIN = f'http://127.0.0.1:{PORT}'
# Loopback never warns. 0.0.0.0 reaches the same fixture and is not exempt, so it exercises the warning.
WARNED = f'http://0.0.0.0:{PORT}'
COUNTS = collections.Counter()
BATCH = threading.Barrier(2, timeout=20)
READY = threading.Event()
RELEASE_BATCH = threading.Event()
DEST = Path('screens')
DEST.mkdir(exist_ok=True)

class Fixture(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        COUNTS[self.path] += 1
        received = self.rfile.read(int(self.headers['Content-Length']))
        if self.path == '/batch':
            assert received in (b'A' * 81920, b'B' * 122880), len(received)
            BATCH.wait()  # Both uploads must reach the server before either gets a response.
            READY.set()
            assert RELEASE_BATCH.wait(60)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'https://cdn.example.org/' + received[:1].lower())
            return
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

def node(*labels):
    deadline = time.monotonic() + 45
    available = []
    while time.monotonic() < deadline:
        available = nodes()
        for n in available:
            if n.get('text') in labels or n.get('content-desc') in labels:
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
    raise AssertionError(f'{labels!r} not visible: {[n.get("text") for n in available if n.get("text")]}')

def tap(*labels):
    # A tap during a scroll is swallowed or misses, so wait for the target to stop moving.
    before, after = None, node(*labels).get('bounds')
    while before != after:
        time.sleep(.5)
        before, after = after, node(*labels).get('bounds')
    bounds = [int(i) for i in re.findall(r'\d+', after)]
    x1, y1, x2, y2 = bounds
    adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))

def screenshot(name):
    png = adb('exec-out', 'screencap', '-p')
    assert png.startswith(b'\x89PNG')
    (DEST / f'{name}.png').write_bytes(png)

def background_rgb(png):
    # Read one pixel in Android's RGB/RGBA, eight-bit, non-interlaced capture.
    w, h, depth, mode, _, _, interlace = struct.unpack('>IIBBBBB', png[16:29])
    assert depth == 8 and mode in (2, 6) and interlace == 0
    channels = 4 if mode == 6 else 3
    blocks = []
    offset = 8
    while offset + 12 <= len(png):
        length = struct.unpack_from('>I', png, offset)[0]
        if png[offset+4:offset+8] == b'IDAT':
            blocks.append(png[offset+8:offset+8+length])
        offset += 12 + length
    rows = zlib.decompress(b''.join(blocks))
    # Filtering depends only on earlier bytes and rows, so read just the first 17 pixels.
    prev = bytearray(17 * channels)
    for y in range(h // 2 + 1):
        start = y * (w * channels + 1)
        filt = rows[start]
        row = bytearray(rows[start+1:start+1+len(prev)])
        for i in range(len(row)):
            a = row[i-channels] if i >= channels else 0
            b = prev[i]
            c = prev[i-channels] if i >= channels else 0
            if filt == 4:
                distances = (abs(b-c), abs(a-c), abs(a+b-2*c))
                add = (a, b, c)[distances.index(min(distances))]
            else:
                add = (0, a, b, (a+b)//2)[filt]
            row[i] = (row[i] + add) & 255
        prev = row
    return bytes(prev[16 * channels:16 * channels + 3])

def prefs(batch=False):
    # Seed only dummy import results. The picker/sandbox import path is separate.
    upload = {'Version': '21.0.0', 'Name': 'Local fixture', 'DestinationType': 'TextUploader',
              'RequestURL': WARNED + '/upload', 'Body': 'JSON', 'Data': '{"text":"{input}"}', 'URL': '{json:url}'}
    shorten = {'Version': '21.0.0', 'Name': 'Local shortener', 'DestinationType': 'URLShortener',
               'RequestURL': ORIGIN + '/shorten', 'RequestMethod': 'GET', 'Parameters': {'url': '{input}'}}
    files = {'Version': '21.0.0', 'Name': 'Files fixture', 'DestinationType': 'FileUploader',
             'RequestURL': ORIGIN + '/batch', 'Body': 'Binary'}
    root = ET.Element('map')
    for name, value in {'profiles': json.dumps({'fixture': json.dumps(upload), 'short': json.dumps(shorten), 'files': json.dumps(files)}),
                        'dest_TEXT': 'fixture', 'dest_SHORTEN': 'short', 'dest_FILE': 'files'}.items():
        ET.SubElement(root, 'string', name=name).text = value
    ET.SubElement(root, 'boolean', name='shorten', value=str(not batch).lower())
    ET.SubElement(root, 'string', name='follow_up').text = 'NONE' if batch else 'QR'
    # The smoke build is not debuggable, so seed as root and hand the files back to the app.
    home = f'/data/data/{PKG}'
    uid = adb('shell', 'stat', '-c', '%u', home).decode().strip()
    cmd = (f'mkdir -p {home}/shared_prefs && cat > {home}/shared_prefs/uploaders.xml && '
           f'chown -R {uid}:{uid} {home}/shared_prefs && restorecon -R {home}/shared_prefs')
    adb('shell', cmd, data=ET.tostring(root, encoding='utf-8', xml_declaration=True))

server = http.server.ThreadingHTTPServer(('127.0.0.1', PORT), Fixture)
threading.Thread(target=server.serve_forever, daemon=True).start()
adb('root')
adb('wait-for-device')
# A slow runner's launcher can raise an ANR dialog that swallows taps.
adb('shell', 'settings', 'put', 'global', 'hide_error_dialogs', '1')
adb('install', '-r', 'app/build/outputs/apk/smoke/app-smoke.apk')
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
    tap('Back')
    tap('Appearance')
    tap('Dark')
    tap('OLED black in dark mode')
    for _ in range(3):
        node('OLED black in dark mode')
        png = adb('exec-out', 'screencap', '-p')
        if background_rgb(png) == bytes(3):
            (DEST / '09-appearance.png').write_bytes(png)
            break
        tap('OLED black in dark mode')
    else:
        screenshot('failure')
        raise AssertionError('OLED appearance did not render an RGB black background')
    adb('shell', 'am', 'force-stop', PKG)
    prefs()
    adb('shell', 'am', 'start', '-n', COMPONENT)
    tap('Manage SXCU')
    node('Local shortener')
    screenshot('03-profiles')
    adb('shell', 'am', 'start', '-n', COMPONENT, '-a', 'android.intent.action.SEND', '-t', 'text/plain',
        '--es', 'android.intent.extra.TEXT', 'sxcu-smoke-test')
    # Sharing starts the upload itself. The unencrypted-HTTP prompt still holds it back.
    node('Send over unencrypted HTTP?')
    assert not COUNTS, COUNTS
    tap('Cancel')
    node('Not sent.')
    assert not COUNTS, COUNTS
    tap('Back')
    node('Shared to SXCU')
    node('sxcu-smoke-test')
    screenshot('04-shared-input')
    tap('Upload')
    node('Send over unencrypted HTTP?')
    tap("Don't warn again")
    # The shortener is on 127.0.0.1 and must not ask.
    node('QR code for the result URL')
    screenshot('05-qr')
    tap('Back')
    node('https://s.example.org/z')
    screenshot('06-result')
    assert COUNTS == {'/upload': 1, '/shorten': 1}, COUNTS
    print('Single upload and QR passed.')
    # The approval is remembered for this profile and host across restarts.
    adb('shell', 'am', 'force-stop', PKG)
    adb('shell', 'am', 'start', '-n', COMPONENT, '-a', 'android.intent.action.SEND', '-t', 'text/plain',
        '--es', 'android.intent.extra.TEXT', 'sxcu-smoke-test')
    node('QR code for the result URL')
    assert COUNTS == {'/upload': 2, '/shorten': 2}, COUNTS
    adb('shell', 'am', 'force-stop', PKG)
    prefs(batch=True)
    for name, content in [('alpha.txt', b'A' * 81920), ('bravo.txt', b'B' * 122880)]:
        location = Path('/tmp') / name
        location.write_bytes(content)
        adb('push', str(location), '/sdcard/Download/' + name)
    adb('shell', 'am', 'start', '-n', COMPONENT, '-a', 'android.intent.action.SEND', '-t', 'text/plain',
        '--es', 'android.intent.extra.TEXT', 'batch-input')
    node('Send over unencrypted HTTP?')
    tap('Cancel')
    node('Not sent.')
    tap('Back')
    node('Shared to SXCU')
    tap('File')
    tap('Choose files')
    # DocumentsUI starts in Recent; the pushed fixture files are in Downloads.
    tap('Show roots')
    tap('Downloads')
    bounds = [int(i) for i in re.findall(r'\d+', node('alpha.txt').get('bounds'))]
    x, y = (bounds[0] + bounds[2]) // 2, (bounds[1] + bounds[3]) // 2
    adb('shell', 'input', 'swipe', str(x), str(y), str(x), str(y), '800')
    tap('bravo.txt')
    tap('Select', 'SELECT', 'Open', 'OPEN')
    node('alpha.txt')
    node('bravo.txt')
    tap('Upload')
    assert READY.wait(25), 'Two simultaneous uploads did not reach the server'
    node('alpha.txt'); node('bravo.txt')
    screenshot('07-progress')
    RELEASE_BATCH.set()
    node('https://cdn.example.org/a'); node('https://cdn.example.org/b')
    assert COUNTS == {'/upload': 2, '/shorten': 2, '/batch': 2}, COUNTS
    screenshot('08-batch-results')
    tap('Dismiss alpha.txt')
    node('https://cdn.example.org/b')
    assert all(n.get('text') != 'alpha.txt' for n in nodes())
    assert COUNTS == {'/upload': 2, '/shorten': 2, '/batch': 2}, COUNTS
    print('Two file uploads overlapped and returned the right labeled URLs.')
    # Senders that ask for a new task must still land in the one running instance.
    for text in ('again-1', 'again-2'):
        adb('shell', 'am', 'start', '-W', '-f', '0x18080000', '-n', COMPONENT, '-a', 'android.intent.action.SEND',
            '-t', 'text/plain', '--es', 'android.intent.extra.TEXT', text)
        node('Send over unencrypted HTTP?')
        tap('Cancel')
        node('Not sent.')
    # A share replayed from Recents must not upload again.
    adb('shell', 'am', 'start', '-W', '-f', '0x10100000', '-n', COMPONENT, '-a', 'android.intent.action.SEND',
        '-t', 'text/plain', '--es', 'android.intent.extra.TEXT', 'replayed')
    time.sleep(3)
    assert all(n.get('text') != 'Send over unencrypted HTTP?' for n in nodes())
    stack = adb('shell', 'dumpsys', 'activity', 'activities').decode(errors='replace')
    instances = set(re.findall(r'ActivityRecord\{(\w+) u\d+ app\.sxcu/\.MainActivity', stack))
    assert len(instances) == 1, instances
    print('Repeated shares reused one instance.')
finally:
    RELEASE_BATCH.set()
    server.shutdown()
    subprocess.run(('adb', 'reverse', '--remove', f'tcp:{PORT}'), check=False, timeout=10)
