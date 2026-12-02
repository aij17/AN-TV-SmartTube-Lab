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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Remove-music audio processor. AudioTrack stays the media clock.
 *
 * The sound is cut into overlapping windows that go to the server (RemoteEngine); of each answer the first "hop" is
 * played and the rest cross-fades into the next window. Windows grow after a start or a seek (6 s, then 10 s, then
 * 20 s) so the first clean sound arrives quickly, and two requests run at once so one slow answer does not hold up
 * the next; answers are always played in order.
 *
 * Playback never waits forever: if the window due next has no answer in time (25 s before the server has answered
 * once, 15 s right after a start or seek, 8 s mid-play) it plays with its original sound and its late answer is dropped.
 * Clean sound leaves in 10 ms pieces, so the sink keeps feeding input and requests run up to ~30 s ahead.
 *
 * Cost: the server is paid for every second it is awake, so windows are long (20 s) and voice-only sound is not sent at
 * all. When two answers in a row say "no music" the player plays the original sound and sends only a short probe every
 * minute; music in a probe switches removal back on. After five quiet probes it stops probing until the next seek.
 */
public final class MusicAudioProcessor implements AudioProcessor {
    private static final String TAG = "ANTV-Remote";
    /** Window and hop lengths (ms) for the 1st, 2nd and every later window after a start or seek. */
    private static final int[] WINDOW_MS = {6000, 10000, 20000}, HOP_MS = {5000, 9000, 18000};
    private static final int AHEAD_MS = 30000;   // input held beyond the next sound to play
    /** Voice-only mode: original sound in short pieces, and a short probe to the server now and then. */
    private static final int QUIET_WINDOW_MS = 3000, QUIET_HOP_MS = 2000, PROBE_WINDOW_MS = 6000, PROBE_HOP_MS = 5000;
    private static final int QUIET_ANSWERS = 2, PROBES = 5;
    private static final long PROBE_EVERY_MS = 60000;
    private static final int IN_FLIGHT = 2, READY_WINDOWS = 3, SLICE_MS = 10;
    private static final long DEADLINE_MS = 8000, SEEK_DEADLINE_MS = 15000, FIRST_DEADLINE_MS = 25000;

    private final Context context;
    private final ExecutorService worker = new ThreadPoolExecutor(IN_FLIGHT, IN_FLIGHT, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, TAG);
        t.setDaemon(true);
        return t;
    });
    private volatile RemoteEngine engine; // stateless; shared by both workers

    /** A window sent to the server; positions are interleaved samples counted from the last flush. */
    private static final class Window {
        final long start;
        final int length, hop, index;
        final boolean probe;
        Window(long start, int length, int hop, int index, boolean probe) {
            this.start = start; this.length = length; this.hop = hop; this.index = index; this.probe = probe;
        }
    }

    private int rate, channels, pendingRate, pendingChannels, pendingEncoding, generation;
    private float[] pending;          // input from `base` on
    private int used;                 // valid samples in pending
    private long base;                // position of pending[0] = the next sample to play
    private long nextStart;           // where the next window starts
    private int nextIndex;            // windows scheduled since the flush
    private int sizeIndex;            // picks the window length: short right after a start, a seek or music coming back
    private int inFlight;
    private final ArrayDeque<Window> sent = new ArrayDeque<>();      // scheduled and not played yet, in order
    private final Map<Long, float[]> answers = new HashMap<>();      // answers that arrived, by window start
    private float[] previousTail;
    private boolean ended, active, primed, warned, anyProcessed, playedSinceFlush;
    private long waitingSince;
    private boolean quiet;            // voice only: play the original, probe now and then
    private int quietAnswers, probesLeft;
    private long lastProbeAt;
    private final ArrayDeque<ByteBuffer> ready = new ArrayDeque<>();

    public MusicAudioProcessor(Context c) { context = c.getApplicationContext(); }

    @Override public synchronized boolean configure(int sampleRate, int channelCount, int encoding) {
        boolean changed = pendingRate != sampleRate || pendingChannels != channelCount || pendingEncoding != encoding;
        pendingRate = sampleRate;
        pendingChannels = channelCount;
        pendingEncoding = encoding;
        active = encoding == C.ENCODING_PCM_16BIT && channelCount >= 1 && channelCount <= 2 && sampleRate >= 16000 && sampleRate <= 96000;
        if (!active) notice("صيغة الصوت غير مدعومة في التجربة؛ سيبقى الصوت الأصلي");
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
        if (out == null && used > 0 && !sent.isEmpty()) {
            long now = SystemClock.elapsedRealtime();
            long limit = !anyProcessed ? FIRST_DEADLINE_MS : !playedSinceFlush ? SEEK_DEADLINE_MS : DEADLINE_MS;
            Window due = sent.peekFirst();
            if (waitingSince == 0) {
                waitingSince = now;
            } else if (now - waitingSince > limit && (used >= due.hop || ended)) {
                Log.w(TAG, "answer late, original sound for window " + due.index);
                sent.pollFirst();
                emit(Arrays.copyOf(pending, Math.min(used, due.length)), due);
                out = slice();
            }
        }
        if (out != null) waitingSince = 0;
        schedule();
        return out == null ? EMPTY_BUFFER : out;
    }

    @Override public synchronized boolean isEnded() { return ended && inFlight == 0 && used == 0 && ready.isEmpty(); }

    @Override public synchronized void flush() {
        generation++;   // answers for the old position are dropped when they arrive
        used = 0;
        base = 0;
        nextStart = 0;
        nextIndex = 0;
        sizeIndex = 0;
        inFlight = 0;
        sent.clear();
        answers.clear();
        ready.clear();
        previousTail = null;
        ended = false;
        primed = false;
        playedSinceFlush = false;
        waitingSince = 0;
        quiet = false;
        quietAnswers = 0;
        if (active) RemoteEngine.wake(context);                       // start or seek: wake the server now
        if (pendingRate > 0 && pendingChannels > 0) {
            rate = pendingRate;
            channels = pendingChannels;
            int size = samples(WINDOW_MS[WINDOW_MS.length - 1] + AHEAD_MS);
            if (pending == null || pending.length != size) pending = new float[size];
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

    private int samples(int ms) { return (int) ((long) rate * ms / 1000) * channels; }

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

    /** Plays the window due now ({@code w}, starting at base): its first hop, cross-faded with the last tail. */
    private void emit(float[] sound, Window w) {
        int emit = Math.min(used, w.hop), ch = channels;
        float[] tail = previousTail;
        ByteBuffer out = ByteBuffer.allocateDirect(emit * 2).order(ByteOrder.nativeOrder());
        for (int i = 0; i < emit; i++) {
            float value = i < sound.length ? sound[i] : 0;
            if (tail != null && i < tail.length) {
                float t = (i / ch) / (float) Math.max(1, tail.length / ch - 1);
                value = tail[i] * (1 - t) + value * t;
            }
            out.putShort((short) Math.round(Math.max(-1, Math.min(32767f / 32768, value)) * 32768));
        }
        out.flip();
        ready.addLast(out);
        previousTail = sound.length >= w.length ? Arrays.copyOfRange(sound, w.hop, w.length) : null;
        System.arraycopy(pending, emit, pending, 0, used - emit);
        used -= emit;
        base += emit;
        playedSinceFlush = true;
        answers.remove(w.start);
    }

    /** Plays every answer that is due, in order. */
    private void drain() {
        while (!sent.isEmpty()) {
            Window due = sent.peekFirst();
            float[] answer = answers.get(due.start);
            if (answer == null) return;
            sent.pollFirst();
            emit(answer, due);
        }
    }

    private synchronized void schedule() {
        while (inFlight < IN_FLIGHT && ready.size() < READY_WINDOWS && used > 0) {
            boolean probe = false;
            int w, h;
            if (quiet) {
                long now = SystemClock.elapsedRealtime();
                probe = probesLeft > 0 && now - lastProbeAt >= PROBE_EVERY_MS;
                w = samples(probe ? PROBE_WINDOW_MS : QUIET_WINDOW_MS);
                h = samples(probe ? PROBE_HOP_MS : QUIET_HOP_MS);
            } else {
                int k = Math.min(sizeIndex, WINDOW_MS.length - 1);   // advanced only once the window is really sent
                w = samples(WINDOW_MS[k]);
                h = samples(HOP_MS[k]);
            }
            int rel = (int) (nextStart - base);
            if (rel < 0 || rel >= used) return;                       // nothing new to send yet
            if (used < rel + w && !ended) {
                // A slow line: the sound has not loaded a full window ahead. When nothing else is coming and playback
                // is about to stop, send what is there (at least 1.5 s) instead of waiting for the network.
                int have = used - rel, min = samples(1500), overlap = samples(500);
                if (inFlight > 0 || !ready.isEmpty() || have < min) return;
                w = have - have % channels;
                h = Math.min(h, w - overlap);
                h -= h % channels;
            }
            final Window win = new Window(nextStart, w, h, nextIndex, probe);
            final float[] input = Arrays.copyOfRange(pending, rel, Math.min(used, rel + w));
            sent.addLast(win);
            nextStart += h;
            nextIndex++;
            if (!quiet) sizeIndex++;
            if (quiet && !probe) {                                    // voice only: nothing to remove, nothing to pay
                answers.put(win.start, input);
                drain();
                continue;
            }
            if (probe) lastProbeAt = SystemClock.elapsedRealtime();
            final int token = generation, ch = channels, sr = rate;
            final boolean align = win.index == 0;                     // measure the reply offset once per start/seek
            inFlight++;
            worker.execute(() -> {
                RemoteEngine.Answer answer = null;
                Exception error = null;
                try {
                    RemoteEngine e = engine;
                    if (e == null) engine = e = new RemoteEngine(context);
                    long t0 = System.nanoTime();
                    answer = e.process(input, ch, sr, align);
                    Log.i(TAG, "window " + win.index + (win.probe ? " (probe)" : "") + " ms=" + (System.nanoTime() - t0) / 1000000);
                } catch (Exception | OutOfMemoryError e) {
                    error = e instanceof Exception ? (Exception) e : new Exception(e);
                }
                synchronized (MusicAudioProcessor.this) {
                    if (token != generation) return;                  // a seek happened: its counters were reset
                    inFlight--;
                    if (answer != null) heard(answer.music, win);
                    if (sent.contains(win)) {                         // not already played with its original sound
                        float[] clean;
                        if (answer != null) {
                            anyProcessed = true;
                            clean = answer.voice;
                        } else {
                            Log.e(TAG, "Keeping original audio for window " + win.index, error);
                            if (!warned) {
                                warned = true;
                                notice("الاتصال بخادم إزالة الموسيقى ضعيف؛ يُشغَّل الصوت الأصلي حتى يتحسّن");
                            }
                            clean = input;
                        }
                        answers.put(win.start, clean);
                        drain();
                    }
                    schedule();
                }
            });
        }
    }

    /** Switches between removing music and playing the original, from what the server heard in a window. */
    private void heard(Boolean music, Window win) {
        if (music == null) return;                                    // an older server that does not say
        if (music) {
            quietAnswers = 0;
            if (quiet) {
                quiet = false;
                sizeIndex = 1;                                        // a 10 s window first, so it is back in time
                Log.i(TAG, "music again at window " + win.index + ": removing");
            }
        } else if (!quiet) {
            if (++quietAnswers >= QUIET_ANSWERS) {
                quiet = true;
                probesLeft = PROBES;
                lastProbeAt = SystemClock.elapsedRealtime();
                Log.i(TAG, "no music in " + quietAnswers + " windows: original sound, probing every minute");
            }
        } else if (win.probe && --probesLeft == 0) {
            Log.i(TAG, "no music in " + PROBES + " probes: no more probes until a seek");
        }
    }

    private void notice(String s) { new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, s, Toast.LENGTH_LONG).show()); }
}
