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
 * After a start or a seek the player waits for clean sound (up to SEEK_DEADLINE_MS) instead of playing music, and the
 * first window is short (5 s) so that wait is a couple of seconds; an answer still on its way for the old position no
 * longer holds up the new one.
 */
public final class MusicAudioProcessor implements AudioProcessor {
    private static final String TAG = "ANTV-Remote";
    private static final int WINDOW_S = 10, HOP_S = 8, FIRST_WINDOW_S = 5, FIRST_HOP_S = 4;
    /** Input held ahead of what has been sent: one window plus three hops, about 34 s, so requests can run ahead. */
    private static final int AHEAD_HOPS = 3;
    /** Clean sound goes to the AudioTrack in 10 ms pieces: a 10 s buffer would block the sink from feeding new input. */
    private static final int SLICE_MS = 10;
    private static final long DEADLINE_MS = 8000, SEEK_DEADLINE_MS = 15000, FIRST_DEADLINE_MS = 25000;

    private final Context context;
    // Two threads: a request for the old position may still be running when the one for the new position starts.
    private final ExecutorService worker = new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, TAG);
        t.setDaemon(true);
        return t;
    });
    private volatile RemoteEngine engine; // created by a worker; stateless, so both workers may use it

    private int rate, channels, chunk, hop, used, generation, pendingRate, pendingChannels, pendingEncoding, skip;
    private int runningToken = -1;   // generation of the request in flight for the current position, -1 if none
    private float[] pending, previousTail;
    private boolean ended, active, primed, warned, anyProcessed, fresh;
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
        ByteBuffer out = slice();
        if (out == null && used > 0) {
            long now = SystemClock.elapsedRealtime();
            if (waitingSince == 0) waitingSince = now;
            else if (now - waitingSince > (!anyProcessed ? FIRST_DEADLINE_MS : fresh ? SEEK_DEADLINE_MS : DEADLINE_MS) && (used >= hopNow() || ended)) {
                // The answer is late: play this window as it is and drop the answer when it comes.
                Log.w(TAG, "answer late, original sound for this window");
                generation++;
                emit(pending, null, hopNow(), windowNow());
                fresh = false;
                out = slice();
                primed = true;
            }
        }
        if (out != null) waitingSince = 0;
        schedule();
        return out == null ? EMPTY_BUFFER : out;
    }

    /** The next 10 ms of the oldest clean window, or null when nothing is ready. */
    private ByteBuffer slice() {
        ByteBuffer head = ready.peekFirst();
        if (head == null) return null;
        int bytes = Math.max(2 * channels, rate * channels * 2 * SLICE_MS / 1000);
        int n = Math.min(head.remaining(), bytes - bytes % (2 * channels));
        ByteBuffer piece = head.duplicate().order(ByteOrder.nativeOrder());
        piece.limit(piece.position() + n);
        head.position(head.position() + n);
        if (!head.hasRemaining()) ready.pollFirst();
        return piece;
    }

    @Override public synchronized boolean isEnded() { return ended && runningToken != generation && used == 0 && ready.isEmpty(); }

    /** Window and hop for the next request: short right after a start or seek, then the steady 12 s / 10 s. */
    private int windowNow() { return fresh ? rate * FIRST_WINDOW_S * channels : chunk; }
    private int hopNow() { return fresh ? rate * FIRST_HOP_S * channels : hop; }

    @Override public synchronized void flush() {
        generation++;
        used = 0;
        ended = false;
        primed = false;
        ready.clear();
        previousTail = null;
        skip = 0;
        waitingSince = 0;
        fresh = true;
        if (pendingRate > 0 && pendingChannels > 0) {
            rate = pendingRate;
            channels = pendingChannels;
            chunk = rate * WINDOW_S * channels;
            hop = rate * HOP_S * channels;
            if (pending == null || pending.length != chunk + AHEAD_HOPS * hop) pending = new float[chunk + AHEAD_HOPS * hop];
        }
    }

    @Override public synchronized void reset() {
        flush();
        active = false;
        pendingRate = 0;
        pendingChannels = 0;
        pendingEncoding = 0;
        engine = null;
    }

    /** Appends the first {@code h} of {@code clean} (cross-faded with the last window's tail) and slides the input along. */
    private void emit(float[] clean, float[] cleanTail, int h, int w) {
        int emit = Math.min(used, h), ch = channels;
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
        previousTail = cleanTail != null ? cleanTail : used >= w ? Arrays.copyOfRange(pending, h, w) : null;
        System.arraycopy(pending, emit, pending, 0, used - emit);
        used -= emit;
    }

    private synchronized void schedule() {
        final int w = windowNow(), h = hopNow();
        if (runningToken == generation || ready.size() >= 3 || used == 0 || (!ended && used < w)) return;
        if (skip > 0) { // just failed: keep the original sound for this window without asking the server
            skip--;
            emit(pending, null, h, w);
            fresh = false;
            return;
        }
        final int token = generation, ch = channels, sr = rate;
        final boolean align = fresh;   // measure the reply's offset once after a start or seek, then reuse it
        final float[] input = Arrays.copyOf(pending, w);
        runningToken = token;
        worker.execute(() -> {
            float[] clean = null;
            Exception error = null;
            try {
                RemoteEngine e = engine;
                if (e == null) engine = e = new RemoteEngine(context);
                long start = System.nanoTime();
                clean = e.process(input, ch, sr, align);
                Log.i(TAG, "window_ms=" + (System.nanoTime() - start) / 1000000);
            } catch (Exception | OutOfMemoryError e) {
                error = e instanceof Exception ? (Exception) e : new Exception(e);
            }
            synchronized (MusicAudioProcessor.this) {
                if (runningToken == token) runningToken = -1;
                if (token == generation) {
                    if (clean != null) {
                        anyProcessed = true;
                        emit(clean, Arrays.copyOfRange(clean, h, w), h, w);
                        fresh = false;
                    } else {
                        Log.e(TAG, "Keeping original audio for this window", error);
                        skip = 1;
                        if (!warned) {
                            warned = true;
                            notice("الاتصال بخادم إزالة الموسيقى ضعيف؛ يُشغَّل الصوت الأصلي حتى يتحسّن");
                        }
                        emit(input, null, h, w);
                        fresh = false;
                    }
                }
                schedule();
            }
        });
    }

    private void notice(String s) { new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, s, Toast.LENGTH_LONG).show()); }
}
