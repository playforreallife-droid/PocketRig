"""The language of the agent's own texts: Russian or English, like L.java in the phone app.

Taken from the Windows display language; the button in the control window writes another choice into language.txt.
"""
import ctypes
import os

FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'language.txt')
ru = ctypes.windll.kernel32.GetUserDefaultUILanguage() & 0x3FF in (0x19, 0x22, 0x23)       # Russian, Ukrainian, Belarusian
try:
    with open(FILE, encoding='ascii') as f:
        ru = f.read().strip() == 'ru'
except (OSError, ValueError):
    pass


def t(russian, english):
    return russian if ru else english


def choose(code):
    global ru
    if code not in ('ru', 'en'):
        return False
    with open(FILE, 'w', encoding='ascii') as f:
        f.write(code)
    ru = code == 'ru'
    return True
