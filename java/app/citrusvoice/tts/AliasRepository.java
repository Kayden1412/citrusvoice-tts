package app.citrusvoice.tts;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Loads the bundled per-app voice aliases from assets/aliases_config.json.
 * Ported from the Kotlin scaffold's AliasRepository.
 */
public final class AliasRepository {

    public static final class VoiceAlias {
        public final String id;
        public final String alias;
        public final String appName;
        public final String packageName;
        public final String language;
        public final String locale;
        public final String voice;
        public final float speed;
        public final String effectId;

        VoiceAlias(String id, String alias, String appName, String packageName,
                   String language, String locale, String voice, float speed, String effectId) {
            this.id = id;
            this.alias = alias;
            this.appName = appName;
            this.packageName = packageName;
            this.language = language;
            this.locale = locale;
            this.voice = voice;
            this.speed = speed;
            this.effectId = effectId;
        }
    }

    private AliasRepository() {
    }

    public static List<VoiceAlias> loadAliases(Context context) {
        List<VoiceAlias> result = new ArrayList<>();
        String raw;
        try (InputStream in = context.getAssets().open("aliases_config.json");
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            raw = sb.toString();
        } catch (IOException | RuntimeException e) {
            return Collections.emptyList();
        }

        try {
            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray("aliases");
            if (arr == null) {
                return Collections.emptyList();
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                result.add(new VoiceAlias(
                        obj.optString("id", "alias-" + i),
                        obj.optString("alias", ""),
                        obj.optString("appName", ""),
                        obj.optString("packageName", ""),
                        obj.optString("language", ""),
                        obj.optString("locale", ""),
                        obj.optString("voice", ""),
                        (float) obj.optDouble("speed", 1.0),
                        obj.optString("effectId", "natural")
                ));
            }
        } catch (JSONException | RuntimeException e) {
            return Collections.emptyList();
        }
        return result;
    }

    public static VoiceAlias resolveForPackage(List<VoiceAlias> aliases, String callingPackage) {
        if (aliases == null || callingPackage == null || callingPackage.isEmpty()) {
            return null;
        }
        for (VoiceAlias alias : aliases) {
            if (callingPackage.equals(alias.packageName)) {
                return alias;
            }
        }
        return null;
    }

    public static VoiceAlias resolveForPackages(List<VoiceAlias> aliases, String[] callingPackages) {
        if (aliases == null || callingPackages == null) {
            return null;
        }
        for (String pkg : callingPackages) {
            VoiceAlias alias = resolveForPackage(aliases, pkg);
            if (alias != null) {
                return alias;
            }
        }
        return null;
    }
}
