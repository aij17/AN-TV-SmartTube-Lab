package com.antv.smarttube.lab;
import android.app.*;import android.os.*;import android.widget.*;import java.io.*;import java.nio.*;import java.nio.file.*;import org.json.*;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab.*;
public class MusicLabProbeActivity extends Activity {
 public void onCreate(Bundle b){super.onCreate(b);TextView v=new TextView(this);v.setText("اختبار معالجة محلي — لا يتغير صوت الجهاز");setContentView(v);getWindow().addFlags(128);new Thread(()->{JSONObject report=new JSONObject();try{
  File dir=getExternalFilesDir(null);byte[] pcm=Files.readAllBytes(new File(dir,"input.pcm").toPath());
  MusicAudioProcessor p=new MusicAudioProcessor(this);p.configure(44100,1,2);p.flush();ByteBuffer in=ByteBuffer.allocateDirect(pcm.length).order(ByteOrder.nativeOrder());in.put(pcm).flip();ByteArrayOutputStream out=new ByteArrayOutputStream();
  long started=System.nanoTime();boolean eos=false;while(!p.isEnded()){
   if(in.hasRemaining())p.queueInput(in);else if(!eos){p.queueEndOfStream();eos=true;}
   ByteBuffer buf=p.getOutput();byte[] bytes=new byte[buf.remaining()];buf.get(bytes);out.write(bytes);
   if((System.nanoTime()-started)>120000000000L)throw new IOException("timeout");Thread.sleep(1);
  }
  byte[] result=out.toByteArray();Files.write(new File(dir,"output.pcm").toPath(),result);
  report.put("seconds",(System.nanoTime()-started)/1e9);report.put("input_bytes",pcm.length);report.put("output_bytes",result.length);report.put("length_equal",pcm.length==result.length);p.reset();
  report.put("status",pcm.length==result.length?"pass":"fail");
 }catch(Throwable e){try{report.put("error",e.toString());}catch(Exception ignored){}}try{Files.write(new File(getExternalFilesDir(null),"pipeline-report.json").toPath(),report.toString(2).getBytes("UTF-8"));}catch(Exception ignored){}runOnUiThread(()->v.setText(report.toString()));}).start();}
}
