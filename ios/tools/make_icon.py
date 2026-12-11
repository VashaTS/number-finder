"""Regenerates the iOS app icon (1024x1024, opaque, full-bleed) matching the Android/store icon."""
import os
from PIL import Image, ImageDraw, ImageFont
S = 1024
here = os.path.dirname(os.path.abspath(__file__))
out = os.path.join(here, "..", "NumberFinder", "Assets.xcassets", "AppIcon.appiconset", "icon-1024.png")
im = Image.new("RGB", (S, S), (24, 32, 48))
d = ImageDraw.Draw(im)
# red frame (same proportions as store/icon-512.png: x 70..442, y 155..357 at 512)
k = S / 512
d.rounded_rectangle([70 * k, 155 * k, 442 * k, 357 * k], radius=16 * k, outline=(230, 30, 30), width=int(14 * k))
font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", int(100 * k))
d.text((S / 2, 256 * k), "6461", fill=(240, 240, 240), font=font, anchor="mm")
im.save(out)
print(out)
