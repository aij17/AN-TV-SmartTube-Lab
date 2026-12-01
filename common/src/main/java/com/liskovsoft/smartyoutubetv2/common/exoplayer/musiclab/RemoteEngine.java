package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;

import android.content.Context;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Properties;

/**
 * Worker-thread only. Sends one window of audio to the remove-music server and returns the voice track.
 * Wire format both ways: mono IMA ADPCM (Python audioop layout, high nibble first, state starts at 0/0) at a third of the
 * player's sample rate, about 64 kbps each way, so it fits beside the video on a slow home line.
 * No codec priming delay, so the returned window lines up sample for sample with what was sent.
 */
public final class RemoteEngine {
    private static final String TAG = "ANTV-Remote";
    private final String url;
    private final String key;

    public RemoteEngine(Context c) throws IOException {
        Properties p = new Properties();
        try (InputStream in = c.getAssets().open("musiclab/remote.properties")) { p.load(in); }
        url = p.getProperty("url", "");
        key = p.getProperty("key", "");
        if (url.isEmpty() || key.isEmpty()) throw new IOException("remove-music server is not configured in this build");
    }

    /** The wire carries every FACTOR-th sample: 16 kHz from 48 kHz (14.7 kHz from 44.1), about 64 kbps each way. */
    private static final int FACTOR = 3;
    private static long sWarmedAt;

    /** Wakes the server while the video is still loading, so the first window does not pay the ~20 s cold start. */
    public static void warmUp(Context c) {
        synchronized (RemoteEngine.class) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (sWarmedAt != 0 && now - sWarmedAt < 90000) return;
            sWarmedAt = now;
        }
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                long t0 = System.nanoTime();
                new RemoteEngine(app).post(Adpcm.encode(new short[8000]), 16000);
                Log.i(TAG, "warm-up ms=" + (System.nanoTime() - t0) / 1000000);
            } catch (Exception e) {
                Log.w(TAG, "warm-up failed: " + e);
            }
        }, TAG + "-warm");
        t.setDaemon(true);
        t.start();
    }

    /** Interleaved float PCM in, same length out: the voice in every channel. */
    public float[] process(float[] original, int channels, int rate) throws IOException {
        int frames = original.length / channels;
        int small = (frames + FACTOR - 1) / FACTOR;
        short[] down = new short[small + (small & 1)];
        for (int i = 0; i < small; i++) {
            float s = 0;
            int n = 0;
            for (int k = i * FACTOR; k < Math.min(frames, i * FACTOR + FACTOR); k++, n++) s += mono(original, channels, k);
            float v = s / Math.max(1, n);   // box filter, then keep one sample in FACTOR
            down[i] = (short) Math.round(Math.max(-1f, Math.min(32767f / 32768, v)) * 32768);
        }
        long t0 = System.nanoTime();
        byte[] reply = post(Adpcm.encode(down), rate / FACTOR);
        long t1 = System.nanoTime();
        short[] voice = Adpcm.decode(reply);
        if (voice.length < small) throw new IOException("short reply: " + voice.length + " < " + small);
        float[] out = new float[original.length];
        for (int i = 0; i < frames; i++) {
            // sample i sits at (i - (FACTOR-1)/2) / FACTOR on the small grid: interpolate between its neighbours
            float pos = (i - (FACTOR - 1) / 2f) / FACTOR;
            int j = (int) Math.floor(pos);
            float f = pos - j;
            float a = voice[Math.max(0, Math.min(small - 1, j))], b = voice[Math.max(0, Math.min(small - 1, j + 1))];
            float v = (a + (b - a) * f) / 32768f;
            if (!Float.isFinite(v)) throw new IOException("non-finite reply");
            for (int c = 0; c < channels; c++) out[i * channels + c] = v;
        }
        Log.i(TAG, "seconds=" + (frames / (float) rate) + " sent=" + down.length / 2 + "B round_trip_ms=" + (t1 - t0) / 1000000);
        return out;
    }

    private static float mono(float[] pcm, int channels, int frame) {
        float s = 0;
        for (int c = 0; c < channels; c++) s += pcm[frame * channels + c];
        return s / channels;
    }

    private byte[] post(byte[] body, int wireRate) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(url + "?fmt=adpcm&rate=" + wireRate).openConnection();
        try {
            http.setConnectTimeout(8000);
            http.setReadTimeout(25000);   // a cold server needs about 20 s; later windows have their own deadline
            http.setDoOutput(true);
            http.setRequestMethod("POST");
            http.setRequestProperty("X-Key", key);
            http.setRequestProperty("Content-Type", "application/octet-stream");
            http.setFixedLengthStreamingMode(body.length);
            try (OutputStream o = http.getOutputStream()) { o.write(body); }
            int code = http.getResponseCode();
            if (code != 200) throw new IOException("server answered " + code);
            String timing = http.getHeaderField("X-Timing");
            if (timing != null) Log.i(TAG, "server " + timing);
            try (InputStream in = http.getInputStream(); ByteArrayOutputStream b = new ByteArrayOutputStream(body.length)) {
                byte[] block = new byte[16384];
                int n;
                while ((n = in.read(block)) != -1) b.write(block, 0, n);
                return b.toByteArray();
            }
        } finally {
            http.disconnect();
        }
    }

    /** IMA/DVI ADPCM exactly as CPython's audioop.lin2adpcm / adpcm2lin with state None. */
    static final class Adpcm {
        private static final int[] INDEX = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
        private static final int[] STEP = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
            107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724,
            796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026,
            4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500,
            20350, 22385, 24623, 27086, 29794, 32767};

        /** Even number of samples in, samples/2 bytes out. */
        static byte[] encode(short[] pcm) {
            byte[] out = new byte[pcm.length / 2];
            int valpred = 0, index = 0, o = 0, outputbuffer = 0;
            boolean bufferstep = true;
            for (int i = 0; i < out.length * 2; i++) {
                int step = STEP[index];
                int diff = pcm[i] - valpred;
                int sign = diff < 0 ? 8 : 0;
                if (sign != 0) diff = -diff;
                int delta = 0, vpdiff = step >> 3;
                if (diff >= step) { delta = 4; diff -= step; vpdiff += step; }
                step >>= 1;
                if (diff >= step) { delta |= 2; diff -= step; vpdiff += step; }
                step >>= 1;
                if (diff >= step) { delta |= 1; vpdiff += step; }
                valpred += sign != 0 ? -vpdiff : vpdiff;
                if (valpred > 32767) valpred = 32767; else if (valpred < -32768) valpred = -32768;
                delta |= sign;
                index += INDEX[delta];
                if (index < 0) index = 0; else if (index > 88) index = 88;
                if (bufferstep) outputbuffer = (delta << 4) & 0xf0;
                else out[o++] = (byte) ((delta & 0x0f) | outputbuffer);
                bufferstep = !bufferstep;
            }
            return out;
        }

        static short[] decode(byte[] in) {
            short[] out = new short[in.length * 2];
            int valpred = 0, index = 0, step = STEP[0], inputbuffer = 0, p = 0;
            boolean bufferstep = false;
            for (int i = 0; i < out.length; i++) {
                int delta;
                if (bufferstep) delta = inputbuffer & 0xf;
                else { inputbuffer = in[p++] & 0xff; delta = (inputbuffer >> 4) & 0xf; }
                bufferstep = !bufferstep;
                index += INDEX[delta];
                if (index < 0) index = 0; else if (index > 88) index = 88;
                int sign = delta & 8;
                delta &= 7;
                int vpdiff = step >> 3;
                if ((delta & 4) != 0) vpdiff += step;
                if ((delta & 2) != 0) vpdiff += step >> 1;
                if ((delta & 1) != 0) vpdiff += step >> 2;
                valpred += sign != 0 ? -vpdiff : vpdiff;
                if (valpred > 32767) valpred = 32767; else if (valpred < -32768) valpred = -32768;
                step = STEP[index];
                out[i] = (short) valpred;
            }
            return out;
        }
    }
}
