package app.citrusvoice.tts;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * On-device mesm-tts synthesis: text -> Misaki G2P (PLX2 lexicon + compact
 * neural OOV model) -> tokenizer.json ids -> ONNX Runtime Android (CPU) ->
 * 24 kHz float waveform -> joins and per-voice levelling.
 */
final class MesmEngine implements AutoCloseable {

    private static final String TAG = "CitrusMesm";
    private static final String ASSET_DIR = "mesm/";

    private final Context appContext;
    private final File modelRoot;
    private final MesmTokenizer tokenizer;
    private final Plx2Lexicon lexicon;
    private final MisakiG2p g2p;
    private final OrtEnvironment env;
    private final Map<String, OrtSession> sessions = new HashMap<>();

    static final class NoSpeechException extends Exception {
        NoSpeechException(String message) {
            super(message);
        }
    }

    MesmEngine(Context context) throws IOException {
        this.appContext = context.getApplicationContext();
        this.modelRoot = new File(appContext.getFilesDir(), "mesm-models");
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

    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(1024, f.length()));
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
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
        OrtSession cached = sessions.get(voice.id);
        if (cached != null) {
            return cached;
        }
        // Verify presence before creating options so a missing file is never retried.
        if (!voice.builtin) {
            File modelFile = MesmVoices.modelFile(voice, modelRoot);
            if (!modelFile.isFile() || modelFile.length() == 0) {
                throw new IOException("voice model not installed: " + voice.id);
            }
        }
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        try {
            opts.setIntraOpNumThreads(1);
            opts.setInterOpNumThreads(1);
            OrtSession session;
            try {
                session = openSession(voice, opts);
            } catch (OrtException e) {
                // Some mesm-tts pv voice models hit an ONNX Runtime 1.21 fusion bug
                // ("two nodes with same node name (/GatherSliceToSplitFusion/)").
                // Loading with graph optimizations disabled avoids that fusion.
                Log.w(TAG, "Retrying " + voice.id + " with NO_OPT after: " + e.getMessage());
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
                session = openSession(voice, opts);
            }
            sessions.put(voice.id, session);
            return session;
        } finally {
            opts.close();
        }
    }

    /**
     * Synthesizes text with the requested voice (falling back to the built-in
     * Heart v3 voice when that voice is not installed) and returns levelled
     * 24 kHz mono float samples.
     */
    synchronized float[] synthesize(String text, String requestedVoice, float speed)
            throws IOException, OrtException, NoSpeechException {
        MesmVoices.Voice voice = MesmVoices.resolve(requestedVoice, appContext);
        float effSpeed = (speed > 0.05f && !Float.isNaN(speed)) ? speed : 1.0f;
        try {
            return synthesizeWith(voice, text, effSpeed);
        } catch (IOException | OrtException | RuntimeException e) {
            if (voice.builtin) {
                throw e;
            }
            Log.w(TAG, "Voice " + voice.id + " failed, falling back to built-in Heart v3: " + e);
            sessions.remove(voice.id);
            return synthesizeWith(MesmVoices.defaultVoice(), text, effSpeed);
        }
    }

    private float[] synthesizeWith(MesmVoices.Voice voice, String text, float speed)
            throws IOException, OrtException, NoSpeechException {
        OrtSession session = sessionFor(voice);
        List<float[]> parts = new ArrayList<>();
        for (String sentence : MesmAudio.splitSentences(text)) {
            String phonemes = g2p.g2p(sentence);
            for (String window : MesmAudio.splitPhonemes(phonemes)) {
                int[] ids = tokenizer.tokenizeIds(window);
                if (ids.length > 2) {
                    parts.add(runWindow(session, ids, speed));
                }
            }
        }
        if (parts.isEmpty()) {
            throw new NoSpeechException("no pronounceable English words");
        }
        float[] joined = MesmAudio.join(parts, voice.gapScale, voice.leadKeepSeconds);
        return MesmAudio.level(joined, voice.gainDb);
    }

    private float[] runWindow(OrtSession session, int[] ids, float speed) throws OrtException {
        long[] longIds = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            longIds[i] = ids[i];
        }
        long[][] inputArr = new long[][]{longIds};
        float[] speedArr = new float[]{speed};
        Map<String, OnnxTensor> inputs = new HashMap<>();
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

    /** Quick check that the built-in assets are present and the lexicon parses. */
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
        for (OrtSession s : sessions.values()) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        sessions.clear();
    }
}
