"""Writes licenses/dwnet-crates.txt: every Rust crate inside libdwnet.so with its licence text.
Run after a change of net/Cargo.lock:  python scripts/net_licenses.py"""
import json
import pathlib
import subprocess

root = pathlib.Path(__file__).resolve().parent.parent
meta = json.loads(subprocess.run(
    ["cargo", "metadata", "--format-version", "1", "--locked", "--filter-platform", "aarch64-linux-android",
     "--manifest-path", str(root / "net/Cargo.toml")], check=True, capture_output=True).stdout)
packages = {p["id"]: p for p in meta["packages"]}
nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
start = meta["resolve"]["root"]
seen, todo = set(), [start]
while todo:
    i = todo.pop()
    if i not in seen:
        seen.add(i)
        todo += [d["pkg"] for d in nodes[i]["deps"] if any(k["kind"] is None for k in d["dep_kinds"])]
texts, lines = {}, []
for p in sorted((packages[i] for i in seen if i != start), key=lambda p: (p["name"], p["version"])):
    files = sorted(f for f in pathlib.Path(p["manifest_path"]).parent.iterdir()
                   if f.is_file() and f.name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE", "UNLICENSE")))
    refs = []
    for f in files:
        t = "\n".join(l.rstrip() for l in f.read_text("utf-8", "replace").strip().splitlines())
        refs.append(texts.setdefault(t, len(texts) + 1))
    lines.append(f"{p['name']} {p['version']}  {p['license']}  {p['repository'] or ''}  "
                 + (f"texts {', '.join(map(str, refs))}" if refs else "(no licence file in the package)"))
out = ["Rust crates in libdwnet.so (DualWield Network). Numbers refer to the texts below.", ""] + lines
for t, n in texts.items():
    out += ["", "=" * 30 + f" text {n} " + "=" * 30, "", t]
(root / "licenses/dwnet-crates.txt").write_text("\n".join(out) + "\n", "utf-8", newline="\n")
print(len(lines), "crates,", len(texts), "texts")
