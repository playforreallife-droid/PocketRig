"""Desktop side of PocketRig: the control window (panel.html, opened as an Edge app window)
and the tray icon. The agent owns the HTTP server and calls into this module.

The window is served only to this PC: see allowed(). Standard library only.
"""
import ctypes
import ctypes.wintypes as wt
import json
import os
import re
import subprocess
import threading
import time
from urllib.parse import unquote

HERE = os.path.dirname(os.path.abspath(__file__))
TITLE = 'PocketRig'
NOWIN = 0x08000000
PICTURES = os.path.join(HERE, 'pictures')      # for the tiles and the background: <id>.jpg
MAX_IMAGE = 6 << 20
picture_users = []                             # functions that name more pictures in use
KEEP_PICTURES = 40                             # unused ones beyond this are deleted
KINDS = ('auto', 'fps', 'cpu', 'gpu', 'mem', 'clock', 'weather', 'net', 'timer', 'fans', 'phone', 'buttons')

lock = threading.Lock()
phone = {}              # what the phone said about itself in its last request
command = {}            # settings waiting for the phone: {'id', 'layout', 'bg', 'solid', 'image', 'city'}


# ---------- link with the phone (rides on its /stats requests) ----------
def phone_seen(headers, ip):
    """Reads the X-* headers of a phone request; returns the command it has not applied yet, or None."""
    app = headers.get('X-App')
    if not app:
        return None
    bat = (headers.get('X-Bat') or '').split(',')
    def number(i):
        try:
            return float(bat[i])
        except (IndexError, ValueError):
            return None
    layout = headers.get('X-Layout') or ''
    look = re.fullmatch(r'(-|[0-9a-f]{6})\.(\d{2,3})\.(\d+)', headers.get('X-Look') or '-.100.0')
    with lock:
        phone.update(at=time.time(), app=app[:20], link='USB' if ip == '127.0.0.1' else 'Wi-Fi',
                     layout=layout if valid_layout(layout) else None,
                     bg=look[1] if look else '-', solid=int(look[2]) if look else 100, image=int(look[3]) if look else 0, city=unquote(headers.get('X-City') or '')[:60],
                     land=headers.get('X-Land') != '0', battery=number(0), charging=number(1) == 1, temp=number(2))
        if command and headers.get('X-Cmd') == str(command['id']):
            command.clear()
        return dict(command) or None


def valid_layout(s):
    """kind.x.y.w.h.color.picture.solid for 1-8 tiles on a 12 x 6 grid; the same rules as parseLayout() in the phone app."""
    kinds, taken = set(), set()
    parts = s.split(',') if isinstance(s, str) else []
    for part in parts:
        m = re.fullmatch(r'([a-z]+)\.(\d\d?)\.(\d)\.(\d\d?)\.(\d)\.(-|[0-9a-f]{6})(?:\.\d{1,16}(?:\.(\d{1,3}))?)?', part)
        if not m or m[1] not in KINDS or m[1] in kinds:
            return False
        kinds.add(m[1])
        x, y, w, h = (int(m[i]) for i in range(2, 6))
        cells = {(i, j) for i in range(x, x + w) for j in range(y, y + h)}
        if m[7] and int(m[7]) and not 20 <= int(m[7]) <= 100:
            return False
        if w < 3 or h < 2 or x + w > 12 or y + h > 6 or cells & taken:
            return False
        taken |= cells
    return 1 <= len(parts) <= 8


def set_phone(req):
    new = {}
    if 'layout' in req:
        if not valid_layout(req['layout']):
            return False
        new['layout'] = req['layout']
    if 'bg' in req:
        if not (isinstance(req['bg'], str) and re.fullmatch('-|[0-9a-f]{6}', req['bg'])):
            return False
        new['bg'] = req['bg']
    if 'solid' in req:
        if type(req['solid']) is not int or not 20 <= req['solid'] <= 100:
            return False
        new['solid'] = req['solid']
    if 'image' in req:                      # id from save_picture(), 0 = none
        if type(req['image']) is not int or not 0 <= req['image'] < 10 ** 16:
            return False
        new['image'] = req['image']
    if 'city' in req:
        city = req['city'].strip() if isinstance(req['city'], str) else ''
        if not 1 <= len(city) <= 60:
            return False
        new['city'] = city
    return queue(new)


def queue(new):
    if not new:
        return False
    with lock:
        command.update(new, id=max(int(time.time() * 1000), command.get('id', 0) + 1))
    return True


def picture_file(number):
    """(path, content type) of a stored picture, or None."""
    for ext, kind in ('.jpg', 'image/jpeg'), ('.png', 'image/png'):
        path = os.path.join(PICTURES, '%d%s' % (number, ext))
        if os.path.exists(path):
            return path, kind
    return None


def save_picture(data):
    """The window sends a JPEG or PNG already scaled for the phone, then puts its id into the layout; the phone downloads it."""
    ext = '.jpg' if data.startswith(b'\xff\xd8\xff') else '.png' if data.startswith(b'\x89PNG\r\n') else None
    if not ext:
        return None
    os.makedirs(PICTURES, exist_ok=True)
    number = int(time.time() * 1000)
    while picture_file(number):
        number += 1
    path = os.path.join(PICTURES, '%d%s' % (number, ext))
    with open(path + '.tmp', 'wb') as f:
        f.write(data)
    os.replace(path + '.tmp', path)
    with lock:
        used = ' '.join(str(v) for d in (phone, command) for v in (d.get('layout'), d.get('image')))
    used += ' ' + ' '.join(p for f in picture_users for p in f())
    for name in sorted(n for n in os.listdir(PICTURES) if re.fullmatch(r'\d+\.(jpg|png)', n))[:-KEEP_PICTURES]:
        if name[:-4] not in used and name[:-4] != str(number):
            os.remove(os.path.join(PICTURES, name))
    return number


def phone_info():
    with lock:
        if not phone:
            return {'online': False, 'known': False, 'pending': dict(command)}
        age = time.time() - phone['at']
        return dict(phone, online=age < 8, known=True, age=round(age), pending=dict(command))


# ---------- access: this PC only ----------
def allowed(handler, port, post=False):
    """Loopback client, a loopback Host header (stops DNS rebinding) and, for changes, a header that
    another website cannot send without a CORS preflight, which this server never answers."""
    if handler.client_address[0] != '127.0.0.1':
        return False
    if handler.headers.get('Host') not in ('127.0.0.1:%d' % port, 'localhost:%d' % port):
        return False
    return not post or handler.headers.get('X-Panel') == '1'


def page(name):
    with open(os.path.join(HERE, name), 'rb') as f:
        return f.read()


def log_tail(path, n=60):
    try:
        with open(path, encoding='utf-8', errors='replace') as f:
            return f.read()[-12000:].splitlines()[-n:]
    except OSError:
        return []


# ---------- opening the window ----------
SHORTCUT = os.path.join(HERE, TITLE + '.lnk')


def find_edge():
    for base in (os.environ.get('ProgramFiles(x86)'), os.environ.get('ProgramFiles')):
        p = os.path.join(base or '', r'Microsoft\Edge\Application\msedge.exe')
        if base and os.path.exists(p):
            return p
    return None


def make_shortcut(port):
    """The shortcut that opens the window; the installer copies it to the Start menu."""
    if os.path.exists(SHORTCUT):
        return
    url, edge = 'http://127.0.0.1:%d/ui' % port, find_edge()
    target, args = (edge, '--app=%s --window-size=1080,820' % url) if edge else (r'C:\Windows\explorer.exe', url)
    q = lambda s: "'" + s.replace("'", "''") + "'"
    ps = ('$s = (New-Object -ComObject WScript.Shell).CreateShortcut(%s); $s.TargetPath = %s; $s.Arguments = %s; $s.IconLocation = %s; $s.Save()'
          % (q(SHORTCUT), q(target), q(args), q(os.path.join(HERE, 'panel.ico'))))
    import base64
    subprocess.run(['powershell', '-NoProfile', '-EncodedCommand', base64.b64encode(ps.encode('utf-16-le')).decode()],
                   capture_output=True, timeout=30, creationflags=NOWIN)


def open_window():
    # through Explorer, so the browser does not inherit the agent's administrator rights
    subprocess.Popen([os.path.join(os.environ.get('WINDIR', r'C:\Windows'), 'explorer.exe'), SHORTCUT])


# ---------- tray icon ----------
LRESULT = ctypes.c_ssize_t
WNDPROC = ctypes.WINFUNCTYPE(LRESULT, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)
WM_DESTROY, WM_TIMER, WM_LBUTTONUP, WM_RBUTTONUP, WM_TRAY = 0x2, 0x113, 0x202, 0x205, 0x8001
NIM_ADD, NIM_MODIFY, NIM_DELETE = 0, 1, 2


class WNDCLASS(ctypes.Structure):
    _fields_ = [('style', wt.UINT), ('proc', WNDPROC), ('clsExtra', ctypes.c_int), ('wndExtra', ctypes.c_int),
                ('inst', wt.HINSTANCE), ('icon', wt.HICON), ('cursor', wt.HANDLE), ('brush', wt.HBRUSH),
                ('menu', wt.LPCWSTR), ('name', wt.LPCWSTR)]


class NOTIFYICONDATA(ctypes.Structure):
    _fields_ = [('size', wt.DWORD), ('hwnd', wt.HWND), ('id', wt.UINT), ('flags', wt.UINT), ('msg', wt.UINT),
                ('icon', wt.HICON), ('tip', wt.WCHAR * 128), ('state', wt.DWORD), ('stateMask', wt.DWORD),
                ('info', wt.WCHAR * 256), ('version', wt.UINT), ('infoTitle', wt.WCHAR * 64), ('infoFlags', wt.DWORD),
                ('guid', ctypes.c_byte * 16), ('balloon', wt.HICON)]


class Tray:
    """One icon. `items()` returns [(text, function), ...]; the first one also runs on a left click."""

    def __init__(self, icon, tip, items, log):
        self.icon_file, self.tip, self.items, self.log = icon, tip, items, log
        self.nid = None
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        u = self.u = ctypes.WinDLL('user32', use_last_error=True)       # own instance: prototypes stay private to this module
        s = self.s = ctypes.WinDLL('shell32', use_last_error=True)
        k = ctypes.WinDLL('kernel32', use_last_error=True)
        k.GetModuleHandleW.restype, k.GetModuleHandleW.argtypes = wt.HMODULE, [wt.LPCWSTR]
        u.DefWindowProcW.restype, u.DefWindowProcW.argtypes = LRESULT, [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
        u.CreateWindowExW.restype = wt.HWND
        u.CreateWindowExW.argtypes = [wt.DWORD, wt.LPCWSTR, wt.LPCWSTR, wt.DWORD] + [ctypes.c_int] * 4 + [wt.HWND, wt.HMENU, wt.HINSTANCE, wt.LPVOID]
        u.LoadImageW.restype, u.LoadImageW.argtypes = wt.HANDLE, [wt.HINSTANCE, wt.LPCWSTR, wt.UINT, ctypes.c_int, ctypes.c_int, wt.UINT]
        u.CreatePopupMenu.restype = wt.HMENU
        u.AppendMenuW.argtypes = [wt.HMENU, wt.UINT, ctypes.c_size_t, wt.LPCWSTR]
        u.SetMenuDefaultItem.argtypes = [wt.HMENU, wt.UINT, wt.UINT]
        u.TrackPopupMenu.argtypes = [wt.HMENU, wt.UINT, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.HWND, wt.LPVOID]
        u.DestroyMenu.argtypes = [wt.HMENU]
        u.SetForegroundWindow.argtypes = [wt.HWND]
        u.SetTimer.argtypes = [wt.HWND, ctypes.c_size_t, wt.UINT, wt.LPVOID]
        u.ChangeWindowMessageFilterEx.argtypes = [wt.HWND, wt.UINT, wt.DWORD, wt.LPVOID]
        s.Shell_NotifyIconW.argtypes = [wt.DWORD, ctypes.POINTER(NOTIFYICONDATA)]
        self.taskbar_created = u.RegisterWindowMessageW('TaskbarCreated')
        self.proc = WNDPROC(self.on_message)
        wc = WNDCLASS(proc=self.proc, inst=k.GetModuleHandleW(None), name='PocketRigTray')
        u.RegisterClassW(ctypes.byref(wc))
        hwnd = u.CreateWindowExW(0, wc.name, TITLE, 0, 0, 0, 0, 0, None, None, wc.inst, None)
        u.ChangeWindowMessageFilterEx(hwnd, self.taskbar_created, 1, None)     # we are elevated, Explorer is not
        nid = NOTIFYICONDATA(size=ctypes.sizeof(NOTIFYICONDATA), hwnd=hwnd, id=1, flags=7, msg=WM_TRAY)   # message | icon | tip
        nid.icon = u.LoadImageW(None, self.icon_file, 1, u.GetSystemMetrics(49), u.GetSystemMetrics(50), 0x10)
        nid.tip = self.tip()[:127]
        self.nid = nid
        self.added = bool(s.Shell_NotifyIconW(NIM_ADD, ctypes.byref(nid)))
        self.log('tray: icon %s' % ('shown' if self.added and nid.icon else 'not shown yet, error %d' % ctypes.get_last_error()))
        u.SetTimer(hwnd, 1, 5000, None)
        msg = wt.MSG()
        while u.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            u.TranslateMessage(ctypes.byref(msg))
            u.DispatchMessageW(ctypes.byref(msg))

    def on_message(self, hwnd, msg, wp, lp):
        try:
            if msg == WM_TRAY:
                if lp == WM_LBUTTONUP:
                    self.items()[0][1]()
                elif lp == WM_RBUTTONUP:
                    self.menu(hwnd)
                return 0
            if msg == WM_TIMER or msg == self.taskbar_created:
                self.nid.tip = self.tip()[:127]
                if msg == self.taskbar_created or not self.added:       # Explorer restarted, or was not ready at logon
                    self.added = bool(self.s.Shell_NotifyIconW(NIM_ADD, ctypes.byref(self.nid)))
                else:
                    self.s.Shell_NotifyIconW(NIM_MODIFY, ctypes.byref(self.nid))
                return 0
        except Exception:
            return 0
        return self.u.DefWindowProcW(hwnd, msg, wp, lp)

    def menu(self, hwnd):
        u, items = self.u, self.items()
        m = u.CreatePopupMenu()
        for i, (text, _) in enumerate(items, 1):
            u.AppendMenuW(m, 0, i, text)
        u.SetMenuDefaultItem(m, 1, 0)
        pt = wt.POINT()
        u.GetCursorPos(ctypes.byref(pt))
        u.SetForegroundWindow(hwnd)                     # otherwise the menu does not close on a click elsewhere
        n = u.TrackPopupMenu(m, 0x100 | 0x20 | 0x2, pt.x, pt.y, 0, hwnd, None)      # RETURNCMD | BOTTOMALIGN | RIGHTBUTTON
        u.DestroyMenu(m)
        if n:
            items[n - 1][1]()

    def remove(self):
        if self.nid is not None:
            self.s.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(self.nid))
