package app.citrusvoice.tts;

import java.util.Locale;

/**
 * Pure-Java language detection shared by CitrusTtsService and the desktop
 * regression checks (no Android dependencies).
 *
 * Kana presence identifies Japanese even when a reading app sends an English
 * locale; bare CJK ideographs are intentionally ignored so Chinese (zh) text
 * is not hijacked by chibi-tts.
 */
final class ChibiRouting {

    private ChibiRouting() {
    }

    static boolean containsJapaneseKana(CharSequence text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '\u3040' && c <= '\u309F')  // Hiragana
                    || (c >= '\u30A0' && c <= '\u30FF')  // Katakana
                    || (c >= '\u31F0' && c <= '\u31FF')  // Katakana Phonetic Extensions
                    || (c >= '\uFF66' && c <= '\uFF9F')) { // Halfwidth Katakana
                return true;
            }
        }
        return false;
    }

    /** True when kana-bearing text with an English/unset locale should auto-route to chibi-tts. */
    static boolean autoDetectJapanese(CharSequence text, Locale targetLocale,
                                      boolean explicitAliasLocale, boolean explicitAliasVoice) {
        if (explicitAliasLocale || explicitAliasVoice) {
            return false;
        }
        String lang = targetLocale == null ? "" : targetLocale.getLanguage();
        boolean englishOrDefault = lang.isEmpty() || "und".equalsIgnoreCase(lang)
                || "en".equalsIgnoreCase(lang);
        return englishOrDefault && containsJapaneseKana(text);
    }
}
