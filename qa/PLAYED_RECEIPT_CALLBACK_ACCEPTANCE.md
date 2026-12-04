# Played-receipt callback acceptance

This focused JVM suite compiles the complete production HideReceiptsHook, BaseFeature,
hook lifecycle, shared privacy/message layer and receipt policies. It invokes the actual
registered callback through an explicit Xposed boundary.

Run from the repository using existing tools/dependencies:

    python qa/test_played_receipt_callback.py --out /new/output/path --kotlinc /kotlin/bin/kotlinc --dexkit-jar /verified/dexkit-2.2.0.jar

Use --java /path/to/java and --javac /path/to/javac when those tools are not on PATH.
No downloader is present. The output directory must be new so failed attempts remain
available. The expected DexKit JAR SHA-256 is fixed in the runner, matching the existing
receipt-stanza suite.

## Reused boundaries

The runner imports only definitions from qa/test_receipt_stanza_runtime.py and compiles
the unchanged ReceiptStanzaRuntimeChecks synthetic host shapes. It does not run that
suite's matrix or download function. Three explicit extensions allow a cached Field,
record swallowed exception classes and record hidden-message storage calls.

Android APIs, Xposed invocation, positive DexKit lookup cache, database/capture/contact
services and message objects are doubles. PrivacyPrefs, WaMessage, PlayedReceiptBatch,
the complete hook and its callback bodies are real production sources. No helper body
is copied into a double. The test does not run native DexKit, an APK, SQLite, WhatsApp,
a server connection or a physical gesture.

## Cases and expected outcome after the fix

| Cases | Required result |
|---|---|
| Voice privacy, without/with an exact read grant | Played remains blocked; the real read generator admits the granted ID while another ID for the same recipient stays hidden. |
| Voice privacy off, with grant | Original dispatcher runs once with the original collection. |
| Mixed voice/ordinary/view-once, voice only or both options | Only the selected types are filtered; order and caller collection remain intact. |
| Ghost after a valid grant | The grant cannot override read or played privacy. |
| Media field absent | Existing conservative fallback remains. |
| Media field inaccessible, without/with grant | Real reflection returns -1 after IllegalAccessException; played remains blocked. |
| Both options off, field absent or inaccessible | Dispatcher runs; no additional media-field access occurs in the callback. |
| Null message with both privacy options on | Existing null guard leaves the message and collection untouched. |
| Incompatible/normal/null batch, options on or off | Only an unclassifiable non-null entry is filtered when enabled; normal/null survive, no invented storage identity. |
| Mixed known and explicit -1 media types | The unknown entry is filtered while known normal entries survive. |
| Other negative media type (-2) | It is not reclassified as the -1 sentinel. |

Each scenario starts a fresh JVM. All use synthetic IDs and unmodifiable caller sets.
The inaccessible-field cases deliberately revoke accessibility on the same cached
private Field after production initialization. This verifies error handling, not natural
reachability of that state in WhatsApp. Logs retain each process exit and case marker.

Acceptance requires all 16 scenarios, successful full compilation, exact source hashes
preserved and a result of PASS. Baseline failures must not be rewritten as acceptance.
A separate private qualification also retains a deliberate unsafe grant-bypass variant
to demonstrate oracle sensitivity; it is not product code.

This suite does not establish the cause of any historical chat report. It is a manual
focused QA entry point; adding it to wider CI is a separate integration decision.
