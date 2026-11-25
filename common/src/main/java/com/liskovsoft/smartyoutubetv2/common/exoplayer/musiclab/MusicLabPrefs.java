package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;
import android.content.Context;
public final class MusicLabPrefs {
 public static boolean enabled(Context c) { return c.getPackageName().equals("com.antv.smarttube.lab") && c.getSharedPreferences("antv_music_lab",0).getBoolean("enabled",false); }
 public static void setEnabled(Context c,boolean enabled) { c.getSharedPreferences("antv_music_lab",0).edit().putBoolean("enabled",enabled).apply(); }
}
