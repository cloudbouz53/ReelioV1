#!/usr/bin/env python3
"""Generate simple geometric placeholder art; authored for this source snapshot."""
from pathlib import Path
from PIL import Image, ImageDraw

root = Path(__file__).resolve().parents[1] / 'app/src/main/res'

def icon(path, size, color, background=None, foreground=False):
    scale = 4
    im = Image.new('RGBA', (size * scale, size * scale), background or (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    s = size * scale
    # A play triangle, centered in the adaptive icon's safe area.
    margin = .34 if foreground else .27
    d.polygon([(int(s*margin), int(s*.22)), (int(s*margin), int(s*.78)), (int(s*(1-margin)), int(s*.5))], fill=color)
    im.resize((size, size), Image.Resampling.LANCZOS).save(path, optimize=True)

for name, color in [('ic_reelio_logo.png', '#6557D2'), ('ic_reelio_logo_dark.png', '#FFFFFF'), ('ic_reelio_logo_light.png', '#171525')]:
    icon(root/'drawable-nodpi'/name, 384, color)
for density, launcher, foreground in [('mdpi',48,108),('hdpi',72,162),('xhdpi',96,216),('xxhdpi',144,324),('xxxhdpi',192,432)]:
    icon(root/f'drawable-{density}'/'ic_launcher_foreground.png', foreground, '#FFFFFF', foreground=True)
    for name in ['ic_launcher.png','ic_launcher_round.png']:
        icon(root/f'mipmap-{density}'/name, launcher, '#FFFFFF', '#6557D2')
