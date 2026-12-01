package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;
import android.content.Context;
import android.os.*;
import android.widget.Toast;
import android.util.Log;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioProcessor;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
/** Bounded asynchronous PCM processor. AudioTrack remains the media clock.
 * Each 12 s window goes to the remove-music server (RemoteEngine); 10 s of it is played and the last 2 s cross-fade into the next window. */
public final class MusicAudioProcessor implements AudioProcessor {
 private final Context context;
 private final ExecutorService worker=new ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,new LinkedBlockingQueue<>(),r->{Thread t=new Thread(r,"ANTV-Remote");t.setDaemon(true);return t;});
 private RemoteEngine engine; // Only touched by worker.
 private static final int WINDOW_S=12,HOP_S=10;
 private int rate,channels,chunk,hop,used,generation,pendingRate,pendingChannels,pendingEncoding;private float[] pending,previousTail;
 private boolean ended,running,failed,active,primed;
 private final ArrayDeque<ByteBuffer> ready=new ArrayDeque<>();
 public MusicAudioProcessor(Context c){context=c.getApplicationContext();}
 public synchronized boolean configure(int sampleRate,int channelCount,int encoding) {
  boolean changed=pendingRate!=sampleRate||pendingChannels!=channelCount||pendingEncoding!=encoding;
  pendingRate=sampleRate;pendingChannels=channelCount;pendingEncoding=encoding;
  active=encoding==C.ENCODING_PCM_16BIT&&channelCount>=1&&channelCount<=2&&sampleRate>=16000&&sampleRate<=96000;
  if(!active)notice("صيغة الصوت غير مدعومة في التجربة؛ سيبقى الصوت الأصلي");
  return changed;
 }
 public synchronized boolean isActive(){return active;}
 public synchronized int getOutputChannelCount(){return pendingChannels;}
 public int getOutputEncoding(){return C.ENCODING_PCM_16BIT;}
 public synchronized int getOutputSampleRateHz(){return pendingRate;}
 public synchronized void queueInput(ByteBuffer input){
  int count=Math.min(input.remaining()/2,pending.length-used);count-=count%channels;
  for(int i=0;i<count;i++){int lo=input.get()&255;int hi=input.get();pending[used++]=(short)(lo|(hi<<8))/32768f;}
  schedule();
 }
 public synchronized void queueEndOfStream(){ended=true;schedule();}
 public synchronized ByteBuffer getOutput(){if(!primed&&(ready.size()>=1||ended))primed=true;ByteBuffer out=primed?ready.pollFirst():null;schedule();return out==null?EMPTY_BUFFER:out;}
 public synchronized boolean isEnded(){return ended&&!running&&used==0&&ready.isEmpty();}
 public synchronized void flush(){
  generation++;used=0;ended=false;primed=false;ready.clear();previousTail=null;failed=false;
  if(pendingRate>0&&pendingChannels>0){rate=pendingRate;channels=pendingChannels;chunk=rate*WINDOW_S*channels;hop=rate*HOP_S*channels;if(pending==null||pending.length!=chunk+hop)pending=new float[chunk+hop];}
 }
 public synchronized void reset(){flush();active=false;pendingRate=0;pendingChannels=0;pendingEncoding=0;worker.execute(()->engine=null);}
 private synchronized void schedule(){
  if(running||ready.size()>=3||used==0||(!ended&&used<chunk))return;
  final int token=generation,n=Math.min(used,chunk),emit=Math.min(used,hop),ch=channels,sr=rate;
  final float[] input=Arrays.copyOf(pending,chunk),tail=previousTail;final boolean bypass=failed;
  running=true;
  worker.execute(()->{
   float[] clean=input;
   try {if(!bypass){if(engine==null)engine=new RemoteEngine(context);long start=System.nanoTime();clean=engine.process(input,ch,sr);Log.i("ANTV-Remote","window_ms="+(System.nanoTime()-start)/1000000);}}
   catch(Exception|OutOfMemoryError e){Log.e("ANTV-Remote","Keeping original audio",e);synchronized(this){if(token==generation){failed=true;notice("تعذّر الوصول لخادم إزالة الموسيقى؛ رجع الصوت الأصلي");}}}
   synchronized(this){
    running=false;
    if(token==generation){
     ByteBuffer out=ByteBuffer.allocateDirect(emit*2).order(ByteOrder.nativeOrder());
     for(int i=0;i<emit;i++){float value=clean[i];if(tail!=null&&i<tail.length){float t=(i/ch)/(float)Math.max(1,tail.length/ch-1);value=tail[i]*(1-t)+value*t;}out.putShort((short)Math.round(Math.max(-1,Math.min(32767f/32768,value))*32768));}
     out.flip();ready.addLast(out);previousTail=Arrays.copyOfRange(clean,hop,chunk);
     System.arraycopy(pending,emit,pending,0,used-emit);used-=emit;
    }
    schedule();
   }
  });
 }
 private void notice(String s){new Handler(Looper.getMainLooper()).post(()->Toast.makeText(context,s,Toast.LENGTH_LONG).show());}
}
