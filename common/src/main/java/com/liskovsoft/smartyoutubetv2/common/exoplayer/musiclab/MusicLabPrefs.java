package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;

import android.content.Context;

public final class MusicLabPrefs {
    private static final String FILE = "antv_music_lab";

    /** Read by the track selector: the lab plays adaptive video (quality follows the line) until a fixed quality is chosen. */
    public static volatile boolean sAutoVideo;

    private MusicLabPrefs() { }

    public static boolean isLab(Context c) { return c.getPackageName().equals("com.antv.smarttube.lab"); }

    public static boolean enabled(Context c) { return isLab(c) && c.getSharedPreferences(FILE, 0).getBoolean("enabled", false); }

    public static void setEnabled(Context c, boolean enabled) { c.getSharedPreferences(FILE, 0).edit().putBoolean("enabled", enabled).apply(); }

    public static boolean autoVideo(Context c) {
        sAutoVideo = isLab(c) && c.getSharedPreferences(FILE, 0).getBoolean("auto_video", true);
        return sAutoVideo;
    }

    public static void setAutoVideo(Context c, boolean auto) {
        c.getSharedPreferences(FILE, 0).edit().putBoolean("auto_video", auto).apply();
        sAutoVideo = auto && isLab(c);
    }
}
