package com.waenhancer.xposed.features.privacy;

import android.content.Context;
import com.whatsapp.infra.core.jid.Jid;
import com.waenhancer.xposed.core.devkit.DexCacheManager;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import com.waenhancer.xposed.core.db.HideSeenStore;
import com.waenhancer.xposed.core.wa.WaMessage;
import com.waenhancer.xposed.utils.HookErrors;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Real production callback and parsing; synthetic objects and explicit service boundaries. */
public final class VoiceReceiptContractChecks {
    private static final String PERSON = "1001@s.whatsapp.net";
    private static final String VOICE_ID = "synthetic-voice";
    private static final ReceiptStanzaRuntimeChecks.Preferences PREFS =
            new ReceiptStanzaRuntimeChecks.Preferences();
    private static final ReceiptStanzaRuntimeChecks.Generator GENERATOR =
            new ReceiptStanzaRuntimeChecks.Generator();
    private static final PlayedDispatcher PLAYED = new PlayedDispatcher();
    private static Method playedMethod, generateMethod;
    private static Field mediaField;
    private static int checks;

    public static final class Key {
        private final String id;
        private final boolean fromMe;
        private final Jid remote;
        Key(String id) { this.id = id; this.fromMe = false; this.remote = new Jid(PERSON); }
    }
    public static final class FMessage {
        private final Key key;
        private final int mediaType;
        FMessage(String id, int kind) { key = new Key(id); mediaType = kind; }
        public Jid sender() { return key.remote; }
    }
    public static final class PlayedDispatcher {
        public int calls;
        public Set<?> last;
        public boolean flag;
        public void dispatch(Set<?> messages, boolean value) {
            calls++;
            last = messages;
            flag = value;
        }
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    private static String attribute(ReceiptStanzaRuntimeChecks.Node node, String key) {
        for (ReceiptStanzaRuntimeChecks.Attribute attr : node.attributes) {
            if (key.equals(attr.key)) return attr.value;
        }
        return null;
    }
    private static ReceiptStanzaRuntimeChecks.Node readNode(String id) {
        return new ReceiptStanzaRuntimeChecks.Node(new ReceiptStanzaRuntimeChecks.Attribute[]{
                new ReceiptStanzaRuntimeChecks.Attribute("to", PERSON),
                new ReceiptStanzaRuntimeChecks.Attribute("id", id),
                new ReceiptStanzaRuntimeChecks.Attribute("type", "read"),
                new ReceiptStanzaRuntimeChecks.Attribute("sts", "1")
        });
    }
    private static void expectReadAllowed(String id, boolean allowed) throws Throwable {
        ReceiptStanzaRuntimeChecks.Node node = readNode(id);
        int before = GENERATOR.calls;
        Object returned = XposedBridge.invoke(generateMethod, GENERATOR,
                new ReceiptStanzaRuntimeChecks.DeviceJid(), node);
        check(returned == node && GENERATOR.calls == before + 1,
                "read control must execute the real registered generator callback");
        check("read".equals(attribute(node, "type")) == allowed,
                "read control does not match grant/recipient/ID conditions");
    }

    private static void install(boolean missingField) throws Throwable {
        ClassLoader loader = VoiceReceiptContractChecks.class.getClassLoader();
        DexSearchEngine.classes.put("waex_fmessage_class", FMessage.class);
        DexSearchEngine.classes.put("waex_wa_message_key_class_v1", Key.class);
        DexSearchEngine.methods.put("waex_wa_fmessage_sender_getter_v1",
                FMessage.class.getMethod("sender"));
        mediaField = FMessage.class.getDeclaredField("mediaType");
        if (!missingField) {
            DexCacheManager.fields.put("waex_wa_media_type_field_v1", mediaField);
        }

        DexSearchEngine.classes.put("waex_protocol_tree_node_class",
                ReceiptStanzaRuntimeChecks.Node.class);
        DexSearchEngine.classes.put("waex_key_value_class",
                ReceiptStanzaRuntimeChecks.Attribute.class);
        DexSearchEngine.classes.put("waex_send_read_receipt_job_class",
                ReceiptStanzaRuntimeChecks.ReadJob.class);
        generateMethod = ReceiptStanzaRuntimeChecks.Generator.class.getMethod("generate",
                ReceiptStanzaRuntimeChecks.DeviceJid.class, ReceiptStanzaRuntimeChecks.Node.class);
        DexSearchEngine.methods.put("waex_receipt_node_generator", generateMethod);
        DexSearchEngine.methods.put("waex_send_read_receipt_execution_v2",
                ReceiptStanzaRuntimeChecks.ReadJob.class.getMethod("run"));
        DexSearchEngine.methods.put("waex_on_dispatch_message_419",
                ReceiptStanzaRuntimeChecks.Writer.class.getMethod("dispatch", android.os.Message.class));
        DexSearchEngine.methods.put("waex_delivery_anchor_ReadReceipts_sendDeliveryReadReceipt",
                ReceiptStanzaRuntimeChecks.Delivery.class.getMethod("combined"));
        DexSearchEngine.methods.put("waex_delivery_anchor_ReadReceipts_sendDeliveryReceiptIfNotRetry",
                ReceiptStanzaRuntimeChecks.Delivery.class.getMethod("ordinary"));
        playedMethod = PlayedDispatcher.class.getMethod("dispatch", Set.class, boolean.class);
        DexSearchEngine.methods.put("waex_wa_send_played_receipts_v1", playedMethod);

        new HideReceiptsHook(new Context(), loader, PREFS).hook();
        WaMessage.requireKeyContract();
        check(XposedBridge.hooks.getOrDefault(playedMethod, List.of()).size() == 1,
                "complete production hook must register exactly one played callback");
        check(XposedBridge.hooks.getOrDefault(generateMethod, List.of()).size() == 1,
                "complete production hook must register exactly one generator callback");
        check(WaMessage.hasMediaType() == !missingField, "field-cache boundary not honored");
        check(XposedBridge.logs.stream().noneMatch(s -> s.contains("Error") || s.contains("unavailable")),
                "unexpected installation failure: " + XposedBridge.logs);
    }

    private static void verifyAndDispatch(String name, boolean shouldBlock, FMessage[] input,
            FMessage[] expectedKept, List<String> expectedHidden) throws Throwable {
        LinkedHashSet<FMessage> backing = new LinkedHashSet<>(Arrays.asList(input));
        Set<FMessage> batch = Collections.unmodifiableSet(backing);
        List<FMessage> before = new ArrayList<>(batch);
        List<String> ids = new ArrayList<>();
        List<Integer> kinds = new ArrayList<>();
        for (FMessage value : input) {
            check(WaMessage.isMessage(value), "synthetic FMessage not parsed by real WaMessage");
            check(PERSON.equals(WaMessage.remoteJid(value)), "real key/JID reflection failed");
            check(Boolean.FALSE.equals(WaMessage.isFromMe(value)), "received-message flag changed");
            ids.add(value.key.id);
            kinds.add(value.mediaType);
        }
        HideSeenStore.inserts = 0;
        HideSeenStore.events.clear();
        int errorsBeforeDispatch = HookErrors.failures.size();
        Object returned = XposedBridge.invoke(playedMethod, PLAYED, batch, false);
        if (name.endsWith("_options_off")) {
            check(HookErrors.failures.size() == errorsBeforeDispatch,
                    "both options off must return before reading the media field");
        }
        check(returned == null, "void dispatcher result changed");
        check(before.equals(new ArrayList<>(batch)), "caller-owned set contents/order changed");
        check(backing.equals(new LinkedHashSet<>(before)), "backing collection changed");
        for (int i = 0; i < input.length; i++) {
            check(ids.get(i).equals(input[i].key.id) && kinds.get(i) == input[i].mediaType,
                    "message identity or media value mutated");
        }
        System.out.println("OBS|case=" + name + "|calls=" + PLAYED.calls
                + "|same_set=" + (PLAYED.last == batch) + "|input_size=" + batch.size()
                + "|passed_size=" + (PLAYED.last == null ? -1 : PLAYED.last.size())
                + "|hidden=" + HideSeenStore.events + "|reflection_errors=" + HookErrors.failures);
        if (shouldBlock) {
            check(PLAYED.calls == 0, "privacy: expected dispatcher blocked, actual calls=" + PLAYED.calls);
            check(PLAYED.last == null, "blocked dispatcher received arguments");
        } else {
            check(PLAYED.calls == 1, "control: expected dispatcher once");
            check(new ArrayList<>(PLAYED.last).equals(Arrays.asList(expectedKept)),
                    "wrong members/order forwarded");
            check(!PLAYED.flag, "dispatcher boolean argument reinterpreted");
            if (expectedKept.length == input.length) {
                check(PLAYED.last == batch, "unchanged batch should retain identity");
            } else {
                check(PLAYED.last != batch, "filtered batch must use another collection");
            }
        }
        check(HideSeenStore.events.equals(expectedHidden), "wrong hidden IDs or receipt types");
    }

    private static void checkNullMessage() throws Throwable {
        PREFS.values.put("hideaudioseen", true);
        PREFS.values.put("hideonceseen", true);
        Set<Object> batch = Collections.singleton(null);
        HideSeenStore.events.clear();
        HookErrors.failures.clear();
        Object result = XposedBridge.invoke(playedMethod, PLAYED, batch, false);
        check(result == null && PLAYED.calls == 1, "null message must remain untouched");
        check(PLAYED.last == batch && batch.size() == 1 && batch.contains(null),
                "null-containing caller set changed");
        check(!PLAYED.flag, "null-case dispatcher flag changed");
        check(HideSeenStore.events.isEmpty(), "null message cannot produce hidden-record metadata");
        check(HookErrors.failures.isEmpty(), "null guard must precede message reflection");
        System.out.println("OBS|case=null_message_with_privacy|calls=1|same_set=true|hidden=[]");
    }

    private static void checkIncompatibleBatch(boolean off) throws Throwable {
        PREFS.values.put("hideaudioseen", !off);
        PREFS.values.put("hideonceseen", false);
        Object incompatible = new Object();
        FMessage normal = new FMessage("synthetic-normal", 0);
        check(WaMessage.hasMediaType() && WaMessage.mediaType(incompatible) == -1,
                "incompatible object must use the real unknown sentinel");
        check(WaMessage.id(incompatible) == null && WaMessage.remoteJid(incompatible) == null,
                "incompatible object cannot acquire an invented identity");
        Set<Object> batch = Collections.unmodifiableSet(new LinkedHashSet<>(
                Arrays.asList(incompatible, normal, null)));
        List<Object> before = new ArrayList<>(batch);
        HideSeenStore.events.clear();
        HookErrors.failures.clear();
        Object value = XposedBridge.invoke(playedMethod, PLAYED, batch, false);
        check(value == null && PLAYED.calls == 1, "normal/null entries must still dispatch");
        check(before.equals(new ArrayList<>(batch)), "incompatible caller batch changed");
        System.out.println("OBS|case=mixed_incompatible_" + (off ? "options_off" : "on")
                + "|calls=" + PLAYED.calls + "|passed_size=" + PLAYED.last.size()
                + "|same_set=" + (PLAYED.last == batch) + "|hidden=" + HideSeenStore.events);
        List<?> expected = off ? before : Arrays.asList(normal, null);
        check(expected.equals(new ArrayList<>(PLAYED.last)),
                "incompatible: wrong forwarded members/order");
        check((PLAYED.last == batch) == off, "incompatible filtering collection identity wrong");
        check(HideSeenStore.events.isEmpty(), "incompatible object cannot be stored without identity");
        check(HookErrors.failures.isEmpty(), "incompatible batch threw unexpectedly");
        check(!PLAYED.flag && normal.mediaType == 0 && normal.key.id.equals("synthetic-normal"),
                "incompatible batch changed retained message or boolean flag");
    }

    private static void run(String name) throws Throwable {
        boolean absent = name.equals("field_absent_with_grant") || name.equals("field_absent_options_off");
        boolean inaccessible = name.startsWith("field_unreadable_");
        boolean grant = name.contains("with_grant") || name.startsWith("mixed_")
                || name.equals("ghost_with_grant");
        boolean off = name.equals("voice_off_with_grant") || name.endsWith("_options_off");
        boolean ghost = name.equals("ghost_with_grant");
        boolean both = name.equals("mixed_voice_and_once");
        install(absent);
        if (name.equals("null_message_with_privacy")) { checkNullMessage(); return; }
        if (name.startsWith("mixed_incompatible_")) { checkIncompatibleBatch(off); return; }
        PREFS.values.put("hide_read_receipts", true);
        PREFS.values.put("hideaudioseen", !off);
        PREFS.values.put("hideonceseen", both);
        FMessage voice = new FMessage(VOICE_ID, 2);
        FMessage normal = new FMessage("synthetic-normal", 0);
        FMessage once = new FMessage("synthetic-once", 42);
        check(VOICE_ID.equals(WaMessage.id(voice)), "real ID reflection failed");
        if (!absent) check(WaMessage.mediaType(voice) == 2, "real readable int field not exercised");
        if (grant) {
            HideReceiptsHook.allowExplicitReceiptIds(PERSON, new Object[]{new String[]{VOICE_ID}});
        }
        expectReadAllowed(VOICE_ID, grant);
        expectReadAllowed("synthetic-not-granted", false);
        if (ghost) {
            PREFS.values.put("ghostmode_active", true);
            expectReadAllowed(VOICE_ID, false);
        }
        if (inaccessible) {
            // Fault injection only: change accessibility on the actual cached Field object.
            // WaMessage then catches a real IllegalAccessException; no -1 getter double.
            mediaField.setAccessible(false);
            HookErrors.failures.clear();
            check(WaMessage.hasMediaType(), "fault requires a present cached field");
            check(WaMessage.mediaType(voice) == -1, "actual reflection read did not fail");
            check(HookErrors.failures.contains("java.lang.IllegalAccessException"),
                    "expected real reflection access denial not observed");
        }
        String hiddenVoice = PERSON + "|" + VOICE_ID + "|1";
        String hiddenOnce = PERSON + "|synthetic-once|1";
        if (name.equals("mixed_known_unknown")) {
            FMessage unknown = new FMessage("synthetic-unknown", -1);
            check(WaMessage.mediaType(unknown) == -1, "explicit unknown sentinel not exercised");
            verifyAndDispatch(name, false, new FMessage[]{voice, normal, unknown},
                    new FMessage[]{normal}, List.of(hiddenVoice, PERSON + "|synthetic-unknown|1"));
        } else if (name.equals("other_negative_type")) {
            FMessage negative = new FMessage("synthetic-negative", -2);
            check(WaMessage.mediaType(negative) == -2, "non-sentinel negative type not exercised");
            verifyAndDispatch(name, false, new FMessage[]{negative}, new FMessage[]{negative}, List.of());
        } else if (name.startsWith("mixed_") || ghost) {
            FMessage[] keep = both || ghost ? new FMessage[]{normal} : new FMessage[]{normal, once};
            List<String> hidden = both || ghost ? List.of(hiddenVoice, hiddenOnce) : List.of(hiddenVoice);
            verifyAndDispatch(name, false, new FMessage[]{voice, normal, once}, keep, hidden);
        } else if (absent && !off) {
            verifyAndDispatch(name, true, new FMessage[]{voice, normal}, new FMessage[]{},
                    List.of(hiddenVoice, PERSON + "|synthetic-normal|1"));
        } else {
            verifyAndDispatch(name, !off, new FMessage[]{voice},
                    off ? new FMessage[]{voice} : new FMessage[]{},
                    off ? List.of() : List.of(hiddenVoice));
        }
    }

    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("exactly one scenario required");
        String name = args[0];
        Set<String> permitted = Set.of("voice_no_grant", "voice_with_grant", "voice_off_with_grant",
                "mixed_voice_only", "mixed_voice_and_once", "ghost_with_grant",
                "field_absent_with_grant", "field_unreadable_no_grant", "field_unreadable_with_grant",
                "field_absent_options_off", "field_unreadable_options_off", "null_message_with_privacy",
                "mixed_incompatible_on", "mixed_incompatible_options_off",
                "mixed_known_unknown", "other_negative_type");
        if (!permitted.contains(name)) throw new IllegalArgumentException(name);
        try {
            run(name);
            System.out.println("CASE|" + name + "|" + checks + "|PASS");
        } catch (Throwable failure) {
            failure.printStackTrace(System.out);
            System.out.println("CASE|" + name + "|" + checks + "|FAIL|" + failure.getClass().getName()
                    + "|" + failure.getMessage());
            System.exit(1);
        }
    }
}
