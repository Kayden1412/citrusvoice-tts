package app.citrusvoice.tts;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Catalog of public mesmertech/mesm-tts voices (Apache-2.0), loaded from
 * assets/mesm/voices.json so metadata has one source of truth. Heart v2f-lite
 * ships inside the APK; every other Heart v2 ONNX model (including the fp32
 * *_noint8.onnx twins), Heart v3/v4 pdn models and Phonon (pv) voices can be
 * downloaded from Hugging Face into app-private storage by MesmModelDownloader.
 * pdn v3 voices need the bundled native libpdnwasm.so runtime; when it is
 * absent they are marked unavailable and never selected.
 */
final class MesmVoices {

    static final String DEFAULT_ID = "heart-v2f-lite";
    static final String DEFAULT_REPO_PATH = "onnx/heart/v2f_lite.onnx";

    enum Backend {
        ONNX,
        PDN_V3
    }

    private static final String CATALOG_ASSET = "mesm/voices.json";
    private static final String PREFS_NAME = "citrusvoice_prefs";
    private static final String KEY_SELECTED_VOICE = "selected_mesm_voice";
    private static final AtomicInteger MODEL_GENERATION = new AtomicInteger(1);
    private static volatile Voice[] cachedCatalog;

    static final class Voice {
        final String id;
        final String label;
        final String repoPath;
        final String sha256;
        final long approxBytes;
        final float gainDb;
        final float linearGain;
        final float gapScale;
        final float leadKeepSeconds;
        final boolean builtin;
        /** Phonon (pv) ONNX graphs hit an ORT 1.21 fusion bug; load them with NO_OPT. */
        final boolean noOptByDefault;
        final Backend backend;
        /** Shown in the model list: "ONNX", "ONNX fp32" or "pdn v3". */
        final String formatLabel;

        Voice(String id, String label, String repoPath, String sha256, long approxBytes,
              float gainDb, float gapScale, float leadKeepSeconds, boolean builtin,
              boolean noOptByDefault, Backend backend) {
            this.id = id;
            this.label = label;
            this.repoPath = repoPath;
            this.sha256 = sha256;
            this.approxBytes = approxBytes;
            this.gainDb = gainDb;
            this.linearGain = (float) Math.pow(10.0, gainDb / 20.0);
            this.gapScale = gapScale;
            this.leadKeepSeconds = leadKeepSeconds;
            this.builtin = builtin;
            this.noOptByDefault = noOptByDefault;
            this.backend = backend;
            this.formatLabel = backend == Backend.PDN_V3 ? "pdn v3"
                    : (repoPath.endsWith("_noint8.onnx") ? "ONNX fp32" : "ONNX");
        }

        boolean isPdnV3() {
            return backend == Backend.PDN_V3;
        }

        /** pdn v3 voices require the bundled native WASM runtime; ONNX voices do not. */
        boolean isRuntimeAvailable() {
            return backend != Backend.PDN_V3 || PdnV3Engine.isRuntimeAvailable();
        }
    }

    static Voice[] catalog(Context context) {
        Voice[] local = cachedCatalog;
        if (local != null) {
            return local;
        }
        synchronized (MesmVoices.class) {
            if (cachedCatalog == null) {
                cachedCatalog = loadCatalog(context.getApplicationContext());
            }
            return cachedCatalog;
        }
    }

    private static Voice[] loadCatalog(Context context) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = context.getAssets().open(CATALOG_ASSET)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            Object root = new MesmJson(new String(out.toByteArray(), StandardCharsets.UTF_8)).parse();
            Object voicesObj = asMap(root).get("voices");
            if (!(voicesObj instanceof Map)) {
                throw new IOException("voices.json has no voices object");
            }
            Map<String, Object> voices = asMap(voicesObj);
            List<Voice> result = new ArrayList<>();

            // Heart v2 ONNX models first (built-in default, then the two optional int8 ones).
            Map<String, Object> heart = asMap(voices.get("heart"));
            float heartGain = num(heart.get("gain_db"), 2.4f);
            Map<String, Object> heartModels = asMap(heart.get("models"));
            String[] heartOrder = {"v2f_lite", "v2g", "v2f"};
            for (String modelKey : heartOrder) {
                Map<String, Object> model = asMap(heartModels.get(modelKey));
                if (model.isEmpty()) {
                    continue;
                }
                String onnxPath = str(model.get("onnx"));
                if (onnxPath.isEmpty()) {
                    continue;
                }
                Map<String, Object> fileInfo = findFile(model.get("files"), onnxPath, ".onnx");
                boolean builtin = DEFAULT_REPO_PATH.equals(onnxPath);
                String name = modelKey.replace('_', '-');
                String id = "heart-" + name;
                String label = "Heart " + name + " (US female"
                        + (builtin ? ", built-in" : "") + ")";
                result.add(new Voice(id, label, onnxPath,
                        str(fileInfo.get("sha256")), (long) num(fileInfo.get("bytes"), 0),
                        heartGain, 1.0f, 0.02f, builtin, false, Backend.ONNX));
            }

            // Phonon (pv) voices, in the order listed by voices.json.
            for (Map.Entry<String, Object> entry : voices.entrySet()) {
                if ("heart".equals(entry.getKey())) {
                    continue;
                }
                Map<String, Object> x = asMap(entry.getValue());
                String onnxPath = str(x.get("onnx"));
                if (onnxPath.isEmpty()) {
                    continue;
                }
                Map<String, Object> fileInfo = findFile(x.get("files"), onnxPath, ".onnx");
                Map<String, Object> join = asMap(x.get("join"));
                String accent = str(x.get("accent")).toUpperCase(Locale.ROOT);
                String gender = str(x.get("gender"));
                String name = str(x.get("name"));
                if (name.isEmpty()) {
                    name = entry.getKey();
                }
                String label = accent.isEmpty() ? name : name + " (" + accent + " " + gender + ")";
                boolean isPv = "pv".equalsIgnoreCase(str(x.get("engine")));
                result.add(new Voice(entry.getKey(), label, onnxPath,
                        str(fileInfo.get("sha256")), (long) num(fileInfo.get("bytes"), 0),
                        num(x.get("gain_db"), 0f),
                        num(join.get("gap_scale"), 1.0f),
                        num(join.get("lead_keep_s"), 0.02f),
                        false, isPv, Backend.ONNX));
            }

            // Heart v2 fp32-compute ONNX twins (*_noint8.onnx), downloadable.
            for (String modelKey : heartOrder) {
                Map<String, Object> model = asMap(heartModels.get(modelKey));
                if (model.isEmpty()) {
                    continue;
                }
                String fp32Path = str(model.get("onnx_fp32_compute"));
                if (fp32Path.isEmpty()) {
                    continue;
                }
                Map<String, Object> fileInfo = findFile(model.get("files"), fp32Path, "_noint8.onnx");
                String name = modelKey.replace('_', '-');
                String id = "heart-" + name + "-fp32";
                String label = "Heart " + name + " (US female, fp32)";
                result.add(new Voice(id, label, fp32Path,
                        str(fileInfo.get("sha256")), (long) num(fileInfo.get("bytes"), 0),
                        heartGain, 1.0f, 0.02f, false, false, Backend.ONNX));
            }

            // Heart v3 pdn WebAssembly models (newest first: v4, v3, v2g_v3).
            Map<String, Object> v3Models = asMap(heart.get("v3_models"));
            String[] v3Order = {"v4", "v3", "v2g_v3"};
            for (String modelKey : v3Order) {
                Map<String, Object> model = asMap(v3Models.get(modelKey));
                if (model.isEmpty()) {
                    continue;
                }
                String pdnPath = str(model.get("pdn"));
                if (pdnPath.isEmpty()) {
                    continue;
                }
                Map<String, Object> fileInfo = findFile(model.get("files"), pdnPath, ".pdn");
                String name = modelKey.replace('_', '-');
                String id = "heart-" + name;
                String label = "Heart " + name + " (US female)";
                result.add(new Voice(id, label, pdnPath,
                        str(fileInfo.get("sha256")), (long) num(fileInfo.get("bytes"), 0),
                        heartGain, 1.0f, 0.02f, false, false, Backend.PDN_V3));
            }

            if (result.isEmpty()) {
                throw new IOException("voices.json produced an empty catalog");
            }
            return result.toArray(new Voice[0]);
        } catch (Exception e) {
            // Minimal built-in fallback if the asset is missing or malformed.
            return new Voice[]{defaultVoice()};
        }
    }

    private static Map<String, Object> findFile(Object filesObj, String wantedPath,
                                                String fallbackSuffix) {
        if (filesObj instanceof List) {
            for (Object item : (List<?>) filesObj) {
                Map<String, Object> file = asMap(item);
                if (wantedPath.equals(str(file.get("path")))) {
                    return file;
                }
            }
            for (Object item : (List<?>) filesObj) {
                Map<String, Object> file = asMap(item);
                if (str(file.get("path")).endsWith(fallbackSuffix)) {
                    return file;
                }
            }
        }
        return new HashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new HashMap<String, Object>();
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : "";
    }

    private static float num(Object o, float fallback) {
        if (o instanceof Number) {
            return ((Number) o).floatValue();
        }
        return fallback;
    }

    private MesmVoices() {
    }

    /** Incremented whenever a model file is deleted or replaced so cached sessions are reopened. */
    static void bumpModelGeneration() {
        MODEL_GENERATION.incrementAndGet();
    }

    static int modelGeneration() {
        return MODEL_GENERATION.get();
    }

    static Voice byId(String id, Context context) {
        if (id == null) {
            return null;
        }
        for (Voice v : catalog(context)) {
            if (v.id.equalsIgnoreCase(id.trim())) {
                return v;
            }
        }
        return null;
    }

    static Voice defaultVoice() {
        return new Voice(DEFAULT_ID, "Heart v2f-lite (US female, built-in)", DEFAULT_REPO_PATH,
                "35a9dd81e2ac0d52e14786a35935f6e4183dc9dd3b63b168831be2eefba5121d",
                2642629L, 2.4f, 1.0f, 0.02f, true, false, Backend.ONNX);
    }

    static File modelRoot(Context context) {
        return new File(context.getFilesDir(), "mesm-models");
    }

    private static boolean isUsable(Voice v, File modelRoot) {
        return v != null && isInstalled(v, modelRoot) && v.isRuntimeAvailable();
    }

    /** The model/voice the user picked in the switcher, or built-in Heart v2f-lite by default. */
    static Voice selected(Context context) {
        Voice chosen = null;
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            chosen = byId(prefs.getString(KEY_SELECTED_VOICE, DEFAULT_ID), context);
        } catch (Throwable ignored) {
        }
        File root = modelRoot(context);
        if (!isUsable(chosen, root)) {
            chosen = defaultVoice();
        }
        return chosen;
    }

    /** Persists the active English model; returns false if it is not installed or runnable. */
    static boolean select(Context context, String id) {
        Voice v = byId(id, context);
        if (!isUsable(v, modelRoot(context))) {
            return false;
        }
        context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_SELECTED_VOICE, v.id).apply();
        return true;
    }

    /**
     * Resolves a requested Android voice / alias voice name to an installed
     * mesm voice. An explicit catalog voice id overrides the saved selection;
     * otherwise the user's chosen model wins, with Heart v2f-lite as fallback.
     */
    static Voice resolve(String requestedVoice, Context context) {
        File modelRoot = modelRoot(context);
        Voice v = byId(requestedVoice, context);
        if (isUsable(v, modelRoot)) {
            return v;
        }
        Voice chosen = selected(context);
        return isUsable(chosen, modelRoot) ? chosen : defaultVoice();
    }

    static boolean isInstalled(Voice v, File modelRoot) {
        if (v == null) {
            return false;
        }
        if (v.builtin) {
            return true;
        }
        File f = new File(modelRoot, v.repoPath);
        return f.isFile() && f.length() > 0;
    }

    static File modelFile(Voice v, File modelRoot) {
        return new File(modelRoot, v.repoPath);
    }
}
