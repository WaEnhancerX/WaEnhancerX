# Recorder failure cleanup

Always release the local MediaRecorder instance after attempted stop, even when
stop throws after the recorder field has been cleared. Descriptor closing and
destination handling remain in an outer finally even if release fails. A failed
stop no longer deletes the file: the provider keeps any audio of at least one
second (see CALL_RECORDING_CRASH_SAFETY_ACCEPTANCE.md). Only a recorder that
never started deletes its destination.
No recording preference, consent, audio source or provider authorization
changes are included.

Run test_recorder_cleanup.py. It compiles the exact production cleanup method
bodies with explicit recorder, descriptor and provider doubles. Normal/failed stop,
failed release, duplicate/inactive stop and 2,000 repeated cycles are checked.
This proves explicit release control flow, not microphone capture or native audio
server resource reclamation. Test immediate stop and real media failures on an
authorized device; do not close the historical RAM issue on this evidence alone.
