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
 * Up: mono IMA ADPCM (Python audioop layout) at a third of the player's rate, about 64 kbps (a small upload keeps
 * the round trip short on a weak line). Down: the voice as Ogg Opus, 48 kHz mono at 48 kbps, decoded on the TV with MediaCodec; if this
 * TV cannot decode Opus the reply falls back to ADPCM. After a start or seek the first reply is checked against the
 * original for a time offset (cross-fades stay clean); later windows reuse it, which keeps the TV's CPU free.
 * The server also says whether the window had music at all (X-Music), so the player can stop sending voice-only parts.
 */
public final class RemoteEngine {
    private static final String TAG = "ANTV-Remote";
    /** The wire carries every FACTOR-th sample: 16 kHz from 48 kHz (14.7 kHz from 44.1). */
    private static final int FACTOR = 3;
    private static final String MODEL = "htdemucs";
    private static volatile int sLag;
    private static volatile boolean sNoOpus;
    private final String url;
    private final String key;

    /** One answer: the voice, and whether the server heard music in the window (null when it did not say). */
    public static final class Answer {
        public final float[] voice;
        public final Boolean music;
        Answer(float[] voice, Boolean music) { this.voice = voice; this.music = music; }
    }

    private static final class Reply {
        final byte[] body;
        final Boolean music;
        Reply(byte[] body, Boolean music) { this.body = body; this.music = music; }
    }

    public RemoteEngine(Context c) throws IOException {
        Properties p = new Properties();
        try (InputStream in = c.getAssets().open("musiclab/remote.properties")) { p.load(in); }
        url = p.getProperty("url", "");
        key = p.getProperty("key", "");
        if (url.isEmpty() || key.isEmpty()) throw new IOException("remove-music server is not configured in this build");
    }

    private static long sWokenAt;

    /**
     * Wakes a sleeping server the moment playback starts or seeks, while the first window's sound is still loading:
     * the server sleeps 2 s after each request to save money, and waking it takes a few seconds. At most once per 5 s.
     */
    public static void wake(Context c) {
        synchronized (RemoteEngine.class) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - sWokenAt < 5000) return;
            sWokenAt = now;
        }
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                long t0 = System.nanoTime();
                new RemoteEngine(app).post(Adpcm.encode(new short[8000]), 16000, false);
                Log.i(TAG, "wake ms=" + (System.nanoTime() - t0) / 1000000);
            } catch (Exception e) {
                Log.w(TAG, "wake failed: " + e);
            }
        }, TAG + "-wake");
        t.setDaemon(true);
        t.start();
    }

    /** Interleaved float PCM in, same length out: the voice in every channel. */
    public Answer process(float[] original, int channels, int rate, boolean align) throws IOException {
        int frames = original.length / channels;
        float[] mono = new float[frames];
        for (int i = 0; i < frames; i++) mono[i] = mono(original, channels, i);
        int small = (frames + FACTOR - 1) / FACTOR;
        short[] down = new short[small + (small & 1)];
        for (int i = 0; i < small; i++) {
            float s = 0;
            int n = 0;
            for (int k = i * FACTOR; k < Math.min(frames, i * FACTOR + FACTOR); k++, n++) s += mono[k];
            down[i] = pcm16(s / Math.max(1, n));   // box filter, then keep one sample in FACTOR
        }
        boolean opus = !sNoOpus;
        long t0 = System.nanoTime();
        Reply answer = post(Adpcm.encode(down), rate / FACTOR, opus);
        byte[] reply = answer.body;
        long t1 = System.nanoTime();
        float[] voice;
        if (opus) {
            short[] v48;
            try {
                v48 = OggOpus.decode(reply);
            } catch (Exception e) {
                sNoOpus = true;   // this TV: ADPCM replies from now on
                throw new IOException("Opus decode failed, switching to ADPCM", e);
            }
            voice = resample(v48, 48000, rate, frames, 0f);
        } else {
            short[] v = Adpcm.decode(reply);
            if (v.length < small) throw new IOException("short reply: " + v.length + " < " + small);
            voice = resample(v, rate / (float) FACTOR, rate, frames, (FACTOR - 1) / 2f);
        }
        long t2 = System.nanoTime();
        int lag = sLag;
        if (align) sLag = lag = lag(mono, voice, rate);
        float[] out = new float[original.length];
        for (int i = 0; i < frames; i++) {
            int j = Math.max(0, Math.min(frames - 1, i + lag));
            float v = voice[j];
            if (!Float.isFinite(v)) throw new IOException("non-finite reply");
            for (int c = 0; c < channels; c++) out[i * channels + c] = v;
        }
        Log.i(TAG, "seconds=" + (frames / (float) rate) + " sent=" + down.length / 2 + "B got=" + reply.length + "B "
                + (opus ? "opus" : "adpcm") + " lag=" + lag + " music=" + answer.music + " round_trip_ms=" + (t1 - t0) / 1000000 + " decode_ms=" + (t2 - t1) / 1000000);
        return new Answer(out, answer.music);
    }

    /**
     * Linear resampling of {@code in} (at inRate) onto {@code frames} samples at outRate. {@code shift} is where the
     * first input sample sits, in output samples (the ADPCM grid holds box-filter centres, half a sample in).
     */
    private static float[] resample(short[] in, float inRate, int outRate, int frames, float shift) {
        float[] out = new float[frames];
        float step = inRate / outRate;
        for (int i = 0; i < frames; i++) {
            float pos = (i - shift) * step;
            int j = (int) Math.floor(pos);
            float f = pos - j;
            float a = in[Math.max(0, Math.min(in.length - 1, j))], b = in[Math.max(0, Math.min(in.length - 1, j + 1))];
            out[i] = (a + (b - a) * f) / 32768f;
        }
        return out;
    }

    /**
     * Offset (in samples at {@code rate}) at which the voice lines up best with the original, searched over +-10 ms on
     * the loudest second of the window. The voice is part of the mix, so the true offset gives a clear peak; a weak
     * peak (music only, silence) returns 0.
     */
    private static int lag(float[] mix, float[] voice, int rate) {
        int len = Math.min(rate, mix.length / 3), max = rate / 100;
        if (mix.length < len * 2 + 2 * max) return 0;
        int start = max, bestStart = max;
        double bestEnergy = -1;
        for (start = max; start + len + max < mix.length; start += len / 2) {
            double e = 0;
            for (int i = start; i < start + len; i += 8) e += voice[i] * voice[i];
            if (e > bestEnergy) { bestEnergy = e; bestStart = start; }
        }
        double mixEnergy = 0, voiceEnergy = 0;
        for (int i = bestStart; i < bestStart + len; i++) { mixEnergy += mix[i] * mix[i]; voiceEnergy += voice[i] * voice[i]; }
        if (mixEnergy < 1e-6 || voiceEnergy < 1e-6) return 0;
        double best = -1;
        int bestLag = 0;
        for (int d = -max; d <= max; d++) {
            double c = 0;
            for (int i = bestStart; i < bestStart + len; i += 4) c += mix[i] * voice[i + d];
            if (c > best) { best = c; bestLag = d; }
        }
        double norm = best * 4 / Math.sqrt(mixEnergy * voiceEnergy);
        return norm > 0.3 ? bestLag : 0;
    }

    private static short pcm16(float v) { return (short) Math.round(Math.max(-1f, Math.min(32767f / 32768, v)) * 32768); }

    private static float mono(float[] pcm, int channels, int frame) {
        float s = 0;
        for (int c = 0; c < channels; c++) s += pcm[frame * channels + c];
        return s / channels;
    }

    private Reply post(byte[] body, int wireRate, boolean opus) throws IOException {
        try {
            return post(body, wireRate, opus, 12000);
        } catch (java.net.SocketTimeoutException e) {
            Log.w(TAG, "no answer in 12 s, trying once more");   // a lost request on a weak line: ask again, fast
            return post(body, wireRate, opus, 12000);
        }
    }

    private Reply post(byte[] body, int wireRate, boolean opus, int readTimeout) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(url + "?fmt=adpcm&model=" + MODEL + "&rate=" + wireRate + (opus ? "&out=opus" : "")).openConnection();
        try {
            http.setConnectTimeout(8000);
            http.setReadTimeout(readTimeout);   // a sleeping server needs a few seconds to wake; the player has its own deadline
            http.setDoOutput(true);
            http.setRequestMethod("POST");
            http.setRequestProperty("X-Key", key);
            http.setRequestProperty("Connection", "close");
            http.setRequestProperty("Content-Type", "application/octet-stream");
            http.setFixedLengthStreamingMode(body.length);
            try (OutputStream o = http.getOutputStream()) { o.write(body); }
            int code = http.getResponseCode();
            if (code != 200) throw new IOException("server answered " + code);
            String timing = http.getHeaderField("X-Timing");
            if (timing != null) Log.i(TAG, "server " + timing);
            String music = http.getHeaderField("X-Music");
            try (InputStream in = http.getInputStream(); ByteArrayOutputStream b = new ByteArrayOutputStream(body.length)) {
                byte[] block = new byte[16384];
                int n;
                while ((n = in.read(block)) != -1) b.write(block, 0, n);
                return new Reply(b.toByteArray(), music == null ? null : "1".equals(music.trim()));
            }
        } finally {
            // A fresh connection every time: the server sleeps between windows and drops idle connections, and a reused
            // dead one hung a request until the read timeout.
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
