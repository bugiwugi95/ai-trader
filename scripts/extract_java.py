"""Container worker. Receives only validated Java blobs on stdin."""
import json
import sys
from pathlib import Path

if not Path("/deps/graphify").is_dir() or not sys.flags.isolated:
    raise SystemExit("Run scripts/graph.py instead")
sys.path.insert(0, "/deps")
from graphify.extract import extract_java

root = Path("/tmp/java")
for name, source in json.load(sys.stdin).items():
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(source, encoding="utf-8")

files = sorted(root.rglob("*.java"))
types = {path.stem.lower(): path.stem for path in files}
if not files or len(types) != len(files):
    raise SystemExit("Run from repository root. Java file names must be unique.")

lines = []
for path in files:
    graph = extract_java(path)
    if len(graph["nodes"]) < 2:
        raise SystemExit(f"Check Java parser for {path}")
    targets = {
        types[edge["target"]]
        for edge in graph["edges"]
        if edge["relation"] in {"references", "imports", "implements", "extends"}
        and edge["target"] in types
    }
    targets.discard(path.stem)
    name = ".".join(path.relative_to(root).with_suffix("").parts)
    lines.append(f"{name} -> {', '.join(sorted(targets)) or '-'}")

print("\n".join(lines))
