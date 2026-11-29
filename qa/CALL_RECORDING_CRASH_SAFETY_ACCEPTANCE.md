# Call recording crash safety

Goal: a call recording cut off by a crash is finished and shown in the
Recordings tab, labelled "Recovered", and no recorded audio is deleted on the
way.

## What changed

- The hook sends a new Binder token with every `create_call_recording` and
  keeps it until it has stopped the recorder and closed the file. The provider
  links to the token's death (`CallRecordingWriters`). The kernel reports the
  death when the hooked process dies, for any reason.
- A row in `recording` state is finished only on positive evidence that its
  writer is gone:
  1. the hook calls `finish_call_recording` after `stop()`;
  2. the token died (finished 5 seconds later, so the media server can close
     the file first);
  3. no token is known in this WaEnhancerX process (it was restarted during the
     call) and the file was last written before the current boot, or not for
     six hours (`CallRecordingFinalizer.ORPHAN_QUIET_MS`).
  A row with a live token is never finished, however old its file looks.
- Before a row becomes `completed`, the file must be a readable container
  (`RecordingMedia`): an `.m4a` needs a complete `moov` box, an `.opus` needs a
  complete Ogg page with audio. An empty file, or an Ogg file with headers but
  no audio, is deleted and the row is `failed`. A non-empty unreadable file is
  `failed` and stays on disk.
- A failed `MediaRecorder.stop()` no longer deletes the file. Only a recorder
  that never started deletes its empty file, as before.
- The sweep (`recover_call_recordings`) runs when WaEnhancerX starts and when
  the hook installs in a WhatsApp process. A row that throws (an unsupported
  extension, an unreadable file) is logged without its path, skipped, and
  retried by the next sweep.
- `finish_call_recording`, `recover_call_recordings` and
  `delete_call_recording` return what they did: the outcome, the files they
  deleted and whether the row changed. The hook logs a failed finish or sweep.
- Database version 2 adds `recovered INTEGER NOT NULL DEFAULT 0`. Existing rows
  keep their values. `.call.json` sidecars may set `"recovered": true`.

## What the device tests showed

On a OnePlus 12 with Android 16, MediaRecorder recorded 8 seconds of microphone
audio, then a process was killed:

- Killing the recording app: MPEG-4, ADTS and Ogg files were all complete and
  playable. The media server finishes the file when its client dies. Before
  this change the row stayed `recording`.
- Killing the media server: the MPEG-4 file had no `moov` box and did not play.
  This change marks such a file `failed` and keeps it. It cannot repair it.

Power loss was not tested.

## Automated checks (no device)

- `android_call_recording_crash_safety_test.py`: production store, writer
  registry, container checks and finalizer on Robolectric API 24 and 34 with
  real SQLite and files. It covers a live token with an old file, a dead token,
  the boot time and quiet-time fallback, short and empty files, MPEG-4 without
  `moov`, garbage, a sweep with an unsupported row, repeat finishes, the
  version 1 upgrade and sidecars.
- `test_call_recording_lifecycle.py`: the hook sends a fresh token per
  recording, asks for recovery once per install, and keeps the file after a
  failed `stop()`.
- `test_recorder_cleanup.py`: a failed `stop()` releases everything and
  deletes nothing.

Not proven by these checks: a real WhatsApp call, real Binder death
notifications across processes, and the Compose UI.

## Device acceptance (needs an authorized device)

1. Normal call, hang up. Expect a playable entry without "Recovered".
2. Call, then `am force-stop com.whatsapp` mid-call. Within about 10 seconds,
   open the Recordings tab. Expect one playable entry labelled "Recovered".
3. Call, then kill the WaEnhancerX process mid-call. Expect the recording to
   continue and finish normally at hang-up, without "Recovered".
4. Call, then kill WaEnhancerX and WhatsApp mid-call. Reboot, open WaEnhancerX.
   Expect the entry labelled "Recovered".
5. Call, then kill the media server mid-call. Expect the entry to stay on disk,
   with the row `failed`. Nothing is deleted.
6. Upgrade from a build with database version 1 that holds recordings. Expect
   all entries kept and none labelled "Recovered".
