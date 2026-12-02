package com.liskovsoft.smartyoutubetv2.common.exoplayer.musiclab;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Ogg Opus (one mono stream, 48 kHz) to 16-bit PCM with Android's own Opus decoder. Worker thread only. */
final class OggOpus {
    private static final long WAIT_US = 2_000;

    private OggOpus() { }

    static short[] decode(byte[] ogg) throws IOException {
        List<byte[]> packets = packets(ogg);
        if (packets.size() < 3) throw new IOException("Ogg Opus: " + packets.size() + " packets");
        byte[] head = packets.get(0);
        if (head.length < 19 || head[0] != 'O' || head[1] != 'p' || head[4] != 'H') throw new IOException("no OpusHead");
        int channels = head[9] & 0xff;
        int preSkip = (head[10] & 0xff) | (head[11] & 0xff) << 8;

        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, channels);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(head));
        format.setByteBuffer("csd-1", nanos(preSkip * 1_000_000_000L / 48000));   // samples the decoder drops first
        format.setByteBuffer("csd-2", nanos(80_000_000L));                         // seek pre-roll
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        ByteArrayOutputStream pcm = new ByteArrayOutputStream(ogg.length * 16);
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int next = 2;   // 0 = OpusHead, 1 = OpusTags
            long pts = 0;
            boolean inputDone = false, outputDone = false;
            int idle = 0;
            // Feed every free input buffer and take every ready output without waiting; wait 2 ms only when nothing
            // moved (a 10 ms wait per packet made a 20 s reply take seconds on a slow TV).
            while (!outputDone) {
                boolean moved = false;
                while (!inputDone) {
                    int in = codec.dequeueInputBuffer(0);
                    if (in < 0) break;
                    ByteBuffer buf = codec.getInputBuffer(in);
                    if (next < packets.size()) {
                        byte[] p = packets.get(next++);
                        buf.clear();
                        buf.put(p);
                        codec.queueInputBuffer(in, 0, p.length, pts, 0);
                        pts += frameUs(p);
                    } else {
                        codec.queueInputBuffer(in, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    }
                    moved = true;
                }
                int out;
                while ((out = codec.dequeueOutputBuffer(info, moved ? 0 : WAIT_US)) >= 0
                        || out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    if (out < 0) continue;
                    moved = true;
                    if (info.size > 0) {
                        ByteBuffer buf = codec.getOutputBuffer(out);
                        byte[] chunk = new byte[info.size];
                        buf.position(info.offset);
                        buf.get(chunk);
                        pcm.write(chunk, 0, chunk.length);
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { outputDone = true; break; }
                }
                if (moved) idle = 0;
                else if (++idle > 1500) throw new IOException("Opus decoder stalled");
            }
        } finally {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            codec.release();
        }
        byte[] bytes = pcm.toByteArray();
        short[] all = new short[bytes.length / 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asShortBuffer().get(all);
        if (channels == 1) return all;
        short[] mono = new short[all.length / channels];
        for (int i = 0; i < mono.length; i++) {
            int s = 0;
            for (int c = 0; c < channels; c++) s += all[i * channels + c];
            mono[i] = (short) (s / channels);
        }
        return mono;
    }

    /** Packets of an Ogg stream, laced segments joined. */
    private static List<byte[]> packets(byte[] ogg) throws IOException {
        List<byte[]> packets = new ArrayList<>();
        ByteArrayOutputStream current = new ByteArrayOutputStream();
        int p = 0;
        while (p + 27 <= ogg.length) {
            if (ogg[p] != 'O' || ogg[p + 1] != 'g' || ogg[p + 2] != 'g' || ogg[p + 3] != 'S') throw new IOException("bad Ogg page at " + p);
            int segments = ogg[p + 26] & 0xff;
            int body = p + 27 + segments;
            for (int i = 0; i < segments; i++) {
                int len = ogg[p + 27 + i] & 0xff;
                if (body + len > ogg.length) throw new IOException("truncated Ogg page");
                current.write(ogg, body, len);
                body += len;
                if (len < 255) {
                    packets.add(current.toByteArray());
                    current.reset();
                }
            }
            p = body;
        }
        return packets;
    }

    /** Duration of an Opus packet from its TOC byte (RFC 6716, 3.1). */
    private static long frameUs(byte[] packet) {
        if (packet.length == 0) return 0;
        int toc = packet[0] & 0xff, config = toc >> 3;
        long frame = config < 12 ? new long[]{10_000, 20_000, 40_000, 60_000}[config & 3]
                : config < 16 ? ((config & 1) == 0 ? 10_000 : 20_000)
                : new long[]{2_500, 5_000, 10_000, 20_000}[config & 3];
        int code = toc & 3;
        int count = code == 0 ? 1 : code == 1 || code == 2 ? 2 : packet.length > 1 ? packet[1] & 0x3f : 1;
        return frame * count;
    }

    private static ByteBuffer nanos(long value) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        b.putLong(value);
        b.flip();
        return b;
    }
}
