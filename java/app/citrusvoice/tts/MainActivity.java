package app.citrusvoice.tts;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.SpannableString;
import android.text.style.StyleSpan;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/**
 * CitrusVoice dashboard: setup instructions, backend status, bundled per-app
 * aliases, a test button and a shortcut to Android's TTS settings.
 */
public class MainActivity extends Activity {

    private TextView queuedView;
    private TextView modelStatusView;
    private TextView testStatusView;
    private TextToSpeech testTts;
    private boolean testPending;
    private final Handler statusHandler = new Handler(Looper.getMainLooper());
    private String pendingStatus;
    private boolean flushScheduled;
    private long lastStatusUpdateAt;
    private final Runnable statusFlush = new Runnable() {
        @Override
        public void run() {
            flushScheduled = false;
            applyStatus(pendingStatus);
        }
    };
    private final CitrusTtsService.StatusListener statusListener = new CitrusTtsService.StatusListener() {
        @Override
        public void onStatus(final String status) {
            statusHandler.post(new Runnable() {
                @Override
                public void run() {
                    pendingStatus = status;
                    long wait = 400L - (System.currentTimeMillis() - lastStatusUpdateAt);
                    if (wait <= 0 || status == null || !status.contains("synthesizing")) {
                        statusHandler.removeCallbacks(statusFlush);
                        applyStatus(status);
                    } else if (!flushScheduled) {
                        flushScheduled = true;
                        statusHandler.postDelayed(statusFlush, wait);
                    }
                }
            });
        }
    };

    private void applyStatus(String status) {
        if (testStatusView != null && status != null) {
            lastStatusUpdateAt = System.currentTimeMillis();
            testStatusView.setText("Engine status: " + status);
        }
    }

    private static final String TEST_PHRASE =
            "Hello from CitrusVoice. This English voice is synthesized on your phone, even in airplane mode.";
    private static final String TEST_PHRASE_JA =
            "こんにちは、今日はいい天気ですね。東京へ行きたいです。";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        updateQueuedSelection(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        updateQueuedSelection(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateModelStatus();
        applyStatus(CitrusTtsService.lastStatus);
        CitrusTtsService.addStatusListener(statusListener);
    }

    @Override
    protected void onPause() {
        CitrusTtsService.removeStatusListener(statusListener);
        statusHandler.removeCallbacks(statusFlush);
        flushScheduled = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (testTts != null) {
            try {
                testTts.shutdown();
            } catch (Throwable ignored) {
            }
            testTts = null;
        }
        super.onDestroy();
    }

    private void buildUi() {
        int pad = dp(20);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFFF5F6F8);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("CitrusVoice");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF1A1C1E);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Text-to-speech engine with per-app voice aliases");
        subtitle.setTextSize(15);
        subtitle.setTextColor(0xFF5F6368);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        root.addView(subtitle);

        addCard(root, buildSetupCard());
        addCard(root, buildModelCard());

        queuedView = new TextView(this);
        queuedView.setTextSize(15);
        queuedView.setTextColor(0xFF1A1C1E);
        queuedView.setPadding(dp(14), dp(12), dp(14), dp(12));
        queuedView.setBackground(rounded(0xFFFFF3E0, 0xFFF0C36D));
        queuedView.setVisibility(View.GONE);
        LinearLayout.LayoutParams qp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qp.bottomMargin = dp(12);
        root.addView(queuedView, qp);

        Button settingsButton = new Button(this);
        settingsButton.setText("Open Text-to-Speech settings");
        settingsButton.setAllCaps(false);
        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openTtsSettings();
            }
        });
        root.addView(settingsButton);

        Button testButton = new Button(this);
        testButton.setText("Speak test phrase");
        testButton.setAllCaps(false);
        testButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                speakTestPhrase(TEST_PHRASE, Locale.US);
            }
        });
        root.addView(testButton);

        Button jaButton = new Button(this);
        jaButton.setText("Speak Japanese test phrase");
        jaButton.setAllCaps(false);
        jaButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                speakTestPhrase(TEST_PHRASE_JA, Locale.JAPAN);
            }
        });
        root.addView(jaButton);

        testStatusView = new TextView(this);
        testStatusView.setTextSize(13);
        testStatusView.setTextColor(0xFF1A1C1E);
        testStatusView.setPadding(dp(10), dp(8), dp(10), dp(8));
        testStatusView.setBackground(rounded(0xFFE8F0FE, 0xFFAECBFA));
        applyStatus(CitrusTtsService.lastStatus);
        LinearLayout.LayoutParams tsp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsp.topMargin = dp(6);
        tsp.bottomMargin = dp(10);
        root.addView(testStatusView, tsp);

        String backend = CitrusTtsService.findBackendPackage(this, getPackageName());
        TextView status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(0xFF5F6368);
        status.setPadding(dp(4), dp(10), dp(4), dp(16));
        if (backend != null) {
            status.setText("English speech: on-device mesm-tts with your selected model (works offline)."
                    + "\nOther languages / fallback: " + backend + "."
                    + "\nCitrusVoice routes language, voice and speed from the per-app aliases.");
        } else {
            status.setText("English speech: on-device mesm-tts with your selected model (works offline)."
                    + "\nOther languages need an installed TTS engine; none found on this device.");
        }
        root.addView(status);

        TextView aliasesHeader = new TextView(this);
        aliasesHeader.setText("Per-app aliases");
        aliasesHeader.setTextSize(19);
        aliasesHeader.setTypeface(Typeface.DEFAULT_BOLD);
        aliasesHeader.setTextColor(0xFF1A1C1E);
        aliasesHeader.setPadding(0, 0, 0, dp(10));
        root.addView(aliasesHeader);

        List<AliasRepository.VoiceAlias> aliases = AliasRepository.loadAliases(this);
        if (aliases.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No aliases found in assets/aliases_config.json.");
            empty.setTextSize(14);
            empty.setTextColor(0xFF5F6368);
            root.addView(empty);
        } else {
            for (AliasRepository.VoiceAlias alias : aliases) {
                root.addView(buildAliasCard(alias));
            }
        }
        setContentView(scroll);
    }

    private View buildSetupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(rounded(0xFFFFFFFF, 0xFFDADCE0));

        TextView heading = new TextView(this);
        heading.setText("Use it as your system TTS engine");
        heading.setTextSize(16);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(0xFF1A1C1E);
        card.addView(heading);

        TextView body = new TextView(this);
        body.setText("1. Tap “Open Text-to-Speech settings”.\n"
                + "2. Choose CitrusVoice as the preferred engine.\n"
                + "3. Pick a default voice (for example heart-v2f-lite or hadley).\n"
                + "4. Return here and tap “Speak test phrase”.");
        body.setTextSize(14);
        body.setTextColor(0xFF3C4043);
        body.setLineSpacing(2f, 1.1f);
        body.setPadding(0, dp(6), 0, 0);
        card.addView(body);
        return card;
    }

    private View buildModelCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(rounded(0xFFFFFFFF, 0xFFDADCE0));

        TextView heading = new TextView(this);
        heading.setText("mesm-tts English voices");
        heading.setTextSize(16);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(0xFF1A1C1E);
        card.addView(heading);

        modelStatusView = new TextView(this);
        modelStatusView.setTextSize(14);
        modelStatusView.setTextColor(0xFF3C4043);
        modelStatusView.setLineSpacing(2f, 1.08f);
        modelStatusView.setPadding(0, dp(6), 0, dp(4));
        card.addView(modelStatusView);
        updateModelStatus();

        Button manageButton = new Button(this);
        manageButton.setText("Switch / Download English Model");
        manageButton.setAllCaps(false);
        manageButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ModelDownloadActivity.class));
            }
        });
        card.addView(manageButton);
        return card;
    }

    private void updateModelStatus() {
        if (modelStatusView == null) {
            return;
        }
        boolean ready = MesmEngine.assetsPresent(this);
        int extra = 0;
        for (MesmVoices.Voice v : MesmVoices.catalog(this)) {
            if (!v.builtin && MesmVoices.isInstalled(v, new java.io.File(getFilesDir(), "mesm-models"))) {
                extra++;
            }
        }
        if (ready) {
            String active = MesmVoices.selected(this).label;
            String text = "Active model: " + active
                    + "\n24 kHz English synthesis runs fully on this phone, even in airplane mode.";
            if (extra > 0) {
                text += "\n" + extra + " extra model(s) installed.";
            }
            text += "\nTap “Switch / Download English Model” to switch models or add more.";
            modelStatusView.setText(text);
        } else {
            modelStatusView.setText("mesm-tts assets are missing from this build; English speech will fall back to the system TTS engine.");
        }
    }

    private View buildAliasCard(AliasRepository.VoiceAlias alias) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(10), dp(14), dp(10));
        card.setBackground(rounded(0xFFFFFFFF, 0xFFDADCE0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);

        TextView name = new TextView(this);
        String titleText = alias.alias + "  ·  " + alias.appName;
        SpannableString span = new SpannableString(titleText);
        span.setSpan(new StyleSpan(Typeface.BOLD), 0, titleText.length(), 0);
        name.setText(span);
        name.setTextSize(16);
        name.setTextColor(0xFF1A1C1E);
        card.addView(name);

        TextView detail = new TextView(this);
        detail.setText(alias.language + " (" + alias.locale + ")  ·  voice " + alias.voice
                + "  ·  speed ×" + alias.speed + "  ·  " + alias.effectId
                + "\nPackage: " + alias.packageName);
        detail.setTextSize(13);
        detail.setTextColor(0xFF5F6368);
        detail.setPadding(0, dp(4), 0, 0);
        detail.setLineSpacing(1.5f, 1.05f);
        card.addView(detail);
        return card;
    }

    private GradientDrawable rounded(int fillColor, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(10));
        gd.setStroke(dp(1), strokeColor);
        return gd;
    }

    private void addCard(LinearLayout root, View card) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        root.addView(card, lp);
    }

    private void updateQueuedSelection(Intent intent) {
        if (queuedView == null || intent == null) {
            return;
        }
        String text = null;
        CharSequence processText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        if (processText != null) {
            text = processText.toString();
        } else if (intent.getStringExtra(Intent.EXTRA_TEXT) != null) {
            text = intent.getStringExtra(Intent.EXTRA_TEXT);
        }
        if (text != null && !text.trim().isEmpty()) {
            queuedView.setText("Queued selection: " + text.trim());
            queuedView.setVisibility(View.VISIBLE);
        } else {
            queuedView.setVisibility(View.GONE);
        }
    }

    private void openTtsSettings() {
        Intent tts = new Intent("com.android.settings.TTS_SETTINGS");
        try {
            startActivity(tts);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, "Open Settings → Accessibility → Text-to-speech output",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void speakTestPhrase(final String phrase, final Locale locale) {
        if (testTts != null) {
            testTts.setLanguage(locale);
            testTts.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "citrus-test");
            return;
        }
        testPending = true;
        testTts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS && testTts != null) {
                    testTts.setLanguage(locale);
                    testTts.setSpeechRate(1.0f);
                    if (testPending) {
                        testPending = false;
                        int result = testTts.speak(phrase, TextToSpeech.QUEUE_FLUSH,
                                null, "citrus-test");
                        if (result != TextToSpeech.SUCCESS) {
                            Toast.makeText(MainActivity.this,
                                    "Could not start CitrusVoice speech.",
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                } else {
                    testTts = null;
                    Toast.makeText(MainActivity.this,
                            "Could not start CitrusVoice TTS engine.",
                            Toast.LENGTH_LONG).show();
                }
            }
        }, getPackageName());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
