#!/usr/bin/env python3
# scripts/page.py ENGINE CLASSES [PICTURE_FOLDER]
"""Opens the real pairing page on phone screens of every usual size and measures it: nothing may
reach over the side, buttons are at least 48 high, text has enough contrast, the fonts are loaded.
Needs playwright and Chrome."""
import pathlib, subprocess, sys
from playwright.sync_api import sync_playwright

engine, classes = sys.argv[1:3]
pictures = pathlib.Path(sys.argv[3]) if len(sys.argv) > 3 else None
# The longest name without a space is the hardest one.
server = subprocess.Popen(["java", "-cp", classes, "PageServer", engine, "Bhaskarbhais-MacBook-Pro-Sixteen-Inch.local"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
MEASURE = """() => {
  const shown = [...document.querySelectorAll('body *')].filter(e => e.getClientRects().length && !e.closest('svg'));
  const lum = c => { const v = c.match(/[\\d.]+/g).slice(0, 3).map(x => x / 255).map(x => x <= .04045 ? x / 12.92 : ((x + .055) / 1.055) ** 2.4); return .2126 * v[0] + .7152 * v[1] + .0722 * v[2]; };
  const ground = e => { for (; e; e = e.parentElement) { const c = getComputedStyle(e).backgroundColor; if (!/^rgba.*, 0\\)$/.test(c)) return c; } return 'rgb(255,255,255)'; };
  const contrast = e => { const a = lum(getComputedStyle(e).color), b = lum(ground(e)); return (Math.max(a, b) + .05) / (Math.min(a, b) + .05); };
  const texts = shown.filter(e => [...e.childNodes].some(n => n.nodeType == 3 && n.textContent.trim()) && !['SCRIPT', 'STYLE'].includes(e.tagName));
  const m = [...document.querySelectorAll('.module')].filter(e => e.getClientRects().length).map(e => e.getBoundingClientRect());
  return {
    over: Math.max(document.documentElement.scrollWidth, ...shown.map(e => Math.ceil(e.getBoundingClientRect().right))) - innerWidth,
    left: [...new Set(m.map(r => Math.round(r.left)))], right: [...new Set(m.map(r => Math.round(innerWidth - r.right)))],
    gaps: [...new Set(m.slice(1).map((r, i) => Math.round(r.top - m[i].bottom)))],
    empty: Math.round(Math.max(0, innerHeight - m[m.length - 1].bottom)),
    buttons: Math.min(...[...document.querySelectorAll('a')].filter(e => e.getClientRects().length).map(e => e.getBoundingClientRect().height)),
    contrast: Math.min(...texts.map(contrast)), size: Math.min(...texts.map(e => parseFloat(getComputedStyle(e).fontSize))),
    fonts: document.fonts.check('700 16px Grotesk') && document.fonts.check('16px Grotesk'),
  };
}"""
failed = 0
try:
    url = server.stdout.readline().strip()
    with sync_playwright() as p:
        browser = p.chromium.launch(channel="chrome")
        for step in ("open", "incomplete", "closed"):
            if step == "closed":
                server.stdin.write("\n")
                server.stdin.flush()
            for scheme in ("light", "dark"):
                for w, h in ((320, 568), (360, 640), (360, 800), (412, 915), (480, 1040), (800, 360), (820, 1180)):
                    c = browser.new_context(viewport={"width": w, "height": h}, color_scheme=scheme, is_mobile=True, has_touch=True, device_scale_factor=2)
                    page = c.new_page()
                    page.goto(url if step != "incomplete" else url.split("#")[0])
                    page.evaluate("document.fonts.ready.then(() => 1)")
                    m = page.evaluate(MEASURE)
                    ok = m["over"] <= 0 and len(m["left"]) == 1 and m["left"] == m["right"] and m["gaps"] in ([8], []) and m["empty"] <= 16 \
                        and (step != "open" or m["buttons"] >= 48) and m["contrast"] >= 4.5 and m["size"] >= 16 and m["fonts"]
                    failed += not ok
                    print("PASS" if ok else "FAIL", step, scheme, f"{w}x{h}", m)
                    if pictures and (w, h) in ((360, 800), (320, 568)):
                        pictures.mkdir(parents=True, exist_ok=True)
                        page.screenshot(path=pictures / f"page-{step}-{scheme}-{w}.png")
                    c.close()
        browser.close()
finally:
    server.kill()
sys.exit(1 if failed else 0)
