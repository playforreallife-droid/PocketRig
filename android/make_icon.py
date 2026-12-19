"""Launcher icon: a gauge on a dark rounded tile. Usage: python make_icon.py <res_dir>"""
import sys
from pathlib import Path
from PIL import Image, ImageDraw

res = Path(sys.argv[1])
for folder, size in [('mipmap-mdpi', 48), ('mipmap-hdpi', 72), ('mipmap-xhdpi', 96), ('mipmap-xxhdpi', 144), ('mipmap-xxxhdpi', 192)]:
    S = size * 4
    im = Image.new('RGBA', (S, S))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle((S * .04, S * .04, S * .96, S * .96), radius=S * .22, fill=(21, 24, 30))
    box = (S * .18, S * .22, S * .82, S * .86)
    d.arc(box, 160, 380, fill=(60, 66, 78), width=int(S * .08))
    d.arc(box, 160, 300, fill=(0, 200, 140), width=int(S * .08))
    d.line((S * .5, S * .54, S * .68, S * .36), fill='white', width=int(S * .05))
    d.ellipse((S * .45, S * .49, S * .55, S * .59), fill='white')
    out = res / folder
    out.mkdir(parents=True, exist_ok=True)
    im.resize((size, size), Image.Resampling.LANCZOS).save(out / 'ic_launcher.png')
print('icons ok')
