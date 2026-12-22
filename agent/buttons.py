"""Launch buttons: programs, files and sites that the phone can open on this PC.

The phone knows only the id, name and picture of a button and asks to run it by id (with its token). What a button
opens is chosen in the control window on this PC. Everything starts through Explorer, so without the agent's
administrator rights. Standard library only.
"""
import ctypes
import json
import os
import re
import subprocess
import threading
import time

import panel
from lang import t

HERE = os.path.dirname(os.path.abspath(__file__))
FILE = os.path.join(HERE, 'buttons.json')
LINKS = os.path.join(HERE, 'buttons')           # shortcuts for sites and typed paths
ICONS = os.path.join(HERE, 'icons')             # icons of all programs, for the list in the window
MAX = 12
NOWIN = 0x08000000
user32 = ctypes.windll.user32

lock = threading.RLock()
items = []              # {'id', 'name', 'target', 'icon': picture id of the program's icon, 'pic': shown picture, 'full': fills the button}
apps = []
scan_at, scanning = 0, False
last_run = {}


def load():
    try:
        with open(FILE, encoding='utf-8') as f:
            items[:] = json.load(f)
    except (OSError, ValueError):
        pass


def save():
    with open(FILE + '.tmp', 'w', encoding='utf-8') as f:
        json.dump(items, f, ensure_ascii=False, indent=1)
    os.replace(FILE + '.tmp', FILE)


def public():
    with lock:
        return [dict({k: b[k] for k in ('id', 'name', 'pic', 'full')}, own=b['pic'] != b['icon']) for b in items]


def used_pictures():
    with lock:
        return [str(b[k]) for b in items for k in ('icon', 'pic')]


def script(*args):
    r = subprocess.run(['powershell', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', os.path.join(HERE, 'apps.ps1'), '-Icons', ICONS, *args],
                       capture_output=True, timeout=120, creationflags=NOWIN)
    return r.stdout.decode('utf-8', 'replace').lstrip('\ufeff').strip()


# ---------- programs on this PC ----------
def scan():
    global scan_at, scanning
    try:
        os.makedirs(ICONS, exist_ok=True)
        found = json.loads(script())
        found.sort(key=lambda a: (not a['desktop'], a['name'].lower()))
        apps[:] = found
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    scan_at, scanning = time.time(), False


def list_apps():
    """The last known list at once; a new scan runs in the background when that one is old."""
    global scanning
    with lock:
        if not scanning and time.time() - scan_at > 300:
            scanning = True
            threading.Thread(target=scan, daemon=True).start()
        return {'busy': scanning, 'apps': list(apps)}


def icon_file(name):
    return os.path.join(ICONS, name + '.png') if re.fullmatch('[0-9a-f]{32}', name) else None


def icon_picture(target):
    """Icon of a program as a picture for the phone; 0 when there is none."""
    if target.startswith('url:'):
        return 0
    try:
        os.makedirs(ICONS, exist_ok=True)
        with open(icon_file(script('-Target', target)) or '', 'rb') as f:
            return panel.save_picture(f.read()) or 0
    except (OSError, subprocess.SubprocessError):
        return 0


# ---------- changes from the window ----------
def parse(text):
    """What was typed by hand -> (target, name), or an error text."""
    text = text.strip().strip('"').strip()
    if re.match(r'[a-zA-Z]:[\\/]|\\\\', text):
        path = os.path.normpath(text)
        if not os.path.exists(path):
            return t('Такого файла или папки нет', 'There is no such file or folder')
        return 'file:' + path, os.path.splitext(os.path.basename(path))[0] or path
    if re.fullmatch(r'[^\s/:]+\.[^\s/:.]+(:\d+)?(/\S*)?', text):
        text = 'https://' + text
    m = re.fullmatch(r'([a-z][a-z0-9+.-]*)://([^\s"<>]+)', text, re.I)
    if not m or m[1].lower() in ('file', 'javascript', 'data', 'shell'):
        return t('Нужен адрес сайта или полный путь к файлу', 'Enter a website address or a full path to a file')
    return 'url:' + text, re.sub(r'^www\.', '', m[2].split('/')[0]) if m[1].lower() in ('http', 'https') else text


def make_link(number, target):
    """A shortcut for what Explorer cannot take from its command line as is; returns its path or None."""
    kind, _, what = target.partition(':')
    if kind == 'url':
        os.makedirs(LINKS, exist_ok=True)
        path = os.path.join(LINKS, number + '.url')
        with open(path, 'w', encoding='mbcs', errors='replace') as f:
            f.write('[InternetShortcut]\nURL=%s\n' % what)
        return path
    if kind == 'file' and what.lower().endswith(('.exe', '.bat', '.cmd')):          # so that it starts in its own folder
        os.makedirs(LINKS, exist_ok=True)
        path = os.path.join(LINKS, number + '.lnk')
        q = lambda s: "'" + s.replace("'", "''") + "'"
        ps = ('$s = (New-Object -ComObject WScript.Shell).CreateShortcut(%s); $s.TargetPath = %s; $s.WorkingDirectory = %s; $s.Save()'
              % (q(path), q(what), q(os.path.dirname(what))))
        subprocess.run(['powershell', '-NoProfile', '-Command', ps], capture_output=True, timeout=30, creationflags=NOWIN)
        return path
    return None


def find(number):
    return next((b for b in items if b['id'] == number), None)


def change(req):
    """One change from the window; returns an error text or None."""
    op = req.get('op')
    if op == 'add':
        if len(items) >= MAX:
            return t('Больше %d кнопок не поместится', 'No more than %d buttons fit') % MAX
        target, name = req.get('target'), req.get('name')
        if isinstance(target, str):                             # picked from the list
            if not any(a['target'] == target for a in apps):
                return t('Этой программы нет в списке', 'This program is not in the list')
        else:
            r = parse(str(req.get('text') or ''))
            if isinstance(r, str):
                return r
            target, name = r
        number = str(int(time.time() * 1000))
        make_link(number, target)
        icon = icon_picture(target)
        with lock:
            items.append({'id': number, 'name': str(name)[:40], 'target': target, 'icon': icon, 'pic': icon, 'full': False})
            save()
        return None
    with lock:
        b = find(req.get('id'))
        if not b:
            return t('Этой кнопки уже нет', 'This button is already gone')
        if op == 'edit':
            if isinstance(req.get('name'), str) and req['name'].strip():
                b['name'] = req['name'].strip()[:40]
            if type(req.get('pic')) is int:
                b['pic'], b['full'] = (req['pic'], req.get('full') is True) if req['pic'] > 0 else (b['icon'], False)
        elif op == 'move':
            i = items.index(b)
            j = max(0, min(len(items) - 1, i + (1 if req.get('by', 0) > 0 else -1)))
            items[i], items[j] = items[j], items[i]
        elif op == 'del':
            items.remove(b)
            for ext in ('.url', '.lnk'):
                try:
                    os.remove(os.path.join(LINKS, b['id'] + ext))
                except OSError:
                    pass
        else:
            return t('Неизвестная команда', 'Unknown command')
        save()
    return None


# ---------- running ----------
def launch(number, log):
    with lock:
        b = find(number)
        if not b:
            return False
        if time.time() - last_run.get(number, 0) < 1.5:         # a double tap is one tap
            return True
        last_run[number] = time.time()
    kind, _, what = b['target'].partition(':')
    link = next((p for p in (os.path.join(LINKS, number + e) for e in ('.url', '.lnk')) if os.path.exists(p)), None)
    what = link or ('shell:AppsFolder\\' + what if kind == 'app' else what)
    if kind == 'file' and not os.path.exists(b['target'][5:]):
        log('launch: the file is gone')
        return False
    # Windows lets only the program that got the last key press put windows in front; 0xE8 is a key that does nothing
    user32.keybd_event(0xE8, 0, 0, 0)
    front = user32.AllowSetForegroundWindow(-1)
    subprocess.Popen([os.path.join(os.environ.get('WINDIR', r'C:\Windows'), 'explorer.exe'), what])
    user32.keybd_event(0xE8, 0, 2, 0)
    log('launch: %s%s' % (kind, '' if front else ' (may open behind other windows)'))
    return True


load()
panel.picture_users.append(used_pictures)
