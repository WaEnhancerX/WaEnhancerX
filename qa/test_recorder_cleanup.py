"""Execute unmodified production recorder cleanup bodies with explicit media/IPC doubles."""
from pathlib import Path
import argparse,hashlib,json,subprocess,re
p=argparse.ArgumentParser();p.add_argument('--root',type=Path,default=Path(__file__).resolve().parents[1]);p.add_argument('--out',type=Path,default=Path(__import__('tempfile').mkdtemp(prefix='waex-recorder-')));a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
s=a.root/'app/src/main/java/com/waenhancer/xposed/features/media/CallRecordingHook.java';text=s.read_text()
def method(marker):
 start=text.index(marker);opening=text.index('{',start);depth=0
 for i in range(opening,len(text)):
  depth+=(text[i]=='{')-(text[i]=='}')
  if not depth:return text[start:i+1]
 raise ValueError(marker)
parts=[method(x) for x in ['private synchronized void stopRecorder(', 'private void releaseRecorder(', 'private void closeDestination(']]
program=r'''
import java.util.concurrent.atomic.AtomicBoolean;
import android.content.Context;
import android.os.Bundle;
import com.waenhancer.xposed.bridge.client.HookProviderIpc;
import com.waenhancer.xposed.utils.HookErrors;
public class RecorderCleanupProbe {
 static final String TAG="[probe]", BRIDGE_URI="fixture";
 final AtomicBoolean recording=new AtomicBoolean(false);
 MediaRecorder recorder; ParcelFileDescriptor destination;
 String outputPath,outputName,outputCallId,outputRecordingId; java.util.Map<String,Object> unsettled=new java.util.HashMap<>(),watchedBy=new java.util.HashMap<>(); void unwatchProvider(){} Context context=new Context();
 static class MediaRecorder {
  boolean throwsOnStop,throwsOnRelease;int stops,releases,resets;
  void stop(){stops++;if(throwsOnStop)throw new RuntimeException("controlled stop failure");}
  void reset(){resets++;}void release(){releases++;if(throwsOnRelease)throw new IllegalStateException("release failed");}
 }
 static class ParcelFileDescriptor {int closes;void close(){closes++;}}
 static class XposedBridge {static void log(String s){}}
 BODY
 static RecorderCleanupProbe fixture(boolean stopFails){
  RecorderCleanupProbe p=new RecorderCleanupProbe();p.recording.set(true);p.recorder=new MediaRecorder();p.recorder.throwsOnStop=stopFails;p.destination=new ParcelFileDescriptor();p.outputPath="fixture/call.m4a";p.outputName="call.m4a";p.outputCallId="fixture-call";p.outputRecordingId="fixture-recording";return p;
 }
 public static void main(String[] args){
  for(boolean failure:new boolean[]{false,true}){
   RecorderCleanupProbe p=fixture(failure);MediaRecorder r=p.recorder;ParcelFileDescriptor fd=p.destination;
   p.stopRecorder("probe");
   System.out.println("OBSERVATION|stop_throws="+failure+"|stop_calls="+r.stops+"|release_calls="+r.releases+"|descriptor_closes="+fd.closes+"|invalid_file_deletes="+p.context.deletes+"|recorder_reference_cleared="+(p.recorder==null));
   if(r.stops!=1||fd.closes!=1||p.recording.get())throw new AssertionError("bad fixture");
   if(r.releases!=1)throw new AssertionError("release omitted on stop failure");
   if(!failure && r.releases!=1)throw new AssertionError("success control failed");
   if(p.context.deletes!=0)throw new AssertionError("a stopped recording was deleted; the provider judges its content");
   if(p.context.acquires!=p.context.closes || p.context.acquires!=1)throw new AssertionError("unstable provider reference leaked");
   if(p.context.finishes!=1||!Boolean.valueOf(!failure).equals(p.context.success))
    throw new AssertionError("recording completion notification omitted or incorrect");
  }
  for(int i=0;i<2000;i++){
   RecorderCleanupProbe x=fixture(i%2==0);MediaRecorder rr=x.recorder;rr.throwsOnRelease=i%3==0;ParcelFileDescriptor dd=x.destination;
   x.stopRecorder("cycle");x.stopRecorder("duplicate");
   if(rr.releases!=1||rr.stops!=1||dd.closes!=1||x.recorder!=null||x.destination!=null||x.context.finishes!=1)throw new AssertionError("cleanup cycle "+i);
  }
  RecorderCleanupProbe direct=fixture(false);MediaRecorder r=direct.recorder;direct.releaseRecorder(false);if(r.releases!=1||r.resets!=1)throw new AssertionError("release helper control failed");
  RecorderCleanupProbe inactive=fixture(false);r=inactive.recorder;inactive.recording.set(false);inactive.stopRecorder("inactive");if(r.stops!=0||r.releases!=0)throw new AssertionError("inactive control failed");
  System.out.println("COMPILE_OK; PASS: cleanup, once-only completion metadata, stop/release failure, success/helper/inactive controls and 2000 repeated cycles. No microphone, Android media server, root or real recording.");
 }
}
'''.replace('BODY','\n'.join(parts))
platform={
 'androidx/annotation/NonNull.java':'package androidx.annotation; public @interface NonNull {}',
 'androidx/annotation/VisibleForTesting.java':'package androidx.annotation; public @interface VisibleForTesting {}',
 'android/net/Uri.java':'package android.net; public class Uri {public static Uri parse(String s){return new Uri();}}',
 'android/os/RemoteException.java':'package android.os; public class RemoteException extends Exception {}',
 'android/os/Bundle.java':'''package android.os; public class Bundle {
  public final java.util.Map<String,Object> values=new java.util.HashMap<>();
  public void putString(String k,String v){values.put(k,v);}public void putLong(String k,long v){values.put(k,v);}
  public void putBoolean(String k,boolean v){values.put(k,v);}
  public boolean getBoolean(String k){return Boolean.TRUE.equals(values.get(k));}public String getString(String k){return (String)values.get(k);}
 }''',
 'android/content/Context.java':'''package android.content; import android.os.*;import android.net.Uri;
 public class Context {
  public int deletes,finishes,acquires,closes;public Boolean success;
  public Context getContentResolver(){return this;}
  public ContentProviderClient acquireUnstableContentProviderClient(Uri uri){acquires++;return new ContentProviderClient(this);}
  public Bundle call(String op,String arg,Bundle b){
   if("delete_call_recording".equals(op)){deletes++;return null;}
   if("finish_call_recording".equals(op)){
    if(!"fixture-call".equals(b.values.get("call_id")) || !"fixture-recording".equals(b.values.get("recording_id")) || !(b.values.get("ended_at") instanceof Long))
     throw new AssertionError("Invalid recording completion metadata");
    finishes++;success=(Boolean)b.values.get("successful");Bundle r=new Bundle();r.putString("outcome","COMPLETED");r.putBoolean("row_changed",true);return r;
   }
   throw new AssertionError("Unexpected recorder IPC: "+op);
  }
 }''',
 'android/content/ContentProviderClient.java':'''package android.content; import android.os.*;
 public class ContentProviderClient implements AutoCloseable {
  private final Context owner; private boolean closed;
  public ContentProviderClient(Context c){owner=c;}
  public Bundle call(String method,String arg,Bundle b)throws RemoteException{
   if(closed)throw new AssertionError("Provider used after close");return owner.call(method,arg,b);
  }
  public void close(){if(closed)throw new AssertionError("Provider closed twice");closed=true;owner.closes++;}
 }''',
 'de/robv/android/xposed/XposedBridge.java':'package de.robv.android.xposed; public class XposedBridge {public static void log(String s){System.err.println("[QA diagnostic sink] "+s);}}',
}
java_sources=[a.out/'RecorderCleanupProbe.java',
 a.root/'app/src/main/java/com/waenhancer/xposed/bridge/client/HookProviderIpc.java',
 a.root/'app/src/main/java/com/waenhancer/xposed/utils/HookErrors.java']
for name,content in platform.items():
 target=a.out/'platform'/name;target.parent.mkdir(parents=True,exist_ok=True);target.write_text(content);java_sources.append(target)
(a.out/'RecorderCleanupProbe.java').write_text(program)
with (a.out/'compile.log').open('w') as f:r=subprocess.run(['javac','--release','17','-d',str(a.out),*map(str,java_sources)],stdout=f,stderr=subprocess.STDOUT,timeout=30)
if r.returncode:print((a.out/'compile.log').read_text())
r.check_returncode()
print("COMPILE_OK", flush=True)
with (a.out/'behavior.log').open('w') as f:r=subprocess.run(['java','-cp',str(a.out),'RecorderCleanupProbe'],stdout=f,stderr=subprocess.STDOUT,timeout=30)
print((a.out/'behavior.log').read_text());r.check_returncode()
(a.out/'source-identity.json').write_text(json.dumps({'path':str(s.relative_to(a.root)),'sha256':hashlib.sha256(s.read_bytes()).hexdigest(),'dependencies':{str(p.relative_to(a.root)):hashlib.sha256(p.read_bytes()).hexdigest() for p in java_sources if p.is_relative_to(a.root)},'extracted_methods':['stopRecorder','releaseRecorder','closeDestination'],'limitations':'Exact method bodies; field environment, MediaRecorder, Context/IPC and file descriptor are explicit doubles; no Android cleanup or microphone observation.'},indent=2))
