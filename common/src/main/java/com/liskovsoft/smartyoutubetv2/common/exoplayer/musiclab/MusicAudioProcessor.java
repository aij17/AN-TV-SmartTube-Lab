package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.audio.AudioProcessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Remove-music audio processor. AudioTrack stays the media clock.
 * Each 12 s window goes to the server (RemoteEngine); 10 s of the answer is played and its last 2 s cross-fade into the
 * next window. Playback never waits long on the network: if a window's answer is late (DEADLINE_MS, longer for the very
 * first window while the server wakes up) that window plays with its original sound, and after a failure the next
 * window is skipped too, so a weak line is not loaded with requests that cannot arrive in time.
 */
public final class MusicAudioProcessor implements AudioProcessor {
    private static final String TAG = "ANTV-Remote";
    private static final int WINDOW_S = 12, HOP_S = 10;
    private static final long DEADLINE_MS = 6000, FIRST_DEADLINE_MS = 25000;

    private final Context context;
    private final ExecutorService worker = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, TAG);
        t.setDaemon(true);
        return t;
    });
    private RemoteEngine engine; // worker thread only

    private int rate, channels, chunk, hop, used, generation, pendingRate, pendingChannels, pendingEncoding, skip;
    private float[] pending, previousTail;
    private boolean ended, running, active, primed, warned, anyProcessed;
    private long waitingSince;
    private final ArrayDeque<ByteBuffer> ready = new ArrayDeque<>();

    public MusicAudioProcessor(Context c) { context = c.getApplicationContext(); }

    @Override public synchronized boolean configure(int sampleRate, int channelCount, int encoding) {
        boolean changed = pendingRate != sampleRate || pendingChannels != channelCount || pendingEncoding != encoding;
        pendingRate = sampleRate;
        pendingChannels = channelCount;
        pendingEncoding = encoding;
        active = encoding == C.ENCODING_PCM_16BIT && channelCount >= 1 && channelCount <= 2 && sampleRate >= 16000 && sampleRate <= 96000;
        if (active) RemoteEngine.warmUp(context);
        else notice("صيغة الصوت غير مدعومة في التجربة؛ سيبقى الصوت الأصلي");
        return changed;
    }

    @Override public synchronized boolean isActive() { return active; }
    @Override public synchronized int getOutputChannelCount() { return pendingChannels; }
    @Override public int getOutputEncoding() { return C.ENCODING_PCM_16BIT; }
    @Override public synchronized int getOutputSampleRateHz() { return pendingRate; }

    @Override public synchronized void queueInput(ByteBuffer input) {
        int count = Math.min(input.remaining() / 2, pending.length - used);
        count -= count % channels;
        for (int i = 0; i < count; i++) {
            int lo = input.get() & 255, hi = input.get();
            pending[used++] = (short) (lo | (hi << 8)) / 32768f;
        }
        schedule();
    }

    @Override public synchronized void queueEndOfStream() { ended = true; schedule(); }

    @Override public synchronized ByteBuffer getOutput() {
        if (!primed && (!ready.isEmpty() || ended)) primed = true;
        ByteBuffer out = ready.pollFirst();
        if (out == null && used > 0) {
            long now = SystemClock.elapsedRealtime();
            if (waitingSince == 0) waitingSince = now;
            else if (now - waitingSince > (anyProcessed ? DEADLINE_MS : FIRST_DEADLINE_MS) && (used >= hop || ended)) {
                // The answer is late: play this window as it is and drop the answer when it comes.
                Log.w(TAG, "answer late, original sound for this window");
                generation++;
                emit(pending, null);
                out = ready.pollFirst();
                primed = true;
            }
        }
        if (out != null) waitingSince = 0;
        schedule();
        return out == null ? EMPTY_BUFFER : out;
    }

    @Override public synchronized boolean isEnded() { return ended && !running && used == 0 && ready.isEmpty(); }

    @Override public synchronized void flush() {
        generation++;
        used = 0;
        ended = false;
        primed = false;
        ready.clear();
        previousTail = null;
        skip = 0;
        waitingSince = 0;
        if (pendingRate > 0 && pendingChannels > 0) {
            rate = pendingRate;
            channels = pendingChannels;
            chunk = rate * WINDOW_S * channels;
            hop = rate * HOP_S * channels;
            if (pending == null || pending.length != chunk + hop) pending = new float[chunk + hop];
        }
    }

    @Override public synchronized void reset() {
        flush();
        active = false;
        pendingRate = 0;
        pendingChannels = 0;
        pendingEncoding = 0;
        worker.execute(() -> engine = null);
    }

    /** Appends the first hop of {@code clean} (cross-faded with the last window's tail) and slides the input along. */
    private void emit(float[] clean, float[] cleanTail) {
        int emit = Math.min(used, hop), ch = channels;
        float[] tail = previousTail;
        ByteBuffer out = ByteBuffer.allocateDirect(emit * 2).order(ByteOrder.nativeOrder());
        for (int i = 0; i < emit; i++) {
            float value = clean[i];
            if (tail != null && i < tail.length) {
                float t = (i / ch) / (float) Math.max(1, tail.length / ch - 1);
                value = tail[i] * (1 - t) + value * t;
            }
            out.putShort((short) Math.round(Math.max(-1, Math.min(32767f / 32768, value)) * 32768));
        }
        out.flip();
        ready.addLast(out);
        previousTail = cleanTail != null ? cleanTail : used >= chunk ? Arrays.copyOfRange(pending, hop, chunk) : null;
        System.arraycopy(pending, emit, pending, 0, used - emit);
        used -= emit;
    }

    private synchronized void schedule() {
        if (running || ready.size() >= 3 || used == 0 || (!ended && used < chunk)) return;
        if (skip > 0) { // just failed: keep the original sound for this window without asking the server
            skip--;
            emit(pending, null);
            return;
        }
        final int token = generation, ch = channels, sr = rate;
        final float[] input = Arrays.copyOf(pending, chunk);
        running = true;
        worker.execute(() -> {
            float[] clean = null;
            Exception error = null;
            try {
                if (engine == null) engine = new RemoteEngine(context);
                long start = System.nanoTime();
                clean = engine.process(input, ch, sr);
                Log.i(TAG, "window_ms=" + (System.nanoTime() - start) / 1000000);
            } catch (Exception | OutOfMemoryError e) {
                error = e instanceof Exception ? (Exception) e : new Exception(e);
            }
            synchronized (MusicAudioProcessor.this) {
                running = false;
                if (token == generation) {
                    if (clean != null) {
                        anyProcessed = true;
                        emit(clean, Arrays.copyOfRange(clean, hop, chunk));
                    } else {
                        Log.e(TAG, "Keeping original audio for this window", error);
                        skip = 1;
                        if (!warned) {
                            warned = true;
                            notice("الاتصال بخادم إزالة الموسيقى ضعيف؛ يُشغَّل الصوت الأصلي حتى يتحسّن");
                        }
                        emit(input, null);
                    }
                }
                schedule();
            }
        });
    }

    private void notice(String s) { new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, s, Toast.LENGTH_LONG).show()); }
}
