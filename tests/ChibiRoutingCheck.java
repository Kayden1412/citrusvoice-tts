package app.citrusvoice.tts;

import java.util.Locale;

/** Desktop checks for Japanese auto-detection and alias precedence. */
public final class ChibiRoutingCheck {

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static void main(String[] args) {
        // Hiragana / Katakana with an English request locale routes to chibi-tts.
        check(ChibiRouting.containsJapaneseKana("こんにちは、世界。"), "hiragana not detected");
        check(ChibiRouting.containsJapaneseKana("カタカナ"), "katakana not detected");
        check(ChibiRouting.containsJapaneseKana("ㇰ"), "katakana phonetic extension not detected");
        check(ChibiRouting.containsJapaneseKana("ｺﾝﾆﾁﾊ"), "halfwidth katakana not detected");
        check(ChibiRouting.autoDetectJapanese("こんにちは、今日はいい天気ですね。", Locale.US, false, false),
                "Japanese with en-US locale did not auto-route");
        check(ChibiRouting.autoDetectJapanese("東京へ行きたいです。", Locale.ENGLISH, false, false),
                "Katakana with en locale did not auto-route");
        check(ChibiRouting.autoDetectJapanese("hello カタカナ", null, false, false),
                "Kana with unset locale did not auto-route");

        // Pure English stays on mesm-tts.
        check(!ChibiRouting.containsJapaneseKana("Hello from CitrusVoice."), "English has kana?");
        check(!ChibiRouting.autoDetectJapanese("Hello from CitrusVoice.", Locale.US, false, false),
                "English auto-routed to Japanese");

        // Pure Chinese (Hanzi without kana) with zh-CN does NOT route to Japanese.
        check(!ChibiRouting.containsJapaneseKana("你好，今天天气很好。"), "Hanzi detected as kana");
        check(!ChibiRouting.autoDetectJapanese("你好，今天天气很好。", Locale.SIMPLIFIED_CHINESE, false, false),
                "Chinese auto-routed to Japanese");
        check(!ChibiRouting.autoDetectJapanese("你好，今天天气很好。", Locale.US, false, false),
                "Hanzi with en locale hijacked by Japanese");

        // Explicit per-app alias locale or voice still wins over auto-detection.
        check(!ChibiRouting.autoDetectJapanese("こんにちは", Locale.US, true, false),
                "explicit alias locale did not win");
        check(!ChibiRouting.autoDetectJapanese("こんにちは", Locale.JAPAN, false, true),
                "explicit alias voice did not win");
        check(!ChibiRouting.autoDetectJapanese("こんにちは", Locale.JAPAN, true, true),
                "explicit alias locale+voice did not win");

        // Explicit non-ja, non-en locales never auto-route even if kana appears.
        check(!ChibiRouting.autoDetectJapanese("こんにちは", Locale.KOREA, false, false),
                "ko locale hijacked by Japanese");
        check(!ChibiRouting.autoDetectJapanese("こんにちは", Locale.FRANCE, false, false),
                "fr locale hijacked by Japanese");

        System.out.println("Chibi routing checks passed.");
    }
}
