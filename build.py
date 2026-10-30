from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


C2ME_BASE_SHA256 = "F0A488FA26A1D1C7668F644527C470941D41474DA2D7D620620DA13473509B84"
CHUNKY_BASE_SHA256 = "3E443780A0FFA4D3D3D84C1C5BC4E11771B73B43A0BF157D74F6903941FC7D8B"
CHUNKY_VERSION = '0.7.16-local'
NESTED_BASE = "META-INF/jars/c2me-fabric-base-mc1.21.1-0.4.0-alpha.0.27-all.jar"
NESTED_NOTICK = "META-INF/jars/c2me-fabric-notickvd-mc1.21.1-0.4.0-alpha.0.27.jar"
NESTED_CHUNK_SYSTEM = "META-INF/jars/c2me-fabric-rewrites-chunk-system-mc1.21.1-0.4.0-alpha.0.27.jar"
NESTED_NATIVES_MATH = "META-INF/jars/c2me-fabric-opts-natives-math-mc1.21.1-0.4.0-alpha.0.27.jar"
NESTED_RXJAVA = "META-INF/jars/rxjava-3.1.12.jar"
NESTED_REACTIVE_STREAMS = "META-INF/jars/reactive-streams-1.0.4.jar"
WORKER_CLASS = "com/ishland/flowsched/executor/WorkerThread.class"
GLOBAL_EXECUTORS_CLASS = "com/ishland/c2me/base/common/GlobalExecutors.class"
NO_TICK_CLASS = "com/ishland/c2me/notickvd/common/PlayerNoTickLoader.class"
LIMITER_CLASS = "local/plaincraftc2meqos/RuntimeLimiter.class"
CONTROL_METHODS_CLASS = "local/plaincraftc2meqos/RuntimeLimiter$ControlMethods.class"
FEATURE_CYCLE_FALLBACK_CLASS = "local/plaincraftc2meqos/FeatureOrderCycleFallback.class"
VANILLA_WORLDGEN_DELEGATE_CLASS = (
    "com/ishland/c2me/rewrites/chunksystem/common/statuses/VanillaWorldGenerationDelegate.class"
)
# 原生数学加速的 ISA 选择器。0.3.6 起强制夹紧到 AVX2（见 C2meNativesMathClassPatch）。
NATIVE_LOADER_CLASS = "com/ishland/c2me/opts/natives_math/common/NativeLoader.class"
EARLY_MIXIN_CONFIG = "plaincraft-c2me-runtime-limiter.mixins.json"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest().upper()


def run(command: list[str], **kwargs: object) -> None:
    subprocess.run(command, check=True, **kwargs)


def is_signature(name: str) -> bool:
    upper = name.upper()
    return upper.startswith("META-INF/") and upper.endswith((".SF", ".RSA", ".DSA"))


def compile_sources(
        project: Path, build: Path, javac: Path, asm: Path, asm_tree: Path, c2me_base: Path
) -> tuple[Path, Path, Path]:
    main_classes = build / "main-classes"
    test_classes = build / "test-classes"
    patch_classes = build / "patch-classes"
    empty_source = build / "empty-source"
    for directory in (main_classes, test_classes, patch_classes, empty_source):
        directory.mkdir(parents=True)

    with zipfile.ZipFile(c2me_base) as archive:
        rxjava_bytes = archive.read(NESTED_RXJAVA)
        reactive_streams_bytes = archive.read(NESTED_REACTIVE_STREAMS)
    rxjava = build / "rxjava-3.1.12.jar"
    reactive_streams = build / "reactive-streams-1.0.4.jar"
    rxjava.write_bytes(rxjava_bytes)
    reactive_streams.write_bytes(reactive_streams_bytes)

    main_source = project / "src/main/java/local/plaincraftc2meqos/RuntimeLimiter.java"
    run([
        str(javac), "--release", "21", "-encoding", "UTF-8", "-proc:none",
        "-sourcepath", str(empty_source), "-implicit:none", "-d", str(main_classes),
        str(main_source),
    ])
    feature_cycle_source = project / "src/main/java/local/plaincraftc2meqos/FeatureOrderCycleFallback.java"
    run([
        str(javac), "--release", "21", "-encoding", "UTF-8", "-proc:none",
        "-classpath", str(rxjava), "-sourcepath", str(empty_source), "-implicit:none",
        "-d", str(main_classes), str(feature_cycle_source),
    ])
    test_sources = [
        project / "src/test/java/local/plaincraftc2meqos/RuntimeLimiterSelfTest.java",
        project / "src/test/java/local/plaincraftc2meqos/RuntimeLimiterTeleportIntegrationSelfTest.java",
        project / "src/test/java/local/plaincraftc2meqos/FeatureOrderCycleFallbackSelfTest.java",
        project / "src/test/java/local/plaincraft/twilightteleportintent/TeleportDestinationPrewarmer.java",
        project / "src/test/java/local/plaincraft/immersivegatewaysstability/GatewayPrewarmManager.java",
    ]
    run([
        str(javac), "--release", "21", "-encoding", "UTF-8", "-proc:none",
        "-classpath", os.pathsep.join((str(main_classes), str(rxjava))),
        "-sourcepath", str(empty_source), "-implicit:none",
        "-d", str(test_classes), *(str(source) for source in test_sources),
    ])
    patch_sources = [
        project / "src/patch/java/C2meWorkerClassPatch.java",
        project / "src/patch/java/C2meGlobalExecutorClassPatch.java",
        project / "src/patch/java/C2meNoTickClassPatch.java",
        project / "src/patch/java/C2meFeatureCycleClassPatch.java",
        project / "src/patch/java/C2meNativesMathClassPatch.java",
    ]
    run([
        str(javac), "--release", "21", "-encoding", "UTF-8", "-proc:none",
        "-classpath", os.pathsep.join((str(asm), str(asm_tree))),
        "-sourcepath", str(empty_source), "-implicit:none", "-d", str(patch_classes),
        *(str(source) for source in patch_sources),
    ])
    return main_classes, test_classes, patch_classes


def rewrite_zip(source_bytes: bytes, replacements: dict[str, bytes], additions: dict[str, bytes]) -> bytes:
    output = io.BytesIO()
    written: set[str] = set()
    with zipfile.ZipFile(io.BytesIO(source_bytes)) as source, zipfile.ZipFile(output, "w") as target:
        for entry in source.infolist():
            if is_signature(entry.filename):
                continue
            data = replacements.get(entry.filename, source.read(entry))
            target.writestr(entry, data)
            if entry.filename in written:
                raise RuntimeError(f"Duplicate JAR entry: {entry.filename}")
            written.add(entry.filename)
        for name, data in additions.items():
            if name in written:
                raise RuntimeError(f"Addition already exists: {name}")
            entry = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            entry.compress_type = zipfile.ZIP_DEFLATED
            target.writestr(entry, data)
            written.add(name)
    return output.getvalue()


def patch_c2me(
        base: Path, output: Path, main_classes: Path, patch_classes: Path,
        java: Path, asm: Path, asm_tree: Path, build: Path
) -> None:
    with zipfile.ZipFile(base) as outer:
        nested_bytes = outer.read(NESTED_BASE)
        notick_bytes = outer.read(NESTED_NOTICK)
        with zipfile.ZipFile(io.BytesIO(nested_bytes)) as nested:
            names = {entry.filename for entry in nested.infolist()}
            if WORKER_CLASS not in names:
                raise RuntimeError("C2ME WorkerThread class is missing")
            if GLOBAL_EXECUTORS_CLASS not in names:
                raise RuntimeError("C2ME GlobalExecutors class is missing")
            if LIMITER_CLASS in names:
                raise RuntimeError("C2ME QoS limiter is already present")
            if CONTROL_METHODS_CLASS in names:
                raise RuntimeError("C2ME QoS control-method holder is already present")
            worker_bytes = nested.read(WORKER_CLASS)
            global_executors_bytes = nested.read(GLOBAL_EXECUTORS_CLASS)
        with zipfile.ZipFile(io.BytesIO(outer.read(NESTED_CHUNK_SYSTEM))) as chunk_system:
            names = {entry.filename for entry in chunk_system.infolist()}
            if VANILLA_WORLDGEN_DELEGATE_CLASS not in names:
                raise RuntimeError("C2ME VanillaWorldGenerationDelegate class is missing")
            if FEATURE_CYCLE_FALLBACK_CLASS in names:
                raise RuntimeError("C2ME feature cycle fallback is already present")
            delegate_bytes = chunk_system.read(VANILLA_WORLDGEN_DELEGATE_CLASS)
        with zipfile.ZipFile(io.BytesIO(outer.read(NESTED_NATIVES_MATH))) as natives_math:
            names = {entry.filename for entry in natives_math.infolist()}
            if NATIVE_LOADER_CLASS not in names:
                raise RuntimeError("C2ME natives-math NativeLoader class is missing")
            native_loader_bytes = natives_math.read(NATIVE_LOADER_CLASS)
        with zipfile.ZipFile(io.BytesIO(notick_bytes)) as notick:
            names = {entry.filename for entry in notick.infolist()}
            if NO_TICK_CLASS not in names:
                raise RuntimeError("C2ME PlayerNoTickLoader class is missing")
            no_tick_bytes = notick.read(NO_TICK_CLASS)

        worker_input = build / "WorkerThread-input.class"
        worker_output = build / "WorkerThread-output.class"
        global_executors_input = build / "GlobalExecutors-input.class"
        global_executors_output = build / "GlobalExecutors-output.class"
        no_tick_input = build / "PlayerNoTickLoader-input.class"
        no_tick_output = build / "PlayerNoTickLoader-output.class"
        delegate_input = build / "VanillaWorldGenerationDelegate-input.class"
        delegate_output = build / "VanillaWorldGenerationDelegate-output.class"
        native_loader_input = build / "NativeLoader-input.class"
        native_loader_output = build / "NativeLoader-output.class"
        worker_input.write_bytes(worker_bytes)
        global_executors_input.write_bytes(global_executors_bytes)
        no_tick_input.write_bytes(no_tick_bytes)
        delegate_input.write_bytes(delegate_bytes)
        native_loader_input.write_bytes(native_loader_bytes)
        run([
            str(java), "-Xverify:all", "-classpath",
            os.pathsep.join((str(patch_classes), str(asm), str(asm_tree))),
            "C2meWorkerClassPatch", str(worker_input), str(worker_output),
        ])
        run([
            str(java), "-Xverify:all", "-classpath",
            os.pathsep.join((str(patch_classes), str(asm), str(asm_tree))),
            "C2meGlobalExecutorClassPatch",
            str(global_executors_input), str(global_executors_output),
        ])
        run([
            str(java), "-Xverify:all", "-classpath",
            os.pathsep.join((str(patch_classes), str(asm), str(asm_tree))),
            "C2meNoTickClassPatch", str(no_tick_input), str(no_tick_output),
        ])
        run([
            str(java), "-Xverify:all", "-classpath",
            os.pathsep.join((str(patch_classes), str(asm), str(asm_tree))),
            "C2meFeatureCycleClassPatch", str(delegate_input), str(delegate_output),
        ])
        run([
            str(java), "-Xverify:all", "-classpath",
            os.pathsep.join((str(patch_classes), str(asm), str(asm_tree))),
            "C2meNativesMathClassPatch",
            str(native_loader_input), str(native_loader_output),
        ])
        patched_nested = rewrite_zip(
            nested_bytes,
            {
                WORKER_CLASS: worker_output.read_bytes(),
                GLOBAL_EXECUTORS_CLASS: global_executors_output.read_bytes(),
            },
            {
                LIMITER_CLASS: (main_classes / LIMITER_CLASS).read_bytes(),
                CONTROL_METHODS_CLASS: (main_classes / CONTROL_METHODS_CLASS).read_bytes(),
            },
        )
        patched_notick = rewrite_zip(
            notick_bytes,
            {NO_TICK_CLASS: no_tick_output.read_bytes()},
            {},
        )
        patched_chunk_system = rewrite_zip(
            outer.read(NESTED_CHUNK_SYSTEM),
            {VANILLA_WORLDGEN_DELEGATE_CLASS: delegate_output.read_bytes()},
            {FEATURE_CYCLE_FALLBACK_CLASS: (main_classes / FEATURE_CYCLE_FALLBACK_CLASS).read_bytes()},
        )
        patched_natives_math = rewrite_zip(
            outer.read(NESTED_NATIVES_MATH),
            {NATIVE_LOADER_CLASS: native_loader_output.read_bytes()},
            {},
        )
        outer_bytes = base.read_bytes()
    patched_outer = rewrite_zip(
        outer_bytes,
        {
            NESTED_BASE: patched_nested,
            NESTED_NOTICK: patched_notick,
            NESTED_CHUNK_SYSTEM: patched_chunk_system,
            NESTED_NATIVES_MATH: patched_natives_math,
        },
        {},
    )
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(output.suffix + ".tmp")
    temporary.write_bytes(patched_outer)
    os.replace(temporary, output)


def patch_chunky(base: Path, output: Path) -> None:
    with zipfile.ZipFile(base) as source:
        metadata = json.loads(source.read("fabric.mod.json"))
        mixins = list(metadata.get("mixins", []))
        if mixins.count(EARLY_MIXIN_CONFIG) != 1:
            raise RuntimeError("Expected one registered legacy C2ME limiter config")
        metadata["mixins"] = [name for name in mixins if name != EARLY_MIXIN_CONFIG]
        metadata["version"] = CHUNKY_VERSION
        metadata["description"] = (
            "PlainCraft Chunky pregeneration with direct C2ME WorkerThread QoS, "
            "non-blocking Voxy submission, region-boundary Huge Trees yielding, and Voxy final drain."
        )
        metadata_bytes = (json.dumps(metadata, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    patched = rewrite_zip(base.read_bytes(), {"fabric.mod.json": metadata_bytes}, {})
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(output.suffix + ".tmp")
    temporary.write_bytes(patched)
    os.replace(temporary, output)


def verify(c2me: Path, chunky: Path | None = None) -> None:
    with zipfile.ZipFile(c2me) as outer:
        nested_bytes = outer.read(NESTED_BASE)
        notick_bytes = outer.read(NESTED_NOTICK)
        chunk_system_bytes = outer.read(NESTED_CHUNK_SYSTEM)
        natives_math_bytes = outer.read(NESTED_NATIVES_MATH)
    with zipfile.ZipFile(io.BytesIO(nested_bytes)) as nested:
        names = [entry.filename for entry in nested.infolist()]
        if (names.count(WORKER_CLASS) != 1
                or names.count(LIMITER_CLASS) != 1
                or names.count(CONTROL_METHODS_CLASS) != 1):
            raise RuntimeError("Patched C2ME nested JAR entries are invalid")
        worker = nested.read(WORKER_CLASS)
        if b"local/plaincraftc2meqos/RuntimeLimiter" not in worker:
            raise RuntimeError("WorkerThread does not reference the direct QoS limiter")
        global_executors = nested.read(GLOBAL_EXECUTORS_CLASS)
        if b"workerPoolSize" not in global_executors or b"local/plaincraftc2meqos/RuntimeLimiter" not in global_executors:
            raise RuntimeError("GlobalExecutors does not reference teleport pool sizing")
    with zipfile.ZipFile(io.BytesIO(notick_bytes)) as notick:
        names = [entry.filename for entry in notick.infolist()]
        if names.count(NO_TICK_CLASS) != 1:
            raise RuntimeError("Patched C2ME no-tick JAR entries are invalid")
        no_tick = notick.read(NO_TICK_CLASS)
        if b"noTickLoadLimit" not in no_tick or b"local/plaincraftc2meqos/RuntimeLimiter" not in no_tick:
            raise RuntimeError("PlayerNoTickLoader does not reference the no-tick QoS limiter")
    with zipfile.ZipFile(io.BytesIO(chunk_system_bytes)) as chunk_system:
        names = [entry.filename for entry in chunk_system.infolist()]
        if (names.count(VANILLA_WORLDGEN_DELEGATE_CLASS) != 1
                or names.count(FEATURE_CYCLE_FALLBACK_CLASS) != 1):
            raise RuntimeError("Patched C2ME feature cycle entries are invalid")
        delegate = chunk_system.read(VANILLA_WORLDGEN_DELEGATE_CLASS)
        fallback_references = delegate.count(b"local/plaincraftc2meqos/FeatureOrderCycleFallback")
        if fallback_references != 1:
            raise RuntimeError(
                "VanillaWorldGenerationDelegate must reference feature cycle fallback exactly once, "
                f"found {fallback_references}")
    with zipfile.ZipFile(io.BytesIO(natives_math_bytes)) as natives_math:
        names = [entry.filename for entry in natives_math.infolist()]
        if names.count(NATIVE_LOADER_CLASS) != 1:
            raise RuntimeError("Patched C2ME natives-math JAR entries are invalid")
        native_loader = natives_math.read(NATIVE_LOADER_CLASS)
        # 夹紧逻辑必须真的写进去了：补丁在 native 取 ISA 索引之后插入了
        # Math.min(index, AVX2) —— 因此 NativeLoader 常量池里应出现 java/lang/Math。
        if b"java/lang/Math" not in native_loader:
            raise RuntimeError("NativeLoader was not patched with the AVX2 ISA clamp")
    if chunky is not None:
        with zipfile.ZipFile(chunky) as archive:
            metadata = json.loads(archive.read("fabric.mod.json"))
            if metadata.get("version") != CHUNKY_VERSION:
                raise RuntimeError("Unexpected Chunky AutoGen version")
            if EARLY_MIXIN_CONFIG in metadata.get("mixins", []):
                raise RuntimeError("Legacy C2ME limiter mixin is still registered")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--c2me-base", required=True, type=Path)
    parser.add_argument("--chunky-base", required=False, type=Path)
    parser.add_argument("--c2me-output", required=True, type=Path)
    parser.add_argument("--chunky-output", required=False, type=Path)
    parser.add_argument("--javac", required=True, type=Path)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--asm", required=True, type=Path)
    parser.add_argument("--asm-tree", required=True, type=Path)
    arguments = parser.parse_args()

    c2me_base = arguments.c2me_base.resolve()
    chunky_base = arguments.chunky_base.resolve() if arguments.chunky_base else None
    if sha256(c2me_base) != C2ME_BASE_SHA256:
        raise RuntimeError("C2ME base SHA-256 mismatch")
    if (chunky_base is None) != (arguments.chunky_output is None):
        raise RuntimeError("--chunky-base and --chunky-output must be provided together")
    if chunky_base is not None and sha256(chunky_base) != CHUNKY_BASE_SHA256:
        raise RuntimeError("Chunky AutoGen base SHA-256 mismatch")

    project = Path(__file__).resolve().parent
    build = project / "build"
    if build.exists():
        shutil.rmtree(build)
    build.mkdir(parents=True)
    main_classes, test_classes, patch_classes = compile_sources(
        project, build, arguments.javac.resolve(), arguments.asm.resolve(), arguments.asm_tree.resolve(), c2me_base)
    with tempfile.TemporaryDirectory(prefix="plaincraft-c2me-qos-test-") as working:
        run([
            str(arguments.java.resolve()), "-Xverify:all", "-classpath",
            os.pathsep.join((str(test_classes), str(main_classes))),
            "local.plaincraftc2meqos.RuntimeLimiterSelfTest",
        ], cwd=working)
        run([
            str(arguments.java.resolve()), "-Xverify:all", "-classpath",
            os.pathsep.join((
                str(test_classes), str(main_classes), str(build / "rxjava-3.1.12.jar"),
                str(build / "reactive-streams-1.0.4.jar"),
            )),
            "local.plaincraftc2meqos.FeatureOrderCycleFallbackSelfTest",
        ], cwd=working)

    patch_c2me(
        c2me_base, arguments.c2me_output.resolve(), main_classes, patch_classes,
        arguments.java.resolve(), arguments.asm.resolve(), arguments.asm_tree.resolve(), build)
    chunky_output = None
    if chunky_base is not None:
        chunky_output = arguments.chunky_output.resolve()
        patch_chunky(chunky_base, chunky_output)
    verify(arguments.c2me_output.resolve(), chunky_output)

    report = {
        "c2meBaseSha256": C2ME_BASE_SHA256,
        "chunkyBaseSha256": CHUNKY_BASE_SHA256 if chunky_base is not None else None,
        "c2meOutput": str(arguments.c2me_output.resolve()),
        "c2meOutputSha256": sha256(arguments.c2me_output.resolve()),
        "chunkyVersion": CHUNKY_VERSION if chunky_output is not None else None,
        "chunkyOutput": str(chunky_output) if chunky_output is not None else None,
        "chunkyOutputSha256": sha256(chunky_output) if chunky_output is not None else None,
        "profiles": {"normal": "adaptive", "hyperspeed": 5, "chunky": "hardware-ceiling", "teleport": 12},
        "noTickLoadProfiles": {
            "normal": "configured", "hyperspeed": 8,
            "chunky": "configured", "teleport": 12,
        },
        "teleportPoolSizing": "configured>=9 and logical>=16 reserves 12; otherwise hardware plan is retained",
        "legacyMixinRegistered": False,
        "directWorkerPatch": True,
        "directGlobalExecutorPatch": True,
        "directNoTickPatch": True,
        "directNativesMathIsaClamp": "native ISA index clamped to AVX2 (index <= 4)",
        "featureOrderCycleFallback": "only FEATURES errors containing Feature order cycle found",
    }
    (build / "build-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
