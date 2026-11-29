#!/usr/bin/env python3
"""Compile the production both-voices recorder core and launcher and run them with fakes.

Pure JVM. Fake audio sources, a fake AAC encoder and fake root processes drive the real mix
timeline, ADTS writer, self-stop watch, recorder loop and su launcher. It proves the file stays
readable by the PR1 scanner, start with fallback when root fails, stop, and the self-stop safety
net. No AudioRecord, AudioPolicy, MediaCodec, su, app_process or device is involved.
"""
import argparse
import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = Path("app/src/main/java/com/waenhancer/calls/bothsides")
SOURCES = [
    PACKAGE / "TimelineMixer.java",
    PACKAGE / "AdtsFrameWriter.java",
    PACKAGE / "CallEndWatch.java",
    PACKAGE / "BothSidesEngine.java",
    PACKAGE / "BothSidesSessions.java",
    Path("app/src/main/java/com/waenhancer/calls/RecordingAudio.java"),
]
FIXTURE = Path("qa/fixtures/CallRecordingBothSidesChecks.java")


def run(command, log, timeout=120):
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
    log.write_text(result.stdout + result.stderr)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    root = args.root.resolve()
    out = args.out or Path(tempfile.mkdtemp(prefix="waex-both-sides-"))
    out.mkdir(parents=True, exist_ok=True)
    classes = out / "classes"
    classes.mkdir(exist_ok=True)
    compiled = run(["javac", "--release", "17", "-d", str(classes),
                    *[str(root / source) for source in SOURCES], str(root / FIXTURE)], out / "compile.log")
    if compiled.returncode:
        raise AssertionError("Java compiler failure: " + compiled.stderr[:1500])
    print("COMPILE_OK: production both-voices recorder core, launcher and fixture", flush=True)
    executed = run(["java", "-Xmx128m", "-cp", str(classes),
                    "com.waenhancer.calls.bothsides.CallRecordingBothSidesChecks"], out / "run.log")
    print(executed.stdout.strip())
    if executed.returncode or "PASS: " not in executed.stdout:
        raise AssertionError("Both-voices fixture failed: " + executed.stderr[:2000])
    (out / "result.json").write_text(json.dumps({
        "status": "PASS",
        "sources_sha256": {str(source): hashlib.sha256((root / source).read_bytes()).hexdigest() for source in SOURCES},
        "limitations": "Fake audio, encoder and root processes on the JVM; no Android audio stack, su or device",
    }, indent=2) + "\n")
    print("EVIDENCE:", out)


if __name__ == "__main__":
    main()
