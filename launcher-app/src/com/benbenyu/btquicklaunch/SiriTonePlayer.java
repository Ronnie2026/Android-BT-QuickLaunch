package com.benbenyu.btquicklaunch;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * Synthesizes clean iPhone / Siri-inspired soft harmonic dual-tone chimes via AudioTrack without
 * relying on harsh system ToneGenerator beeps.
 */
final class SiriTonePlayer {
  private static final int SAMPLE_RATE = 44100;

  static void playWakeChime() {
    playSequenceAsync(new double[] {783.99, 987.77}, new int[] {85, 135}, 0.30);
  }

  static void playCaptureDoneChime() {
    playSequenceAsync(new double[] {987.77, 783.99}, new int[] {70, 105}, 0.20);
  }

  static void playErrorChime() {
    playSequenceAsync(new double[] {392.00, 329.63}, new int[] {95, 130}, 0.22);
  }

  private static void playSequenceAsync(
      final double[] freqs, final int[] durationsMs, final double gain) {
    new Thread(
            () -> {
              try {
                int gapSamples = (int) (SAMPLE_RATE * 0.018);
                int totalSamples = 0;
                for (int i = 0; i < durationsMs.length; i++) {
                  totalSamples += (int) (SAMPLE_RATE * (durationsMs[i] / 1000.0));
                  if (i < durationsMs.length - 1) totalSamples += gapSamples;
                }
                short[] pcm = new short[totalSamples];
                int offset = 0;
                for (int i = 0; i < freqs.length; i++) {
                  int len = (int) (SAMPLE_RATE * (durationsMs[i] / 1000.0));
                  double f = freqs[i];
                  for (int n = 0; n < len; n++) {
                    double t = n / (double) SAMPLE_RATE;
                    // Smooth attack + exponential bell-like decay for iOS chime feel
                    double attack = Math.min(1.0, n / (SAMPLE_RATE * 0.008));
                    double decay = Math.exp(-4.5 * n / (double) len);
                    double env = attack * decay;
                    double wave =
                        0.78 * Math.sin(2.0 * Math.PI * f * t)
                            + 0.22 * Math.sin(2.0 * Math.PI * (f * 2.0) * t);
                    double sample = Math.max(-1.0, Math.min(1.0, wave * env * gain));
                    pcm[offset + n] = (short) (sample * 32767.0);
                  }
                  offset += len + gapSamples;
                }

                int minBuf =
                    AudioTrack.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                AudioTrack track =
                    new AudioTrack.Builder()
                        .setAudioAttributes(
                            new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(
                            new AudioFormat.Builder()
                                .setSampleRate(SAMPLE_RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(Math.max(minBuf, pcm.length * 2))
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                track.write(pcm, 0, pcm.length);
                track.play();
                long playMs = (long) (pcm.length * 1000.0 / SAMPLE_RATE) + 40L;
                Thread.sleep(playMs);
                try {
                  track.stop();
                } catch (Throwable ignored) {
                }
                track.release();
              } catch (Throwable ignored) {
              }
            },
            "siri-tone")
        .start();
  }
}
