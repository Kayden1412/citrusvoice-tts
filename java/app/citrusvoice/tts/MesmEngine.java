package app.citrusvoice.tts;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * On-device mesm-tts synthesis: text -> Misaki G2P (PLX2 lexicon + compact
 * neural OOV model) -> tokenizer.json ids -> ONNX Runtime Android (CPU) ->
 * 24 kHz float waveform, streamed window by window.
 */
final class MesmEngine implements AutoCloseable {

    private static final String TAG = "CitrusMesm";
    private static final String ASSET_DIR = "mesm/";
    private static final int MAX_CACHED_SESSIONS = 2;
    /** Bump when the bundled ONNX asset changes so the extracted copy is refreshed. */
    private static final int BUILTIN_MODEL_VERSION = 1;

    /**
     * ONNX Runtime intra-op threads. Capped at 2: phones often report 8 cores,
     * but these small audio graphs gain little from more workers while extra
     * threads add scheduling overhead, latency and memory/heat pressure.
     */
    private static final int INTRA_OP_THREADS = Math.min(2,
            Math.max(1, Runtime.getRuntime().availableProcessors() / 2));

    /** Receives levelled 24 kHz float windows as soon as they are synthesized. */
    interface AudioConsumer {
        /** @return false to stop synthesis (normal cancellation, not an error). */
        boolean onChunk(float[] samples, int offset, int count, boolean isLast);

        /** Checked before every sentence and ONNX window for prompt cancellation. */
        boolean isCancelled();
    }

    static final class NoSpeechException extends Exception {
        NoSpeechException(String message) {
            super(message);
        }
    }

    private static final class CachedSession {
        final OrtSession ort;
        final PdnV3Engine pdn;
        final long fileLength;
        final long lastModified;

        CachedSession(OrtSession ort, PdnV3Engine pdn, long fileLength, long lastModified) {
            this.ort = ort;
            this.pdn = pdn;
            this.fileLength = fileLength;
            this.lastModified = lastModified;
        }
    }

    private final Context appContext;
    private final File modelRoot;
    private final MesmTokenizer tokenizer;
    private final Plx2Lexicon lexicon;
    private final MisakiG2p g2p;
    private final OrtEnvironment env;
    private final Map<String, OnnxTensor> inputTensors = new HashMap<>(2);
    /** Last synthesis timings (milliseconds), for the status line / benchmark. */
    private long lastInitMs = -1;
    private long lastSynthMs = 0;
    private long lastSynthSamples = 0;
    private final LongBuffer idBuffer = ByteBuffer.allocateDirect(MesmTokenizer.MAX_IDS * 8)
            .order(ByteOrder.nativeOrder())
            .asLongBuffer();
    private OnnxTensor speedTensor;
    private float speedTensorValue = Float.NaN;

    /** Bounded LRU so switching between many voices never accumulates ONNX arenas. */
    private final LinkedHashMap<String, CachedSession> sessions =
            new LinkedHashMap<String, CachedSession>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSession> eldest) {
                    if (size() > MAX_CACHED_SESSIONS) {
                        closeSession(eldest.getValue());
                        return true;
                    }
                    return false;
                }
            };

    /** Voices that needed NO_OPT on their first cold load remember it for later loads. */
    private final Set<String> noOptVoiceIds = new HashSet<>();
    private int generation = MesmVoices.modelGeneration();

    MesmEngine(Context context) throws IOException {
        this.appContext = context.getApplicationContext();
        this.modelRoot = MesmVoices.modelRoot(appContext);
        if (!modelRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            modelRoot.mkdirs();
        }
        byte[] tokenizerBytes = readAsset(appContext, ASSET_DIR + "tokenizer.json");
        byte[] plxBytes = readAsset(appContext, ASSET_DIR + "us.plx2");
        this.tokenizer = new MesmTokenizer(tokenizerBytes);
        this.lexicon = Plx2Lexicon.parse(plxBytes);
        this.g2p = new MisakiG2p(lexicon);
        this.env = OrtEnvironment.getEnvironment();
    }

    private static byte[] readAsset(Context context, String name) throws IOException {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String readSmallText(File file) {
        if (!file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[64];
            int n = in.read(buf);
            if (n <= 0) {
                return "";
            }
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeSmallText(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void copyAsset(Context context, String name, File dest) throws IOException {
        try (InputStream in = context.getAssets().open(name);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    /**
     * Extracts the bundled ONNX model once into app-private storage, so ORT can
     * open it from a file path instead of copying 2.6 MB through a Java byte[].
     * A missing, wrong-size or older-version copy is re-extracted atomically.
     */
    private synchronized File ensureBuiltinModelFile(MesmVoices.Voice voice) throws IOException {
        File dest = MesmVoices.modelFile(voice, modelRoot);
        File marker = new File(dest.getPath() + ".version");
        String expectedMarker = BUILTIN_MODEL_VERSION + ":" + voice.approxBytes;
        if (dest.isFile() && dest.length() > 0
                && (voice.approxBytes <= 0 || dest.length() == voice.approxBytes)
                && expectedMarker.equals(readSmallText(marker))) {
            return dest;
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create model directory: " + parent);
        }
        File tmp = new File(dest.getPath() + ".tmp");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        try {
            copyAsset(appContext, ASSET_DIR + voice.repoPath, tmp);
            if (voice.approxBytes > 0 && tmp.length() != voice.approxBytes) {
                throw new IOException("built-in model size mismatch: " + tmp.length()
                        + " != " + voice.approxBytes);
            }
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (!tmp.renameTo(dest)) {
                throw new IOException("cannot move built-in model into place: " + dest);
            }
            writeSmallText(marker, expectedMarker);
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        return dest;
    }

    private static void closeQuietly(OrtSession session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeSession(CachedSession cached) {
        if (cached == null) {
            return;
        }
        closeQuietly(cached.ort);
        if (cached.pdn != null) {
            try {
                cached.pdn.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Reopens sessions if a voice file was deleted or re-downloaded anywhere in the app. */
    synchronized void syncModelGeneration() {
        int current = MesmVoices.modelGeneration();
        if (current != generation) {
            generation = current;
            clearSessions();
        }
    }

    /** Closes the cached session for a single voice (e.g. after a download error). */
    synchronized void evict(String voiceId) {
        closeSession(sessions.remove(voiceId));
    }

    private void clearSessions() {
        for (CachedSession cached : sessions.values()) {
            closeSession(cached);
        }
        sessions.clear();
    }

    /** Built-in assets are static; downloaded models are tracked by length + mtime. */
    private long[] fileSignature(MesmVoices.Voice voice) {
        if (voice.builtin) {
            return new long[]{-1L, -1L};
        }
        File f = MesmVoices.modelFile(voice, modelRoot);
        return new long[]{f.length(), f.lastModified()};
    }

    private OrtSession openSession(MesmVoices.Voice voice, OrtSession.SessionOptions opts)
            throws IOException, OrtException {
        if (voice.builtin) {
            File modelFile = ensureBuiltinModelFile(voice);
            return env.createSession(modelFile.getAbsolutePath(), opts);
        }
        File modelFile = MesmVoices.modelFile(voice, modelRoot);
        if (!modelFile.isFile() || modelFile.length() == 0) {
            throw new IOException("voice model not installed: " + voice.id);
        }
        return env.createSession(modelFile.getAbsolutePath(), opts);
    }

    private CachedSession sessionFor(MesmVoices.Voice voice) throws IOException, OrtException {
        syncModelGeneration();
        long[] sig = fileSignature(voice);
        CachedSession cached = sessions.get(voice.id);
        boolean sameKind = cached != null && (voice.isPdnV3() ? cached.pdn != null : cached.ort != null);
        if (cached != null && sameKind && cached.fileLength == sig[0] && cached.lastModified == sig[1]) {
            lastInitMs = 0; // session already open
            return cached;
        }
        if (cached != null) {
            sessions.remove(voice.id);
            closeSession(cached);
        }
        // Verify presence before creating options so a missing file is never retried.
        if (!voice.builtin) {
            File modelFile = MesmVoices.modelFile(voice, modelRoot);
            if (!modelFile.isFile() || modelFile.length() == 0) {
                throw new IOException("voice model not installed: " + voice.id);
            }
        }
        if (voice.isPdnV3()) {
            if (!PdnV3Engine.isRuntimeAvailable()) {
                throw new IOException("pdn v3 runtime unavailable: "
                        + PdnV3Engine.unavailableReason());
            }
            File modelFile = MesmVoices.modelFile(voice, modelRoot);
            PdnV3Engine pdn = null;
            long t0 = System.nanoTime();
            try {
                pdn = new PdnV3Engine(appContext, modelFile);
                CachedSession opened = new CachedSession(null, pdn, sig[0], sig[1]);
                sessions.put(voice.id, opened);
                lastInitMs = Math.max(0, Math.round((System.nanoTime() - t0) / 1e6));
                return opened;
            } catch (IOException | RuntimeException e) {
                if (pdn != null) {
                    try {
                        pdn.close();
                    } catch (Throwable ignored) {
                    }
                }
                throw e;
            }
        }
        long t0 = System.nanoTime();
        boolean noOpt = voice.noOptByDefault || noOptVoiceIds.contains(voice.id);
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        try {
            opts.setIntraOpNumThreads(INTRA_OP_THREADS);
            opts.setInterOpNumThreads(1);
            if (noOpt) {
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
            }
            OrtSession session;
            try {
                session = openSession(voice, opts);
            } catch (OrtException e) {
                if (noOpt) {
                    throw e;
                }
                // Some mesm-tts pv voice models hit an ONNX Runtime 1.21 fusion bug
                // ("two nodes with same node name (/GatherSliceToSplitFusion/)").
                // Loading with graph optimizations disabled avoids that fusion;
                // remember this voice so future cold loads skip the failed attempt.
                Log.w(TAG, "Retrying " + voice.id + " with NO_OPT after: " + e.getMessage());
                noOptVoiceIds.add(voice.id);
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
                session = openSession(voice, opts);
            }
            CachedSession opened = new CachedSession(session, null, sig[0], sig[1]);
            sessions.put(voice.id, opened);
            lastInitMs = Math.max(0, Math.round((System.nanoTime() - t0) / 1e6));
            return opened;
        } finally {
            opts.close();
        }
    }

    /** Last voice-session open time in ms (0 for a cached session, -1 if none). */
    synchronized long lastInitMs() {
        return lastInitMs;
    }

    /** Total time spent in runWindow() for the last synthesizeStream() call. */
    synchronized long lastSynthMs() {
        return lastSynthMs;
    }

    /** Total raw waveform samples produced by the last synthesizeStream() call. */
    synchronized long lastSynthSamples() {
        return lastSynthSamples;
    }

    /** Opens and caches a voice session ahead of the first synthesis request. */
    synchronized void prewarm(MesmVoices.Voice voice) throws IOException, OrtException {
        if (voice != null) {
            sessionFor(voice);
        }
    }

    /**
     * Processes the utterance sentence by sentence: G2P and tokenize one
     * sentence, stream its windows, then move to the next. Falls back to the
     * built-in Heart v2f-lite voice from the current window when another
     * voice fails before any audio has been emitted.
     */
    synchronized void synthesizeStream(String text, String requestedVoice, float speed,
                                       AudioConsumer consumer)
            throws IOException, OrtException, NoSpeechException {
        List<String> sentences = MesmAudio.splitSentences(text);
        float effSpeed = (speed > 0.05f && !Float.isNaN(speed)) ? speed : 1.0f;
        MesmVoices.Voice activeVoice = MesmVoices.resolve(requestedVoice, appContext);
        final boolean[] audioDelivered = {false};
        AudioConsumer tracking = new AudioConsumer() {
            @Override
            public boolean onChunk(float[] samples, int offset, int count, boolean isLast) {
                audioDelivered[0] = true;
                return consumer.onChunk(samples, offset, count, isLast);
            }

            @Override
            public boolean isCancelled() {
                return consumer.isCancelled();
            }
        };

        CachedSession session = null;
        boolean sessionOpen = false;
        lastSynthMs = 0;
        lastSynthSamples = 0;
        boolean firstWindow = true;
        boolean anyWindow = false;
        boolean emitted = false;
        int lastSentence = sentences.size() - 1;
        for (int si = 0; si < sentences.size(); si++) {
            if (consumer.isCancelled()) {
                return;
            }
            String sentence = sentences.get(si);
            String phonemes = g2p.g2p(sentence);
            List<String> windows = MesmAudio.splitPhonemes(phonemes);
            for (int wi = 0; wi < windows.size(); wi++) {
                if (consumer.isCancelled()) {
                    return;
                }
                int[] ids = tokenizer.tokenizeIds(windows.get(wi));
                if (ids.length <= 2) {
                    continue;
                }
                boolean isFirst = firstWindow;
                boolean isLast = si == lastSentence && wi == windows.size() - 1;
                firstWindow = false;
                anyWindow = true;

                float[] raw;
                while (true) {
                    try {
                        if (!sessionOpen) {
                            session = sessionFor(activeVoice);
                            sessionOpen = true;
                        }
                        long t0 = System.nanoTime();
                        raw = runWindow(session, activeVoice, ids, effSpeed);
                        lastSynthMs += Math.max(0, Math.round((System.nanoTime() - t0) / 1e6));
                        lastSynthSamples += raw.length;
                        break;
                    } catch (IOException | OrtException | RuntimeException e) {
                        if (activeVoice.builtin || audioDelivered[0] || consumer.isCancelled()) {
                            throw e;
                        }
                        Log.w(TAG, "Voice " + activeVoice.id
                                + " failed, falling back to built-in Heart v2f-lite: " + e);
                        evict(activeVoice.id);
                        session = null;
                        sessionOpen = false;
                        activeVoice = MesmVoices.defaultVoice();
                    }
                }
                if (raw.length == 0) {
                    continue;
                }
                int[] trim = MesmAudio.trimRange(raw, isFirst, isLast,
                        activeVoice.gapScale, activeVoice.leadKeepSeconds);
                int from = trim[0];
                int count = trim[1] - from;
                if (count <= 0) {
                    continue;
                }
                MesmAudio.applyFade(raw, from, trim[1], trim[2], trim[3]);
                MesmAudio.levelInPlace(raw, from, trim[1], activeVoice.linearGain);
                emitted = true;
                if (!tracking.onChunk(raw, from, count, isLast)) {
                    return;
                }
            }
        }
        if (!anyWindow) {
            if (consumer.isCancelled()) {
                return;
            }
            throw new NoSpeechException("no pronounceable English words");
        }
        if (!emitted && !consumer.isCancelled()) {
            throw new NoSpeechException("no synthesized audio");
        }
    }

    private float[] runWindow(CachedSession session, MesmVoices.Voice voice, int[] ids, float speed)
            throws OrtException {
        if (voice.isPdnV3()) {
            return session.pdn.synthesize(ids, speed);
        }
        return runOnnxWindow(session.ort, ids, speed);
    }

    private float[] runOnnxWindow(OrtSession session, int[] ids, float speed) throws OrtException {
        if (speedTensor == null || Float.compare(speed, speedTensorValue) != 0) {
            if (speedTensor != null) {
                inputTensors.remove("speed");
                speedTensor.close();
                speedTensor = null;
            }
            speedTensor = OnnxTensor.createTensor(env, new float[]{speed});
            speedTensorValue = speed;
        }
        idBuffer.clear();
        for (int i = 0; i < ids.length; i++) {
            idBuffer.put(ids[i]);
        }
        idBuffer.flip();
        OnnxTensor inputTensor = OnnxTensor.createTensor(env, idBuffer, new long[]{1, ids.length});
        try {
            inputTensors.put("input_ids", inputTensor);
            inputTensors.put("speed", speedTensor);
            try (OrtSession.Result result = session.run(inputTensors)) {
                OnnxValue value = result.size() > 0 ? result.get(0) : null;
                if (value == null) {
                    return new float[0];
                }
                Object raw = value.getValue();
                if (raw instanceof float[][]) {
                    float[][] arr = (float[][]) raw;
                    return arr.length > 0 ? arr[0] : new float[0];
                }
                if (raw instanceof float[]) {
                    return (float[]) raw;
                }
                if (raw instanceof Object[]) {
                    Object[] arr = (Object[]) raw;
                    if (arr.length > 0 && arr[0] instanceof float[]) {
                        return (float[]) arr[0];
                    }
                }
                throw new IllegalStateException("Unexpected waveform output type: "
                        + (raw == null ? "null" : raw.getClass().getName()));
            }
        } finally {
            inputTensors.remove("input_ids");
            inputTensor.close();
        }
    }

    /** Quick check that the built-in assets are present. */
    static boolean assetsPresent(Context context) {
        try (InputStream a = context.getAssets().open(ASSET_DIR + "tokenizer.json");
             InputStream b = context.getAssets().open(ASSET_DIR + "us.plx2");
             InputStream c = context.getAssets().open(ASSET_DIR + MesmVoices.DEFAULT_REPO_PATH)) {
            return a.read() >= 0 && b.read() >= 0 && c.read() >= 0;
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public synchronized void close() {
        clearSessions();
        inputTensors.clear();
        if (speedTensor != null) {
            try {
                speedTensor.close();
            } catch (Throwable ignored) {
            }
            speedTensor = null;
        }
        speedTensorValue = Float.NaN;
    }
}
