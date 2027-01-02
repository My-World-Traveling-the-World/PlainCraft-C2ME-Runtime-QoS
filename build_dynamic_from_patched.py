from __future__ import annotations

import argparse
import hashlib
import io
import json
import subprocess
import tempfile
import zipfile
from pathlib import Path


LIMITER = "local/plaincraftc2meqos/RuntimeLimiter.class"
CONTROL = "local/plaincraftc2meqos/RuntimeLimiter$ControlMethods.class"
NESTED_BASE = "META-INF/jars/c2me-fabric-base-mc1.21.1-0.4.0-alpha.0.27-all.jar"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest().upper()


def run(command: list[str], **kwargs: object) -> None:
    subprocess.run(command, check=True, **kwargs)


def rewrite_nested(source: bytes, replacements: dict[str, bytes]) -> bytes:
    output = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(source)) as old, zipfile.ZipFile(output, "w") as new:
        for entry in old.infolist():
            data = replacements.get(entry.filename, old.read(entry))
            new.writestr(entry, data)
    return output.getvalue()


def rewrite_outer(source: bytes, nested: bytes) -> bytes:
    output = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(source)) as old, zipfile.ZipFile(output, "w") as new:
        for entry in old.infolist():
            data = nested if entry.filename == NESTED_BASE else old.read(entry)
            new.writestr(entry, data)
    return output.getvalue()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--javac", required=True, type=Path)
    parser.add_argument("--build-dir", type=Path)
    args = parser.parse_args()

    project = Path(__file__).resolve().parent
    build = args.build_dir or project / "build-dynamic"
    classes = build / "classes"
    tests = build / "tests"
    classes.mkdir(parents=True, exist_ok=True)
    tests.mkdir(parents=True, exist_ok=True)

    source = project / "src/main/java/local/plaincraftc2meqos/RuntimeLimiter.java"
    run([
        str(args.javac), "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-d", str(classes), str(source),
    ])

    test_source = project / "src/test/java/local/plaincraftc2meqos/RuntimeLimiterSelfTest.java"
    run([
        str(args.javac), "--release", "21", "-encoding", "UTF-8",
        "-classpath", str(classes), "-proc:none", "-d", str(tests),
        str(test_source),
    ])
    run([
        str(args.javac.with_name("java")), "-Xverify:all", "-classpath",
        str(tests) + ";" + str(classes),
        "local.plaincraftc2meqos.RuntimeLimiterSelfTest",
    ])

    limiter = (classes / LIMITER).read_bytes()
    control = (classes / CONTROL).read_bytes()
    with zipfile.ZipFile(args.base) as outer:
        nested_source = outer.read(NESTED_BASE)
    with zipfile.ZipFile(io.BytesIO(nested_source)) as nested:
        names = set(nested.namelist())
    if LIMITER not in names or CONTROL not in names:
        raise RuntimeError("patched C2ME base does not contain the expected QoS classes")
    nested_output = rewrite_nested(nested_source, {LIMITER: limiter, CONTROL: control})
    output_bytes = rewrite_outer(args.base.read_bytes(), nested_output)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_suffix(args.output.suffix + ".tmp")
    temporary.write_bytes(output_bytes)
    temporary.replace(args.output)

    report = {
        "baseSha256": sha256(args.base),
        "outputSha256": sha256(args.output),
        "mode": "dynamic-hardware-budget",
        "workerPool": "CPU-sized pool, independent runtime heap protection",
        "chunky": "startup and manual generation ignore frame pressure",
        "manualOverride": "requires performanceC2meParallelismMode=manual",
    }
    (build / "build-report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
