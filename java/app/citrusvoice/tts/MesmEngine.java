package app.citrusvoice.tts;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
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
        final OrtSession session;
        final long fileLength;
        final long lastModified;

        CachedSession(OrtSession session, long fileLength, long lastModified) {
            this.session = session;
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

    /** Bounded LRU so switching between many voices never accumulates ONNX arenas. */
    private final LinkedHashMap<String, CachedSession> sessions =
            new LinkedHashMap<String, CachedSession>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSession> eldest) {
                    if (size() > MAX_CACHED_SESSIONS) {
                        closeQuietly(eldest.getValue().session);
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

    private static void closeQuietly(OrtSession session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (Throwable ignored) {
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
        CachedSession cached = sessions.remove(voiceId);
        closeQuietly(cached != null ? cached.session : null);
    }

    private void clearSessions() {
        for (CachedSession cached : sessions.values()) {
            closeQuietly(cached.session);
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
            byte[] modelBytes = readAsset(appContext, ASSET_DIR + voice.repoPath);
            return env.createSession(modelBytes, opts);
        }
        File modelFile = MesmVoices.modelFile(voice, modelRoot);
        if (!modelFile.isFile() || modelFile.length() == 0) {
            throw new IOException("voice model not installed: " + voice.id);
        }
        return env.createSession(modelFile.getAbsolutePath(), opts);
    }

    private OrtSession sessionFor(MesmVoices.Voice voice) throws IOException, OrtException {
        syncModelGeneration();
        long[] sig = fileSignature(voice);
        CachedSession cached = sessions.get(voice.id);
        if (cached != null && cached.fileLength == sig[0] && cached.lastModified == sig[1]) {
            return cached.session;
        }
        if (cached != null) {
            sessions.remove(voice.id);
            closeQuietly(cached.session);
        }
        // Verify presence before creating options so a missing file is never retried.
        if (!voice.builtin) {
            File modelFile = MesmVoices.modelFile(voice, modelRoot);
            if (!modelFile.isFile() || modelFile.length() == 0) {
                throw new IOException("voice model not installed: " + voice.id);
            }
        }
        boolean noOpt = voice.noOptByDefault || noOptVoiceIds.contains(voice.id);
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        try {
            opts.setIntraOpNumThreads(1);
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
            sessions.put(voice.id, new CachedSession(session, sig[0], sig[1]));
            return session;
        } finally {
            opts.close();
        }
    }

    /**
     * Plans the whole utterance (cheap G2P, no audio buffering), then streams
     * each phoneme window to the consumer as soon as ONNX returns its waveform.
     * Falls back to the built-in Heart v2f-lite voice when another voice fails
     * before any audio has been emitted.
     */
    synchronized void synthesizeStream(String text, String requestedVoice, float speed,
                                       AudioConsumer consumer)
            throws IOException, OrtException, NoSpeechException {
        List<int[]> plan = new ArrayList<>();
        for (String sentence : MesmAudio.splitSentences(text)) {
            if (consumer.isCancelled()) {
                return;
            }
            String phonemes = g2p.g2p(sentence);
            for (String window : MesmAudio.splitPhonemes(phonemes)) {
                int[] ids = tokenizer.tokenizeIds(window);
                if (ids.length > 2) {
                    plan.add(ids);
                }
            }
        }
        if (plan.isEmpty()) {
            throw new NoSpeechException("no pronounceable English words");
        }
        int[][] windows = plan.toArray(new int[0][]);
        float effSpeed = (speed > 0.05f && !Float.isNaN(speed)) ? speed : 1.0f;
        MesmVoices.Voice voice = MesmVoices.resolve(requestedVoice, appContext);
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
        boolean emitted;
        try {
            emitted = streamWith(voice, windows, effSpeed, tracking);
        } catch (IOException | OrtException | RuntimeException e) {
            if (voice.builtin || audioDelivered[0] || consumer.isCancelled()) {
                throw e;
            }
            Log.w(TAG, "Voice " + voice.id + " failed, falling back to built-in Heart v2f-lite: " + e);
            evict(voice.id);
            emitted = streamWith(MesmVoices.defaultVoice(), windows, effSpeed, tracking);
        }
        if (!emitted && !consumer.isCancelled()) {
            throw new NoSpeechException("no synthesized audio");
        }
    }

    private boolean streamWith(MesmVoices.Voice voice, int[][] windows, float speed,
                               AudioConsumer consumer) throws IOException, OrtException {
        OrtSession session = sessionFor(voice);
        boolean emitted = false;
        for (int i = 0; i < windows.length; i++) {
            if (consumer.isCancelled()) {
                return emitted;
            }
            float[] raw = runWindow(session, windows[i], speed);
            if (raw.length == 0) {
                continue;
            }
            int[] trim = MesmAudio.trimRange(raw, i == 0, i == windows.length - 1,
                    voice.gapScale, voice.leadKeepSeconds);
            int from = trim[0];
            int count = trim[1] - from;
            if (count <= 0) {
                continue;
            }
            MesmAudio.applyFade(raw, from, trim[1], trim[2], trim[3]);
            MesmAudio.levelInPlace(raw, from, trim[1], voice.gainDb);
            emitted = true;
            if (!consumer.onChunk(raw, from, count, i == windows.length - 1)) {
                return emitted;
            }
        }
        return emitted;
    }

    private float[] runWindow(OrtSession session, int[] ids, float speed) throws OrtException {
        long[] longIds = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            longIds[i] = ids[i];
        }
        long[][] inputArr = new long[][]{longIds};
        float[] speedArr = new float[]{speed};
        Map<String, OnnxTensor> inputs = new HashMap<>(2);
        OnnxTensor inputTensor = null;
        OnnxTensor speedTensor = null;
        try {
            inputTensor = OnnxTensor.createTensor(env, inputArr);
            speedTensor = OnnxTensor.createTensor(env, speedArr);
            inputs.put("input_ids", inputTensor);
            inputs.put("speed", speedTensor);
            try (OrtSession.Result result = session.run(inputs)) {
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
            if (inputTensor != null) {
                inputTensor.close();
            }
            if (speedTensor != null) {
                speedTensor.close();
            }
            inputs.clear();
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
    }
}
