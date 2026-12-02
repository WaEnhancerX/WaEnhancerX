#!/usr/bin/env python3
"""Compile the complete played-receipt callback with explicit, offline JVM boundaries."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
CASES = (
    "voice_no_grant", "voice_with_grant", "voice_off_with_grant",
    "mixed_voice_only", "mixed_voice_and_once", "ghost_with_grant",
    "field_absent_with_grant", "field_unreadable_no_grant", "field_unreadable_with_grant",
    "field_absent_options_off", "field_unreadable_options_off", "null_message_with_privacy",
    "mixed_incompatible_on", "mixed_incompatible_options_off", "mixed_known_unknown", "other_negative_type",
)
DEXKIT_SHA256 = "195979d9576ba6d68a1c60bdd3e38cd3aed068d4e0c5c6c99caa50bc25fcb9f1"

def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()

def boundaries(original):
    """Reuse the existing receipt fixture boundaries, with three observable extensions."""
    stubs = dict(original.STUBS)
    cache = "com/waenhancer/xposed/core/devkit/DexCacheManager.java"
    assert stubs[cache].count("return null;") == 1
    stubs[cache] = stubs[cache].replace(" public interface Resolver",
        " public static final java.util.Map<String,java.lang.reflect.Field> fields = new java.util.HashMap<>();\n"
        " public interface Resolver").replace("return null;", "return fields.get(key);")
    stubs["com/waenhancer/xposed/utils/HookErrors.java"] = (
        "package com.waenhancer.xposed.utils;\npublic final class HookErrors {\n"
        " public static final java.util.List<String> failures = new java.util.ArrayList<>();\n"
        " public static void swallowed(String s,Throwable t){failures.add(t.getClass().getName());}\n}\n")
    store = "com/waenhancer/xposed/core/db/HideSeenStore.java"
    assert stubs[store].count("public static boolean viewed;") == 1
    assert stubs[store].count("inserts++;") == 1
    stubs[store] = stubs[store].replace("public static boolean viewed;",
        "public static final java.util.List<String> events = new java.util.ArrayList<>(); public static boolean viewed;")
    stubs[store] = stubs[store].replace("inserts++;", 'events.add(jid+"|"+id+"|"+type);inserts++;')
    return stubs

def run(args):
    source, out = args.source_root.resolve(), args.out.resolve()
    if out.exists():
        raise ValueError("Use a new output directory to preserve previous attempts")
    dexkit = args.dexkit_jar.resolve()
    if sha(dexkit) != DEXKIT_SHA256:
        raise ValueError("DexKit JAR identity mismatch")
    kotlin_home = args.kotlinc.resolve().parents[1]
    stdlib = kotlin_home / "lib/kotlin-stdlib.jar"
    if not stdlib.is_file():
        raise ValueError("Complete Kotlin compiler distribution required")
    spec = importlib.util.spec_from_file_location(
        "receipt_stanza_fixture", ROOT / "qa/test_receipt_stanza_runtime.py")
    original = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(original)  # Definitions only: do not call its downloader/run_contracts.
    early = [source / p for p in original.SHARED_EARLY]
    late = [source / p for p in original.SHARED_LATE]
    production = [source / original.AREA / p for p in original.PRODUCTION]
    base = source / "app/src/main/java/com/waenhancer/xposed/core/BaseFeature.kt"
    lifecycle = [base.parent / n for n in ("HookRegistrar.java", "ViewHookDispatcher.java")]
    sources = [*early, *late, *production, base, *lifecycle]
    identities = {p.relative_to(source).as_posix(): sha(p) for p in sources}
    fixture = ROOT / "qa/fixtures/VoiceReceiptContractChecks.java"
    original_fixture = ROOT / "qa/fixtures/ReceiptStanzaRuntimeChecks.java"
    out.mkdir(parents=True)
    generated, classes = out / "generated", out / "classes"
    generated.mkdir()
    classes.mkdir()
    classpath = os.pathsep.join(map(str, [classes, stdlib, dexkit]))
    result = {"status": "RUNNING", "cases": [], "commands": [],
              "production_sources": identities, "fixture_sha256": sha(fixture),
              "shared_fixture_sha256": sha(original_fixture),
              "shared_runner_sha256": sha(ROOT / "qa/test_receipt_stanza_runtime.py"),
              "runner_sha256": sha(Path(__file__)), "dexkit_sha256": sha(dexkit),
              "kotlin_stdlib_sha256": sha(stdlib), "full_production_closure_compiled": False,
              "android_or_apk_executed": False, "network_used": False,
              "boundaries": ["Android/Xposed JVM doubles", "positive DexKit cache",
                  "synthetic FMessage/key with actual reflection", "capture/storage/contact service doubles"]}
    def command(label, argv, timeout=60):
        value = subprocess.run(argv, capture_output=True, timeout=timeout)
        (out / (label + ".stdout")).write_bytes(value.stdout)
        (out / (label + ".stderr")).write_bytes(value.stderr)
        result["commands"].append({"label": label, "argv": list(map(str, argv)),
                                   "returncode": value.returncode})
        return value
    def compile_step(label, argv):
        value = command(label, argv)
        if value.returncode:
            raise RuntimeError("Compile failed; see " + label + ".stderr")
    try:
        stubs = []
        for name, text in boundaries(original).items():
            path = generated / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8", newline="\n")
            stubs.append(path)
        result["generated_boundaries"] = {p.relative_to(out).as_posix(): sha(p) for p in stubs}
        compile_step("compile-early", [args.javac, "--release", "17", "-encoding", "UTF-8",
            "-cp", classpath, "-d", str(classes), *map(str, stubs), *map(str, early)])
        compile_step("compile-base", [args.java, "-cp", str(kotlin_home / "lib/*"),
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-kotlin-home", str(kotlin_home),
            "-jvm-target", "17", "-classpath", classpath, "-d", str(classes),
            str(base), *map(str, lifecycle)])
        compile_step("compile-hook", [args.javac, "--release", "17", "-encoding", "UTF-8",
            "-cp", classpath, "-d", str(classes), *map(str, lifecycle), *map(str, late),
            *map(str, production), str(original_fixture), str(fixture)])
        result["full_production_closure_compiled"] = True
        for name in CASES:
            value = command(name, [args.java, "-ea", "-cp", classpath,
                "com.waenhancer.xposed.features.privacy.VoiceReceiptContractChecks", name], 30)
            text = (value.stdout + value.stderr).decode("utf-8", errors="strict")
            pattern = r"CASE\|([^|]+)\|(\d+)\|(PASS|FAIL)(?:\|(.*))?"
            markers = [m for line in text.splitlines() if (m := re.fullmatch(pattern, line))]
            exact = len(markers) == 1 and markers[0][1] == name
            marker = markers[0] if exact else None
            result["cases"].append({
                "name": name, "exit_code": value.returncode, "completed": exact,
                "checks": int(marker[2]) if marker else 0,
                "passed": bool(marker and marker[3] == "PASS" and value.returncode == 0),
                "failure": marker[4] if marker else "missing or ambiguous CASE marker",
                "observations": [line for line in text.splitlines() if line.startswith("OBS|")],
            })
        result["status"] = "PASS" if all(row["passed"] for row in result["cases"]) else "FAIL"
    except BaseException as error:
        result["status"] = "FAILED_EXECUTION"
        result["error"] = type(error).__name__ + ": " + str(error)
    finally:
        result["sources_preserved"] = all(sha(source / p) == digest for p, digest in identities.items())
        if not result["sources_preserved"]:
            result["status"] = "FAILED_SOURCE_IDENTITY"
        result["checks"] = sum(row["checks"] for row in result["cases"])
        (out / "RESULT.json").write_text(json.dumps(result, indent=2) + "\n",
                                         encoding="utf-8", newline="\n")
    print(json.dumps({k: result.get(k) for k in (
        "status", "checks", "full_production_closure_compiled", "sources_preserved", "error")}))
    return 0 if result["status"] == "PASS" else 1

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-root", type=Path, default=ROOT)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--kotlinc", type=Path, required=True)
    parser.add_argument("--dexkit-jar", type=Path,
                        default=os.environ.get("WAEX_QA_DEXKIT_JAR"))
    parser.add_argument("--java", default=shutil.which("java") or "java")
    parser.add_argument("--javac", default=shutil.which("javac") or "javac")
    args = parser.parse_args()
    if args.dexkit_jar is None:
        parser.error("Supply --dexkit-jar or WAEX_QA_DEXKIT_JAR; this runner never downloads dependencies")
    return run(args)

if __name__ == "__main__":
    raise SystemExit(main())
