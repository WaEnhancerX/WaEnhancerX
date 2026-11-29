# Call recording crash safety

Goal: an interrupted call never loses its recording. After the interruption the
user finds a playable file in the normal Recordings tab, marked "Recovered".

## What changed

- While recording, audio goes to `<name>.part`, not to the final name. The
  Recordings list only shows finished audio extensions, so a live or crashed
  recording is never listed half-written.
- `.m4a` recordings are now written as raw AAC in ADTS frames (same encoder,
  44.1 kHz, 96 kbps). Every frame stands alone, so a cut-off file is still
  audio. A normal MPEG-4 file keeps its index at the end and is unreadable if
  the writer dies before it is finished. Opus recordings were already OGG
  pages and are unchanged.
- On a normal stop the provider converts the ADTS file to a real `.m4a` with
  `MediaExtractor` and `MediaMuxer` (no re-encode) and removes the `.part` file.
  If the conversion fails, the audio is kept as `<name>.aac` and the row points
  there. Audio is never dropped because of a failed conversion.
- A failed `MediaRecorder.stop()` no longer deletes the file. Audio of at least
  1 second is kept; shorter audio is deleted and the row is marked `failed`.
- Interrupted means: row status is `recording` and the file was last written at
  least 60 seconds ago. Recovery cuts a half-written last frame, finalizes the
  file, sets status `completed`, and sets the new `recovered` flag
  (database version 2). The sidecar importer also reads an optional
  `"recovered": true` from `.call.json` files; nothing in this app writes them.
- Recovery runs when the app starts, when WhatsApp starts and the hook installs,
  and when the Recordings tab opens.

## What this protects against

ADTS keeps its audio when the phone shuts down, the battery dies or the media
server crashes. These stop the writer without letting it finish an MP4.

A crash of the WhatsApp process alone does not damage the file, because
`MediaRecorder` runs in the media server. In that case the file is already
playable, but the row stays at `recording`. Recovery fixes the row and adds the
"Recovered" label.

## Limits

- Recovery waits until the file is 60 seconds old. If the app restarts sooner,
  the call is picked up at the next trigger (next app start, next WhatsApp start
  or the next time the Recordings tab opens).
- The conversion runs in the app process on a provider thread. It is disk bound
  and takes seconds for an hour of audio.
- Rows from before this change that are stuck at `recording` with a normal
  file and no `.part` file are marked `completed` and not labelled "Recovered".

## Automated checks (no device)

- `test_recording_audio_scan.py`: scanner for ADTS and OGG, whole, cut, garbage,
  empty and shifted input, and the 1 second boundary.
- `test_call_recording_output_safety.py`, `test_call_recording_lifecycle.py`,
  `test_recorder_cleanup.py`: partial file naming, ADTS/OGG format choice, a
  failed stop keeps audio, a failed start still deletes.
- `android_call_recording_crash_safety_test.py`: the production store and
  finalizer on Robolectric API 24 and 34 with real SQLite and files. It covers
  the version 1 to 2 upgrade, staleness, too-short audio, truncation, remux
  failure fallback, Opus rename, sidecar import and repeat recovery.

Not proven by these checks: the real `MediaExtractor`/`MediaMuxer` output
(`AdtsRemuxer` is only compiled), a real WhatsApp call, and the Compose UI.

## Device acceptance (needs an authorized device)

1. Normal call, hang up. Expect a playable `.m4a`, no `.part` file, no
   "Recovered" label.
2. Call, then force-stop WhatsApp mid-call. Wait over 60 seconds, open the
   Recordings tab. Expect one playable entry labelled "Recovered", and the row
   no longer at `recording`.
3. Call, then kill the media server (or power the phone off with a long call
   running and boot it). Open the Recordings tab after 60 seconds. Expect the
   audio recorded up to that point, labelled "Recovered".
4. Make `MediaRecorder.stop()` fail (immediate stop after start works on some
   devices). Expect audio of 1 second or more kept, under 1 second removed.
5. Recovery triggers: repeat step 2 and open (a) the app, (b) WhatsApp, (c) the
   Recordings tab separately.
6. Force a conversion failure (for example fill the storage). Expect a playable
   `<name>.aac` entry.
7. Upgrade from a build with database version 1 with existing recordings. Expect
   all rows kept and none labelled "Recovered".
8. Import a `.call.json` with `"recovered": true` next to an audio file and
   restart the app. Expect the "Recovered" label on that entry.
