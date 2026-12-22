"""One video over a tile of the phone: a YouTube link or a file dropped on the control window.

A link is played by the phone itself. A file is copied into video\\ (the browser gives no path), the phone
streams it from there, and the copy is deleted when the video ends.
"""
import hashlib
import hmac
import json
import os
import re
import shutil
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import panel
from lang import t

HERE = os.path.dirname(os.path.abspath(__file__))
FOLDER = os.path.join(HERE, 'video')
NOW = os.path.join(FOLDER, 'now.json')          # survives a restart of the agent
MAX_FILE, KEEP_FREE = 4 << 30, 5 << 30
TYPES = {'.mp4': 'video/mp4', '.m4v': 'video/mp4', '.mov': 'video/mp4', '.webm': 'video/webm', '.mkv': 'video/x-matroska', '.3gp': 'video/3gpp'}
FAILED = {2: ('Ссылка на ролик неправильная', 'The video link is wrong'), 100: ('Ролик удалён или закрыт', 'The video was removed or is private'),
          101: ('Автор запретил показывать этот ролик вне YouTube', 'The owner does not allow this video outside YouTube'),
          900: ('Телефону не хватило памяти на это видео', 'The phone ran out of memory for this video'),
          999: ('У телефона нет интернета, YouTube не открылся', 'The phone has no internet, YouTube did not open'),
          1002: ('Связь с телефоном прервалась', 'The connection to the phone was lost'), 1003: ('Телефон не смог прочитать это видео', 'The phone could not read this video'),
          1004: ('Такой формат телефон не понимает. Лучше всего подходит MP4', 'The phone cannot play this format. MP4 works best')}
FAILED[150] = FAILED[101]

lock = threading.RLock()
now = None              # {'id', 'kind', 'title', 'yt', 'start' | 'file', 'state': sent/play, 'stop'}
problem = None          # what went wrong on the phone: {'id', 'text'}


def parse_link(text):
    """(video id, start second) from any usual form of a YouTube link, or None."""
    text = text.strip() if isinstance(text, str) else ''
    m = re.match(r'(?:https?://)?(?:(?:www|m|music)\.)?(youtube\.com|youtube-nocookie\.com|youtu\.be)/(\S*)', text, re.I)
    if not m:
        return None
    url = urllib.parse.urlsplit('https://x/' + m[2])
    query = urllib.parse.parse_qs(url.query)
    parts = url.path.strip('/').split('/')
    if m[1].lower() == 'youtu.be':
        video = parts[0]
    elif parts[0] == 'watch':
        video = query.get('v', [''])[0]
    else:
        video = parts[1] if len(parts) > 1 and parts[0] in ('shorts', 'live', 'embed', 'v') else ''
    if not re.fullmatch(r'[\w-]{11}', video, re.A):
        return None
    at = re.fullmatch(r'(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s?)?', (query.get('t') or query.get('start') or [''])[0])
    return video, sum(int(v or 0) * k for v, k in zip(at.groups(), (3600, 60, 1))) if at else 0


def look_up(video):
    """(title, error): YouTube says here at once when a video is private or may not be shown on other pages."""
    url = 'https://www.youtube.com/oembed?format=json&url=' + urllib.parse.quote('https://www.youtube.com/watch?v=' + video, safe='')
    try:
        with urllib.request.urlopen(url, timeout=5) as r:
            return str(json.loads(r.read()).get('title') or '')[:120], None
    except urllib.error.HTTPError as e:
        return '', t(*FAILED[101]) if e.code in (401, 403) else t(*FAILED[100]) if e.code in (400, 404) else None
    except Exception:
        return '', None                         # let the phone try


def ready(kind):
    if kind not in panel.KINDS:
        return t('Такой плитки нет', 'There is no such tile')
    return None if panel.phone_info()['online'] else t('Телефон сейчас не на связи', 'The phone is not connected right now')


def new_id():
    return max(int(time.time() * 1000), now['id'] + 1 if now else 0)


def start(clip):
    global now, problem
    with lock:
        now, problem = dict(clip, state='sent'), None
        save()
    sweep()


def play_link(kind, text):
    error = ready(kind)
    link = parse_link(text)
    if error or not link:
        return error or t('Это не похоже на ссылку на ролик YouTube', 'This does not look like a YouTube video link')
    title, error = look_up(link[0])
    if not error:
        start({'id': new_id(), 'kind': kind, 'title': title or 'YouTube', 'yt': link[0], 'start': link[1]})
    return error


def play_file(kind, name, source, size):
    """Copies `size` bytes from the request; returns an error text or None."""
    ext = os.path.splitext(name)[1].lower()
    error = ready(kind)
    if not error and ext not in TYPES:
        error = t('Такой формат телефон не поймёт. Подойдут MP4, WebM и MKV', 'The phone cannot play this format. Use MP4, WebM or MKV')
    if not error and not 0 < size <= MAX_FILE:
        error = t('Файл слишком большой, пока можно до 4 ГБ', 'The file is too large, the limit is 4 GB')
    os.makedirs(FOLDER, exist_ok=True)
    if not error and shutil.disk_usage(FOLDER).free - size < KEEP_FREE:
        error = t('На диске мало места для копии этого видео', 'There is not enough disk space for a copy of this video')
    if error:
        return error
    number = new_id()
    path = os.path.join(FOLDER, '%d%s' % (number, ext))
    left = size
    try:
        with open(path + '.part', 'wb') as f:
            while left:
                data = source.read(min(left, 1 << 20))
                if not data:
                    break
                f.write(data)
                left -= len(data)
        if not left:
            os.replace(path + '.part', path)
    finally:
        if os.path.exists(path + '.part'):
            os.remove(path + '.part')
    if left:
        return t('Копирование прервалось', 'Copying was interrupted')
    start({'id': number, 'kind': kind, 'title': os.path.splitext(name)[0][:120], 'file': os.path.basename(path)})
    return None


def stop():
    with lock:
        if now:
            now['stop'] = True
            save()


def finish():
    global now
    now = None
    save()
    threading.Timer(15, sweep).start()          # the phone may still hold the file for a moment


def phone_seen(status):
    """`status` is "<id>.p" while the phone shows it, "<id>.e" when it is over, "<id>.x<code>" when it failed.
    Returns what the phone should play, or None."""
    global problem
    m = re.fullmatch(r'(\d{1,16})\.(p|e|x(\d{1,4}))', status or '')
    with lock:
        if now and m and int(m[1]) == now['id']:
            if m[2] == 'p':
                now['state'] = 'play'
            else:
                if m[3]:
                    problem = {'id': now['id'], 'text': t(*FAILED.get(int(m[3]), ('Телефон не смог включить это видео', 'The phone could not play this video')))}
                finish()
        if not now:
            return None
        return {k: v for k, v in now.items() if k not in ('state', 'file')} | ({'file': True} if 'file' in now else {})


def public():
    with lock:
        clip = None if not now or now.get('stop') else {k: now.get(k) for k in ('id', 'kind', 'title', 'yt', 'state')}
        return {'now': clip, 'problem': problem}


def signature(token, number):
    """The phone proves with this that it knows the token, without sending it in an address."""
    return hmac.new(token.encode(), b'video:%d' % number, hashlib.sha256).hexdigest()


def current_file(path, token):
    """(file, content type) for /video/<id>/<signature>, or None."""
    m = re.fullmatch(r'/video/(\d{1,16})/([0-9a-f]{64})', path)
    with lock:
        if not m or not now or 'file' not in now or int(m[1]) != now['id'] or not hmac.compare_digest(m[2], signature(token, now['id'])):
            return None
        return os.path.join(FOLDER, now['file']), TYPES[os.path.splitext(now['file'])[1]]


def byte_range(header, size):
    """(first, last) for a Range header, None for the whole file, False when it is outside the file."""
    m = re.fullmatch(r'bytes=(\d*)-(\d*)', header or '')
    if not m or not (m[1] or m[2]):
        return None
    if not m[1]:
        first, last = max(0, size - int(m[2])), size - 1
    else:
        first, last = int(m[1]), min(int(m[2]) if m[2] else size - 1, size - 1)
    return (first, last) if first <= last else False


def send(handler, path, ctype):
    size = os.path.getsize(path)
    part = byte_range(handler.headers.get('Range'), size)
    handler.protocol_version = 'HTTP/1.1'       # players ask 1.0 servers for no ranges
    handler.close_connection = True
    first, last = part or (0, size - 1)
    handler.send_response(416 if part is False else 206 if part else 200)
    handler.send_header('Content-Type', ctype)
    handler.send_header('Accept-Ranges', 'bytes')
    handler.send_header('Connection', 'close')
    if part is False:
        handler.send_header('Content-Range', 'bytes */%d' % size)
    elif part:
        handler.send_header('Content-Range', 'bytes %d-%d/%d' % (first, last, size))
    left = 0 if part is False else last - first + 1
    handler.send_header('Content-Length', str(left))
    handler.end_headers()
    handler.connection.settimeout(300)          # a paused player reads nothing; it asks again when it goes on
    try:
        with open(path, 'rb') as f:
            f.seek(first)
            while left:
                data = f.read(min(left, 1 << 18))
                if not data:
                    break
                handler.wfile.write(data)
                left -= len(data)
    except OSError:
        pass                                    # the player jumped to another place or closed


def save():
    os.makedirs(FOLDER, exist_ok=True)
    with open(NOW + '.tmp', 'w', encoding='utf-8') as f:
        json.dump(now, f, ensure_ascii=False)
    os.replace(NOW + '.tmp', NOW)


def sweep():
    """Deletes the copies that are not played any more."""
    with lock:
        keep = {now['file']} if now and 'file' in now else set()
        for name in os.listdir(FOLDER) if os.path.isdir(FOLDER) else ():
            if re.fullmatch(r'\d+\.\w+', name) and name not in keep:
                try:
                    os.remove(os.path.join(FOLDER, name))
                except OSError:
                    pass                        # still open: next time


def load():
    global now
    try:
        with open(NOW, encoding='utf-8') as f:
            now = json.load(f)
        if now and 'file' in now and not os.path.exists(os.path.join(FOLDER, now['file'])):
            now = None
    except (OSError, ValueError):
        now = None
    sweep()


load()
