package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;

import android.content.Context;
import com.google.android.exoplayer2.trackselection.AdaptiveTrackSelection;
import com.google.android.exoplayer2.upstream.DefaultBandwidthMeter;

/**
 * The lab's view of the home line. SmartTube ships with its bandwidth meter switched off, so ExoPlayer's adaptive
 * quality had nothing to go on and stayed at the top. Here every media download feeds one meter, the first guess is
 * modest (0.8 Mbps) and quality rises only after 20 s of headroom, using half of the measured speed.
 */
public final class MusicLabNet {
    private static DefaultBandwidthMeter sMeter;

    private MusicLabNet() { }

    public static synchronized DefaultBandwidthMeter meter(Context c) {
        if (sMeter == null) {
            sMeter = new DefaultBandwidthMeter.Builder(c.getApplicationContext()).setInitialBitrateEstimate(800_000).build();
        }
        return sMeter;
    }

    @SuppressWarnings("deprecation")
    public static AdaptiveTrackSelection.Factory adaptiveFactory(Context c) {
        return new AdaptiveTrackSelection.Factory(meter(c), 20_000, 25_000, 25_000, 0.5f);
    }
}
