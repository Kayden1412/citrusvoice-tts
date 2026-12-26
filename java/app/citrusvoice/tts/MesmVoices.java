package app.citrusvoice.tts;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.Locale;

/**
 * Catalog of public mesmertech/mesm-tts voices (Apache-2.0). Heart v3 ships
 * inside the APK; every other voice can be downloaded from Hugging Face into
 * app-private storage by MesmModelDownloader.
 */
final class MesmVoices {

    static final String DEFAULT_ID = "heart-v3";
    static final String DEFAULT_REPO_PATH = "onnx/heart/v2f_lite.onnx";

    static final class Voice {
        final String id;
        final String label;
        final String repoPath;
        final String sha256;
        final long approxBytes;
        final float gainDb;
        final float gapScale;
        final float leadKeepSeconds;
        final boolean builtin;

        Voice(String id, String label, String repoPath, String sha256, long approxBytes,
              float gainDb, float gapScale, float leadKeepSeconds, boolean builtin) {
            this.id = id;
            this.label = label;
            this.repoPath = repoPath;
            this.sha256 = sha256;
            this.approxBytes = approxBytes;
            this.gainDb = gainDb;
            this.gapScale = gapScale;
            this.leadKeepSeconds = leadKeepSeconds;
            this.builtin = builtin;
        }
    }

    static final Voice[] CATALOG = new Voice[]{
            new Voice("heart-v3", "Heart v3 (US female, built-in)", "onnx/heart/v2f_lite.onnx",
                    "35a9dd81e2ac0d52e14786a35935f6e4183dc9dd3b63b168831be2eefba5121d", 2642629L, 2.4f, 1.0f, 0.02f, true),
            new Voice("heart-v4", "Heart v4 (US female)", "onnx/heart/v2g.onnx",
                    "3194a5d447e4f34333f1764d3da4ffab546acee728d57539c887c5b6b4e8eb1a", 2320277L, 2.4f, 1.0f, 0.02f, false),
            new Voice("heart-v2f", "Heart v2f (US female)", "onnx/heart/v2f.onnx",
                    "542e0439dbbeee7041c8139c0cf7ce31f01f9fb52d81cf7661cee285abd6b27e", 3424978L, 2.4f, 1.0f, 0.02f, false),
            new Voice("wren", "Wren (US female)", "onnx/voices/wren.onnx",
                    "3b9485e8d546b437ede4c1b31d04879d0378e2167585647775e146ebf0522e93", 5340533L, 1.4f, 0.787f, 0.02f, false),
            new Voice("everly", "Everly (US female)", "onnx/voices/everly.onnx",
                    "5f3240766efd56333f4be0c3a52bddc8e9c3438d37707abf96ed5c8e770875ca", 5340541L, 1.7f, 0.741f, 0.02f, false),
            new Voice("hadley", "Hadley (US female)", "onnx/voices/hadley.onnx",
                    "045069a58980ad74e141f6f61eb2a0611841dbba5a45a1fa7aac8eed17a4b2dc", 5340541L, 2.2f, 0.496f, 0.02f, false),
            new Voice("bryony", "Bryony (UK female)", "onnx/voices/bryony.onnx",
                    "80c0f9e939e64220806622bf9c86d35330fde1dd72bbdb8e535094d94f57d1ab", 5340541L, 0.1f, 0.75f, 0.02f, false),
            new Voice("maeve", "Maeve (UK female)", "onnx/voices/maeve.onnx",
                    "c690e522715d142f37f99bec07e1dbe8b7a2f2197b15a55514ee66910f2eeeb1", 5340540L, 1.4f, 0.756f, 0.02f, false),
            new Voice("miles", "Miles (US male)", "onnx/voices/miles.onnx",
                    "ef9d59b43885b8806b100773fae52c086abc2d5afb59c4fcf3e93644856f22b6", 5340540L, 2.8f, 0.597f, 0.02f, false),
            new Voice("trevor", "Trevor (US male)", "onnx/voices/trevor.onnx",
                    "ff8f8fba5fc1f2436e37d54c3cc7fe40499d35c5e3373dfe55e25168573cba1f", 5340541L, 1.2f, 0.905f, 0.02f, false),
            new Voice("edwin", "Edwin (UK male)", "onnx/voices/edwin.onnx",
                    "4a6953592d78f0b23dda16c96a7f343d919bfc6cf84baa1cccf661b9bf25e234", 6503216L, -1.8f, 0.92f, 0.02f, false),
            new Voice("hugh", "Hugh (UK male)", "onnx/voices/hugh.onnx",
                    "36db3b18dcdfe1e5bf7e0bd4828a0d2e7cd80556e2b8cdd03ca3026434457232", 5340539L, -1.8f, 0.898f, 0.02f, false),
    };

    private MesmVoices() {
    }

    static Voice byId(String id) {
        if (id == null) return null;
        for (Voice v : CATALOG) {
            if (v.id.equalsIgnoreCase(id.trim())) {
                return v;
            }
        }
        return null;
    }

    static Voice defaultVoice() {
        return CATALOG[0];
    }

    static boolean isInstalled(Voice v, File modelRoot) {
        if (v == null) return false;
        if (v.builtin) return true;
        File f = new File(modelRoot, v.repoPath);
        return f.isFile() && f.length() > 0;
    }

    private static final String PREFS_NAME = "citrusvoice_prefs";
    private static final String KEY_SELECTED_VOICE = "selected_mesm_voice";

    static File modelRoot(Context context) {
        return new File(context.getFilesDir(), "mesm-models");
    }

    /** The model/voice the user picked in the switcher, or Heart v3 by default. */
    static Voice selected(Context context) {
        Voice chosen = null;
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            chosen = byId(prefs.getString(KEY_SELECTED_VOICE, DEFAULT_ID));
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
        Voice v = byId(id);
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
     * otherwise the user's chosen model wins, with Heart v3 as fallback.
     */
    static Voice resolve(String requestedVoice, Context context) {
        File modelRoot = modelRoot(context);
        Voice v = byId(requestedVoice);
        if (v != null && isInstalled(v, modelRoot)) {
            return v;
        }
        Voice chosen = selected(context);
        return isInstalled(chosen, modelRoot) ? chosen : defaultVoice();
    }

    static Voice resolve(String requestedVoice, File modelRoot) {
        Voice v = byId(requestedVoice);
        if (v != null && isInstalled(v, modelRoot)) {
            return v;
        }
        return defaultVoice();
    }

    static File modelFile(Voice v, File modelRoot) {
        return new File(modelRoot, v.repoPath);
    }
}
