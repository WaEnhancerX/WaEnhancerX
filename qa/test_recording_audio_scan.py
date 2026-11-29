#!/usr/bin/env python3
"""Compile the production audio scanner and run it over generated ADTS and Ogg files.

Pure JVM and a real temporary filesystem. It proves where complete audio ends in a file that a
phone shutdown or media server crash cut off, and the one-second threshold used to discard
recordings. No Android media classes, MediaRecorder or device are involved.
"""
import argparse
import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = Path("app/src/main/java/com/waenhancer/calls/RecordingAudio.java")
FIXTURE = Path("qa/fixtures/RecordingAudioChecks.java")


def run(command, log):
    result = subprocess.run(command, capture_output=True, text=True, timeout=60)
    log.write_text(result.stdout + result.stderr)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    root = args.root.resolve()
    out = args.out or Path(tempfile.mkdtemp(prefix="waex-recording-audio-"))
    out.mkdir(parents=True, exist_ok=True)
    classes = out / "classes"
    classes.mkdir(exist_ok=True)
    compiled = run(["javac", "--release", "17", "-d", str(classes), str(root / SOURCE), str(root / FIXTURE)],
                   out / "compile.log")
    if compiled.returncode:
        raise AssertionError("Java compiler failure: " + compiled.stderr[:1200])
    print("COMPILE_OK: production RecordingAudio and fixture", flush=True)
    executed = run(["java", "-cp", str(classes), "com.waenhancer.calls.RecordingAudioChecks"], out / "run.log")
    print(executed.stdout.strip())
    if executed.returncode or "PASS " not in executed.stdout:
        raise AssertionError("Audio scan fixture failed: " + executed.stderr[:1500])
    (out / "result.json").write_text(json.dumps({
        "status": "PASS",
        "source_sha256": hashlib.sha256((root / SOURCE).read_bytes()).hexdigest(),
        "limitations": "Generated ADTS and Ogg bytes on the JVM; no Android media stack or real MediaRecorder output",
    }, indent=2) + "\n")
    print("EVIDENCE:", out)


if __name__ == "__main__":
    main()
