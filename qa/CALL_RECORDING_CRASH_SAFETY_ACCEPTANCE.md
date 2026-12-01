# Call recording crash safety

Goal: a call recording cut off by a crash is finished and shown in the
Recordings tab, labelled "Recovered", and no recorded audio is deleted on the
way.

## What changed

- Rows are keyed by recording, not by call. Each recording gets an id at
  `create_call_recording`; a finish or delete that names it touches only that
  recording. One call id may record in WhatsApp and WhatsApp Business at once,
  a new recording of a call keeps the earlier row, and sidecar imports never
  change an existing row.
- A `recording` row is finished only on proof, stored in the row, that its
  writer is gone: the hook's finish after `stop()`, `release()` and the
  descriptor close all worked; the death of the Binder token the hook holds,
  plus 5 seconds for the media server to close the file; or a different
  kernel boot id. Proof that fails to store is held in memory and stored by
  the next call; a death is retried every 30 seconds. When the provider
  process restarts, the hook hands the same token to the new process.
- Without proof the row stays `recording`; its file still shows in the
  Recordings tab and the user can delete it.
- `completed` needs a file `RecordingMedia` judges playable. Only files proven
  to hold no audio are deleted; any other file is `failed` and kept, and a
  later sweep completes it once it is playable.
- Mixed versions: a hook built before recording ids sends no token; its row
  gets no id and its finish matches the one live row of that call without an
  id. That finish reports only `stop()`, so a successful stop is its proof. A
  new hook with an old provider still sends the finish, by call id.
- Database version 2 copies the table to drop the per-call key and adds
  `recovered`, `recording_id`, `boot_id` and `writer_done_at`. Existing rows
  keep their values and have no proof.

Known limit: if the provider and the hooked process die together, or the
provider dies holding a proof it could not store, the row waits for the next
boot.

## What the device tests showed

On a OnePlus 12 with Android 16, MediaRecorder recorded 8 seconds, then a
process was killed. Killing the recording app left complete, playable MPEG-4,
ADTS and Ogg files. Killing the media server left an MPEG-4 file without
`moov` that did not play; this change keeps it as `failed`. Power loss and
reading the boot id in the provider process were not tested.

## Automated checks (no device)

- `android_call_recording_crash_safety_test.py`: production store, registry
  and finalizer on Robolectric API 24 and 34 with real SQLite and files;
  failures come from SQLite triggers and a read-only folder. 22 tests, 44 runs.
- `test_recording_media.py`: the media checks on synthetic MPEG-4 and Ogg.
- `test_call_recording_lifecycle.py` and `test_recorder_cleanup.py`: the hook
  reports stop, release and close, finishes with old providers, hands its
  token to a restarted provider, and names its recording on delete.

Not proven: a real call, real Binder deaths across processes, real encoded
audio, and the Compose UI.

## Device acceptance (needs an authorized device)

1. Normal call, hang up. Expect a playable entry without "Recovered".
2. Call, `am force-stop com.whatsapp` mid-call. Within about 10 seconds expect
   one playable entry labelled "Recovered".
3. Call, kill WaEnhancerX mid-call. Expect a normal finish at hang-up.
4. Call, kill WaEnhancerX mid-call, then force-stop WhatsApp. Expect one entry
   labelled "Recovered".
5. Call, kill WaEnhancerX and WhatsApp mid-call, reboot. Expect the entry
   labelled "Recovered" (proves the boot id is readable).
6. Call, kill the media server mid-call. Expect the file kept, row `failed`.
7. Upgrade from database version 1 with recordings. Expect all entries kept,
   none labelled "Recovered".
