"""Generate the type map from committed Java blobs using local, offline Docker."""
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

IMAGE = "ai-trader-graph:0.9.137"


def java_sources():
    # Never open worktree paths, including symlinks, junctions and parent links.
    tree = subprocess.check_output(["git", "--no-lazy-fetch", "ls-tree", "-rz", "HEAD:src/main/java"])
    sources = {}
    for entry in tree.split(b"\0"):
        if not entry:
            continue
        meta, name = entry.decode().split("\t", 1)
        mode, kind, oid = meta.split()
        if kind != "blob" or mode not in {"100644", "100755"}:
            raise SystemExit("Unsafe entry in Java tree")
        if name.endswith(".java"):
            if not re.fullmatch(r"(?:[\w$]+/)*[\w$-]+\.java", name):
                raise SystemExit("Unexpected Java path")
            sources[name] = subprocess.check_output(["git", "--no-lazy-fetch", "cat-file", "blob", oid]).decode()
    if not sources:
        raise SystemExit("No committed Java sources")
    return sources


def main():
    endpoint = subprocess.check_output(
        ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], text=True
    ).strip()
    if os.environ.get("DOCKER_HOST") or not endpoint.startswith(("unix://", "npipe://")):
        raise SystemExit("Use a trusted local Docker engine")
    if sys.argv[1:] == ["--prepare"]:
        # Build context contains only verified wheels unpacked into a fresh directory.
        with tempfile.TemporaryDirectory() as context:
            subprocess.run([
                "uv", "pip", "install", "--no-config", "--default-index", "https://pypi.org/simple",
                "--python-platform", "x86_64-manylinux_2_28", "--python-version", "3.12",
                "--target", str(Path(context) / "deps"), "--only-binary", ":all:",
                "--require-hashes", "-r", "scripts/graphify.txt",
            ], check=True)
            subprocess.run([
                "docker", "build", "--network=none", "-f", "scripts/graph.Dockerfile",
                "-t", IMAGE, context,
            ], check=True)
        return
    if sys.argv[1:]:
        raise SystemExit("Usage: python -I scripts/graph.py [--prepare]")
    sources = java_sources()
    worker = Path(__file__).with_name("extract_java.py").read_text(encoding="utf-8")
    result = subprocess.run([
        "docker", "run", "--rm", "-i", "--network=none", "--pull=never",
        "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
        "--user=65534:65534", "--pids-limit=32", "--tmpfs=/tmp:rw,noexec,nosuid,size=32m",
        "--entrypoint=/usr/bin/env", IMAGE, "-i", "/usr/local/bin/python", "-I", "-c", worker,
    ], input=json.dumps(sources), stdout=subprocess.PIPE, check=True, encoding="utf-8")
    lines = result.stdout.splitlines()
    names = {path[:-5].replace("/", ".") for path in sources}
    types = {name.split(".")[-1] for name in names}
    for line in lines:
        name, _, targets = line.partition(" -> ")
        if name not in names or (targets != "-" and not set(targets.split(", ")) <= types):
            raise SystemExit("Unexpected graph output")
        names.remove(name)
    if names:
        raise SystemExit("Incomplete graph")
    docs = Path("docs")
    if docs.resolve() != Path.cwd() / docs:
        raise SystemExit("Unsafe docs directory")
    temp = docs / ".java-graph.tmp"
    with temp.open("x", encoding="utf-8", newline="\n") as out:
        out.write("\n".join(lines) + "\n")
    temp.replace(docs / "java-graph.txt")
    print(f"Graphify: {len(lines)} files from HEAD")


if __name__ == "__main__":
    main()
