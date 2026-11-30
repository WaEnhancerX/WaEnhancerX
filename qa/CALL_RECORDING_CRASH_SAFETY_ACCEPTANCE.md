# Call recording crash safety

Goal: a call recording cut off by a crash is finished and shown in the
Recordings tab, labelled "Recovered", and no recorded audio is deleted on the
way.

## What changed

- Each recording gets an id at `create_call_recording`; `finish_call_recording`
  must name it. A stale finish or row snapshot changes nothing, and a row still
  `recording` is never replaced.
- A `recording` row is finished only on proof that its writer is gone, stored
  in the row so it survives a provider restart: the hook's finish after
  `stop()`; the death of the Binder token the hook holds while recording, plus
  5 seconds for the media server to close the file; or a different kernel boot
  id (`/proc/sys/kernel/random/boot_id`). Without proof the row stays
  `recording`; its file still shows in the Recordings tab, which lists files
  from disk, and the user can delete it.
- `completed` needs real audio (`RecordingMedia`): an `.m4a` needs a track with
  at least one sample in `moov` and `mdat` bytes, an `.opus` needs OpusHead,
  OpusTags and one complete audio packet. Only zero-byte files and files
  proven to hold no audio are deleted. Any other file is `failed` and kept. A
  later sweep completes a `failed` row once its file holds audio.
- A failed `MediaRecorder.stop()` no longer deletes the file.
- The sweep runs when WaEnhancerX starts and when the hook installs in a
  WhatsApp process; a token death also schedules a finish 5 seconds later. A
  row that throws is logged without its path and skipped.
- Results say what happened on disk and in the database. The row changes
  before a file is deleted. `succeeded` needs a changed row. A failed finish
  keeps the stored proof for the next sweep. `delete_call_recording` keeps the
  row when the file could not be deleted.
- Database version 2 adds `recovered`, `recording_id`, `boot_id` and
  `writer_done_at`. Existing rows keep their values and have no proof.

## What the device tests showed

On a OnePlus 12 with Android 16, MediaRecorder recorded 8 seconds of microphone
audio, then a process was killed:

- Killing the recording app: MPEG-4, ADTS and Ogg files were all complete and
  playable. The media server finishes the file when its client dies.
- Killing the media server: the MPEG-4 file had no `moov` box and did not play.
  This change marks such a file `failed` and keeps it. It cannot repair it.

Power loss was not tested. Reading the boot id in the provider process was not
tested on a device; if it fails, only the other two proofs apply.

## Automated checks (no device)

- `android_call_recording_crash_safety_test.py`: production store, registry,
  media checks and finalizer on Robolectric API 24 and 34 with real SQLite and
  files; SQLite failures come from triggers, file failures from a read-only
  folder. Containers are synthetic byte layouts.
- `test_call_recording_lifecycle.py` and `test_recorder_cleanup.py`: the hook
  sends a token per recording, finishes with its recording id, asks for
  recovery once per install, and deletes nothing after a failed `stop()`.

Not proven by these checks: a real call, real Binder deaths across processes,
real encoded audio, and the Compose UI.

## Device acceptance (needs an authorized device)

1. Normal call, hang up. Expect a playable entry without "Recovered".
2. Call, then `am force-stop com.whatsapp` mid-call. Within about 10 seconds,
   open the Recordings tab. Expect one playable entry labelled "Recovered".
3. Call, then kill the WaEnhancerX process mid-call. Expect the recording to
   finish normally at hang-up, without "Recovered".
4. Call, then kill WaEnhancerX and WhatsApp mid-call. Reboot, open WaEnhancerX.
   Expect the entry labelled "Recovered" (this proves the boot id is readable).
5. Call, then kill the media server mid-call. Expect the file kept and the row
   `failed`.
6. Upgrade from a build with database version 1 that holds recordings. Expect
   all entries kept and none labelled "Recovered".
