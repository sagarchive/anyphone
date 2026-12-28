#!/usr/bin/env python3
# scripts/pictures.py MAC_SHOTS PHONE_SHOTS
"""Makes the README's pictures from the ones the tests take, so that they always show the real apps."""
import pathlib, sys
from PIL import Image, ImageDraw

mac, phone = map(pathlib.Path, sys.argv[1:3])
out = pathlib.Path(__file__).parent.parent / "docs/images"


def rounded(i, r):
    big = Image.new("L", (i.width * 4, i.height * 4))
    ImageDraw.Draw(big).rounded_rectangle((0, 0, big.width - 1, big.height - 1), r * 4, fill=255)
    i = i.convert("RGBA")
    i.putalpha(big.resize(i.size, Image.LANCZOS))
    return i


def save(i, name):
    i.save(out / name)
    print(name, i.size, (out / name).stat().st_size // 1024, "KB")


for name, shot in [("phone-light", "5-phone"), ("phone-dark", "a-dark-phone"), ("messages", "5-messages"), ("calls", "5-calls"), ("notifications", "5-notifications"), ("apps", "5-apps")]:
    save(Image.open(mac / f"mac-{shot}.png").convert("RGBA"), name + ".png")
panel = Image.open(mac / "mac-4-panel.png").convert("RGB")
# Without the test window's title bar.
save(rounded(panel.crop((0, 28, panel.width, panel.height)), 16), "panel.png")
if (phone / "phone-grid-411.png").exists():
    app = Image.open(phone / "phone-grid-411.png").convert("RGB")
    save(rounded(app.resize((540, app.height * 540 // app.width), Image.LANCZOS), 36), "app.png")
