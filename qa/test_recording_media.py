#!/usr/bin/env python3
"""Compile the production RecordingMedia check and run it on synthetic MPEG-4 and Ogg Opus layouts.

Needs only a JDK 17+. No Android SDK, decoder, MediaRecorder or device.
"""
from pathlib import Path
import argparse, hashlib, json, subprocess, tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCES = [Path('app/src/main/java/com/waenhancer/calls/RecordingMedia.java'), Path('qa/fixtures/RecordingMediaChecks.java')]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=ROOT)
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    out = args.out or Path(tempfile.mkdtemp(prefix='waex-recording-media-'))
    out.mkdir(parents=True, exist_ok=True)
    classes = out / 'classes'
    with (out / 'compile.log').open('w') as log:
        result = subprocess.run(['javac', '--release', '17', '-d', str(classes), *[str(args.root / s) for s in SOURCES]],
                                stdout=log, stderr=subprocess.STDOUT, timeout=120)
    if result.returncode:
        print((out / 'compile.log').read_text())
        result.check_returncode()
    with (out / 'behavior.log').open('w') as log:
        result = subprocess.run(['java', '-Xss512k', '-cp', str(classes), 'com.waenhancer.calls.RecordingMediaChecks'],
                                stdout=log, stderr=subprocess.STDOUT, timeout=120)
    print((out / 'behavior.log').read_text())
    (out / 'source-identity.json').write_text(json.dumps(
        {str(s): hashlib.sha256((args.root / s).read_bytes()).hexdigest() for s in SOURCES}, indent=2) + '\n')
    result.check_returncode()


if __name__ == '__main__':
    main()
