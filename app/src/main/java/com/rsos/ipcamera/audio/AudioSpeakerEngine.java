package com.rsos.ipcamera.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

public class AudioSpeakerEngine {
    private static final String TAG = "AudioSpeakerEngine";
    private static AudioSpeakerEngine instance;

    private AudioTrack audioTrack;
    private int currentSampleRate = 44100;
    private boolean isMuted = false;

    private AudioSpeakerEngine() {
        initAudioTrack(currentSampleRate);
    }

    public static synchronized AudioSpeakerEngine getInstance() {
        if (instance == null) {
            instance = new AudioSpeakerEngine();
        }
        return instance;
    }

    private synchronized void initAudioTrack(int sampleRate) {
        if (audioTrack != null) {
            try {
                audioTrack.stop();
                audioTrack.release();
            } catch (Exception ignored) {}
        }

        currentSampleRate = sampleRate;
        int minBufferSize = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        int bufferSize = Math.max(minBufferSize, 8192);

        audioTrack = new AudioTrack.Builder()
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

        try {
            audioTrack.play();
        } catch (Exception e) {
            Log.e(TAG, "Error starting AudioTrack playback", e);
        }
    }

    public synchronized void writePcmAudio(byte[] pcmData, int sampleRate) {
        if (isMuted || pcmData == null || pcmData.length == 0) {
            return;
        }

        if (sampleRate != currentSampleRate || audioTrack == null || audioTrack.getState() != AudioTrack.STATE_INITIALIZED) {
            initAudioTrack(sampleRate);
        }

        if (audioTrack != null && audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
            audioTrack.write(pcmData, 0, pcmData.length);
        }
    }

    public boolean isMuted() {
        return isMuted;
    }

    public void setMuted(boolean muted) {
        this.isMuted = muted;
    }

    public synchronized void release() {
        if (audioTrack != null) {
            try {
                audioTrack.stop();
                audioTrack.release();
            } catch (Exception ignored) {}
            audioTrack = null;
        }
    }
}
