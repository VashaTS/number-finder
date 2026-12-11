#!/usr/bin/env python3
"""Generates synthetic 'shelf with blue bin labels' photos for the end-to-end OCR test.

usage: make_fixtures.py OUTDIR
Writes shelf_big.jpg (labels large), shelf_mid.jpg, shelf_small.jpg, shelf_tiny.jpg and expected.json.
Labels cycle through 6463, 6421, 6119, 64635, 6461, 26463, ... so every picture has several "FiFo-Nr. 6463" labels plus near-misses (64635, 6461, 26463) that must NOT match.
expected.json lists every label with its number and its rectangle in the photo.
"""
import json, os, random, sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter

OUT = sys.argv[1] if len(sys.argv) > 1 else "fixtures"
os.makedirs(OUT, exist_ok=True)
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
FONT_REG = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"

def label(w, h, number, scale, dark_text=False):
    bg = (30, 80, 200) if not dark_text else (120, 170, 235)
    fg = (255, 255, 255) if not dark_text else (10, 10, 20)
    im = Image.new("RGB", (w, h), bg)
    d = ImageDraw.Draw(im)
    f1 = ImageFont.truetype(FONT, int(h * 0.30))
    f2 = ImageFont.truetype(FONT_REG, int(h * 0.12))
    d.text((int(w * 0.05), int(h * 0.12)), f"FiFo-Nr. {number}", font=f1, fill=fg)
    d.text((int(w * 0.05), int(h * 0.58)), "PP 120x80 kg 25", font=f2, fill=fg)
    d.text((int(w * 0.05), int(h * 0.75)), "2026-12-11 Lager A", font=f2, fill=fg)
    return im

def shelf(name, W, H, lw, lh, seed):
    rnd = random.Random(seed)
    img = Image.new("RGB", (W, H), (150, 140, 125))
    d = ImageDraw.Draw(img)
    # shelf boards + cardboard boxes
    for y in range(0, H, lh * 2 + 60):
        d.rectangle([0, y + lh + 20, W, y + lh + 40], fill=(60, 60, 60))
    cols = max(1, (W - 40) // (lw + 40))
    rows = max(1, (H - 40) // (lh * 2 + 60))
    numbers = ["6463", "6421", "6119", "64635", "6461", "26463", "6463", "7742", "3008", "9150", "1234", "5871"]
    expected = []
    k = 0
    for r in range(rows):
        for c in range(cols):
            n = numbers[k % len(numbers)]; k += 1
            x = 20 + c * (lw + 40); y = 30 + r * (lh * 2 + 60)
            d.rectangle([x - 6, y - lh - 6, x + lw + 6, y + lh - 14], fill=(170, 130, 80))  # box
            lab = label(lw, lh, n, 1.0, dark_text=(k % 5 == 0))
            img.paste(lab, (x, y))
            expected.append({"number": n, "rect": [x, y, lw, lh]})
    img = img.filter(ImageFilter.GaussianBlur(0.8))
    px = img.load()
    # light noise
    noise = Image.effect_noise((W, H), 12).convert("RGB")
    img = Image.blend(img, noise, 0.04)
    img.save(os.path.join(OUT, name), quality=90)
    return {"name": name, "w": W, "h": H, "labels": expected}

meta = [
    shelf("shelf_big.jpg", 4032, 3024, 900, 300, 1),
    shelf("shelf_mid.jpg", 4032, 3024, 560, 190, 2),
    shelf("shelf_small.jpg", 4032, 3024, 380, 130, 3),
    shelf("shelf_tiny.jpg", 4032, 3024, 250, 85, 4),
    shelf("shelf_nano.jpg", 4032, 3024, 118, 40, 6),    # digits ~8 px tall: the deep (2x) pass has to find them
    shelf("shelf_micro.jpg", 4032, 3024, 170, 58, 5),   # digits ~12 px tall: needs the deep (2x) pass
]
json.dump(meta, open(os.path.join(OUT, "expected.json"), "w"), indent=1)
print("ok", [m["name"] + ":" + str(len(m["labels"])) + " labels" for m in meta])
