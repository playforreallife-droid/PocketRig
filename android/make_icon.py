"""Launcher icon: a gauge on a dark rounded tile. Usage: python make_icon.py <res_dir>
With a second argument (the agent folder) also writes panel.ico and the grey panel_off.ico for the PC."""
import sys
from pathlib import Path
from PIL import Image, ImageDraw


def icon(size, accent=(0, 200, 140), needle='white', k=1.0):
    S = size * 4
    im = Image.new('RGBA', (S, S))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle((S * .04, S * .04, S * .96, S * .96), radius=S * .22, fill=(21, 24, 30))
    box = (S * .18, S * .22, S * .82, S * .86)
    d.arc(box, 160, 380, fill=(60, 66, 78), width=int(S * .08 * k))
    d.arc(box, 160, 300, fill=accent, width=int(S * .08 * k))
    d.line((S * .5, S * .54, S * .68, S * .36), fill=needle, width=int(S * .05 * k))
    d.ellipse((S * .45, S * .49, S * .55, S * .59), fill=needle)
    return im.resize((size, size), Image.Resampling.LANCZOS)


res = Path(sys.argv[1])
for folder, size in [('mipmap-mdpi', 48), ('mipmap-hdpi', 72), ('mipmap-xhdpi', 96), ('mipmap-xxhdpi', 144), ('mipmap-xxxhdpi', 192)]:
    out = res / folder
    out.mkdir(parents=True, exist_ok=True)
    icon(size).save(out / 'ic_launcher.png')
for name, colors in [('panel.ico', {}), ('panel_off.ico', {'accent': (120, 128, 142), 'needle': (170, 176, 188)})] if len(sys.argv) > 2 else []:
    sizes = [256, 64, 48, 32, 24, 20, 16]
    all_sizes = [icon(s, k=1.5 if s <= 32 else 1.0, **colors) for s in sizes]
    all_sizes[0].save(Path(sys.argv[2]) / name, sizes=[(s, s) for s in sizes], append_images=all_sizes[1:])
print('icons ok')
