"""Build the repository's Java type map locally with Graphify."""
from pathlib import Path

from graphify.extract import extract_java

root = Path("src/main/java")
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

Path("docs/java-graph.txt").write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
print(f"Graphify: {len(lines)} files -> docs/java-graph.txt")
