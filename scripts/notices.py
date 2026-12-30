#!/usr/bin/env python3
# scripts/notices.py
"""Writes THIRD_PARTY_NOTICES.md for everything linked into the shipped tool."""
import json, pathlib, subprocess

targets = ["aarch64-apple-darwin", "x86_64-apple-darwin", "aarch64-unknown-linux-musl"]
command = ["cargo", "metadata", "--format-version", "1"]
for t in targets:
    command += ["--filter-platform", t]
meta = json.loads(subprocess.check_output(command))
packages = {p["id"]: p for p in meta["packages"]}
nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
start = next(i for i, p in packages.items() if p["name"] == "anyphone")
seen, stack = set(), [start]
while stack:
    i = stack.pop()
    if i in seen:
        continue
    seen.add(i)
    for d in nodes[i]["deps"]:
        # Build-only and test-only crates are not in the binary.
        if any(k["kind"] is None for k in d["dep_kinds"]):
            stack.append(d["pkg"])
used = sorted((packages[i] for i in seen if packages[i]["source"]), key=lambda p: p["name"])
out = ["# Third-party notices", "", "AnyPhone contains the following components, each under its own licence. It also contains the Rust",
       "standard library (MIT OR Apache-2.0) and, in the Android build, the musl C library (MIT).", ""]
for p in used:
    out += [f"## {p['name']} {p['version']}", "", f"Licence: {p['license'] or 'see text'}  ", f"Source: {p['repository']}", ""]
    folder = pathlib.Path(p["manifest_path"]).parent
    for f in sorted(folder.iterdir()):
        if f.is_file() and f.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE")):
            out += [f"<details><summary>{f.name}</summary>", "", "```text", f.read_text(errors="replace").strip(), "```", "", "</details>", ""]
for name, source in (("Space Grotesk", "https://github.com/floriankarsten/space-grotesk"), ("Space Mono", "https://github.com/googlefonts/spacemono")):
    text = pathlib.Path("design/fonts", name.replace(" ", "") + "-OFL.txt").read_text().strip()
    out += [f"## {name} (font)", "", "Licence: OFL-1.1  ", f"Source: {source}", "", "<details><summary>OFL.txt</summary>", "", "```text", text, "```", "", "</details>", ""]
text = pathlib.Path("crates/headset/firmware/LICENSE-Realtek.txt").read_text().strip()
out += ["## RTL8761BU firmware (Mac app only, unchanged)", "", "Licence: Realtek, redistribution in binary form  ", "Source: https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git", "",
        "<details><summary>LICENCE.rtlwifi_firmware.txt</summary>", "", "```text", text, "```", "", "</details>", ""]
pathlib.Path("THIRD_PARTY_NOTICES.md").write_text("\n".join(out))
for p in used:
    print(p["name"], p["version"], "|", p["license"])
