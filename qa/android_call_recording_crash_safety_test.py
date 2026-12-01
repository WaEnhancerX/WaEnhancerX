#!/usr/bin/env python3
"""Compile the production call-recording index, writer registry and finalizer; run them on Android's SQLite.

Pinned Robolectric 4.17 on Android API 24 and 34 with real SQLite files and real temporary
files. Covers the writer proof, held proof, a restarted provider, older hooks, recording identity,
how media verdicts change rows and files, injected SQLite and file failures, the sweep, the
version 1 upgrade and sidecars. Media builders come from qa/fixtures/RecordingMediaChecks.java.
The containers are synthetic byte layouts; playback of real recordings is a device check (see
qa/CALL_RECORDING_CRASH_SAFETY_ACCEPTANCE.md).

Needs JDK 17+, Maven, a Kotlin compiler and network for the first dependency download.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
CALLS = Path('app/src/main/java/com/waenhancer/calls')
JAVA_SOURCES = [CALLS / 'RecordingMedia.java', CALLS / 'CallRecordingWriters.java']
KOTLIN_SOURCES = [CALLS / 'CallRecordingStore.kt', CALLS / 'CallRecordingFinalizer.kt']
FIXTURES = [Path('qa/fixtures/RecordingMediaChecks.java'), Path('qa/fixtures/CallRecordingCrashSafetyTest.java')]
TEST_CLASS = 'com.waenhancer.calls.CallRecordingCrashSafetyTest'
SDK_LEVELS = 2
POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
<modelVersion>4.0.0</modelVersion><groupId>org.waex.qa</groupId>
<artifactId>call-recording-qa-only</artifactId><version>1</version>
<repositories><repository><id>google</id><url>https://dl.google.com/dl/android/maven2/</url></repository></repositories>
<dependencies>
<dependency><groupId>org.robolectric</groupId><artifactId>robolectric</artifactId><version>4.17</version></dependency>
<dependency><groupId>org.robolectric</groupId><artifactId>android-all</artifactId><version>14-robolectric-10818077</version></dependency>
<dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version></dependency>
</dependencies></project>
'''


def run(command, log, allow_failure=False, timeout=900):
    with log.open('w') as output:
        result = subprocess.run(command, stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
    print(log.name, 'exit=' + str(result.returncode), flush=True)
    if result.returncode and not allow_failure:
        print(log.read_text()[-18000:])
        raise RuntimeError('Command failed: ' + command[0])
    return result.returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', type=Path, default=ROOT)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--maven', default='mvn')
    parser.add_argument('--maven-repo', type=Path)
    parser.add_argument('--deps', type=Path)
    parser.add_argument('--sdk-jars', type=Path, help='Use previously downloaded instrumented Android JARs offline')
    args = parser.parse_args()
    root, out = args.source_root.resolve(), args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    deps = args.deps.resolve() if args.deps else out / 'deps'
    deps.mkdir(parents=True, exist_ok=True)
    if not args.deps:
        (out / 'pom.xml').write_text(POM)
        command = [args.maven, '-B', '-f', str(out / 'pom.xml'),
                   'org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies',
                   '-DoutputDirectory=' + str(deps)]
        if args.maven_repo:
            command.append('-Dmaven.repo.local=' + str(args.maven_repo.resolve()))
        from maven_dependencies import resolve_dependencies
        resolve_dependencies(command, out / 'dependencies.log', timeout=600)
        for archive in deps.glob('*.aar'):
            with zipfile.ZipFile(archive) as bundle:
                for name in bundle.namelist():
                    if name == 'classes.jar' or (name.startswith('libs/') and name.endswith('.jar')):
                        (deps / (archive.stem + '-' + name.replace('/', '_'))).write_bytes(bundle.read(name))
    compiler = shutil.which('kotlinc')
    if not compiler:
        raise RuntimeError('Kotlin compiler is required')
    kotlin_runtime = Path(compiler).resolve().parents[1] / 'lib' / 'kotlin-stdlib.jar'
    if not kotlin_runtime.is_file():
        raise RuntimeError('Kotlin standard library was not found beside the compiler')
    android = deps / 'android-all-14-robolectric-10818077.jar'
    if not android.is_file():
        raise RuntimeError('Pinned Android compilation API is missing')
    classes = out / 'classes'
    classes.mkdir()
    identities = {}
    for relative in JAVA_SOURCES + KOTLIN_SOURCES + FIXTURES:
        identities[str(relative)] = hashlib.sha256((root / relative).read_bytes()).hexdigest()
    jars = sorted(deps.glob('*.jar'))
    if not any(re.fullmatch(r'kotlin-stdlib-[0-9].*\.jar', p.name) for p in jars):
        jars.append(kotlin_runtime)
    test_cp = os.pathsep.join([str(classes), *map(str, jars)])
    production_cp = os.pathsep.join([str(classes), str(android), str(kotlin_runtime)])
    # The Java sources do not use Kotlin classes, so they compile first, as in the device probe.
    run(['javac', '--release', '17', '-cp', production_cp, '-d', str(classes),
         *[str(root / p) for p in JAVA_SOURCES]], out / 'javac-production.log')
    # kotlinc.bat on Windows splits an unquoted classpath at ';'; an argument file keeps it whole.
    kotlin_args = ['-jvm-target', '17', '-classpath', production_cp, '-d', str(classes),
                   *[str(root / p) for p in KOTLIN_SOURCES]]
    (out / 'kotlinc.args').write_text(''.join('"' + a.replace('\\', '/') + '"\n' for a in kotlin_args))
    run([compiler, '@' + str(out / 'kotlinc.args')], out / 'kotlinc-production.log')
    run(['javac', '--release', '17', '-cp', test_cp, '-d', str(classes),
         *[str(root / p) for p in FIXTURES]], out / 'javac-tests.log')
    opens = ['java.base/java.lang', 'java.base/java.util', 'java.base/java.io', 'java.base/java.net',
             'java.base/java.security', 'java.base/java.text', 'java.base/jdk.internal.access',
             'java.desktop/java.awt.font', 'jdk.compiler/com.sun.tools.javac.api']
    command = ['java', *['--add-opens=' + p + '=ALL-UNNAMED' for p in opens],
               '-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2',
               '-cp', test_cp, 'org.junit.runner.JUnitCore', TEST_CLASS]
    if args.maven_repo:
        command.insert(1, '-Dmaven.repo.local=' + str(args.maven_repo.resolve()))
    if args.sdk_jars:
        command[1:1] = ['-Drobolectric.offline=true', '-Drobolectric.dependency.dir=' + str(args.sdk_jars.resolve())]
    result = run(command, out / 'junit.log', allow_failure=True)
    junit = (out / 'junit.log').read_text()
    success = re.search(r'OK \((\d+) tests?\)', junit)
    failed = re.search(r'Tests run: (\d+),\s+Failures: (\d+)', junit)
    count = int(success.group(1)) if success else int(failed.group(1)) if failed else 0
    failures = int(failed.group(2)) if failed else 0
    expected = sum(len(re.findall(r'^\s*@Test\b', (root / f).read_text(), re.MULTILINE)) for f in FIXTURES) * SDK_LEVELS
    valid = result == 0 and success is not None and count == expected and failures == 0
    summary = {'source_root': str(root), 'junit_exit_code': result, 'tests': count, 'expected_tests': expected,
               'failures': failures, 'accepted_result': valid, 'source_sha256': identities,
               'limits': 'Production store, registry and finalizer on Robolectric API 24/34 with real SQLite and files. '
                         'Synthetic containers and Binder tokens; no WhatsApp, MediaRecorder, LSPosed or real phone.'}
    (out / 'result.json').write_text(json.dumps(summary, indent=2) + '\n')
    if not valid:
        print(junit[-18000:])
        raise RuntimeError('Unexpected crash-safety result: ' + json.dumps(summary))
    print(json.dumps(summary, indent=2))


if __name__ == '__main__':
    main()
