package com.antv.smarttube.lab;
import android.app.*;import android.os.*;import android.view.*;import android.widget.*;import android.net.Uri;import java.io.*;import java.nio.file.*;import org.json.*;
import com.google.android.exoplayer2.*;import com.google.android.exoplayer2.trackselection.*;import com.google.android.exoplayer2.source.*;import com.google.android.exoplayer2.upstream.*;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab.*;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.versions.renderer.CustomOverridesRenderersFactory;
public class MusicLabPlaybackActivity extends Activity {
 SimpleExoPlayer player;Handler handler=new Handler();JSONArray rows=new JSONArray();long started;TextView status;
 public void onCreate(Bundle b){super.onCreate(b);MusicLabPrefs.setEnabled(this,true);getWindow().addFlags(128);
  android.widget.FrameLayout box=new android.widget.FrameLayout(this);SurfaceView surface=new SurfaceView(this);box.addView(surface);status=new TextView(this);status.setText("SmartTube · اختبار معالجة الصوت");box.addView(status);setContentView(box);
  player=ExoPlayerFactory.newSimpleInstance(this,new CustomOverridesRenderersFactory(this),new DefaultTrackSelector());player.setVideoSurfaceView(surface);
  player.prepare(new ProgressiveMediaSource.Factory(new DefaultDataSourceFactory(this,"ANTV-Lab")).createMediaSource(Uri.fromFile(new File(getExternalFilesDir(null),"film.mp4"))));
  started=SystemClock.elapsedRealtime();player.setPlayWhenReady(true);handler.postDelayed(tick,500);
 }
 Runnable tick=new Runnable(){public void run(){try{JSONObject r=new JSONObject();r.put("wall_ms",SystemClock.elapsedRealtime()-started);r.put("position_ms",player.getCurrentPosition());r.put("state",player.getPlaybackState());rows.put(r);status.setText(r.toString());Files.write(new File(getExternalFilesDir(null),"playback-report.json").toPath(),rows.toString(2).getBytes("UTF-8"));}catch(Exception ignored){}if(player.getPlaybackState()!=Player.STATE_ENDED)handler.postDelayed(this,500);}};
 public void onDestroy(){handler.removeCallbacksAndMessages(null);if(player!=null)player.release();super.onDestroy();}
}
