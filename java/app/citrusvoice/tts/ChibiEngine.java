package app.citrusvoice.tts;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/**
 * Japanese on-device TTS through the bundled native chibi runtime
 * ({@code libchibi.so}, built from {@code native/chibi-jni/} in GitHub Actions
 * with Rust 1.95.0 + Android NDK). The chibi-tts int4, chibi-yomi int4 and
 * words.tsv files are downloaded on demand into filesDir/mesm-models/chibi/
 * and verified by SHA-256; they are never bundled in the APK.
 *
 * Text is NFKC-normalized in Java (matching chibi-yomi's JS
 * String.normalize("NFKC") assumption), split into sentences like
 * chibi-runtime/js/frontend.js, and synthesized sentence by sentence so
 * cancellation is checked between sentences. All native calls are serialized
 * on NATIVE_LOCK because the Rust GGUF models are shared per handle.
 */
final class ChibiEngine implements AutoCloseable {
    static final String VOICE_ID = "chibi-ja";
    private static final float OUTPUT_SAMPLE_RATE = MesmAudio.SAMPLE_RATE;
    private static final Object NATIVE_LOCK = new Object();

    private static final boolean NATIVE_AVAILABLE;
    private static final String LOAD_ERROR;

    static {
        boolean ok = false;
        String error = "";
        try {
            System.loadLibrary("chibi");
            ok = true;
        } catch (Throwable t) {
            error = t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
        }
        NATIVE_AVAILABLE = ok;
        LOAD_ERROR = error;
    }

    private static native long nativeCreate(byte[] ttsGguf, byte[] yomiGguf, String wordsTsv);
    private static native long nativeCreateFromPaths(String ttsPath, String yomiPath, String wordsPath);
    private static native void nativeDestroy(long handle);
    private static native String[] nativeVoiceNames(long handle);
    private static native float nativeSampleRate(long handle);
    private static native float[] nativeSynthesize(long handle, String nfkcText, int voiceIndex,
                                                   float speed, float pitchShift, float pitchRange, int seed);
    private static native String nativeLastError();

    interface AudioConsumer {
        boolean onChunk(float[] samples, int offset, int count, boolean isLast);
        boolean isCancelled();
    }

    private long handle;
    private final float sampleRate;
    private final String[] voiceNames;
    private long lastInitMs = -1;
    private long lastSynthMs = 0;
    private long lastSynthSamples = 0;
    private int seedCounter = 1;

    static boolean isRuntimeAvailable() {
        return NATIVE_AVAILABLE;
    }

    static String unavailableReason() {
        if (NATIVE_AVAILABLE) {
            return "";
        }
        return LOAD_ERROR.isEmpty() ? "libchibi.so missing" : LOAD_ERROR;
    }

    /** True only when both libchibi.so and the three pinned chibi model files are present. */
    static boolean isReady(Context context) {
        return NATIVE_AVAILABLE && ChibiModels.areInstalled(context);
    }

    static String[] voiceNames(Context context) {
        if (!isReady(context)) {
            return new String[0];
        }
        ChibiEngine engine = null;
        try {
            engine = new ChibiEngine(context);
            return engine.voiceNames.clone();
        } catch (Throwable ignored) {
            return new String[0];
        } finally {
            if (engine != null) {
                engine.close();
            }
        }
    }

    ChibiEngine(Context context) throws IOException {
        if (!NATIVE_AVAILABLE) {
            throw new IOException("chibi native runtime unavailable (" + LOAD_ERROR + ")");
        }
        if (!ChibiModels.areInstalled(context)) {
            throw new IOException("chibi-tts model files not installed");
        }
        File[] files = ChibiModels.requiredFiles(context);
        long t0 = System.nanoTime();
        synchronized (NATIVE_LOCK) {
            long h = nativeCreateFromPaths(
                    files[0].getAbsolutePath(), files[1].getAbsolutePath(), files[2].getAbsolutePath());
            if (h == 0) {
                throw new IOException("chibi nativeCreate failed: " + safeLastError());
            }
            this.handle = h;
            boolean ok = false;
            try {
                this.voiceNames = nativeVoiceNames(h);
                this.sampleRate = nativeSampleRate(h);
                if (this.voiceNames == null || this.voiceNames.length == 0
                        || !Float.isFinite(this.sampleRate) || this.sampleRate < 8000f) {
                    throw new IOException("chibi model has no voices or invalid sample rate "
                            + this.sampleRate);
                }
                ok = true;
            } finally {
                if (!ok) {
                    nativeDestroy(h);
                    this.handle = 0;
                }
            }
        }
        this.lastInitMs = Math.max(0, Math.round((System.nanoTime() - t0) / 1e6));
    }

    synchronized float sampleRate() {
        return sampleRate;
    }

    synchronized String[] voiceNames() {
        return voiceNames.clone();
    }

    synchronized long lastInitMs() {
        return lastInitMs;
    }

    synchronized long lastSynthMs() {
        return lastSynthMs;
    }

    synchronized long lastSynthSamples() {
        return lastSynthSamples;
    }

    /**
     * Splits Japanese text into sentences (mirroring chibi-runtime/js/frontend.js),
     * normalizes with NFKC, and streams each sentence's waveform through consumer.
     * Cancellation is checked before every sentence.
     */
    synchronized void synthesizeStream(String text, float speed, int voiceIndex, AudioConsumer consumer) {
        if (handle == 0) {
            throw new IllegalStateException("chibi engine is closed");
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim();
        if (normalized.isEmpty()) {
            return;
        }
        List<String> sentences = sentences(finished(normalized));
        if (sentences.isEmpty()) {
            return;
        }
        lastSynthMs = 0;
        lastSynthSamples = 0;
        // Match chibi_tts::model::Model::synthesize's 0.25..=4.0 speed range.
        float effSpeed = (!Float.isFinite(speed) || speed <= 0f)
                ? 1.0f : Math.min(4.0f, Math.max(0.25f, speed));
        int voice = (voiceIndex >= 0 && voiceIndex < voiceNames.length) ? voiceIndex : 0;
        for (int i = 0; i < sentences.size(); i++) {
            if (consumer.isCancelled()) {
                return;
            }
            float[] wave;
            synchronized (NATIVE_LOCK) {
                if (handle == 0) {
                    throw new IllegalStateException("chibi engine is closed");
                }
                long t0 = System.nanoTime();
                wave = nativeSynthesize(handle, sentences.get(i), voice, effSpeed, 0f, 1f, seedCounter++);
                lastSynthMs += Math.max(0, Math.round((System.nanoTime() - t0) / 1e6));
            }
            if (wave == null || wave.length == 0) {
                continue;
            }
            if (Math.abs(sampleRate - OUTPUT_SAMPLE_RATE) > 1f) {
                wave = resample(wave, sampleRate, OUTPUT_SAMPLE_RATE);
            }
            lastSynthSamples += wave.length;
            boolean isLast = i == sentences.size() - 1;
            if (!consumer.onChunk(wave, 0, wave.length, isLast) || consumer.isCancelled()) {
                return;
            }
        }
    }

    private static float[] resample(float[] in, float srcRate, float dstRate) {
        int outLen = Math.max(1, Math.round(in.length * dstRate / srcRate));
        float[] out = new float[outLen];
        double step = (double) in.length / outLen;
        for (int i = 0; i < outLen; i++) {
            double pos = i * step;
            int j = (int) pos;
            double frac = pos - j;
            float a = in[Math.min(j, in.length - 1)];
            float b = in[Math.min(j + 1, in.length - 1)];
            out[i] = (float) (a + (b - a) * frac);
        }
        return out;
    }

    // --- Sentence splitting ported from chibi-runtime/js/frontend.js ---

    private static final String ENDS = "。．！？!?…";
    private static final String OPENING = "「『（(【〈《“‘";
    private static final String CLOSING = "」』）)】〉》\"'”’";

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || c == '\uFEFF';
    }

    private static boolean hasWord(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String finished(String text) {
        String body = text;
        int end = body.length();
        while (end > 0 && isSpace(body.charAt(end - 1))) {
            end--;
        }
        body = body.substring(0, end);
        if (body.isEmpty()) {
            return text;
        }
        while (end > 0 && CLOSING.indexOf(body.charAt(end - 1)) >= 0) {
            end--;
        }
        if (end > 0 && (ENDS + "、，,").indexOf(body.charAt(end - 1)) >= 0) {
            return text;
        }
        return body + "。";
    }

    private static boolean decimalPoint(String line, int i) {
        return line.charAt(i) == '．' && i > 0 && i + 1 < line.length()
                && Character.isDigit(line.charAt(i - 1)) && Character.isDigit(line.charAt(i + 1));
    }

    private static List<String> sentences(String text) {
        List<String> parts = new ArrayList<>();
        for (String line : text.split("[\\r\\n]+")) {
            String trimmed = line;
            int a = 0;
            int b = trimmed.length();
            while (a < b && isSpace(trimmed.charAt(a))) a++;
            while (b > a && isSpace(trimmed.charAt(b - 1))) b--;
            trimmed = trimmed.substring(a, b);
            StringBuilder current = new StringBuilder();
            int depth = 0;
            boolean ended = false;
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (ended && (CLOSING.indexOf(c) >= 0 || ENDS.indexOf(c) >= 0)) {
                    if (!parts.isEmpty()) {
                        parts.set(parts.size() - 1, parts.get(parts.size() - 1) + c);
                    }
                    continue;
                }
                ended = false;
                current.append(c);
                if (OPENING.indexOf(c) >= 0) {
                    depth++;
                } else if (CLOSING.indexOf(c) >= 0 && depth > 0) {
                    depth--;
                } else if (ENDS.indexOf(c) >= 0 && depth == 0 && !decimalPoint(trimmed, i)) {
                    parts.add(current.toString());
                    current.setLength(0);
                    ended = true;
                }
            }
            String rest = current.toString().trim();
            if (!rest.isEmpty()) {
                parts.add(current.toString());
            }
        }
        List<String> merged = new ArrayList<>();
        for (String part : parts) {
            if (!merged.isEmpty() && !hasWord(part)) {
                merged.set(merged.size() - 1, merged.get(merged.size() - 1) + part);
            } else {
                merged.add(part);
            }
        }
        List<String> out = new ArrayList<>();
        for (String part : merged) {
            if (hasWord(part)) {
                out.add(part.trim());
            }
        }
        return out;
    }

    private static String safeLastError() {
        try {
            String err = nativeLastError();
            return err == null ? "" : err;
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    @Override
    public synchronized void close() {
        synchronized (NATIVE_LOCK) {
            long h = handle;
            handle = 0;
            if (h != 0) {
                try {
                    nativeDestroy(h);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
