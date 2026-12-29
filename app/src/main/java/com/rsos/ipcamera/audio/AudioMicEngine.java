package com.rsos.ipcamera.audio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Captures live mono PCM16 audio from the phone microphone in steady ~128 ms
 * frames and fans out either self-contained IMA-ADPCM packets (~65 kbps at
 * 16 kHz, ~33 kbps at 8 kHz) or raw PCM16 chunks.
 */
public class AudioMicEngine {
    private static final String TAG = "AudioMicEngine";
    private static final int[] CANDIDATE_SAMPLE_RATES = new int[]{16000, 44100};
    private static final int FRAME_SAMPLES_16K = 2048; // 128 ms at 16 kHz
    private static final int FRAME_SAMPLES_44K = 4096; // ~93 ms at 44.1 kHz

    private static AudioMicEngine instance;

    public interface AudioListener {
        void onAudioPacket(byte[] data, int sampleRate, boolean adpcm);

        default boolean wantsAdpcm() {
            return true;
        }

        default boolean wantsLowRate() {
            return false;
        }
    }

    private final CopyOnWriteArrayList<AudioListener> listeners = new CopyOnWriteArrayList<>();
    private AudioRecord audioRecord;
    private Thread captureThread;
    private volatile boolean running = false;
    private volatile boolean audioEnabled = true;
    private volatile int activeSampleRate = 16000;
    private volatile String lastError = null;

    private AudioMicEngine() {}

    public static synchronized AudioMicEngine getInstance() {
        if (instance == null) {
            instance = new AudioMicEngine();
        }
        return instance;
    }

    public boolean isAudioAvailable(Context context) {
        return audioEnabled && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public void setAudioEnabled(boolean enabled) {
        this.audioEnabled = enabled;
        if (!enabled) {
            stopCapture();
        }
    }

    public boolean isAudioEnabled() {
        return audioEnabled;
    }

    public boolean isCapturing() {
        return running;
    }

    public int getSampleRate() {
        return activeSampleRate;
    }

    public String getLastError() {
        return lastError;
    }

    public synchronized boolean addListener(Context context, AudioListener listener) {
        if (listener == null) {
            return false;
        }
        if (!audioEnabled) {
            lastError = "Phone microphone audio is disabled";
            return false;
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            lastError = "RECORD_AUDIO permission is not granted on the phone";
            return false;
        }

        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }

        if (!running) {
            boolean started = startCapture();
            if (!started) {
                listeners.remove(listener);
                return false;
            }
        }
        return true;
    }

    public synchronized void removeListener(AudioListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
        if (listeners.isEmpty() && running) {
            stopCapture();
        }
    }

    @SuppressLint("MissingPermission")
    private synchronized boolean startCapture() {
        if (running) {
            return true;
        }
        lastError = null;
        AudioRecord created = null;
        int chosenRate = 16000;
        int chosenFrameSamples = FRAME_SAMPLES_16K;

        for (int rate : CANDIDATE_SAMPLE_RATES) {
            int minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
            );
            if (minBuf <= 0) {
                continue;
            }
            int frameSamples = (rate == 16000) ? FRAME_SAMPLES_16K : FRAME_SAMPLES_44K;
            int bufferBytes = Math.max(minBuf * 4, frameSamples * 2 * 4);
            try {
                AudioRecord candidate = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferBytes
                );
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    created = candidate;
                    chosenRate = rate;
                    chosenFrameSamples = frameSamples;
                    break;
                } else {
                    candidate.release();
                }
            } catch (Exception e) {
                Log.w(TAG, "AudioRecord init failed at " + rate + " Hz", e);
                lastError = e.getMessage();
            }
        }

        if (created == null) {
            if (lastError == null) {
                lastError = "Unable to initialize phone microphone";
            }
            Log.e(TAG, lastError);
            return false;
        }

        audioRecord = created;
        activeSampleRate = chosenRate;
        running = true;

        try {
            audioRecord.startRecording();
            if (audioRecord.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord did not enter RECORDING state");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to start AudioRecord", e);
            lastError = "Failed to start microphone: " + e.getMessage();
            running = false;
            safeReleaseRecord();
            return false;
        }

        final AudioRecord recordRef = audioRecord;
        final int rateRef = activeSampleRate;
        final int frameBytes = chosenFrameSamples * 2;
        captureThread = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Throwable ignored) {}

            byte[] frame = new byte[frameBytes];
            int stepIndexFull = 0;
            int stepIndexLow = 0;
            try {
                while (running && recordRef.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    int filled = 0;
                    while (running && filled < frameBytes) {
                        int read = recordRef.read(frame, filled, frameBytes - filled);
                        if (read > 0) {
                            filled += read;
                        } else if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                            lastError = "AudioRecord read error: " + read;
                            Log.e(TAG, lastError);
                            running = false;
                            break;
                        } else {
                            break;
                        }
                    }

                    int aligned = filled & ~1;
                    if (aligned < 2 || !running) {
                        continue;
                    }

                    boolean needAdpcmFull = false;
                    boolean needAdpcmLow = false;
                    boolean needPcm = false;
                    for (AudioListener l : listeners) {
                        if (l.wantsAdpcm()) {
                            if (l.wantsLowRate()) {
                                needAdpcmLow = true;
                            } else {
                                needAdpcmFull = true;
                            }
                        } else {
                            needPcm = true;
                        }
                    }

                    byte[] adpcmFull = null;
                    if (needAdpcmFull) {
                        ImaAdpcmCodec.EncodedPacket encoded = ImaAdpcmCodec.encodePacket(frame, aligned, rateRef, stepIndexFull);
                        adpcmFull = encoded.data;
                        stepIndexFull = encoded.nextStepIndex;
                    }

                    byte[] adpcmLow = null;
                    int lowRate = rateRef / 2;
                    if (needAdpcmLow) {
                        byte[] half = ImaAdpcmCodec.downsampleHalf(frame, aligned);
                        ImaAdpcmCodec.EncodedPacket encoded = ImaAdpcmCodec.encodePacket(half, half.length, lowRate, stepIndexLow);
                        adpcmLow = encoded.data;
                        stepIndexLow = encoded.nextStepIndex;
                    }

                    byte[] rawCopy = null;
                    if (needPcm) {
                        rawCopy = new byte[aligned];
                        System.arraycopy(frame, 0, rawCopy, 0, aligned);
                    }

                    for (AudioListener l : listeners) {
                        try {
                            if (l.wantsAdpcm()) {
                                if (l.wantsLowRate() && adpcmLow != null) {
                                    l.onAudioPacket(adpcmLow, lowRate, true);
                                } else if (adpcmFull != null) {
                                    l.onAudioPacket(adpcmFull, rateRef, true);
                                }
                            } else if (rawCopy != null) {
                                l.onAudioPacket(rawCopy, rateRef, false);
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Audio listener error", e);
                        }
                    }
                }
            } catch (Exception e) {
                if (running) {
                    lastError = "Audio capture failed: " + e.getMessage();
                    Log.e(TAG, lastError, e);
                }
            } finally {
                running = false;
                Log.d(TAG, "Phone microphone capture stopped");
            }
        }, "AudioMicCaptureThread");
        captureThread.setDaemon(true);
        captureThread.start();

        Log.i(TAG, "Phone microphone capture started at " + activeSampleRate + " Hz");
        return true;
    }

    private synchronized void stopCapture() {
        running = false;
        Thread t = captureThread;
        captureThread = null;
        safeReleaseRecord();
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void safeReleaseRecord() {
        if (audioRecord != null) {
            try {
                if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop();
                }
            } catch (Exception ignored) {}
            try {
                audioRecord.release();
            } catch (Exception ignored) {}
            audioRecord = null;
        }
    }

    public synchronized void release() {
        listeners.clear();
        stopCapture();
    }
}
