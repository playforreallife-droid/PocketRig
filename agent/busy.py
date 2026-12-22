"""Which programs load the processor and the memory, for the list on the phone, and closing them from there.

One NtQuerySystemInformation call lists every process with its CPU times, so nothing has to be opened to measure.
Processes of one program (same .exe) are added up. Runs only while the list is open on the phone.
"""
import ctypes
import ctypes.wintypes as wt
import hashlib
import os
import threading
import time

EVERY, KEEP = 2.0, 12
WINDIR = os.path.normcase(os.environ.get('WINDIR', r'C:\Windows')) + os.sep
# programs of Windows itself that are ordinary windows and may be closed
ORDINARY = {'notepad.exe', 'mspaint.exe', 'charmap.exe', 'taskmgr.exe', 'mmc.exe', 'regedit.exe', 'cmd.exe', 'powershell.exe', 'snippingtool.exe', 'write.exe'}
# names people understand: Russian, English
NAMES = {'system': ('Ядро Windows', 'Windows kernel'), 'svchost.exe': ('Службы Windows', 'Windows services'), 'dwm.exe': ('Окна Windows', 'Windows desktop'),
         'msmpeng.exe': ('Защитник Windows', 'Windows Defender'), 'explorer.exe': ('Проводник', 'Windows Explorer'), 'memory compression': ('Сжатие памяти', 'Compressed memory'),
         'registry': ('Реестр Windows', 'Windows registry'), 'searchindexer.exe': ('Поиск Windows', 'Windows Search'), 'tiworker.exe': ('Обновление Windows', 'Windows Update'),
         'audiodg.exe': ('Звук Windows', 'Windows audio'), 'aces.exe': ('War Thunder', 'War Thunder'),
         'applicationframehost.exe': ('Окна приложений Windows', 'Windows app frames'), 'wmiprvse.exe': ('Датчики Windows (WMI)', 'Windows sensors (WMI)')}

ntdll, kernel, user, version = (ctypes.WinDLL(n, use_last_error=True) for n in ('ntdll', 'kernel32', 'user32', 'version'))


class PROCESS(ctypes.Structure):                # SYSTEM_PROCESS_INFORMATION, 64-bit
    _fields_ = [('next', wt.ULONG), ('threads', wt.ULONG), ('memory', ctypes.c_longlong), ('faults', wt.ULONG), ('highThreads', wt.ULONG),
                ('cycles', ctypes.c_ulonglong), ('created', ctypes.c_longlong), ('user', ctypes.c_longlong), ('kernel', ctypes.c_longlong),
                ('nameLen', wt.USHORT), ('nameMax', wt.USHORT), ('name', ctypes.c_void_p), ('priority', wt.LONG), ('pid', ctypes.c_size_t),
                ('parent', ctypes.c_size_t), ('handles', wt.ULONG), ('session', wt.ULONG)]


kernel.OpenProcess.restype, kernel.OpenProcess.argtypes = wt.HANDLE, [wt.DWORD, wt.BOOL, wt.DWORD]
kernel.CloseHandle.argtypes = [wt.HANDLE]
kernel.TerminateProcess.argtypes = [wt.HANDLE, wt.UINT]
kernel.QueryFullProcessImageNameW.argtypes = [wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)]
kernel.WTSGetActiveConsoleSessionId.restype = wt.DWORD
ENUM = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)
user.EnumWindows.argtypes = [ENUM, wt.LPARAM]
user.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
user.IsWindowVisible.argtypes = [wt.HWND]
user.GetWindow.restype, user.GetWindow.argtypes = wt.HWND, [wt.HWND, wt.UINT]
user.PostMessageW.argtypes = [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
version.GetFileVersionInfoSizeW.argtypes = [wt.LPCWSTR, wt.LPVOID]
version.GetFileVersionInfoW.argtypes = [wt.LPCWSTR, wt.DWORD, wt.DWORD, wt.LPVOID]
version.VerQueryValueW.argtypes = [wt.LPVOID, wt.LPCWSTR, ctypes.POINTER(wt.LPVOID), ctypes.POINTER(wt.UINT)]

lock = threading.Lock()
wake = threading.Event()
wanted_at = 0.0
top = []                                        # what the phone gets
programs = {}                                   # id -> {'name', 'pids': {pid: created}, 'close'}
closing = None                                  # {'n', 'id', 'name', 'state': wait / gone / alive}
paths, titles = {}, {}                          # (pid, created) -> path, path -> name
own_files = set()                               # programs the agent needs that are not its children, like adb


def snapshot():
    """{pid: (created, cpu time, private memory, session, parent, exe name)}"""
    size = 1 << 20
    while True:
        buf, need = ctypes.create_string_buffer(size), wt.ULONG()
        status = ntdll.NtQuerySystemInformation(5, buf, size, ctypes.byref(need)) & 0xFFFFFFFF
        if status != 0xC0000004:                # not "too small"
            break
        size = need.value + (1 << 16)
    out, at = {}, 0
    while status == 0:
        p = PROCESS.from_buffer(buf, at)
        if p.pid:                               # 0 is the idle time
            name = ctypes.wstring_at(p.name, p.nameLen // 2) if p.name else ''
            out[p.pid] = (p.created, p.user + p.kernel, p.memory, p.session, p.parent, name)
        if not p.next:
            break
        at += p.next
    return out


def path_of(pid, created):
    key = (pid, created)
    if key not in paths:
        path, h = '', kernel.OpenProcess(0x1000, False, pid)        # QUERY_LIMITED_INFORMATION
        if h:
            buf, n = ctypes.create_unicode_buffer(1024), wt.DWORD(1024)
            if kernel.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(n)):
                path = buf.value
            kernel.CloseHandle(h)
        paths[key] = path
    return paths[key]


def title_of(path, exe):
    """The name people know (Russian, English): from our list, else the description inside the .exe."""
    if exe.lower() in NAMES:
        return NAMES[exe.lower()]
    if path not in titles:
        name = ''
        size = version.GetFileVersionInfoSizeW(path, None) if path else 0
        if size:
            data, ptr, n = ctypes.create_string_buffer(size), wt.LPVOID(), wt.UINT()
            if version.GetFileVersionInfoW(path, 0, size, data) and version.VerQueryValueW(data, r'\VarFileInfo\Translation', ctypes.byref(ptr), ctypes.byref(n)) and n.value >= 4:
                lang = ctypes.cast(ptr, ctypes.POINTER(wt.WORD))
                block = r'\StringFileInfo\%04x%04x\FileDescription' % (lang[0], lang[1])
                if version.VerQueryValueW(data, block, ctypes.byref(ptr), ctypes.byref(n)) and n.value > 1:
                    name = ctypes.wstring_at(ptr, n.value).split('\0')[0].strip()
        titles[path] = name
    base = exe[:-4] if exe.lower().endswith('.exe') else exe
    name = (titles[path] or base or '?')[:60]
    return name, name


def group(now):
    """Processes of one program together: {id: {...}}; the agent with everything it started is one program too."""
    mine, me = {os.getpid()}, os.getpid()
    grown = True
    while grown:
        more = {pid for pid, p in now.items() if p[4] in mine and pid not in mine and p[0] >= now.get(p[4], (0,))[0]}
        mine |= more
        grown = bool(more)
    session = now[me][3] if me in now else kernel.WTSGetActiveConsoleSessionId()
    out = {}
    for pid, (created, _, memory, sess, _, exe) in now.items():
        path = path_of(pid, created)
        full = os.path.normcase(path)
        ours = pid in mine or full in own_files
        key = 'agent' if ours else hashlib.md5((full or exe.lower()).encode()).hexdigest()[:12]
        g = out.setdefault(key, {'name': ('PocketRig', 'PocketRig') if ours else title_of(path, exe), 'pids': {}, 'memory': 0, 'close': not ours and bool(full)})
        g['pids'][pid] = created
        g['memory'] += memory
        if sess != session or full.startswith(WINDIR) and exe.lower() not in ORDINARY or '\\windows defender\\' in full:
            g['close'] = False                  # services and parts of Windows
    return out


def measure(before, now, seconds, old):
    """Share of the whole processor for every program, a little smoothed so the list does not jump."""
    global top, programs
    groups, cpus = group(now), os.cpu_count() or 1
    rows = []
    for key, g in groups.items():
        used = sum(now[pid][1] - (before[pid][1] if pid in before and before[pid][0] == created else now[pid][1] if created <= 0 else 0)
                   for pid, created in g['pids'].items())
        load = min(100.0, max(0.0, used / 1e7 / seconds / cpus * 100))
        g['cpu'] = load if key not in old else old[key] * 0.45 + load * 0.55
        rows.append(key)
    rows.sort(key=lambda k: (-groups[k]['cpu'], groups[k]['name']))
    show = rows[:KEEP] + [k for k in sorted(rows, key=lambda k: -groups[k]['memory'])[:KEEP] if k not in rows[:KEEP]]
    with lock:
        programs = groups
        top = [{'id': k, 'name': groups[k]['name'], 'cpu': round(groups[k]['cpu'], 1), 'mem': round(groups[k]['memory'] / 1048576), 'close': groups[k]['close']}
               for k in show]
    return {k: groups[k]['cpu'] for k in rows}


def loop(log):
    global top
    before, at, old = None, 0, {}
    while True:
        try:
            if time.time() - wanted_at > 10:
                before, old = None, {}
                with lock:
                    top = []
                wake.clear()
                wake.wait()
                continue
            now, t = snapshot(), time.monotonic()
            if before is not None:
                old = measure(before, now, t - at, old)
                alive = {(pid, p[0]) for pid, p in now.items()}
                for key in [k for k in paths if k not in alive]:
                    del paths[key]
            before, at = now, t
        except Exception as e:
            log('busy: %r' % e)
            time.sleep(10)
        time.sleep(EVERY if old else 0.7)       # the first numbers come quickly


def start(log, own=()):
    own_files.update(os.path.normcase(p) for p in own if p)
    threading.Thread(target=loop, args=(log,), daemon=True).start()


def public(want, language='ru'):
    pick = lambda d: dict(d, name=d['name'][0 if language == 'ru' else 1])
    global wanted_at
    if want:
        wanted_at = time.time()
        wake.set()
    with lock:
        return {'list': [pick(a) for a in top], 'closing': pick(closing) if closing else None}


# ---------- closing ----------
def still(pids):
    now = snapshot()
    return {pid: created for pid, created in pids.items() if pid in now and now[pid][0] == created}


def ask_windows(pids):
    """The same as a click on the cross of every window, so the program can offer to save."""
    def each(h, _):
        pid = wt.DWORD()
        user.GetWindowThreadProcessId(h, ctypes.byref(pid))
        if pid.value in pids and user.IsWindowVisible(h) and not user.GetWindow(h, 4):
            user.PostMessageW(h, 0x10, 0, 0)
        return True
    user.EnumWindows(ENUM(each), 0)


def kill(pids):
    for pid in still(pids):
        h = kernel.OpenProcess(1, False, pid)
        if h:
            kernel.TerminateProcess(h, 1)
            kernel.CloseHandle(h)


def close(key, force, log):
    """Only programs from the current list that are not part of Windows or of the agent. True when it was started."""
    global closing
    with lock:
        g = programs.get(key) if isinstance(key, str) else None
        if not g or not g['close'] or closing and closing['state'] == 'wait':
            return False
        pids = dict(g['pids'])
        mine = closing = {'n': int(time.time() * 1000), 'id': key, 'name': g['name'], 'state': 'wait', 'force': bool(force)}

    def work():
        global closing
        left = pids
        try:
            (kill if force else ask_windows)(pids)
            for _ in range(8 if force else 14):
                time.sleep(0.5)
                left = still(pids)
                if not left:
                    break
        except Exception as e:
            log('close: %r' % e)
        log('close%s: %s' % (' by force' if force else '', 'still running' if left else 'gone'))
        with lock:
            closing = dict(mine, state='alive' if left else 'gone')
    threading.Thread(target=work, daemon=True).start()
    return True
