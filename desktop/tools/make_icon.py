#!/usr/bin/env python3
"""Generate shahrah-icon.png (1024) and multi-size shahrah.ico in one PIL call.

Used by the Windows CI workflow so the repository never needs a binary icon
checked in. The mark is a plain geometric fork (a highway splitting) on a
teal rounded square; no font is required.
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw

OUT_DIR = Path(sys.argv[1] if len(sys.argv) > 1 else "desktop/icons")
OUT_DIR.mkdir(parents=True, exist_ok=True)

SIZE = 1024
TEAL = (15, 118, 110, 255)      # #0F766E, the Shahrah palette primary
TEAL_DARK = (6, 78, 72, 255)
WHITE = (255, 255, 255, 255)

img = Image.new("RGBA", (SIZE, SIZE), (0, 0, 0, 0))
d = ImageDraw.Draw(img)
d.rounded_rectangle([0, 0, SIZE - 1, SIZE - 1], radius=210, fill=TEAL)

# A highway forking: one stem splitting into two roads.
W = 92
stem_top = 300
fork_y = 520
d.line([(512, 150), (512, fork_y)], fill=WHITE, width=W)
d.line([(512, fork_y), (270, 800)], fill=WHITE, width=W)
d.line([(512, fork_y), (754, 800)], fill=WHITE, width=W)
# Round caps for the three ends.
for cx, cy in [(512, 150), (270, 800), (754, 800)]:
    r = W // 2
    d.ellipse([cx - r, cy - r, cx + r, cy + r], fill=WHITE)

png_path = OUT_DIR / "shahrah-icon.png"
img.save(png_path)

ico_sizes = [(16, 16), (20, 20), (24, 24), (32, 32), (40, 40), (48, 48), (64, 64), (128, 128), (256, 256)]
ico_path = OUT_DIR / "shahrah.ico"
img.save(ico_path, format="ICO", sizes=ico_sizes)
print(f"wrote {png_path} and {ico_path} ({ico_path.stat().st_size} bytes)")
