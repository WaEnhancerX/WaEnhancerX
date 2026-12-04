import com.whatsapp.voipcalling.VoipActivityV2;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import android.os.Binder;
import android.os.Bundle;
import com.waenhancer.xposed.features.media.CallRecordingHook;
import com.whatsapp.calling.infra.voipcalling.CallInfo;
import com.whatsapp.calling.infra.voipcalling.CallLogInfo;
import com.whatsapp.calling.infra.voipcalling.CallState;
import com.whatsapp.calling.service.VoiceServiceEventCallback;
import com.whatsapp.fieldstats.events.WamCall;
import com.whatsapp.infra.core.jid.UserJid;
import de.robv.android.xposed.XposedBridge;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Controlled events exercise the real installed production callbacks and recorder methods. */
public class CallRecordingLifecycleChecks {
    private static int checks;
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static final class Preferences implements SharedPreferences {
        final Map<String, Object> values = new ConcurrentHashMap<>();
        final Set<OnSharedPreferenceChangeListener> listeners = ConcurrentHashMap.newKeySet();
        boolean failRegistration;
        Preferences() { values.put("call_recording_enabled", true); }
        public boolean getBoolean(String key, boolean fallback) {
            Object value = values.get(key); return value == null ? fallback : (Boolean)value;
        }
        public String getString(String key, String fallback) {
            Object value = values.get(key); return value == null ? fallback : (String)value;
        }
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener value) {
            listeners.add(value);
            if(failRegistration) throw new IllegalStateException("private listener failure detail");
        }
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener value) { listeners.remove(value); }
        void enabled(boolean value) {
            values.put("call_recording_enabled", value);
            for (var listener : listeners) listener.onSharedPreferenceChanged(this, "call_recording_enabled");
        }
        void clear() { values.clear(); for (var listener : listeners) listener.onSharedPreferenceChanged(this, null); }
    }

    /** Virtual delays and serialized tasks; forced execution represents an already-entered cancelled task. */
    private static final class Scheduler extends ScheduledThreadPoolExecutor {
        long time, sequence;
        final PriorityQueue<Ticket> tasks = new PriorityQueue<>();
        Scheduler() { super(1); setRemoveOnCancelPolicy(true); }
        final class Ticket extends FutureTask<Object> implements RunnableScheduledFuture<Object> {
            final Runnable original;
            final long due, order;
            Ticket(Runnable work, long due) { super(work, null); original = work; this.due = due; order = sequence++; }
            public long getDelay(TimeUnit unit) { return unit.convert(due-time, TimeUnit.NANOSECONDS); }
            public int compareTo(Delayed other) {
                Ticket ticket=(Ticket)other;int value=Long.compare(due,ticket.due);
                return value == 0 ? Long.compare(order,ticket.order) : value;
            }
            public boolean isPeriodic() { return false; }
            public boolean cancel(boolean interrupt) { boolean result=super.cancel(interrupt);tasks.remove(this);return result; }
            void forceEnteredTask() { original.run(); }
        }
        public ScheduledFuture<?> schedule(Runnable work, long delay, TimeUnit unit) {
            Ticket ticket=new Ticket(work,time+unit.toNanos(delay));tasks.add(ticket);return ticket;
        }
        public void execute(Runnable work) { schedule(work,0,TimeUnit.NANOSECONDS); }
        Ticket next() { Ticket ticket=tasks.remove();time=Math.max(time,ticket.due);return ticket; }
        void drain() throws Exception {
            int count=0;
            while(!tasks.isEmpty()) { Ticket ticket=next();ticket.run();if(!ticket.isCancelled())ticket.get();
                if(++count>100)throw new AssertionError("Unbounded recorder task chain"); }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Context context=new Context();
        final Preferences preferences=new Preferences();
        final VoiceServiceEventCallback host=new VoiceServiceEventCallback();
        final CallRecordingHook hook;
        final Scheduler scheduler=new Scheduler();
        Fixture() throws Throwable { this(true); }
        Fixture(boolean install) throws Throwable {
            XposedBridge.reset();MediaRecorder.resetFixtures();
            hook=new CallRecordingHook(context,Fixture.class.getClassLoader(),preferences);
            Field field=CallRecordingHook.class.getDeclaredField("worker");field.setAccessible(true);
            ScheduledExecutorService old=(ScheduledExecutorService)field.get(hook);field.set(hook,scheduler);old.shutdownNow();
            if(install) { hook.hook();scheduler.drain(); }
        }
        boolean recording() throws Exception {
            Field field=CallRecordingHook.class.getDeclaredField("recording");field.setAccessible(true);
            return ((AtomicBoolean)field.get(hook)).get();
        }
        void state(CallState old,CallState current,String id) throws Throwable {
            host.current=new CallInfo(id,current);stateOnly(host,old,host.current);
        }
        void stateOnly(VoiceServiceEventCallback owner,CallState old,CallInfo info) throws Throwable {
            XposedBridge.fire(owner,"callStateChanged",new Class<?>[]{CallState.class,CallInfo.class},old,info);
        }
        void sound() throws Throwable { XposedBridge.fire(host,"soundPortCreated",new Class<?>[]{int.class},1); }
        void active(String id) throws Throwable { state(CallState.CALLING,CallState.ACTIVE,id);sound();scheduler.drain();check(recording(),"Fixture did not start active call"); }
        void stats(boolean last,boolean realtime) throws Throwable {
            XposedBridge.fire(host,"fieldstatsReady",new Class<?>[]{WamCall.class,UserJid.class,boolean.class,boolean.class},new WamCall(),new UserJid(),last,realtime);
        }
        void ending() throws Throwable {
            XposedBridge.fire(host,"callEnding",new Class<?>[]{CallLogInfo.class,int.class,String.class,String.class},new CallLogInfo(),0,"private time-series path","private log path");
        }
        public void close() { scheduler.shutdownNow();MediaRecorder.prepareRelease=null;MediaRecorder.prepareEntered=null; }
    }

    private static void installation() throws Throwable {
        for(int failureAt=1;failureAt<=3;failureAt++) {
            try(Fixture f=new Fixture(false)) {
                XposedBridge.failRegistration=failureAt;
                XposedBridge.afterRegistration=()->{
                    try { f.state(CallState.CALLING,CallState.ACTIVE,"during-install");f.scheduler.drain(); }
                    catch(Throwable e){throw new AssertionError(e);}
                };
                try { f.hook.hook();throw new AssertionError("Installation error was swallowed"); }
                catch(IllegalStateException expected){}
                check(XposedBridge.hooks.values().stream().allMatch(List::isEmpty),"Partial registration left callbacks installed");
                check(f.preferences.listeners.isEmpty(),"Partial registration retained a preference listener");
                check(f.context.resolver.creates==0 && f.scheduler.tasks.isEmpty(),"A partial installation started or scheduled capture");
            }
        }
        try(Fixture f=new Fixture(false)) {
            f.preferences.failRegistration=true;
            try { f.hook.hook();throw new AssertionError("Listener error was swallowed"); }
            catch(IllegalStateException expected){}
            check(XposedBridge.hooks.values().stream().allMatch(List::isEmpty),"Listener failure left callbacks installed");
            check(f.preferences.listeners.isEmpty(),"Listener registered before throwing was not removed");
        }
        try(Fixture f=new Fixture(false)) {
            XposedBridge.failRegistration=2;XposedBridge.failUnhook=true;
            try { f.hook.hook();throw new AssertionError("Installation error was swallowed"); }
            catch(IllegalStateException expected){}
            f.state(CallState.CALLING,CallState.ACTIVE,"failed-attempt");f.scheduler.drain();
            check(f.context.resolver.creates==0,"A callback that could not be removed remained active");
            XposedBridge.failRegistration=0;XposedBridge.failUnhook=false;
            f.hook.hook();f.active("retry");
            check(f.context.resolver.creates==1,"Failed callbacks became active after retry");
            int count=XposedBridge.registrations;f.hook.hook();
            check(XposedBridge.registrations==count && f.preferences.listeners.size()==1,"Successful installation was repeated");
            check(XposedBridge.logs.stream().noneMatch(s->s.contains("private")),"Installation cleanup logged private failure details");
            f.ending();f.scheduler.drain();check(!f.recording(),"Retry failed to retain terminal cleanup");
        }
    }

    private static void intermediate() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.active("call-A");MediaRecorder active=MediaRecorder.instances.get(0);
            f.stats(false,false);f.scheduler.drain();
            check(f.recording(),"An intermediate statistics report stopped the active recording");
            f.stats(false,true);f.scheduler.drain();
            check(f.recording(),"A realtime statistics report stopped the active recording");
            check(active.stops==0 && active.releases==0,"Statistics closed an active audio resource");
            // A final report also lacks a stable call identity; the actual lifetime signals own cleanup.
            f.stats(true,false);f.scheduler.drain();check(f.recording(),"Unidentified final statistics stopped a live session");
        }
    }

    private static void terminal() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.active("call-A");MediaRecorder active=MediaRecorder.instances.get(0);
            f.state(CallState.ACTIVE,CallState.NONE,"call-A");f.scheduler.drain();
            check(!f.recording(),"The real callStateChanged NONE transition did not stop recording");
            check(active.stops==1 && active.releases==1,"Terminal state must stop/release once");
            check(f.context.resolver.files.get(0).closes==1,"Terminal state did not close the descriptor");
            check(f.context.resolver.deletes==0,"A successful recording was deleted");
            f.state(CallState.ACTIVE,CallState.NONE,"call-A");f.scheduler.drain();
            check(active.stops==1 && f.scheduler.tasks.isEmpty(),"Duplicate terminal work");
        }
        try(Fixture f=new Fixture()) {
            f.active("call-B");MediaRecorder active=MediaRecorder.instances.get(0);
            f.ending();f.scheduler.drain();
            check(f.host.current==null,"Ending fixture did not clear current host info");
            check(!f.recording() && active.stops==1,"callEnding lost the pre-return identity snapshot");
        }
    }

    private static void transitions() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.state(CallState.NONE,CallState.RECEIVED_CALL,"ringing");f.sound();f.scheduler.drain();
            check(!f.recording() && f.context.resolver.creates==0,"Audio port creation during ringing started recording");
            f.state(CallState.NONE,CallState.ACTIVE,"A");f.scheduler.drain();
            check(f.recording(),"Used old NONE argument instead of new ACTIVE state");
            MediaRecorder first=MediaRecorder.instances.get(0);
            XposedBridge.fire(new VoipActivityV2(),"onDestroy",new Class<?>[]{});
            f.scheduler.drain();check(f.recording(),"Activity destruction was treated as the end of a call");
            f.state(CallState.CALLING,CallState.ACTIVE,"B");f.scheduler.drain();
            check(f.recording() && MediaRecorder.instances.size()==2,"A replacement active call did not get its own recording");
            check(first.stops==1 && first.releases==1,"Previous call not released before replacement");
            MediaRecorder second=MediaRecorder.instances.get(1);
            f.stateOnly(f.host,CallState.ACTIVE,new CallInfo("A",CallState.NONE));f.scheduler.drain();
            check(f.recording() && second.stops==0,"A stale end from A stopped B");
            VoiceServiceEventCallback other=new VoiceServiceEventCallback();other.current=new CallInfo("B",CallState.NONE);
            f.stateOnly(other,CallState.ACTIVE,other.current);f.scheduler.drain();
            check(f.recording() && second.stops==0,"Another callback owner stopped this session");
            f.stateOnly(f.host,CallState.ACTIVE,null);f.scheduler.drain();
            check(f.recording(),"An unidentifiable event changed the recording");
            f.stateOnly(f.host,CallState.ACTIVE,new CallInfo("",CallState.NONE));f.scheduler.drain();
            check(f.recording(),"An empty call ID authorized terminal cleanup");
        }
    }

    private static void failures() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.host.current=new CallInfo("A",CallState.ACTIVE);f.host.failNext=true;
            try{f.sound();throw new AssertionError("Original host error missing");}catch(IllegalStateException expected){}
            f.scheduler.drain();check(f.context.resolver.creates==0,"A throwing audio callback started recording");
            f.active("A");f.host.failNext=true;
            try{f.ending();throw new AssertionError("Original host error missing");}catch(IllegalStateException expected){}
            f.scheduler.drain();check(f.recording(),"A throwing ending callback stopped recording");
            f.host.failNext=true;
            try{f.stateOnly(f.host,CallState.ACTIVE,new CallInfo("A",CallState.NONE));throw new AssertionError("Original host error missing");}
            catch(IllegalStateException expected){}
            f.scheduler.drain();check(f.recording(),"A throwing state callback stopped recording");
        }
        try(Fixture f=new Fixture()) {
            MediaRecorder.rejectedSources.addAll(List.of(1,4,7));
            f.state(CallState.CALLING,CallState.ACTIVE,"A");f.sound();f.scheduler.drain();
            check(!f.recording(),"All failed audio sources left recording marked active");
            check(MediaRecorder.instances.size()==3,"Supported-source fallback order was changed");
            check(MediaRecorder.instances.stream().allMatch(x->x.releases==1),"A failed audio source leaked its recorder");
            check(f.context.resolver.files.get(0).closes==1 && f.context.resolver.deletes==1,"Failed output was not closed/removed");
            check(XposedBridge.logs.stream().noneMatch(s->s.contains("private")),"Audio failure diagnostics expose exception details");
        }
        try(Fixture f=new Fixture()) {
            f.preferences.values.put("call_recording_use_root",true);MediaRecorder.rejectedSources.add(4);
            f.active("A");
            check(MediaRecorder.instances.get(0).source==4 && MediaRecorder.instances.get(1).source==7,
                    "The existing preferred-call-source to microphone fallback changed");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.fail=true;f.state(CallState.CALLING,CallState.ACTIVE,"A");f.sound();f.scheduler.drain();
            check(!f.recording() && MediaRecorder.instances.isEmpty(),"Missing storage bridge attempted media capture");
        }
    }

    private static void cancellation() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.state(CallState.CALLING,CallState.ACTIVE,"A");f.sound();Scheduler.Ticket stale=f.scheduler.tasks.peek();
            f.state(CallState.ACTIVE,CallState.NONE,"A");
            f.state(CallState.CALLING,CallState.ACTIVE,"B");f.sound();
            check(stale.isCancelled(),"Ending call did not cancel delayed work");
            stale.forceEnteredTask();check(MediaRecorder.instances.isEmpty(),"An already-entered stale start recorded the next call");
            f.scheduler.drain();check(f.recording() && f.context.resolver.creates==1,"Replacement call failed after stale cancellation");
        }
        try(Fixture f=new Fixture()) {
            f.state(CallState.CALLING,CallState.ACTIVE,"A");f.sound();
            f.preferences.enabled(false);f.scheduler.drain();check(f.context.resolver.creates==0,"Disabled pending recorder created output");
            f.preferences.enabled(true);f.active("A");MediaRecorder active=MediaRecorder.instances.get(0);
            f.preferences.enabled(false);f.scheduler.drain();
            check(!f.recording() && active.stops==1,"Disabling the preference did not stop the current recorder");
            f.preferences.enabled(true);f.active("B");f.preferences.clear();f.scheduler.drain();
            check(!f.recording(),"Clearing preferences did not stop recording");
        }
    }

    private static void blockedPreparation() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.state(CallState.CALLING,CallState.ACTIVE,"A");f.sound();Scheduler.Ticket start=f.scheduler.next();
            MediaRecorder.prepareEntered=new CountDownLatch(1);MediaRecorder.prepareRelease=new CountDownLatch(1);
            AtomicReference<Throwable> failure=new AtomicReference<>();
            Thread recorderThread=new Thread(()->{try{start.run();start.get();}catch(Throwable t){failure.set(t);}},"controlled-media-worker");
            recorderThread.start();check(MediaRecorder.prepareEntered.await(2,TimeUnit.SECONDS),"No blocked prepare reached");
            CountDownLatch callbackReturned=new CountDownLatch(1);
            Thread callbackThread=new Thread(()->{try{f.ending();}catch(Throwable t){failure.set(t);}finally{callbackReturned.countDown();}},"controlled-host-callback");
            callbackThread.start();boolean responsive=callbackReturned.await(1,TimeUnit.SECONDS);
            MediaRecorder.prepareRelease.countDown();recorderThread.join(3000);callbackThread.join(3000);f.scheduler.drain();
            check(responsive,"Host callback waited for MediaRecorder.prepare");
            check(failure.get()==null,"Concurrent fixture failed: "+failure.get());
            check(MediaRecorder.instances.stream().allMatch(x->x.starts==0),"Recording began after cancellation during prepare");
            check(MediaRecorder.instances.size()==1 && MediaRecorder.instances.get(0).releases==1,"Cancelled prepare retried or leaked a source");
            check(!f.recording() && f.context.resolver.files.get(0).closes==1 && f.context.resolver.deletes==1,"Cancelled prepare output not cleaned up");
        }
    }

    /** The provider gets a live-writer token, a failed stop() keeps the file, and recovery is requested once. */
    private static void writerEvidence() throws Throwable {
        try(Fixture f=new Fixture(false)) {
            f.hook.hook();f.hook.hook();f.scheduler.drain();
            check(f.context.resolver.recovers==1,"Installing the hook must ask the provider once to recover interrupted calls");
        }
        try(Fixture f=new Fixture()) {
            f.active("A");Object first=f.context.resolver.creations.get(0).getBinder("writer");
            check(first!=null,"The recording request carries no writer token");
            f.state(CallState.ACTIVE,CallState.NONE,"A");f.scheduler.drain();
            f.active("B");Object second=f.context.resolver.creations.get(1).getBinder("writer");
            check(second!=null && second!=first,"Each recording needs its own writer token");
        }
        try(Fixture f=new Fixture()) {
            MediaRecorder.stopFailure=true;
            f.active("C");MediaRecorder active=MediaRecorder.instances.get(0);
            f.state(CallState.ACTIVE,CallState.NONE,"C");f.scheduler.drain();
            check(active.stops==1 && active.releases==1 && !f.recording(),"Failed stop was not released");
            check(f.context.resolver.deletes==0,"A failed stop() deleted audio that was already recorded");
            check(f.context.resolver.files.get(0).closes==1,"Failed stop did not close the output descriptor");
            check(f.context.resolver.finishes.size()==1 && Boolean.FALSE.equals(f.context.resolver.finishes.get(0).values.get("successful")),
                    "A failed stop() was not handed to the provider with its stop result");
            check("rec-1".equals(f.context.resolver.finishes.get(0).getString("recording_id")),
                    "The finish request does not name the recording the provider created");
            check(reported(f.context.resolver.finishes.get(0),false,true,true),"A failed stop() was reported as a proven close");
        }
        try(Fixture f=new Fixture()) {
            MediaRecorder.releaseFailure=true;
            f.active("D");f.state(CallState.ACTIVE,CallState.NONE,"D");f.scheduler.drain();
            check(reported(f.context.resolver.finishes.get(0),true,false,true),"A failed release() was reported as a proven close");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.closeFailure=true;
            f.active("E");f.state(CallState.ACTIVE,CallState.NONE,"E");f.scheduler.drain();
            check(reported(f.context.resolver.finishes.get(0),true,true,false),"A failed descriptor close was reported as closed");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.legacyProvider=true;
            f.active("F");f.state(CallState.ACTIVE,CallState.NONE,"F");f.scheduler.drain();
            check(f.context.resolver.finishes.size()==1 && "F".equals(f.context.resolver.finishes.get(0).getString("call_id"))
                    && f.context.resolver.finishes.get(0).getString("recording_id")==null,"A provider without recording ids never heard the call end");
        }
        try(Fixture f=new Fixture()) {
            f.active("G");Object writer=f.context.resolver.creations.get(0).getBinder("writer");
            f.context.resolver.restart();f.scheduler.drain();
            f.context.resolver.restart();f.scheduler.drain();
            List<Bundle> watches=f.context.resolver.watches;
            check(watches.size()==2 && watches.stream().allMatch(w->ids(w).equals(Set.of("rec-1")) && w.getBundle("writers").getBinder("rec-1")==writer),
                    "A restarted provider was not handed the same writer token and recording id");
            f.state(CallState.ACTIVE,CallState.NONE,"G");f.scheduler.drain();
            check(f.context.resolver.provider.recipient==null && field(f.hook,"provider")==null,"A settled recording left the provider linked");
            f.context.resolver.restart();f.scheduler.drain();
            check(watches.size()==2,"A finished recording was handed to a restarted provider");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            f.active("I");Binder provider=f.context.resolver.provider;
            // Android keeps a death link only while its proxy object lives, so the hook holds both.
            check(field(f.hook,"provider")==provider && provider.recipient!=null && field(f.hook,"providerWatch")==provider.recipient,
                    "The hook does not hold the provider binder and its death recipient");
            f.state(CallState.ACTIVE,CallState.NONE,"I");f.scheduler.drain();
            check(provider.recipient!=null && XposedBridge.logs.stream().anyMatch(l->l.contains("WRITER_ALIVE")),"A finish that changed nothing stopped the provider watch");
            f.context.resolver.finishOutcome="DISCARDED";
            f.active("J");f.state(CallState.ACTIVE,CallState.NONE,"J");f.scheduler.drain();
            check(provider.links==1,"Each recording linked to the provider again");
            check(XposedBridge.logs.stream().noneMatch(l->l.contains("DISCARDED")),"A finish that changed its row was logged as failed");
            f.context.resolver.restart();f.scheduler.drain();
            check(f.context.resolver.watches.size()==1 && ids(f.context.resolver.watches.get(0)).equals(Set.of("rec-1")),
                    "Only the unsettled recording must be handed to a restarted provider");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishNulls=1;f.context.resolver.watchFailures=1;
            f.active("K");f.context.resolver.restart();f.scheduler.drain();
            check(f.context.resolver.watches.size()==2 && f.context.resolver.provider.recipient!=null,"A failed hand-over was not tried again");
            f.state(CallState.ACTIVE,CallState.NONE,"K");f.scheduler.drain();
            check(f.context.resolver.finishes.size()==2 && f.context.resolver.provider.recipient==null,
                    "A finish lost with its provider was not sent again, or a settled recording kept the provider link");
        }
        try(Fixture f=new Fixture()) {
            MediaRecorder.rejectedSources.addAll(List.of(1,4,7));
            f.state(CallState.CALLING,CallState.ACTIVE,"H");f.sound();f.scheduler.drain();
            check(f.context.resolver.deletions.size()==1 && "rec-1".equals(f.context.resolver.deletions.get(0).getString("recording_id"))
                    && "H".equals(f.context.resolver.deletions.get(0).getString("call_id")),"An unstarted file was deleted without naming its recording and call");
        }
    }

    /** Missed writers reach a later provider, link failures back off without new hand-overs, settled rows drop their tokens. */
    private static void handOvers() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            f.active("L");f.state(CallState.ACTIVE,CallState.NONE,"L");f.scheduler.drain();
            f.context.resolver.watchFailures=1000;f.context.resolver.restart();f.scheduler.drain();
            int failed=f.context.resolver.watches.size();
            f.context.resolver.watchFailures=0;
            f.active("M");
            List<Bundle> watches=f.context.resolver.watches;
            check(watches.size()>failed && ids(watches.get(watches.size()-1)).contains("rec-1"),
                    "A later working provider was not handed the writer an earlier hand-over missed");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            f.active("N");f.state(CallState.ACTIVE,CallState.NONE,"N");f.scheduler.drain();
            f.context.resolver.restart();Binder next=f.context.resolver.provider;next.linkFailures=8;
            long start=f.scheduler.time;f.scheduler.drain();
            check(f.context.resolver.watches.size()==1 && next.links==9 && next.recipient!=null,
                    "Provider link failures sent the writers again, or the link was not tried again");
            check(f.scheduler.time-start>=TimeUnit.SECONDS.toNanos(60),"Provider link failures were tried again without backing off");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            for(int i=0;i<100;i++) {
                f.active("U"+i);f.state(CallState.ACTIVE,CallState.NONE,"U"+i);f.scheduler.drain();
                // The provider's sweep settles every other row meanwhile.
                if(i%2==0)f.context.resolver.settledRows.add("rec-"+(i+1));
            }
            Map<?,?> unsettled=(Map<?,?>)field(f.hook,"unsettled");
            int before=f.context.resolver.watches.size(),held=unsettled.size();
            int sent=f.context.resolver.watches.stream().mapToInt(w->ids(w).size()).sum();
            // Each reconcile waits for as many new recordings as half the writers it sends: at most 2 per recording.
            check(sent<=200 && held<100,"Unsettled writers were never reconciled, or each recording asked again: sent "+sent+", held "+held);
            for(int i=1;i<=100;i++)f.context.resolver.settledRows.add("rec-"+i);
            f.context.resolver.restart();f.scheduler.drain();
            List<Bundle> after=f.context.resolver.watches.subList(before,f.context.resolver.watches.size());
            check(after.stream().mapToInt(w->ids(w).size()).sum()==held && after.stream().allMatch(w->ids(w).size()<=32),
                    "A restarted provider was not handed every unsettled writer in batches of at most 32");
            check(unsettled.isEmpty() && f.context.resolver.provider.recipient==null,"Tokens of rows the provider settled were kept");
            int calls=f.context.resolver.watches.size();
            f.context.resolver.restart();f.scheduler.drain();
            check(f.context.resolver.watches.size()==calls,"Dropped writers were handed over again");
        }
    }

    /** Review 2 of #279: done only against the provider that answered; rows it cannot judge keep their tokens; batches stay small. */
    private static void reconciliation() throws Throwable {
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            for(String call:List.of("P","Q")){f.active(call);f.state(CallState.ACTIVE,CallState.NONE,call);f.scheduler.drain();}
            // The replacement provider answers for rec-1 only and its link fails; during the retry the provider changes again.
            f.context.resolver.unanswered.add("rec-2");
            f.context.resolver.onWatch=w->{if(f.context.resolver.watches.size()==2){f.context.resolver.unanswered.clear();f.context.resolver.restart();}};
            f.context.resolver.restart();f.context.resolver.provider.linkFailures=1;f.scheduler.drain();
            Map<?,?> watchedBy=(Map<?,?>)field(f.hook,"watchedBy");
            check(watchedBy.size()==2 && watchedBy.values().stream().allMatch(p->p==f.context.resolver.provider) && f.context.resolver.provider.recipient!=null,
                    "A writer left out of a partial retry stayed with a dead provider");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="ERROR";
            f.active("R");f.state(CallState.ACTIVE,CallState.NONE,"R");f.scheduler.drain();
            // The provider cannot judge rec-1 yet, as when its boot id is unreadable: retried with backoff, never dropped.
            f.context.resolver.unanswered.add("rec-1");f.context.resolver.restart();f.scheduler.drain();
            Map<?,?> unsettled=(Map<?,?>)field(f.hook,"unsettled");
            check(unsettled.containsKey("rec-1") && f.context.resolver.watches.size()==9,"A row the provider could not judge lost its token, or was retried without bound");
            f.context.resolver.unanswered.clear();f.context.resolver.refusedRows.add("rec-1");f.context.resolver.finishOutcome="NOT_OWNED";
            f.active("S");f.scheduler.drain();
            check(!unsettled.containsKey("rec-1"),"A token the provider refused was kept");
            f.state(CallState.ACTIVE,CallState.NONE,"S");f.scheduler.drain();
            check(unsettled.isEmpty(),"A finish the provider refused kept its token");
        }
        try(Fixture f=new Fixture()) {
            f.context.resolver.finishOutcome="WRITER_ALIVE";
            for(int i=0;i<70;i++){f.active("B"+i);f.state(CallState.ACTIVE,CallState.NONE,"B"+i);f.scheduler.drain();}
            int before=f.context.resolver.watches.size();long start=f.scheduler.time;
            f.context.resolver.restart();f.scheduler.drain();
            List<Bundle> sent=f.context.resolver.watches.subList(before,f.context.resolver.watches.size());
            Map<?,?> watchedBy=(Map<?,?>)field(f.hook,"watchedBy");
            check(sent.size()==3 && sent.stream().allMatch(w->ids(w).size()<=32) && watchedBy.size()==70
                    && watchedBy.values().stream().allMatch(p->p==f.context.resolver.provider),"70 writers were not all handed over in batches of at most 32");
            check(f.scheduler.time==start,"A fully answered batch waited for a retry before the next one");
        }
    }

    private static Set<String> ids(Bundle watch) {return watch.getBundle("writers").keySet();}

    private static boolean reported(Bundle finish,boolean stopped,boolean released,boolean closed) {
        return Boolean.valueOf(stopped).equals(finish.values.get("stopped")) && Boolean.valueOf(released).equals(finish.values.get("released"))
                && Boolean.valueOf(closed).equals(finish.values.get("closed"));
    }

    private static Object field(CallRecordingHook hook,String name) throws Exception {Field field=CallRecordingHook.class.getDeclaredField(name);field.setAccessible(true);return field.get(hook);}

    private static void boundedWork() throws Throwable {
        try(Fixture f=new Fixture()) {
            for(int i=0;i<10000;i++)f.state(CallState.CALLING,CallState.ACTIVE,"A");
            check(f.scheduler.tasks.size()==1,"Repeated active events accumulated or postponed work");
            for(int i=0;i<10000;i++)f.sound();
            check(f.scheduler.tasks.size()==1,"Repeated sound-port events accumulated starts");
            f.scheduler.drain();check(f.context.resolver.creates==1,"Repeated events allocated more than one output");
            for(int i=0;i<10000;i++)f.state(CallState.CALLING,CallState.ACTIVE,"A");
            check(f.scheduler.tasks.isEmpty(),"An active recorder queued redundant starts");
            for(int i=0;i<10000;i++)f.stateOnly(f.host,CallState.ACTIVE,new CallInfo("A",CallState.NONE));
            check(f.scheduler.tasks.size()==1,"Terminal callbacks accumulated cleanup work");
            f.scheduler.drain();check(!f.recording(),"Bounded cleanup did not stop recording");
        }
        try(Fixture f=new Fixture()) {
            for(int i=0;i<10000;i++)f.state(CallState.CALLING,CallState.ACTIVE,"C"+i);
            check(f.scheduler.tasks.size()==1,"Successive pending sessions retained cancelled starts");
            f.scheduler.drain();check(f.context.resolver.creates==1,"Superseded pending calls allocated outputs");
        }
        try(Fixture f=new Fixture()) {
            f.active("original");
            for(int i=0;i<10000;i++)f.state(CallState.CALLING,CallState.ACTIVE,"replacement"+i);
            check(f.scheduler.tasks.size()==2,"Replacement calls accumulated more than one stop and one start");
            f.scheduler.drain();check(f.context.resolver.creates==2,"Superseded replacements allocated outputs");
        }
        Context context=new Context();Preferences preferences=new Preferences();
        CallRecordingHook hook=new CallRecordingHook(context,Fixture.class.getClassLoader(),preferences);
        Field field=CallRecordingHook.class.getDeclaredField("worker");field.setAccessible(true);
        Object value=field.get(hook);
        check(value instanceof ScheduledThreadPoolExecutor && ((ScheduledThreadPoolExecutor)value).getRemoveOnCancelPolicy(),
                "Production executor does not remove cancelled delayed tasks");
        ((ScheduledExecutorService)value).shutdownNow();
    }

    public static void main(String[] args) throws Throwable {
        String scenario=args.length==0?"all":args[0];
        switch(scenario) {
            case "rejected-contract":
                try(Fixture ignored=new Fixture()) { throw new AssertionError("Incompatible host contract was accepted"); }
                catch(IllegalStateException expected) {
                    check(expected.getCause() instanceof ReflectiveOperationException,"Unexpected contract rejection");
                    check(XposedBridge.hooks.isEmpty(),"Rejected contract left partial hooks installed");
                }
                break;
            case "intermediate":intermediate();break;
            case "terminal":terminal();break;
            case "transitions":transitions();break;
            case "failures":failures();break;
            case "cancellation":cancellation();break;
            case "blocked-prepare":blockedPreparation();break;
            case "bounds":boundedWork();break;
            case "installation":installation();break;
            case "writer-evidence":writerEvidence();break;
            case "hand-overs":handOvers();break;
            case "reconciliation":reconciliation();break;
            case "all":installation();intermediate();terminal();transitions();failures();writerEvidence();handOvers();reconciliation();cancellation();blockedPreparation();boundedWork();break;
            default:throw new IllegalArgumentException(scenario);
        }
        System.out.println("PASS: "+checks+" complete-hook checks; scenario="+scenario);
        System.out.println("Explicit host/media/IPC/Xposed/scheduler doubles; no Android audio, native DexKit, LSPosed, root or device performance claim.");
    }
}
