package com.drums.kit;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

/**
 * Простой синтезатор ударных на AudioTrack (48 кГц, моно, 16 бит).
 * Тримбра задаётся номером типа (см. MainActivity.PAD_KIND).
 */
public class AudioEngine {

    private static final String TAG = "DrumsKit";
    public static final int SR = 48000;
    private static final int MAX_VOICES = 16;

    public static final int HAT = 0;
    public static final int HAT_PEDAL = 1;
    public static final int SNARE = 2;
    public static final int TOM = 3;
    public static final int RIDE = 4;
    public static final int FLOOR = 5;
    public static final int PERC = 6;

    private static final class Voice {
        boolean active;
        int kind;
        float amp;
        double t;
        double noisePrev;
        long seed;
        double tone;
    }

    private final Voice[] voices = new Voice[MAX_VOICES];
    private int nextVoice = 0;
    private volatile float master = 0.7f;
    private volatile boolean running = false;
    private Thread worker;
    private AudioTrack track;

    public AudioEngine() {
        for (int i = 0; i < MAX_VOICES; i++) voices[i] = new Voice();
    }

    public void setMaster(float v) {
        master = Math.max(0f, Math.min(1f, v));
    }

    public void start() {
        if (running) return;
        running = true;
        worker = new Thread(this::loop, "drums-audio");
        worker.setPriority(Thread.MAX_PRIORITY);
        worker.start();
    }

    public void stop() {
        running = false;
        try {
            if (worker != null) worker.join(500);
        } catch (InterruptedException ignored) { }
        if (track != null) {
            try { track.stop(); track.release(); } catch (Exception ignored) { }
            track = null;
        }
    }

    public synchronized void trigger(int kind, int velocity) {
        int v = Math.max(1, Math.min(127, velocity));
        Voice vo = voices[nextVoice];
        nextVoice = (nextVoice + 1) % MAX_VOICES;
        vo.active = true;
        vo.kind = kind;
        vo.amp = 0.25f + 0.75f * (v / 127f);
        vo.t = 0.0;
        vo.noisePrev = 0.0;
        vo.seed = System.nanoTime() + (v * 2654435761L);
        vo.tone = 0.0;
    }

    private static double noise(Voice vo) {
        vo.seed = vo.seed * 1103515245L + 12345L;
        return ((vo.seed >> 16) & 0x7fff) / 16384.0 - 1.0;
    }

    private static double tauOf(int kind) {
        switch (kind) {
            case HAT: return 0.030;
            case HAT_PEDAL: return 0.220;
            case SNARE: return 0.130;
            case TOM: return 0.320;
            case RIDE: return 0.550;
            case FLOOR: return 0.480;
            default: return 0.150;
        }
    }

    private double renderVoice(Voice vo) {
        if (!vo.active) return 0.0;
        double t = vo.t;
        double e = Math.exp(-t / tauOf(vo.kind));
        if (t < 0.001) e *= t / 0.001; // мягкая атака против щелчка
        double s;
        double n = noise(vo);
        switch (vo.kind) {
            case HAT: {
                double hp = n - vo.noisePrev;
                vo.noisePrev = n;
                s = hp * 0.30;
                break;
            }
            case HAT_PEDAL: {
                double hp = n - vo.noisePrev;
                vo.noisePrev = n;
                s = hp * 0.26;
                break;
            }
            case SNARE: {
                double hp = n - vo.noisePrev;
                vo.noisePrev = n;
                s = hp * 0.42 + Math.sin(2 * Math.PI * 185 * t) * 0.30;
                break;
            }
            case TOM: {
                double f = 155 + 40 * Math.exp(-t / 0.05);
                vo.tone += 2 * Math.PI * f / SR;
                s = Math.sin(vo.tone) * 0.75 + n * 0.04;
                break;
            }
            case FLOOR: {
                double f = 100 + 25 * Math.exp(-t / 0.06);
                vo.tone += 2 * Math.PI * f / SR;
                s = Math.sin(vo.tone) * 0.85 + n * 0.03;
                break;
            }
            case RIDE: {
                double bp = 0.5 * (n + vo.noisePrev);
                vo.noisePrev = n;
                s = bp * (0.65 + 0.35 * Math.sin(2 * Math.PI * 5200 * t)) * 0.35;
                break;
            }
            default: {
                vo.tone += 2 * Math.PI * 900 / SR;
                s = Math.sin(vo.tone) * 0.55;
                break;
            }
        }
        vo.t += 1.0 / SR;
        if (vo.t > tauOf(vo.kind) * 6.0) vo.active = false;
        return s * e * vo.amp;
    }

    private void loop() {
        int min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = Math.max(min, 256 * 2);
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SR)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
        } catch (Throwable t) {
            Log.w(TAG, "AudioTrack build failed, fallback", t);
            track = new AudioTrack(android.media.AudioManager.STREAM_MUSIC,
                    SR, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(bufBytes, 4096),
                    AudioTrack.MODE_STREAM);
        }
        track.play();

        final int chunk = 128;
        short[] out = new short[chunk];
        while (running) {
            synchronized (this) {
                for (int i = 0; i < chunk; i++) {
                    double mix = 0.0;
                    for (Voice vo : voices) {
                        mix += renderVoice(vo);
                    }
                    mix *= master;
                    if (mix > 1.0) mix = 1.0;
                    if (mix < -1.0) mix = -1.0;
                    out[i] = (short) (mix * 32000.0);
                }
            }
            try {
                track.write(out, 0, chunk);
            } catch (Throwable t) {
                Log.e(TAG, "AudioTrack write failed", t);
                break;
            }
        }
    }
}
