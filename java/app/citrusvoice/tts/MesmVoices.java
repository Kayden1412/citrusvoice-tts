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
 * ships inside the APK; every other Heart v2 ONNX model and Phonon (pv) voice
 * can be downloaded from Hugging Face into app-private storage by
 * MesmModelDownloader. Heart v3/v4 exist only as .pdn web bundles, not ONNX.
 */
final class MesmVoices {

    static final String DEFAULT_ID = "heart-v2f-lite";
    static final String DEFAULT_REPO_PATH = "onnx/heart/v2f_lite.onnx";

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

        Voice(String id, String label, String repoPath, String sha256, long approxBytes,
              float gainDb, float gapScale, float leadKeepSeconds, boolean builtin,
              boolean noOptByDefault) {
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
            Object root = new MiniJson(new String(out.toByteArray(), StandardCharsets.UTF_8)).parse();
            Object voicesObj = asMap(root).get("voices");
            if (!(voicesObj instanceof Map)) {
                throw new IOException("voices.json has no voices object");
            }
            Map<String, Object> voices = asMap(voicesObj);
            List<Voice> result = new ArrayList<>();

            // Heart v2 ONNX models first (built-in default, then the two optional ones).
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
                Map<String, Object> fileInfo = findOnnxFile(model.get("files"), onnxPath);
                boolean builtin = DEFAULT_REPO_PATH.equals(onnxPath);
                String id = "heart-" + modelKey.replace('_', '-');
                String label = "Heart " + modelKey.replace('_', '-') + " (US female"
                        + (builtin ? ", built-in" : "") + ")";
                result.add(new Voice(id, label, onnxPath,
                        str(fileInfo.get("sha256")), (long) num(fileInfo.get("bytes"), 0),
                        heartGain, 1.0f, 0.02f, builtin, false));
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
                Map<String, Object> fileInfo = findOnnxFile(x.get("files"), onnxPath);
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
                        false, isPv));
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

    private static Map<String, Object> findOnnxFile(Object filesObj, String onnxPath) {
        if (filesObj instanceof List) {
            for (Object item : (List<?>) filesObj) {
                Map<String, Object> file = asMap(item);
                if (onnxPath.equals(str(file.get("path")))) {
                    return file;
                }
            }
            for (Object item : (List<?>) filesObj) {
                Map<String, Object> file = asMap(item);
                if (str(file.get("path")).endsWith(".onnx")) {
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

    /** Minimal JSON reader for the local voices.json asset (no external dependency). */
    private static final class MiniJson {
        private final String s;
        private int i;

        MiniJson(String s) {
            this.s = s;
        }

        Object parse() {
            skipWs();
            Object v = value();
            skipWs();
            return v;
        }

        private Object value() {
            skipWs();
            if (i >= s.length()) {
                return null;
            }
            char c = s.charAt(i);
            if (c == '{') {
                return object();
            }
            if (c == '[') {
                return array();
            }
            if (c == '"') {
                return string();
            }
            if (c == 't' && s.startsWith("true", i)) {
                i += 4;
                return Boolean.TRUE;
            }
            if (c == 'f' && s.startsWith("false", i)) {
                i += 5;
                return Boolean.FALSE;
            }
            if (c == 'n' && s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            int start = i;
            while (i < s.length() && "-+.eE0123456789".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String token = s.substring(start, i);
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Bad JSON at " + i);
            }
            if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
                return Double.valueOf(token);
            }
            return Long.valueOf(token);
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new HashMap<>();
            i++; // '{'
            skipWs();
            while (i < s.length() && s.charAt(i) != '}') {
                skipWs();
                String key = string();
                skipWs();
                if (i < s.length() && s.charAt(i) == ':') {
                    i++;
                }
                map.put(key, value());
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                }
            }
            if (i < s.length()) {
                i++; // '}'
            }
            return map;
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            i++; // '['
            skipWs();
            while (i < s.length() && s.charAt(i) != ']') {
                list.add(value());
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                }
            }
            if (i < s.length()) {
                i++; // ']'
            }
            return list;
        }

        private String string() {
            StringBuilder sb = new StringBuilder();
            if (i < s.length() && s.charAt(i) == '"') {
                i++;
            }
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    break;
                }
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }
    }

    private MesmVoices() {
    }

    /** Incremented whenever a model file is deleted or replaced so cached ONNX sessions are reopened. */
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
                2642629L, 2.4f, 1.0f, 0.02f, true, false);
    }

    static File modelRoot(Context context) {
        return new File(context.getFilesDir(), "mesm-models");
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
        if (chosen == null) {
            chosen = defaultVoice();
        }
        if (!isInstalled(chosen, modelRoot(context))) {
            chosen = defaultVoice();
        }
        return chosen;
    }

    /** Persists the active English model; returns false if it is not installed. */
    static boolean select(Context context, String id) {
        Voice v = byId(id, context);
        if (v == null || !isInstalled(v, modelRoot(context))) {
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
        if (v != null && isInstalled(v, modelRoot)) {
            return v;
        }
        Voice chosen = selected(context);
        return isInstalled(chosen, modelRoot) ? chosen : defaultVoice();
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
