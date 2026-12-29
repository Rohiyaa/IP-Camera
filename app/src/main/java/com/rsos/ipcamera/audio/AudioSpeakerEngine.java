package com.rsos.ipcamera.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Process;
import android.util.Log;

/**
 * Plays incoming push-to-talk mono PCM16 audio on the phone speaker through a
 * dedicated real-time thread backed by an adaptive jitter buffer.
 *
 * HTTP upload threads enqueue decoded samples non-blockingly and return
 * immediately, preventing network RTT spikes or AudioTrack blocking from
 * stalling uploads and causing choppy playback.
 */
public class AudioSpeakerEngine {
    private static final String TAG = "AudioSpeakerEngine";
    private static final int DEFAULT_SAMPLE_RATE = 16000;
    private static final int CHUNK_MS = 20;
    private static final int TRACK_BUFFER_MS = 160;
    private static final long WAIT_POLL_MS = 20L;
    private static final long IDLE_WAIT_MS = 200L;
    private static final long IDLE_PAUSE_MS = 1500L;

    private static AudioSpeakerEngine instance;

    private final Object lock = new Object();
    private final JitterBuffer jitterBuffer = new JitterBuffer(DEFAULT_SAMPLE_RATE);
    private volatile boolean isMuted = false;
    private boolean running = false;
    private Thread playbackThread;
    private volatile AudioTrack audioTrack;
    private volatile int trackSampleRate = 0;
    private volatile int trackBufferBytes = 0;

    /**
     * Pure-Java mono PCM16 jitter ring buffer with adaptive prebuffering,
     * latency-bounded overflow trimming, short-utterance flush, and smooth
     * fade-in/fade-out transitions.
     */
    public static final class JitterBuffer {
        public static final int BASE_PREBUFFER_MS = 240;
        public static final int PREBUFFER_STEP_MS = 60;
        public static final int MAX_PREBUFFER_MS = 420;
        public static final int MAX_BUFFERED_MS = 1200;
        public static final long WAIT_FLUSH_TIMEOUT_MS = 240L;
        public static final long IDLE_RESET_MS = 1500L;
        private static final int FADE_IN_SAMPLES = 64;

        private int sampleRate;
        private short[] ring;
        private int readIdx = 0;
        private int writeIdx = 0;
        private int buffered = 0;
        private boolean playing = false;
        private boolean flushRequested = false;
        private int effectivePrebufferMs = BASE_PREBUFFER_MS;
        private int fadeInRemaining = 0;
        private int fadeInTotal = FADE_IN_SAMPLES;
        private float lastSample = 0f;
        private long firstBufferedAtMs = 0L;
        private long lastPushAtMs = 0L;
        private long lastAudioOutAtMs = 0L;
        private int underrunCount = 0;

        public JitterBuffer(int initialSampleRate) {
            configureSampleRate(sanitizeSampleRate(initialSampleRate));
        }

        private static int sanitizeSampleRate(int rate) {
            if (rate < 8000 || rate > 48000) {
                return DEFAULT_SAMPLE_RATE;
            }
            return rate;
        }

        private void configureSampleRate(int rate) {
            this.sampleRate = rate;
            this.ring = new short[rate * 2]; // 2 seconds capacity
            this.readIdx = 0;
            this.writeIdx = 0;
            this.buffered = 0;
            this.playing = false;
            this.flushRequested = false;
            this.fadeInRemaining = 0;
            this.lastSample = 0f;
            this.firstBufferedAtMs = 0L;
        }

        private int msToSamples(int ms) {
            return (sampleRate * ms) / 1000;
        }

        public int getSampleRate() {
            return sampleRate;
        }

        public int getBufferedSamples() {
            return buffered;
        }

        public boolean isPlaying() {
            return playing;
        }

        public int getEffectivePrebufferMs() {
            return effectivePrebufferMs;
        }

        public int getUnderrunCount() {
            return underrunCount;
        }

        public void pushPcm16Le(byte[] pcmData, int rate, long nowMs) {
            if (pcmData == null || pcmData.length < 2) {
                return;
            }
            int cleanRate = sanitizeSampleRate(rate);
            if (cleanRate != sampleRate) {
                configureSampleRate(cleanRate);
                effectivePrebufferMs = BASE_PREBUFFER_MS;
            }

            if (buffered == 0 && (lastPushAtMs == 0L || (nowMs - lastPushAtMs) >= IDLE_RESET_MS)) {
                effectivePrebufferMs = BASE_PREBUFFER_MS;
            }

            int wasBuffered = buffered;
            int sampleCount = pcmData.length & ~1;
            int cap = ring.length;
            for (int i = 0; i < sampleCount; i += 2) {
                short sample = (short) ((pcmData[i] & 0xFF) | ((pcmData[i + 1] & 0xFF) << 8));
                ring[writeIdx] = sample;
                writeIdx++;
                if (writeIdx >= cap) {
                    writeIdx = 0;
                }
                if (buffered < cap) {
                    buffered++;
                } else {
                    readIdx++;
                    if (readIdx >= cap) {
                        readIdx = 0;
                    }
                }
            }

            if (wasBuffered == 0 && buffered > 0) {
                firstBufferedAtMs = nowMs;
            }
            flushRequested = false;
            lastPushAtMs = nowMs;

            int maxBuffered = msToSamples(MAX_BUFFERED_MS);
            if (buffered > maxBuffered) {
                int target = msToSamples(effectivePrebufferMs + 60);
                int drop = buffered - target;
                readIdx = (readIdx + drop) % cap;
                buffered = target;
            }
        }

        public void requestFlush() {
            if (buffered > 0) {
                flushRequested = true;
            }
        }

        public void clear() {
            readIdx = 0;
            writeIdx = 0;
            buffered = 0;
            playing = false;
            flushRequested = false;
            fadeInRemaining = 0;
            lastSample = 0f;
            firstBufferedAtMs = 0L;
            effectivePrebufferMs = BASE_PREBUFFER_MS;
        }

        public boolean shouldPauseIdle(long nowMs) {
            return !playing && buffered == 0 && lastAudioOutAtMs > 0L
                    && (nowMs - lastAudioOutAtMs) >= IDLE_PAUSE_MS;
        }

        /**
         * Attempts to fill {@code outSamples} with decoded speech.
         * Returns the number of real samples copied from the ring buffer (> 0
         * when speech is actively being drained; remaining entries are smoothly
         * faded out to avoid clicks). Returns 0 while prebuffering or idle.
         */
        public int pull(short[] outSamples, int count, long nowMs) {
            if (outSamples == null || count <= 0) {
                return 0;
            }
            if (buffered == 0) {
                if (playing) {
                    playing = false;
                    if (!flushRequested) {
                        underrunCount++;
                        effectivePrebufferMs = Math.min(MAX_PREBUFFER_MS, effectivePrebufferMs + PREBUFFER_STEP_MS);
                    }
                    flushRequested = false;
                }
                fillFadeOut(outSamples, 0, count);
                return 0;
            }

            if (!playing) {
                int prebufferSamples = msToSamples(effectivePrebufferMs);
                boolean timedOut = firstBufferedAtMs > 0L && (nowMs - firstBufferedAtMs) >= WAIT_FLUSH_TIMEOUT_MS;
                if (buffered >= prebufferSamples || flushRequested || timedOut) {
                    playing = true;
                    fadeInTotal = Math.min(FADE_IN_SAMPLES, Math.max(1, buffered));
                    fadeInRemaining = fadeInTotal;
                } else {
                    return 0;
                }
            }

            int cap = ring.length;
            int copied = 0;
            while (copied < count && buffered > 0) {
                int raw = ring[readIdx];
                readIdx++;
                if (readIdx >= cap) {
                    readIdx = 0;
                }
                buffered--;

                float s = raw;
                if (fadeInRemaining > 0) {
                    float gain = 1f - ((float) fadeInRemaining / (float) fadeInTotal);
                    s *= gain;
                    fadeInRemaining--;
                }
                int clamped = Math.round(s);
                if (clamped > 32767) clamped = 32767;
                else if (clamped < -32768) clamped = -32768;
                outSamples[copied] = (short) clamped;
                lastSample = clamped;
                copied++;
            }

            lastAudioOutAtMs = nowMs;

            if (copied < count) {
                playing = false;
                if (!flushRequested) {
                    underrunCount++;
                    effectivePrebufferMs = Math.min(MAX_PREBUFFER_MS, effectivePrebufferMs + PREBUFFER_STEP_MS);
                }
                flushRequested = false;
                fillFadeOut(outSamples, copied, count);
            }
            return copied;
        }

        private void fillFadeOut(short[] outSamples, int start, int end) {
            for (int i = start; i < end; i++) {
                lastSample *= 0.85f;
                if (Math.abs(lastSample) < 1f) {
                    lastSample = 0f;
                }
                outSamples[i] = (short) Math.round(lastSample);
            }
        }
    }

    private AudioSpeakerEngine() {
        // AudioTrack is initialized lazily when incoming audio arrives at its real sample rate.
    }

    public static synchronized AudioSpeakerEngine getInstance() {
        if (instance == null) {
            instance = new AudioSpeakerEngine();
        }
        return instance;
    }

    /**
     * Non-blocking enqueue of mono little-endian PCM16 audio into the jitter buffer.
     */
    public void writePcmAudio(byte[] pcmData, int sampleRate) {
        if (isMuted || pcmData == null || pcmData.length < 2) {
            return;
        }
        synchronized (lock) {
            jitterBuffer.pushPcm16Le(pcmData, sampleRate, System.currentTimeMillis());
            ensurePlaybackThreadLocked();
            lock.notifyAll();
        }
    }

    /**
     * Signals the end of a push-to-talk burst so any remaining buffered speech
     * shorter than the prebuffer threshold plays out immediately.
     */
    public void flush() {
        synchronized (lock) {
            jitterBuffer.requestFlush();
            lock.notifyAll();
        }
    }

    public boolean isMuted() {
        return isMuted;
    }

    public void setMuted(boolean muted) {
        this.isMuted = muted;
        if (muted) {
            synchronized (lock) {
                jitterBuffer.clear();
                lock.notifyAll();
            }
            pauseAndFlushTrack();
        }
    }

    public void release() {
        Thread threadToJoin;
        synchronized (lock) {
            running = false;
            jitterBuffer.clear();
            threadToJoin = playbackThread;
            playbackThread = null;
            lock.notifyAll();
        }
        if (threadToJoin != null && threadToJoin != Thread.currentThread()) {
            try {
                threadToJoin.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        releaseTrack();
    }

    private void ensurePlaybackThreadLocked() {
        if (running && playbackThread != null && playbackThread.isAlive()) {
            return;
        }
        running = true;
        playbackThread = new Thread(this::playbackLoop, "AudioSpeakerPlaybackThread");
        playbackThread.setDaemon(true);
        playbackThread.start();
    }

    private void playbackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}

        short[] chunk = new short[0];
        int tailSilenceChunksRemaining = 0;

        try {
            while (true) {
                int targetRate;
                int realSamples;
                boolean needWait = false;
                boolean pauseTrack = false;

                synchronized (lock) {
                    if (!running) {
                        break;
                    }
                    long now = System.currentTimeMillis();
                    targetRate = jitterBuffer.getSampleRate();
                    int chunkSamples = Math.max(160, (targetRate * CHUNK_MS) / 1000);
                    if (chunk.length != chunkSamples) {
                        chunk = new short[chunkSamples];
                    }

                    if (isMuted) {
                        jitterBuffer.clear();
                        tailSilenceChunksRemaining = 0;
                        pauseTrack = true;
                        needWait = true;
                        realSamples = 0;
                    } else {
                        realSamples = jitterBuffer.pull(chunk, chunk.length, now);
                        if (realSamples > 0) {
                            int chunkBytes = chunk.length * 2;
                            int activeTrackBytes = trackBufferBytes > 0
                                    ? trackBufferBytes
                                    : (targetRate * 2 * TRACK_BUFFER_MS) / 1000;
                            tailSilenceChunksRemaining = Math.max(2, (activeTrackBytes + chunkBytes - 1) / chunkBytes);
                        } else if (tailSilenceChunksRemaining > 0) {
                            tailSilenceChunksRemaining--;
                        } else {
                            needWait = true;
                            if (jitterBuffer.shouldPauseIdle(now)) {
                                pauseTrack = true;
                            }
                        }
                    }
                }

                if (pauseTrack) {
                    pauseAndFlushTrack();
                }

                if (needWait) {
                    synchronized (lock) {
                        if (!running) {
                            break;
                        }
                        if (jitterBuffer.getBufferedSamples() == 0 || isMuted) {
                            lock.wait(IDLE_WAIT_MS);
                        } else {
                            // Prebuffering: wake shortly to check threshold/timeout.
                            lock.wait(WAIT_POLL_MS);
                        }
                    }
                    continue;
                }

                if (!ensureTrackReady(targetRate)) {
                    Log.w(TAG, "Unable to initialize AudioTrack at " + targetRate + " Hz");
                    synchronized (lock) {
                        jitterBuffer.clear();
                        tailSilenceChunksRemaining = 0;
                        lock.wait(100L);
                    }
                    continue;
                }

                int written = writeChunk(chunk, chunk.length, targetRate);
                if (written < 0) {
                    Log.w(TAG, "AudioTrack write error " + written + ", recreating track");
                    recreateTrack(targetRate);
                    writeChunk(chunk, chunk.length, targetRate);
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.e(TAG, "Speaker playback loop failed", e);
        } finally {
            synchronized (lock) {
                running = false;
                if (playbackThread == Thread.currentThread()) {
                    playbackThread = null;
                }
            }
        }
    }

    private synchronized boolean ensureTrackReady(int sampleRate) {
        if (audioTrack != null && sampleRate == trackSampleRate
                && audioTrack.getState() == AudioTrack.STATE_INITIALIZED) {
            if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    audioTrack.play();
                } catch (Exception e) {
                    Log.e(TAG, "Error resuming AudioTrack", e);
                    return recreateTrack(sampleRate);
                }
            }
            return true;
        }
        return recreateTrack(sampleRate);
    }

    private synchronized boolean recreateTrack(int sampleRate) {
        releaseTrackLocked();

        int minBufferSize = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBufferSize <= 0) {
            return false;
        }

        int desiredBytes = (sampleRate * 2 * TRACK_BUFFER_MS) / 1000;
        int bufferSize = Math.max(minBufferSize * 2, desiredBytes);
        // Align to 16-bit mono frame size
        bufferSize = (bufferSize + 1) & ~1;

        try {
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                return false;
            }
            track.play();
            audioTrack = track;
            trackSampleRate = sampleRate;
            trackBufferBytes = bufferSize;
            Log.i(TAG, "AudioTrack ready at " + sampleRate + " Hz (buffer=" + bufferSize + " B)");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Error creating AudioTrack at " + sampleRate + " Hz", e);
            return false;
        }
    }

    private synchronized int writeChunk(short[] samples, int length, int sampleRate) {
        if (audioTrack == null || trackSampleRate != sampleRate
                || audioTrack.getState() != AudioTrack.STATE_INITIALIZED) {
            return AudioTrack.ERROR_INVALID_OPERATION;
        }
        return audioTrack.write(samples, 0, length, AudioTrack.WRITE_BLOCKING);
    }

    private synchronized void pauseAndFlushTrack() {
        if (audioTrack == null) {
            return;
        }
        try {
            if (audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack.pause();
                audioTrack.flush();
            }
        } catch (Exception ignored) {}
    }

    private synchronized void releaseTrack() {
        releaseTrackLocked();
    }

    private void releaseTrackLocked() {
        if (audioTrack != null) {
            try {
                if (audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    audioTrack.pause();
                    audioTrack.flush();
                }
            } catch (Exception ignored) {}
            try {
                audioTrack.stop();
            } catch (Exception ignored) {}
            try {
                audioTrack.release();
            } catch (Exception ignored) {}
            audioTrack = null;
            trackSampleRate = 0;
            trackBufferBytes = 0;
        }
    }
}
