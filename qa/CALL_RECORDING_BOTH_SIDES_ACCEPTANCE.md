# Call recording, both voices: device acceptance

With **Call audio** selected on a rooted phone (Android 13 or newer), WaEnhancerX records both
sides of a WhatsApp call. A root recorder captures WhatsApp's playback (the other person) through
an audio loopback, adds the microphone, mixes both to mono AAC and writes ADTS frames into the
same crash-safe `.part` file that every recording uses. Without root, or when the recorder does not
start, the call is recorded exactly as before.

## What the source checks prove

`python3 qa/test_call_recording_both_sides.py` compiles the production recorder core
(`TimelineMixer`, `AdtsFrameWriter`, `CallEndWatch`, `BothSidesEngine`) and launcher
(`BothSidesSessions`) and runs them with fake audio, a fake AAC encoder and fake root processes:

- the far side and the mic add up on their own capture timeline; late audio, gaps and overflow do
  not shift or corrupt it; loud audio clips instead of wrapping;
- every written frame is a valid ADTS frame that the recovery scanner accepts, and a recorder
  killed mid-frame leaves every earlier frame readable;
- a stop request flushes the last half second; the recorder stops by itself when the call has
  been over for a few seconds, when no call shows up, at the maximum length, when both captures
  end, and when the file cannot be written;
- start waits for `READY`; a missing `su`, denied root, or no `READY` in time falls back, and
  nothing stays running; stop asks the recorder to finish before it kills anything; a recorder
  that stops by itself gets its call finished once; a lost recorder (app restarted) is waited for
  until its file is quiet.

`python3 qa/test_call_recording_lifecycle.py` runs the real hook: with Call audio and a running
root recorder, MediaRecorder never starts and the stop reaches the recorder before the finish;
without root, the hook records with the call source first in the chosen format, as before.

`python3 qa/test_recorder_cleanup.py` runs the exact stop bodies, including the root recorder stop.

None of this runs `su`, `app_process`, AudioRecord, AudioPolicy or MediaCodec. That needs a phone.

## Device acceptance

Needs: a rooted phone (KernelSU, APatch or Magisk) on Android 13+, WaEnhancerX active in LSPosed
for WhatsApp, a second phone to call. Keep the volume low.

1. **Both voices.** Select Call audio. Call the second phone, talk on both ends for 30 s, hang up.
   Grant root when asked. During the call, `adb shell pidof waex-call-recorder` prints a pid and
   `ps -o USER -p <pid>` shows `shell`. After the call the recording is in the list, plays both
   voices in sync, and `ffprobe` shows `aac (LC), 48000 Hz, mono`.
2. **Fallback without root.** Deny root for WaEnhancerX (or uninstall the root manager's grant).
   Make a call. The recording exists and sounds as before this change (call audio or mic). No
   `waex-call-recorder` process appears.
3. **Standard audio.** Select Standard audio. No root prompt, no `waex-call-recorder` process.
4. **WaEnhancerX killed mid-call.** During a call, `adb shell am force-stop <WaEnhancerX package>`.
   The recorder keeps running (`pidof` still prints it) and stops a few seconds after the call
   ends. The next WaEnhancerX start shows the recording with the whole call.
5. **WhatsApp killed mid-call.** During a call, force-stop WhatsApp. The recorder stops within
   about 6 s. The recording is finished or recovered with the audio up to that point.
6. **Power loss.** Hold power to cut the phone mid-call. After boot, the recording is recovered
   with the audio up to the cut (the PR1 recovery path, now with both voices).
7. **Long call.** A 30 minute call: file size grows steadily (about 0.7 MB per minute), no gaps,
   voices stay in sync at the end.
8. **Other loopback tools.** Do not run another playback loopback recorder on the same WhatsApp
   uid during the test; two loopbacks on one uid steal audio from each other.

Keep for each run: phone model, Android version, root manager, WhatsApp version, the
result of each step, and the recording file.
