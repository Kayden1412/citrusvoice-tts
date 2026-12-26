package app.citrusvoice.tts;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Small WAV reader that extracts 16-bit mono PCM suitable for SynthesisCallback.
 * Handles extra chunks (LIST, fact, ...) and 8-bit PCM as well.
 */
final class WavAudio {

    final int sampleRate;
    final byte[] pcm16Mono;

    private WavAudio(int sampleRate, byte[] pcm16Mono) {
        this.sampleRate = sampleRate;
        this.pcm16Mono = pcm16Mono;
    }

    static WavAudio decode(File file) {
        byte[] data;
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(1024, file.length()));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            data = out.toByteArray();
        } catch (IOException e) {
            return null;
        }
        if (data.length < 44) {
            return null;
        }
        if (!"RIFF".equals(new String(data, 0, 4, StandardCharsets.US_ASCII))
                || !"WAVE".equals(new String(data, 8, 4, StandardCharsets.US_ASCII))) {
            return null;
        }

        int audioFormat = -1;
        int channels = 0;
        int sampleRate = 0;
        int bitsPerSample = 0;
        int dataOffset = -1;
        int dataLength = 0;
        long extensibleSubFormat = -1;

        int pos = 12;
        while (pos + 8 <= data.length) {
            String id = new String(data, pos, 4, StandardCharsets.US_ASCII);
            long size = le32u(data, pos + 4);
            int body = pos + 8;
            if ("fmt ".equals(id)) {
                if (body + 16 > data.length) {
                    return null;
                }
                audioFormat = le16(data, body);
                channels = le16(data, body + 2);
                sampleRate = (int) le32u(data, body + 4);
                bitsPerSample = le16(data, body + 14);
                if (audioFormat == 0xFFFE && body + 40 <= data.length) {
                    extensibleSubFormat = le32u(data, body + 24);
                }
            } else if ("data".equals(id)) {
                dataOffset = body;
                long available = data.length - body;
                if (size <= 0 || size > available) {
                    dataLength = (int) available;
                } else {
                    dataLength = (int) size;
                }
                break;
            }
            long next = (long) body + size + (size & 1L);
            if (next <= pos || next > data.length) {
                break;
            }
            pos = (int) next;
        }

        boolean isPcm = audioFormat == 1 || (audioFormat == 0xFFFE && extensibleSubFormat == 1);
        if (!isPcm || channels < 1 || sampleRate <= 0 || dataOffset < 0 || dataLength <= 0) {
            return null;
        }
        if (bitsPerSample != 16 && bitsPerSample != 8) {
            return null;
        }

        byte[] pcm = convertToMono16(data, dataOffset, dataLength, channels, bitsPerSample);
        if (pcm == null || pcm.length == 0) {
            return null;
        }
        return new WavAudio(sampleRate, pcm);
    }

    private static byte[] convertToMono16(byte[] data, int offset, int length, int channels, int bits) {
        if (bits == 16) {
            int frameSize = channels * 2;
            int frames = length / frameSize;
            if (frames <= 0) {
                return null;
            }
            byte[] out = new byte[frames * 2];
            if (channels == 1) {
                System.arraycopy(data, offset, out, 0, frames * 2);
                return out;
            }
            for (int f = 0; f < frames; f++) {
                int sum = 0;
                for (int c = 0; c < channels; c++) {
                    int i = offset + f * frameSize + c * 2;
                    int sample = (short) ((data[i] & 0xFF) | (data[i + 1] << 8));
                    sum += sample;
                }
                int mixed = sum / channels;
                out[f * 2] = (byte) (mixed & 0xFF);
                out[f * 2 + 1] = (byte) ((mixed >> 8) & 0xFF);
            }
            return out;
        } else {
            int frames = length / channels;
            if (frames <= 0) {
                return null;
            }
            byte[] out = new byte[frames * 2];
            for (int f = 0; f < frames; f++) {
                int sum = 0;
                for (int c = 0; c < channels; c++) {
                    sum += data[offset + f * channels + c] & 0xFF;
                }
                int avg = sum / channels; // 0..255
                int sample = (avg - 128) << 8;
                out[f * 2] = (byte) (sample & 0xFF);
                out[f * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
            }
            return out;
        }
    }

    private static int le16(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
    }

    private static long le32u(byte[] b, int i) {
        return (b[i] & 0xFFL)
                | ((b[i + 1] & 0xFFL) << 8)
                | ((b[i + 2] & 0xFFL) << 16)
                | ((b[i + 3] & 0xFFL) << 24);
    }
}
