"""PocketRig agent: collects sensors (LibreHardwareMonitor) and FPS (PresentMon)
and serves them as JSON on http://127.0.0.1:28260/stats. The phone reaches that port
through `adb reverse`, which this agent keeps alive while the phone is plugged in.

Run with administrator rights (the PocketRig scheduled task does this at logon).
Standard library only.
"""
import collections
import csv
import ctypes
import ctypes.wintypes as wt
import json
import secrets
import socket
import os
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote

import busy
import buttons
import clips
import lang
import panel
from lang import t

AGENT_VERSION = '0.3.0'
HERE = os.path.dirname(os.path.abspath(__file__))
PORT = 28260
BEACON_PORT = 28261         # UDP broadcast so the phone finds the laptop on Wi-Fi
INPUT_PORT = 28262          # touchpad/keyboard stream from the phone (token required)
VIDEO_PORT = 28263          # H.264 screen video for the phone (token required)
FW_RULE = 'PocketRig (phone)'
def _find_adb():
    import shutil
    for p in (os.path.join(HERE, 'vendor', 'platform-tools', 'adb.exe'), r'C:\platform-tools\adb.exe'):
        if os.path.exists(p):
            return p
    return shutil.which('adb') or os.path.join(HERE, 'vendor', 'platform-tools', 'adb.exe')


ADB = _find_adb()                # USB link to the phone (adb reverse); Wi-Fi works without it
PRESENTMON = os.path.join(HERE, 'vendor', 'presentmon', 'PresentMon.exe')
LOG = os.path.join(HERE, 'agent.log')
NOWIN = 0x08000000  # CREATE_NO_WINDOW

lock = threading.Lock()
sensors = []            # latest list of {hw, t, k, n, v}
sensors_at = 0.0
frames = collections.deque()   # (monotonic time, pid, app, ms_between_presents)
fps_status = 'starting'
adb_status = 'starting'


def log(msg):
    try:
        with open(LOG, 'a', encoding='utf-8') as f:
            f.write(time.strftime('%Y-%m-%d %H:%M:%S ') + msg + '\n')
        if os.path.getsize(LOG) > 1_000_000:
            os.replace(LOG, LOG + '.old')
    except OSError:
        pass


def is_admin():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


# ---------- sensors ----------
def sensors_loop():
    global sensors, sensors_at
    script = os.path.join(HERE, 'sensors.ps1')
    while True:
        try:
            p = subprocess.Popen(['powershell', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', script],
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                 encoding='utf-8', errors='replace', creationflags=NOWIN)
            for line in p.stdout:
                line = line.strip()
                if not line.startswith('['):
                    if line:
                        log('sensors: ' + line[:300])
                    continue
                try:
                    data = json.loads(line)
                except ValueError:
                    continue
                with lock:
                    sensors, sensors_at = data, time.time()
            log('sensors: process exited with %s' % p.wait())
        except Exception as e:
            log('sensors: %r' % e)
        time.sleep(5)


def pick(hw_type, kind, name, hw_contains=None):
    """First sensor value matching; `name` may be a tuple of alternatives (Intel/AMD/NVIDIA name things differently)."""
    names = name if isinstance(name, tuple) else (name,)
    for n in names:
        for s in sensors:
            if s['t'] == hw_type and s['k'] == kind and s['n'] == n and (hw_contains is None or hw_contains in s['hw']):
                return s['v']
    return None


def main_gpu():
    """The discrete card if there is one: NVIDIA, then AMD, then Intel."""
    present = {s['t'] for s in sensors}
    for t in ('GpuNvidia', 'GpuAmd', 'GpuIntel'):
        if t in present:
            return t
    return 'GpuNvidia'


def hw_name(hw_type):
    name = next((s['hw'] for s in sensors if s['t'] == hw_type), None)
    if not name:
        return None
    for junk in (' with Radeon Graphics', 'NVIDIA GeForce ', 'AMD Radeon ', ' GPU', 'AMD ', 'Intel(R) Core(TM) '):
        name = name.replace(junk, ' ' if junk.startswith(' ') and junk != ' GPU' else '')
    return ' '.join(name.split())


def nz(v):
    """LHM reports 0 for sensors it cannot read without the driver; show those as missing."""
    return v if v not in (None, 0) else None


# ---------- FPS ----------
user32 = ctypes.windll.user32


def foreground_pid():
    hwnd = user32.GetForegroundWindow()
    pid = wt.DWORD()
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    return pid.value


FPS_STALL_SEC = 40
fps_stalls = 0


def fps_loop():
    global fps_status
    if not is_admin():
        fps_status = 'no admin rights'
        log('fps: not elevated, PresentMon will not work')
        return
    while True:
        try:
            p = subprocess.Popen([PRESENTMON, '--output_stdout', '--no_console_stats', '--v1_metrics',
                                  '--session_name', 'PocketRig', '--stop_existing_session',
                                  '--exclude', 'dwm.exe', '--no_track_input', '--no_track_gpu'],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                 encoding='utf-8', errors='replace', creationflags=NOWIN)
            # drain stderr all the time: if nobody reads it, a full pipe blocks PresentMon and frames stop coming
            err_tail = collections.deque(maxlen=20)
            def drain(pipe=p.stderr, tail=err_tail):
                n = 0
                for line in pipe:
                    line = line.strip()
                    if line:
                        tail.append(line)
                        if n < 10:
                            log('fps: PresentMon says: ' + line[:200])
                        n += 1
            threading.Thread(target=drain, daemon=True).start()
            reader = csv.reader(p.stdout)
            header = []
            for header in reader:          # skip anything PresentMon prints before the CSV header
                if 'Application' in header:
                    break
                log('fps: skipped line %r' % header[:5])
            if 'Application' not in header:
                raise RuntimeError('no CSV header; stderr: ' + ' | '.join(err_tail)[:300])
            log('fps: header ' + ','.join(header))
            col = {h.lower(): i for i, h in enumerate(header)}
            ms_col = next((c for c in ('msbetweenpresents', 'msbetweenappstart', 'frametime', 'msbetweendisplaychange')
                           if c in col), None)
            if ms_col is None:
                raise RuntimeError('no frame time column')
            ia, ip, im = col['application'], col['processid'], col[ms_col]
            fps_status = 'ok'
            log('fps: PresentMon started, frame time column ' + ms_col)
            # watchdog: sometimes a fresh ETW session delivers nothing for minutes; restart it instead of waiting
            last_row = [time.monotonic(), False]
            def watchdog(proc=p, last=last_row):
                global fps_stalls
                while proc.poll() is None:
                    time.sleep(5)
                    if time.monotonic() - last[0] > FPS_STALL_SEC:
                        fps_stalls += 1
                        if fps_stalls <= 3:
                            log('fps: no frames for %d s, restarting PresentMon (if this repeats while a game runs, a trace session '
                                'left by another PresentMon-based tool may be in the way; a reboot clears it)' % FPS_STALL_SEC)
                        proc.kill()
                        return
            threading.Thread(target=watchdog, daemon=True).start()
            for row in reader:
                last_row[0] = time.monotonic()
                if not last_row[1]:
                    last_row[1] = True
                    log('fps: first frame from %s' % (row[ia] if len(row) > ia else '?'))
                if len(row) <= max(ia, ip, im):
                    continue
                try:
                    ms = float(row[im])
                    pid = int(row[ip])
                except ValueError:
                    continue
                now = time.monotonic()
                with lock:
                    frames.append((now, pid, row[ia], ms))
                    while frames and now - frames[0][0] > 10:
                        frames.popleft()
            fps_status = 'PresentMon exited'
            log('fps: PresentMon exited with %s %s' % (p.wait(), ' | '.join(err_tail)[:500]))
        except Exception as e:
            fps_status = 'error'
            log('fps: %r' % e)
        time.sleep(5)


def fps_summary():
    now = time.monotonic()
    with lock:
        recent = [f for f in frames if now - f[0] <= 1.0]
        window = list(frames)
    if not recent:
        return None
    counts = collections.Counter(f[1] for f in recent)
    fg = foreground_pid()
    pid = fg if counts.get(fg, 0) >= 5 else counts.most_common(1)[0][0]
    app = next(f[2] for f in recent if f[1] == pid)
    fps = counts[pid]
    times = sorted((f[3] for f in window if f[1] == pid and f[3] > 0), reverse=True)
    low1 = None
    if len(times) >= 30:
        worst = times[:max(1, len(times) // 100)]
        low1 = round(1000.0 / (sum(worst) / len(worst)))
    return {'value': fps, 'low1': low1, 'app': os.path.splitext(app)[0]}


# ---------- adb reverse ----------
def adb_restart():
    """The adb server sometimes hangs after Windows sleep and spins a CPU core; kill ours, the loop restarts it."""
    ps = ("Get-CimInstance Win32_Process -Filter \"Name='adb.exe'\" | "
          "Where-Object { $_.ExecutablePath -eq '%s' } | "
          "ForEach-Object { Stop-Process -Id $_.ProcessId -Force; $_.ProcessId }" % ADB)
    try:
        r = subprocess.run(['powershell', '-NoProfile', '-Command', ps], capture_output=True, text=True,
                           errors='replace', timeout=30, creationflags=NOWIN)
        log('adb: hung, killed server %s' % ' '.join(r.stdout.split()))
    except Exception as e:
        log('adb: restart failed %r' % e)


def adb_loop():
    global adb_status
    hangs = 0
    while True:
        try:
            out = subprocess.run([ADB, 'devices'], capture_output=True, text=True, timeout=10,
                                 creationflags=NOWIN).stdout
            # only USB devices: over Wi-Fi the phone talks to the agent directly
            devices = [l.split('\t')[0] for l in out.splitlines()[1:] if l.endswith('\tdevice') and ':' not in l.split('\t')[0]]
            if not devices:
                adb_status = 'phone not connected'
            for d in devices:
                lst = subprocess.run([ADB, '-s', d, 'reverse', '--list'], capture_output=True, text=True,
                                     timeout=10, creationflags=NOWIN).stdout
                for port in (PORT, INPUT_PORT, VIDEO_PORT):
                    if 'tcp:%d' % port not in lst:
                        subprocess.run([ADB, '-s', d, 'reverse', 'tcp:%d' % port, 'tcp:%d' % port],
                                       capture_output=True, timeout=10, creationflags=NOWIN)
                        log('adb: reverse %d set for %s' % (port, d))
                adb_status = 'ok'
            hangs = 0
        except subprocess.TimeoutExpired as e:
            adb_status = 'error'
            hangs += 1
            log('adb: %r' % e)
            if hangs >= 3:                  # ~45 s without an answer: the server is stuck
                adb_restart()
                hangs = 0
        except Exception as e:
            adb_status = 'error'
            log('adb: %r' % e)
        time.sleep(5)


# ---------- Wi-Fi ----------
def ensure_firewall():
    """Allow the agent's ports from the local subnet only (needs admin, which the agent has)."""
    for name, port in ((FW_RULE, PORT), (FW_RULE + ' input', INPUT_PORT), (FW_RULE + ' video', VIDEO_PORT)):
        try:
            out = subprocess.run(['netsh', 'advfirewall', 'firewall', 'show', 'rule', 'name=' + name],
                                 capture_output=True, text=True, errors='replace', timeout=20, creationflags=NOWIN)
            if out.returncode == 0 and str(port) in out.stdout:
                continue
            r = subprocess.run(['netsh', 'advfirewall', 'firewall', 'add', 'rule', 'name=' + name, 'dir=in',
                                'action=allow', 'protocol=TCP', 'localport=%d' % port, 'remoteip=localsubnet', 'profile=any'],
                               capture_output=True, text=True, errors='replace', timeout=20, creationflags=NOWIN)
            # netsh output is localized and its codepage varies, so log its text only when it failed
            log('firewall: add rule %s -> %s' % (name, 'ok' if r.returncode == 0 else 'failed %s: %s' % (r.returncode, r.stdout.strip()[:200])))
        except Exception as e:
            log('firewall: %r' % e)


def local_ipv4():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith(('127.', '169.254.')):
                ips.add(ip)
    except OSError:
        pass
    return ips


def beacon_loop():
    """Broadcast 'PCMON1 <port>' on every interface every 2 s; the phone takes the sender address."""
    msg = ('PCMON1 %d %s' % (PORT, socket.gethostname())).encode()
    while True:
        for ip in local_ipv4():
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sk:
                    sk.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    sk.bind((ip, 0))
                    sk.sendto(msg, ('255.255.255.255', BEACON_PORT))
            except OSError:
                pass
        time.sleep(2)


# ---------- PC control (Fn buttons) ----------
TOKEN_FILE = os.path.join(HERE, 'token.txt')
pc_state = {}
pc_lock = threading.Lock()
pc_proc = None


def load_token():
    """Shared secret for commands; the phone fetches it once over USB (127.0.0.1)."""
    try:
        t = open(TOKEN_FILE, encoding='ascii').read().strip()
        if len(t) >= 32:
            return t
    except OSError:
        pass
    t = secrets.token_hex(24)
    with open(TOKEN_FILE, 'w', encoding='ascii') as fh:
        fh.write(t)
    return t


TOKEN = load_token()

# Wi-Fi pairing: pair.ps1 asks for a 6-digit code (from this PC only); the phone sends it back to get TOKEN.
pairing = {'code': None, 'until': 0.0, 'tries': 0}
pair_lock = threading.Lock()


def pair_new():
    with pair_lock:
        pairing.update(code='%06d' % secrets.randbelow(1000000), until=time.time() + 600, tries=0)
        return pairing['code']


def pair_check(code):
    """True once for the right code within 10 minutes; five wrong guesses cancel the code."""
    with pair_lock:
        if not pairing['code'] or time.time() > pairing['until']:
            pairing['code'] = None
            return False
        if secrets.compare_digest(str(code), pairing['code']):
            pairing['code'] = None
            return True
        pairing['tries'] += 1
        if pairing['tries'] >= 5:
            pairing['code'] = None
        return False


def pc_cmd(cmd):
    """Send one command to pc.ps1 (started on demand) and return its JSON answer."""
    global pc_proc, pc_state
    with pc_lock:
        for _ in range(2):
            try:
                if pc_proc is None or pc_proc.poll() is not None:
                    pc_proc = subprocess.Popen(['powershell', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
                                                os.path.join(HERE, 'pc.ps1')],
                                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                               text=True, encoding='utf-8', errors='replace', creationflags=NOWIN)
                pc_proc.stdin.write(cmd + '\n')
                pc_proc.stdin.flush()
                line = pc_proc.stdout.readline()
                if line:
                    st = json.loads(line)
                    if 'error' not in st:
                        pc_state = st
                    return pc_state
            except Exception as e:
                log('pc: %r' % e)
            try:
                pc_proc.kill()
            except Exception:
                pass
            pc_proc = None
        return pc_state


def pc_state_loop():
    while True:
        pc_cmd('state')
        time.sleep(1)


KEYUP, EXTENDED = 2, 1
VK = {'vol_up': 0xAF, 'vol_down': 0xAE, 'mute': 0xAD, 'next': 0xB0, 'prev': 0xB1, 'play': 0xB3}


def tap(*vks, extended=False):
    """Press keys in order, release in reverse (a chord when several)."""
    fl = EXTENDED if extended else 0
    for vk in vks:
        user32.keybd_event(vk, 0, fl, 0)
    for vk in reversed(vks):
        user32.keybd_event(vk, 0, fl | KEYUP, 0)


def run_action(a):
    if a in ('vol_up', 'vol_down'):
        tap(VK[a], extended=True); tap(VK[a], extended=True)
    elif a == 'mute':
        tap(VK[a], extended=True)
    elif a in ('next', 'prev', 'play'):
        tap(VK[a], extended=True)
    elif a == 'mic':
        pc_cmd('mic')
    elif a == 'bright_up':
        pc_cmd('bright+')
    elif a == 'bright_down':
        pc_cmd('bright-')
    elif a == 'fan':
        pc_cmd('fan')                       # cycle quiet -> balanced -> performance (as Fn+Q)
    elif a == 'kb_light':
        pc_cmd('kb')                        # keyboard backlight off -> low -> high (as Fn+Space)
    elif a == 'refresh':
        pc_cmd('hz')                        # screen 60 Hz <-> panel maximum
    elif a == 'screenshot':
        tap(0x5B, 0x2C)                     # Win+PrtSc: saved to Pictures\Screenshots
    elif a == 'taskmgr':
        tap(0x11, 0x10, 0x1B)               # Ctrl+Shift+Esc
    elif a == 'desktop':
        tap(0x5B, 0x44)                     # Win+D
    elif a == 'display_off':
        user32.PostMessageW(0xFFFF, 0x0112, 0xF170, 2)   # broadcast SC_MONITORPOWER off
    elif a == 'lock':
        user32.LockWorkStation()
    elif a == 'sleep':
        threading.Timer(1.0, lambda: ctypes.windll.powrprof.SetSuspendState(False, False, False)).start()
    else:
        return False
    log('action ' + a)
    return True


# ---------- sleep / shutdown timer ----------
TIMER_FILE = os.path.join(HERE, 'timer.json')
timer = {}                      # {'do': 'sleep'|'shutdown', 'at': epoch seconds}
timer_lock = threading.Lock()


def timer_save():
    try:
        if timer:
            with open(TIMER_FILE, 'w', encoding='utf-8') as fh:
                json.dump(timer, fh)
        elif os.path.exists(TIMER_FILE):
            os.remove(TIMER_FILE)
    except OSError:
        pass


def timer_load():
    global timer
    try:
        t = json.load(open(TIMER_FILE, encoding='utf-8'))
        if t.get('do') in ('sleep', 'shutdown') and t.get('at', 0) > time.time() - 120:
            timer = t                    # survives an agent restart; a long-missed timer is dropped
        else:
            os.remove(TIMER_FILE)
    except (OSError, ValueError):
        pass


def timer_set(do, minutes):
    global timer
    with timer_lock:
        timer = {'do': do, 'at': time.time() + minutes * 60}
        timer_save()
    log('timer: %s in %d min' % (do, minutes))


def timer_cancel():
    global timer
    with timer_lock:
        timer = {}
        timer_save()
    log('timer: cancelled')


def timer_info():
    with timer_lock:
        if not timer:
            return None
        return {'do': timer['do'], 'left': max(0, int(timer['at'] - time.time()))}


def timer_loop():
    global timer
    timer_load()
    while True:
        time.sleep(1)
        with timer_lock:
            due = timer if timer and time.time() >= timer['at'] else None
            if due:
                timer = {}
                timer_save()
        if due:
            log('timer: firing ' + due['do'])
            if due['do'] == 'shutdown':
                subprocess.run(['shutdown', '/s', '/t', '0'], creationflags=NOWIN)
            else:
                ctypes.windll.powrprof.SetSuspendState(False, False, False)


# ---------- touchpad / keyboard (phone page "Тачпад") ----------
ULONG_PTR = ctypes.c_size_t


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [('dx', ctypes.c_long), ('dy', ctypes.c_long), ('mouseData', wt.DWORD), ('dwFlags', wt.DWORD),
                ('time', wt.DWORD), ('dwExtraInfo', ULONG_PTR)]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [('wVk', wt.WORD), ('wScan', wt.WORD), ('dwFlags', wt.DWORD), ('time', wt.DWORD),
                ('dwExtraInfo', ULONG_PTR)]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [('uMsg', wt.DWORD), ('wParamL', wt.WORD), ('wParamH', wt.WORD)]


class _INPUTUNION(ctypes.Union):
    _fields_ = [('mi', MOUSEINPUT), ('ki', KEYBDINPUT), ('hi', HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [('type', wt.DWORD), ('u', _INPUTUNION)]


user32.SendInput.argtypes = (wt.UINT, ctypes.POINTER(INPUT), ctypes.c_int)
MOVE, LDOWN, LUP, RDOWN, RUP, MDOWN, MUP, WHEEL, HWHEEL = 0x1, 0x2, 0x4, 0x8, 0x10, 0x20, 0x40, 0x800, 0x1000
KF_EXT, KF_UP, KF_UNICODE = 0x1, 0x2, 0x4
BUTTONS = {'l': (LDOWN, LUP), 'r': (RDOWN, RUP), 'm': (MDOWN, MUP)}
EXT_VK = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B}
KEYS = {'esc': (0x1B,), 'tab': (0x09,), 'enter': (0x0D,), 'back': (0x08,), 'del': (0x2E,), 'win': (0x5B,),
        'left': (0x25,), 'up': (0x26,), 'right': (0x27,), 'down': (0x28,), 'home': (0x24,), 'end': (0x23,),
        'alttab': (0x12, 0x09), 'copy': (0x11, 0x43), 'paste': (0x11, 0x56), 'undo': (0x11, 0x5A),
        'selall': (0x11, 0x41), 'f5': (0x74,), 'space': (0x20,)}


def send_inputs(items):
    arr = (INPUT * len(items))(*items)
    user32.SendInput(len(items), arr, ctypes.sizeof(INPUT))


def mouse(flags, dx=0, dy=0, data=0):
    i = INPUT(type=0)
    i.u.mi = MOUSEINPUT(dx, dy, data & 0xFFFFFFFF, flags, 0, 0)
    return i


def key(vk=0, scan=0, flags=0):
    i = INPUT(type=1)
    i.u.ki = KEYBDINPUT(vk, scan, flags | (KF_EXT if vk in EXT_VK else 0), 0, 0)
    return i


def type_text(text):
    items = []
    for ch in text:
        if ch == '\n':
            items += [key(0x0D), key(0x0D, flags=KF_UP)]
            continue
        data = ch.encode('utf-16-le')          # surrogate pairs go as two units
        for k in range(0, len(data), 2):
            unit = int.from_bytes(data[k:k + 2], 'little')
            items += [key(0, unit, KF_UNICODE), key(0, unit, KF_UNICODE | KF_UP)]
    if items:
        send_inputs(items)


def press_keys(vks):
    send_inputs([key(v) for v in vks] + [key(v, flags=KF_UP) for v in reversed(vks)])


def handle_input(msg):
    """One JSON message from the phone: m=[dx,dy] move, w=[dx,dy] scroll, b=[button,'c'|'d'|'u'], t=text, k=key name."""
    if 'p' in msg:                  # absolute position from the screen page
        click_at(float(msg['p'][0]), float(msg['p'][1]))
    if 'm' in msg:
        dx, dy = int(msg['m'][0]), int(msg['m'][1])
        if abs(dx) < 2000 and abs(dy) < 2000:
            send_inputs([mouse(MOVE, dx, dy)])
    if 'w' in msg:
        wx, wy = int(msg['w'][0]), int(msg['w'][1])
        items = []
        if wy and abs(wy) < 5000:
            items.append(mouse(WHEEL, data=wy))
        if wx and abs(wx) < 5000:
            items.append(mouse(HWHEEL, data=wx))
        if items:
            send_inputs(items)
    if 'b' in msg:
        btn, what = msg['b']
        down, up = BUTTONS.get(btn, (0, 0))
        if down:
            if what == 'c':
                send_inputs([mouse(down), mouse(up)])
            elif what == 'd':
                send_inputs([mouse(down)])
            elif what == 'u':
                send_inputs([mouse(up)])
    if 't' in msg:
        type_text(str(msg['t'])[:500])
    if 'k' in msg and msg['k'] in KEYS:
        press_keys(KEYS[msg['k']])


def input_client(conn, addr):
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    conn.settimeout(10)
    f = conn.makefile('rb')
    held = set()
    try:
        first = f.readline(200).decode('ascii', 'replace').strip()
        if not (first.startswith('AUTH ') and secrets.compare_digest(first[5:], TOKEN)):
            conn.sendall(b'DENIED\n')
            log('input: bad token from %s' % addr[0])
            return
        conn.sendall(b'OK\n')
        conn.settimeout(120)            # the phone sends a ping every few seconds
        log('input: phone connected from %s' % addr[0])
        while True:
            line = f.readline(4096)
            if not line:
                break
            try:
                msg = json.loads(line)
            except ValueError:
                continue
            if not isinstance(msg, dict):
                continue
            if 'b' in msg:
                if msg['b'][1] == 'd':
                    held.add(msg['b'][0])
                elif msg['b'][1] == 'u':
                    held.discard(msg['b'][0])
            try:
                handle_input(msg)
            except Exception as e:
                log('input: %r' % e)
    except (OSError, ValueError):
        pass
    finally:
        for btn in list(held):     # never leave a mouse button stuck down
            try:
                send_inputs([mouse(BUTTONS[btn][1])])
            except Exception:
                pass
        conn.close()


def input_server(bind_ip):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    for _ in range(20):
        try:
            srv.bind((bind_ip, INPUT_PORT))
            break
        except OSError:
            time.sleep(0.5)
    else:
        log('input: port %d busy' % INPUT_PORT)
        return
    srv.listen(4)
    while True:
        conn, addr = srv.accept()
        threading.Thread(target=input_client, args=(conn, addr), daemon=True).start()


# ---------- HTTP ----------
# ---------- serious Windows events (blue screens, power losses, crashes) ----------
events_json = b'[]'


# ---------- screen as H.264 video (GPU capture + GPU encoder, through ffmpeg) ----------
def find_ffmpeg():
    import glob
    import shutil
    f = shutil.which('ffmpeg')
    if f:
        return f
    pat = os.path.join(os.environ.get('LOCALAPPDATA', ''), 'Microsoft', 'WinGet', 'Packages', '*FFmpeg*', '*', 'bin', 'ffmpeg.exe')
    hits = sorted(glob.glob(pat))
    return hits[-1] if hits else None


VIDEO_ENCODERS = [   # tried in order; the first that produces video is remembered
    ('nvenc', lambda fps, kb: ['-filter_complex', 'ddagrab=0:framerate=%d:draw_mouse=1' % fps,
                               '-c:v', 'h264_nvenc', '-preset', 'p1', '-tune', 'ull', '-zerolatency', '1',
                               '-rc', 'cbr', '-b:v', '%dk' % kb, '-maxrate', '%dk' % kb, '-bufsize', '%dk' % (kb // 4),
                               '-profile:v', 'main', '-g', str(fps * 4), '-bf', '0']),
    ('x264', lambda fps, kb: ['-filter_complex', 'ddagrab=0:framerate=%d:draw_mouse=1,hwdownload,format=bgra' % fps,
                              '-c:v', 'libx264', '-preset', 'ultrafast', '-tune', 'zerolatency', '-pix_fmt', 'yuv420p',
                              '-b:v', '%dk' % kb, '-maxrate', '%dk' % kb, '-bufsize', '%dk' % (kb // 4),
                              '-profile:v', 'main', '-g', str(fps * 4), '-bf', '0']),
]
video_encoder = None         # name of the encoder that worked last time
video_lock = threading.Lock()
video_proc = None            # the one running ffmpeg (a new phone connection replaces it)


def video_start(fps, kb):
    """Start ffmpeg; returns (process, first bytes) or (None, None)."""
    global video_encoder
    ff = find_ffmpeg()
    if not ff:
        log('video: ffmpeg not found')
        return None, None
    order = sorted(VIDEO_ENCODERS, key=lambda e: e[0] != video_encoder)
    for name, args in order:
        cmd = [ff, '-hide_banner', '-loglevel', 'error', '-fflags', 'nobuffer'] + args(fps, kb) + ['-f', 'h264', '-']
        pr = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, stdin=subprocess.DEVNULL,
                              creationflags=NOWIN, bufsize=0)
        first = []
        t = threading.Thread(target=lambda: first.append(pr.stdout.read(4096)), daemon=True)
        t.start()
        t.join(6)
        if first and first[0]:
            if video_encoder != name:
                log('video: using %s' % name)
            video_encoder = name
            return pr, first[0]
        try:
            pr.kill()
            err = pr.stderr.read(400).decode('utf-8', 'replace').strip()
        except Exception:
            err = ''
        log('video: %s failed %s' % (name, err[:300]))
    return None, None


def video_client(conn, addr):
    """AUTH line, then 'OK w h', then packets: 4-byte length, 1 flag byte (1 config, 2 key frame), Annex-B data."""
    global video_proc
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    conn.settimeout(10)
    pr = None
    try:
        f = conn.makefile('rb')
        parts = f.readline(300).decode('ascii', 'replace').split()
        if len(parts) < 2 or parts[0] != 'AUTH' or not secrets.compare_digest(parts[1], TOKEN):
            conn.sendall(b'DENIED\n')
            log('video: bad token from %s' % addr[0])
            return
        fps = max(10, min(int(parts[2]) if len(parts) > 2 else 60, 60))
        kb = max(1000, min(int(parts[3]) if len(parts) > 3 else 8000, 20000))
        with video_lock:
            if video_proc and video_proc.poll() is None:
                video_proc.kill()           # only one viewer: the newest connection wins
            pr, first = video_start(fps, kb)
            video_proc = pr
        if not pr:
            conn.sendall(b'ERR no encoder\n')
            return
        try:
            user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))
        except Exception:
            pass
        conn.sendall(b'OK %d %d\n' % (user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)))
        conn.settimeout(5)
        log('video: phone connected from %s (%d fps, %d kbit/s)' % (addr[0], fps, kb))
        buf = bytearray(first)
        config = bytearray()
        frame = bytearray()
        frame_key = False
        frame_has_vcl = False

        def send(data, flag):
            conn.sendall(len(data).to_bytes(4, 'big') + bytes([flag]) + data)

        while True:
            # cut complete NAL units off the front of buf (each ends where the next start code begins)
            while True:
                s0 = buf.find(b'\x00\x00\x01')
                if s0 < 0:
                    break
                s1 = buf.find(b'\x00\x00\x01', s0 + 3)
                if s1 < 0:
                    break
                end = s1 - 1 if buf[s1 - 1] == 0 else s1     # a 4-byte start code belongs to the next unit
                nal = bytes(buf[s0 + 3:end])
                del buf[:end]
                if not nal:
                    continue
                t = nal[0] & 0x1F
                if t in (7, 8):                               # SPS / PPS
                    if frame_has_vcl:
                        send(bytes(frame), 2 if frame_key else 0)
                        frame.clear(); frame_key = frame_has_vcl = False
                    config += b'\x00\x00\x00\x01' + nal
                elif t in (1, 5):                             # picture slice
                    new_pic = len(nal) > 1 and nal[1] & 0x80  # first_mb_in_slice == 0
                    if new_pic and frame_has_vcl:
                        send(bytes(frame), 2 if frame_key else 0)
                        frame.clear(); frame_key = frame_has_vcl = False
                    if config:
                        send(bytes(config), 1)
                        config.clear()
                    frame += b'\x00\x00\x00\x01' + nal
                    frame_has_vcl = True
                    frame_key = frame_key or t == 5
            chunk = pr.stdout.read(65536)
            if not chunk:
                log('video: ffmpeg ended: %s' % pr.stderr.read(300).decode('utf-8', 'replace').strip()[:300])
                break
            buf += chunk
    except (OSError, ValueError):
        pass
    finally:
        if pr and pr.poll() is None:
            pr.kill()
        try:
            conn.close()
        except OSError:
            pass
        log('video: phone disconnected')


def video_server(bind_ip):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    for _ in range(20):
        try:
            srv.bind((bind_ip, VIDEO_PORT))
            break
        except OSError:
            time.sleep(0.5)
    else:
        log('video: port %d busy' % VIDEO_PORT)
        return
    srv.listen(2)
    while True:
        conn, addr = srv.accept()
        threading.Thread(target=video_client, args=(conn, addr), daemon=True).start()


def click_at(fx, fy):
    """Move the cursor to a point given as fractions of the primary screen."""
    try:
        user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))
    except Exception:
        pass
    sw, sh = user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)
    if 0 <= fx <= 1 and 0 <= fy <= 1:
        user32.SetCursorPos(int(fx * (sw - 1)), int(fy * (sh - 1)))


def events_loop():
    """Every 5 minutes: events.ps1 lists the serious events of the last 14 days for the phone's alerts page."""
    global events_json
    script = os.path.join(HERE, 'events.ps1')
    while True:
        try:
            r = subprocess.run(['powershell', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', script],
                               capture_output=True, timeout=120, creationflags=NOWIN)
            out = r.stdout.decode('utf-8-sig', 'replace').strip()
            json.loads(out)                      # only keep valid JSON
            events_json = out.encode('utf-8')
        except Exception as e:
            log('events: %r' % e)
        time.sleep(300)


def build_stats():
    with lock:
        age = time.time() - sensors_at if sensors_at else None
    cpu = 'Cpu'
    net_down = net_up = 0.0
    with lock:
        gpu = main_gpu()
        for s in sensors:
            if s['t'] == 'Network' and s['k'] == 'Throughput':
                if s['n'] == 'Download Speed':
                    net_down += s['v']
                elif s['n'] == 'Upload Speed':
                    net_up += s['v']
        stats = {
            'cpu': {
                'load': pick(cpu, 'Load', 'CPU Total'),
                'temp': nz(pick(cpu, 'Temperature', ('Core (Tctl/Tdie)', 'CPU Package', 'Core Max', 'Core Average'))),
                'clock': nz(pick(cpu, 'Clock', 'Cores (Average)')),
                'power': nz(pick(cpu, 'Power', ('Package', 'CPU Package'))),
                'name': hw_name(cpu),
            },
            'gpu': {
                'load': pick(gpu, 'Load', ('GPU Core', 'D3D 3D')),
                'temp': pick(gpu, 'Temperature', 'GPU Core'),
                'hot': pick(gpu, 'Temperature', 'GPU Hot Spot'),
                'clock': pick(gpu, 'Clock', 'GPU Core'),
                'mem_used': pick(gpu, 'SmallData', ('GPU Memory Used', 'D3D Dedicated Memory Used')),
                'mem_total': pick(gpu, 'SmallData', ('GPU Memory Total', 'D3D Dedicated Memory Total')),
                'power': pick(gpu, 'Power', ('GPU Package', 'GPU Core')),
                'name': hw_name(gpu),
            },
            'ram': {
                'used': pick('Memory', 'Data', 'Memory Used', 'Total'),
                'avail': pick('Memory', 'Data', 'Memory Available', 'Total'),
                'load': pick('Memory', 'Load', 'Memory', 'Total'),
            },
            'net': {'down': net_down, 'up': net_up},
            'bat': {
                'level': pick('Battery', 'Level', 'Charge Level'),
                'rate': pick('Battery', 'Power', 'Charge/Discharge Rate'),
            },
        }
    stats['pc'] = dict(pc_state)
    stats['timer'] = timer_info()
    stats['fps'] = fps_summary()
    stats['status'] = {'admin': is_admin(), 'fps': fps_status, 'adb': adb_status,
                       'sensors_age': round(age, 1) if age is not None else None}
    stats['time'] = time.strftime('%H:%M')
    stats['host'] = socket.gethostname()
    return stats


def mask_private(text):
    """Hide what identifies the user in a bug report: PC name, user name, IP addresses."""
    import re
    host = socket.gethostname()
    user = os.environ.get('USERNAME', '')
    if host:
        text = re.sub(re.escape(host), '<PC>', text, flags=re.I)
    if user and len(user) > 1:
        text = re.sub(r'(?i)(\\Users\\)' + re.escape(user), r'\1<user>', text)
        text = re.sub(r'(?i)\b' + re.escape(user) + r'\b', '<user>', text)
    text = re.sub(r'\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b',
                  lambda m: m.group(0) if m.group(0).startswith('127.') else 'x.x.x.x', text)
    text = re.sub(r'(?<=\bset for )[A-Za-z0-9._:-]{6,}', '<phone>', text)        # adb serials in "set for <serial>"
    return text


def diag_text():
    """A short plain-text report for bug reports. Shown to the user before anything is sent."""
    import platform
    st = build_stats()
    s = st.get('status', {})
    def val(*path):
        v = st
        for k in path:
            v = v.get(k) if isinstance(v, dict) else None
        return 'missing' if v is None else v
    lines = [
        'PocketRig agent %s' % AGENT_VERSION,
        'Windows %s (build %s), Python %s' % (platform.release(), platform.version(), platform.python_version()),
        'admin: %s, fps: %s, adb: %s, sensors age: %s s' % (s.get('admin'), s.get('fps'), s.get('adb'), s.get('sensors_age')),
        'CPU: %s | temp %s, load %s, clock %s, power %s' % (val('cpu', 'name'), val('cpu', 'temp'), val('cpu', 'load'),
                                                           val('cpu', 'clock'), val('cpu', 'power')),
        'GPU: %s | temp %s, load %s, VRAM %s/%s' % (val('gpu', 'name'), val('gpu', 'temp'), val('gpu', 'load'),
                                                   val('gpu', 'mem_used'), val('gpu', 'mem_total')),
        'RAM used: %s GB, battery: %s' % (val('ram', 'used'), val('bat', 'level')),
        'pc: ' + json.dumps(st.get('pc', {}), ensure_ascii=False),
        'ffmpeg: %s, video encoder: %s' % ('found' if find_ffmpeg() else 'not found', video_encoder or 'not used yet'),
        'adb: %s' % ('found' if ADB and os.path.exists(ADB) else 'not found'),
        '',
        '--- last log lines ---',
    ]
    try:
        with open(LOG, encoding='utf-8', errors='replace') as f:
            lines += [l.rstrip() for l in collections.deque(f, 40)]
    except OSError:
        lines.append('(no log)')
    return mask_private('\n'.join(lines))


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def local(self):
        return self.client_address[0] == '127.0.0.1'     # this PC itself, or the phone over USB (adb reverse)

    def raw(self, body, ctype):
        self.send_response(200)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.send_header('X-Frame-Options', 'DENY')
        self.end_headers()
        self.wfile.write(body)

    def picture(self, number):
        found = panel.picture_file(int(number)) if number.isascii() and number.isdigit() and len(number) <= 16 else None
        if found:
            with open(found[0], 'rb') as f:
                return self.raw(f.read(), found[1])
        return self.reply(404, {'error': 'no such picture'})

    def panel_get(self):
        if not panel.allowed(self, PORT):
            return self.reply(403, {'error': 'only from this PC'})
        path = self.path.split('?')[0]
        if path == '/ui':
            return self.raw(panel.page('panel.html').replace(b'<html lang="en">', b'<html lang="%s">' % t(b'ru', b'en'), 1), 'text/html; charset=utf-8')
        if path == '/ui/icon.ico':
            return self.raw(panel.page('panel.ico'), 'image/x-icon')
        if path.startswith('/ui/picture/'):
            return self.picture(path[12:])
        if path == '/ui/apps':
            return self.reply(200, buttons.list_apps())
        if path.startswith('/ui/icon/'):
            icon = buttons.icon_file(path[9:])
            if icon and os.path.exists(icon):
                with open(icon, 'rb') as f:
                    return self.raw(f.read(), 'image/png')
            return self.reply(404, {'error': 'no such icon'})
        if path == '/ui/state':
            return self.reply(200, {'stats': build_stats(), 'phone': panel.phone_info(), 'buttons': buttons.public(), 'video': clips.public(), 'uptime': int(time.time() - STARTED),
                                    'wifi': not flags()[0], 'language': t('ru', 'en'), 'agent': AGENT_VERSION, 'page': os.path.getmtime(os.path.join(HERE, 'panel.html'))})
        if path == '/ui/log':
            return self.reply(200, {'lines': panel.log_tail(LOG)})
        return self.reply(404, {'error': 'not found'})

    def panel_post(self):
        if not panel.allowed(self, PORT, post=True):
            return self.reply(403, {'error': 'only from this PC'})
        n = int(self.headers.get('Content-Length') or 0)
        if self.path == '/ui/picture':
            number = panel.save_picture(self.rfile.read(n)) if 0 < n <= panel.MAX_IMAGE else None
            return self.reply(200 if number else 400, {'id': number})
        if self.path == '/ui/video-file':       # as large as a film, so it is not read into memory
            error = clips.play_file(self.headers.get('X-Kind'), unquote(self.headers.get('X-Name') or ''), self.rfile, n)
            if error:
                self.close_connection = True
            return self.reply(200, {'ok': not error, 'error': error, 'video': clips.public()})
        n = min(n, 2048)
        try:
            req = json.loads(self.rfile.read(n) or b'{}')
        except ValueError:
            return self.reply(400, {'error': 'bad json'})
        if self.path == '/ui/phone':
            ok = isinstance(req, dict) and panel.set_phone(req)
            return self.reply(200 if ok else 400, {'ok': ok})
        if self.path == '/ui/button':
            if not isinstance(req, dict):
                return self.reply(400, {'error': 'bad args'})
            if req.get('op') == 'run':
                return self.reply(200, {'ok': buttons.launch(req.get('id'), log), 'buttons': buttons.public()})
            error = buttons.change(req)
            return self.reply(200, {'ok': not error, 'error': error, 'buttons': buttons.public()})
        if self.path == '/ui/video':
            if not isinstance(req, dict):
                return self.reply(400, {'error': 'bad args'})
            error = clips.stop() if req.get('op') == 'stop' else clips.play_link(req.get('kind'), req.get('link'))
            return self.reply(200, {'ok': not error, 'error': error, 'video': clips.public()})
        if self.path == '/ui/language':
            ok = isinstance(req, dict) and lang.choose(req.get('language'))
            return self.reply(200 if ok else 400, {'ok': ok})
        if self.path == '/ui/pause':
            self.reply(200, {'ok': True})
            return set_pause(True)
        if self.path == '/ui/restart':
            self.reply(200, {'ok': True})
            return restart('restart from the window')
        return self.reply(404, {'error': 'not found'})

    def do_POST(self):
        if self.path.startswith('/ui/'):
            return self.panel_post()
        if self.path.startswith('/pair'):
            n = min(int(self.headers.get('Content-Length') or 0), 256)
            try:
                code = json.loads(self.rfile.read(n) or b'{}').get('code', '')
            except ValueError:
                code = ''
            if pair_check(code):
                log('pair: phone paired from %s' % self.client_address[0])
                return self.reply(200, {'token': TOKEN, 'host': socket.gethostname()})
            time.sleep(1)                                   # slow down guessing
            return self.reply(403, {'error': 'wrong or expired code'})
        if not self.path.startswith('/action'):
            return self.reply(404, {'error': 'not found'})
        if not secrets.compare_digest(self.headers.get('X-Token', ''), TOKEN):
            return self.reply(403, {'error': 'bad token'})
        n = min(int(self.headers.get('Content-Length') or 0), 1024)
        try:
            req = json.loads(self.rfile.read(n) or b'{}')
            a = req.get('a', '')
        except ValueError:
            return self.reply(400, {'error': 'bad json'})
        if a == 'launch':
            ok = buttons.launch(req.get('id'), log)
            return self.reply(200 if ok else 400, {'ok': ok})
        if a == 'close':
            ok = busy.close(req.get('id'), req.get('force') is True, log)
            return self.reply(200 if ok else 400, {'ok': ok})
        if a == 'timer':
            do, mins = req.get('do'), req.get('min')
            if do not in ('sleep', 'shutdown') or not isinstance(mins, int) or not 1 <= mins <= 600:
                return self.reply(400, {'error': 'bad args'})
            timer_set(do, mins)
            return self.reply(200, {'ok': True, 'timer': timer_info()})
        if a == 'timer_cancel':
            timer_cancel()
            return self.reply(200, {'ok': True, 'timer': None})
        ok = run_action(a)
        if ok and a in ('vol_up', 'vol_down', 'mute', 'mic'):
            time.sleep(0.05)
            pc_cmd('state')
        return self.reply(200 if ok else 400, {'ok': ok, 'pc': dict(pc_state)})

    def do_GET(self):
        if self.path.startswith('/ui'):
            return self.panel_get()
        if self.path.startswith('/token'):
            # only over USB (adb reverse arrives from 127.0.0.1) or from the laptop itself
            if not self.local():
                return self.reply(403, {'error': 'pair with a code or connect the USB cable once'})
            return self.reply(200, {'token': TOKEN})
        if self.path.startswith('/picture/'):
            if not secrets.compare_digest(self.headers.get('X-Token', ''), TOKEN):
                return self.reply(403, {'error': 'bad token'})
            return self.picture(self.path[9:])
        if self.path.startswith('/video/'):
            found = clips.current_file(self.path, TOKEN)
            return clips.send(self, *found) if found else self.reply(404, {'error': 'no such video'})
        if self.path.startswith('/pair/new'):
            if not self.local():
                return self.reply(403, {'error': 'only from this PC'})
            return self.reply(200, {'code': pair_new(), 'host': socket.gethostname(), 'ips': sorted(local_ipv4())})
        if self.path.startswith(('/stats', '/events', '/diag')) and not self.local() \
                and not secrets.compare_digest(self.headers.get('X-Token', ''), TOKEN):
            return self.reply(403, {'error': 'pair the phone first'})
        if self.path.startswith('/events'):
            body = events_json
            self.send_response(200)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
        elif self.path.startswith('/diag'):
            body = diag_text().encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'text/plain; charset=utf-8')
        elif self.path.startswith('/stats'):
            stats = build_stats()
            stats['buttons'] = buttons.public()
            cmd = panel.phone_seen(self.headers, self.client_address[0])
            if cmd:
                stats['cmd'] = cmd
            clip = clips.phone_seen(self.headers.get('X-Video')) if self.headers.get('X-Video') else None
            if clip:
                stats['video'] = clip
            if self.headers.get('X-Top') == '1':        # the list of programs is open on the phone
                stats['top'] = busy.public(True, self.headers.get('X-Lang') or 'en')
            body = json.dumps(stats, ensure_ascii=False).encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
        else:
            body = b'PocketRig agent. See /stats\n'
            self.send_response(200)
            self.send_header('Content-Type', 'text/plain')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def kill_leftovers():
    """A previous agent ended by Task Scheduler leaves its sensors/PresentMon children behind."""
    me = os.getpid()
    # only our own leftovers: our scripts, PresentMon from our folder, and orphaned screen-capture ffmpeg
    ps = ("$all = @(Get-CimInstance Win32_Process); $ids = @($all | ForEach-Object { $_.ProcessId }); "
          "$all | Where-Object { ($_.CommandLine -match 'PocketRig\\\\(sensors|pc)\\.ps1' -or "
          "$_.ExecutablePath -eq '%s' -or "
          "($_.Name -eq 'ffmpeg.exe' -and $_.CommandLine -match 'ddagrab' -and $ids -notcontains $_.ParentProcessId)) -and $_.ParentProcessId -ne %d } | "
          "ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }" % (PRESENTMON.replace("'", "''"), me))
    # a killed PresentMon leaves its trace session running, and an orphaned session stops every PresentMon from getting frames
    ps += '; logman stop PocketRig -ets *> $null'
    subprocess.run(['powershell', '-NoProfile', '-Command', ps], capture_output=True, timeout=60, creationflags=NOWIN)


def flags():
    return tuple(os.path.exists(os.path.join(HERE, n)) for n in ('no_wifi', 'pause'))


STARTED = time.time()
tray = None
restart_lock = threading.Lock()


def restart(why):
    if not restart_lock.acquire(blocking=False):
        return                              # already on the way out
    log(why)
    if tray:
        tray.remove()
    kill_leftovers_all()
    subprocess.Popen([sys.executable, os.path.abspath(__file__)], cwd=HERE, creationflags=NOWIN)
    os._exit(0)


def set_pause(on):
    """The pause file stops everything but the tray icon; watch_self notices it and restarts the agent."""
    path = os.path.join(HERE, 'pause')
    try:
        if on:
            open(path, 'w').close()
        elif os.path.exists(path):
            os.remove(path)
    except OSError as e:
        log('pause: %r' % e)


def tray_tip():
    if flags()[1]:
        return panel.TITLE + t(': на паузе', ': paused')
    ph = panel.phone_info()
    stats = build_stats()
    cpu, gpu = stats['cpu']['temp'], stats['gpu']['temp']
    temps = t('\nпроцессор %s, видеокарта %s', '\nCPU %s, GPU %s') % tuple('%d°' % v if v is not None else '—' for v in (cpu, gpu))
    return panel.TITLE + (t(': телефон на связи, ', ': phone connected, ') + ph['link'] if ph['online'] else t(': телефон не на связи', ': phone not connected')) + temps


def tray_items():
    if flags()[1]:
        return [(t('Продолжить работу', 'Resume'), lambda: set_pause(False))]
    return [(t('Открыть', 'Open'), panel.open_window), (t('Поставить на паузу', 'Pause'), lambda: set_pause(True)),
            (t('Перезапустить', 'Restart'), lambda: threading.Thread(target=restart, args=('restart from the tray',)).start())]


def watch_self():
    """Restart when the code is edited or a flag file appears/disappears, so changes apply without admin rights."""
    files = [os.path.abspath(__file__), os.path.abspath(panel.__file__), os.path.abspath(buttons.__file__), os.path.abspath(clips.__file__), os.path.abspath(busy.__file__), os.path.abspath(lang.__file__)]
    mtimes = [os.path.getmtime(p) for p in files]
    start_flags = flags()
    while True:
        time.sleep(3)
        try:
            if [os.path.getmtime(p) for p in files] != mtimes or flags() != start_flags:
                restart('agent.py changed, restarting')
        except OSError:
            pass


def kill_leftovers_all():
    ps = ("Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match 'PocketRig\\\\(sensors|pc)\\.ps1' -or "
          "$_.ExecutablePath -eq '%s' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }" % PRESENTMON.replace("'", "''"))
    # a killed PresentMon leaves its trace session running, and an orphaned session stops every PresentMon from getting frames
    ps += '; logman stop PocketRig -ets *> $null'
    subprocess.run(['powershell', '-NoProfile', '-Command', ps], capture_output=True, timeout=60, creationflags=NOWIN)


def main():
    no_wifi, pause = flags()
    log('agent start, admin=%s, no_wifi=%s, pause=%s' % (is_admin(), no_wifi, pause))
    kill_leftovers()
    threading.Thread(target=watch_self, daemon=True).start()
    global tray
    try:
        panel.make_shortcut(PORT)
        tray = panel.Tray(os.path.join(HERE, 'panel_off.ico' if pause else 'panel.ico'), tray_tip, tray_items, log)
    except Exception as e:
        log('tray: %r' % e)
    if pause:                       # diagnostics: nothing running but this watcher
        while True:
            time.sleep(60)
    bind_ip = '127.0.0.1' if no_wifi else '0.0.0.0'
    # the previous instance may still be releasing the port
    for _ in range(20):
        try:
            server = ThreadingHTTPServer((bind_ip, PORT), Handler)
            break
        except OSError:
            time.sleep(0.5)
    else:
        log('port %d busy, exiting' % PORT)
        return
    busy.start(log, [ADB])
    loops = [sensors_loop, fps_loop, adb_loop, pc_state_loop, timer_loop, events_loop]
    if not no_wifi:
        ensure_firewall()
        loops.append(beacon_loop)
    for fn in loops:
        threading.Thread(target=fn, daemon=True).start()
    threading.Thread(target=input_server, args=(bind_ip,), daemon=True).start()
    threading.Thread(target=video_server, args=(bind_ip,), daemon=True).start()
    server.serve_forever()


if __name__ == '__main__':
    main()
