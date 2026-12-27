package app.citrusvoice.tts;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.AudioFormat;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import ai.onnxruntime.OrtException;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CitrusVoice TextToSpeechService.
 *
 * Exposes the real mesm-tts English voices from assets/mesm/voices.json and
 * routes each aliased app to its configured locale, voice and speed from
 * assets/aliases_config.json. English is synthesized on-device by MesmEngine;
 * non-English requests fall back to another installed Android TTS engine.
 */
public class CitrusTtsService extends TextToSpeechService {

    private static final String TAG = "CitrusVoice";
    private static final String ACTION_TTS_SERVICE = "android.intent.action.TTS_SERVICE";
    private static final String DEFAULT_VOICE = MesmVoices.DEFAULT_ID;

    /** Non-English voice names offered only for the installed backend TTS engine. */
    private static final Object[][] BACKEND_VOICES = {
            {"louis", Locale.FRANCE},
            {"lena", Locale.GERMANY},
            {"carmen", new Locale("es", "ES")},
            {"rafael", new Locale("pt", "BR")},
            {"giulia", Locale.ITALY},
            {"mei", Locale.SIMPLIFIED_CHINESE},
            {"haruka", Locale.JAPAN},
            {"minji", Locale.KOREA}
    };

    private static final Set<String> SUPPORTED_LANGUAGES = new HashSet<>(
            Arrays.asList("en", "fr", "de", "es", "pt", "it", "zh", "ja", "ko"));

    interface StatusListener {
        void onStatus(String status);
    }

    private static final CopyOnWriteArrayList<StatusListener> STATUS_LISTENERS =
            new CopyOnWriteArrayList<>();

    static void addStatusListener(StatusListener listener) {
        STATUS_LISTENERS.add(listener);
    }

    static void removeStatusListener(StatusListener listener) {
        STATUS_LISTENERS.remove(listener);
    }

    private final Object backendLock = new Object();
    private final Object synthesisLock = new Object();
    private final AtomicInteger utteranceCounter = new AtomicInteger(0);

    private List<AliasRepository.VoiceAlias> aliases = Collections.emptyList();
    private File workDir;
    private TextToSpeech backend;
    private boolean backendInitialized;
    private boolean backendReady;
    private String backendPackage;
    private MesmEngine mesmEngine;
    private boolean mesmInitAttempted;
    private ChibiEngine chibiEngine;
    private boolean chibiInitAttempted;
    private Thread mesmPrewarmThread;
    private volatile boolean destroyed;
    /** Per-utterance generation tokens: only the currently active utterance can be cancelled. */
    private final AtomicLong utteranceSeq = new AtomicLong(0L);
    private final AtomicLong activeUtteranceSeq = new AtomicLong(0L);
    private final AtomicLong cancelledUtteranceSeq = new AtomicLong(0L);
    static volatile String lastStatus = "Not tested yet.";
    static volatile long lastStatusAt = 0L;
    static volatile String lastMesmIssue = null;
    private static volatile String lastCaller = null;

    private static void setStatus(String message) {
        lastStatus = message;
        lastStatusAt = System.currentTimeMillis();
        Log.i(TAG, message);
        for (StatusListener listener : STATUS_LISTENERS) {
            listener.onStatus(message);
        }
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        aliases = AliasRepository.loadAliases(this);
        workDir = new File(getCacheDir(), "citrus_tts");
        if (!workDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            workDir.mkdirs();
        }
        File[] old = workDir.listFiles();
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        initBackend();
        startMesmPrewarm();
    }

    private void cancelActiveUtterance() {
        long active = activeUtteranceSeq.get();
        if (active != 0L) {
            cancelledUtteranceSeq.set(active);
        }
    }

    private void startMesmPrewarm() {
        destroyed = false;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                synchronized (synthesisLock) {
                    if (destroyed) {
                        return;
                    }
                    MesmEngine engine = getMesmEngine();
                    if (engine == null) {
                        return;
                    }
                    try {
                        MesmVoices.Voice selected = MesmVoices.selected(CitrusTtsService.this);
                        engine.prewarm(selected);
                    } catch (Throwable t) {
                        Log.w(TAG, "mesm-tts prewarm failed", t);
                    }
                }
            }
        }, "mesm-prewarm");
        mesmPrewarmThread = thread;
        thread.start();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        Thread prewarm = mesmPrewarmThread;
        mesmPrewarmThread = null;
        if (prewarm != null) {
            prewarm.interrupt();
        }
        cancelActiveUtterance();
        // Wait for any in-flight onSynthesizeText() before closing the ONNX sessions.
        synchronized (synthesisLock) {
            if (mesmEngine != null) {
                try {
                    mesmEngine.close();
                } catch (Throwable ignored) {
                }
                mesmEngine = null;
            }
            if (chibiEngine != null) {
                try {
                    chibiEngine.close();
                } catch (Throwable ignored) {
                }
                chibiEngine = null;
            }
        }
        if (prewarm != null && prewarm != Thread.currentThread()) {
            try {
                prewarm.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (backendLock) {
            backendReady = false;
            if (backend != null) {
                try {
                    backend.shutdown();
                } catch (Throwable ignored) {
                }
                backend = null;
            }
            backendLock.notifyAll();
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // Backend discovery / initialization
    // ---------------------------------------------------------------------

    /**
     * Finds an installed TTS engine other than this app. Prefers the current
     * system default engine when it is not CitrusVoice itself.
     */
    public static String findBackendPackage(Context context, String selfPackage) {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        try {
            Intent intent = new Intent(ACTION_TTS_SERVICE);
            List<ResolveInfo> resolved = context.getPackageManager().queryIntentServices(intent, 0);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    if (ri != null && ri.serviceInfo != null) {
                        String pkg = ri.serviceInfo.packageName;
                        if (pkg != null && !pkg.equals(selfPackage)) {
                            candidates.add(pkg);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (candidates.isEmpty()) {
            return null;
        }
        String currentDefault = null;
        try {
            currentDefault = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.TTS_DEFAULT_SYNTH);
        } catch (Throwable ignored) {
        }
        if (currentDefault != null && candidates.contains(currentDefault)) {
            return currentDefault;
        }
        for (String pkg : candidates) {
            String lower = pkg.toLowerCase(Locale.ROOT);
            if (lower.contains("google") && lower.contains("tts")) {
                return pkg;
            }
        }
        for (String pkg : candidates) {
            String lower = pkg.toLowerCase(Locale.ROOT);
            if (lower.contains("tts") || lower.contains("speech")) {
                return pkg;
            }
        }
        return candidates.iterator().next();
    }

    private void initBackend() {
        final String pkg = findBackendPackage(this, getPackageName());
        if (pkg == null) {
            synchronized (backendLock) {
                backendPackage = null;
                backendInitialized = true;
                backendReady = false;
                backendLock.notifyAll();
            }
            return;
        }
        backendPackage = pkg;
        try {
            backend = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    synchronized (backendLock) {
                        backendReady = (status == TextToSpeech.SUCCESS) && backend != null;
                        backendInitialized = true;
                        backendLock.notifyAll();
                    }
                }
            }, pkg);
        } catch (Throwable t) {
            synchronized (backendLock) {
                backendReady = false;
                backendInitialized = true;
                backendLock.notifyAll();
            }
        }
    }

    private boolean waitForBackend(long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        synchronized (backendLock) {
            while (!backendInitialized) {
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    backendLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return backendReady && backend != null;
        }
    }

    // ---------------------------------------------------------------------
    // TextToSpeechService callbacks
    // ---------------------------------------------------------------------

    @Override
    protected int onIsLanguageAvailable(String lang, String country, String variant) {
        String iso = normalizeLanguage(lang);
        if (iso == null || !SUPPORTED_LANGUAGES.contains(iso)) {
            return TextToSpeech.LANG_NOT_SUPPORTED;
        }
        if (country != null && !country.isEmpty()) {
            return TextToSpeech.LANG_COUNTRY_AVAILABLE;
        }
        return TextToSpeech.LANG_AVAILABLE;
    }

    @Override
    protected String[] onGetLanguage() {
        return new String[]{"eng", "USA", ""};
    }

    @Override
    protected int onLoadLanguage(String lang, String country, String variant) {
        return onIsLanguageAvailable(lang, country, variant);
    }

    @Override
    public List<Voice> onGetVoices() {
        List<Voice> voices = new ArrayList<>();
        for (MesmVoices.Voice spec : MesmVoices.catalog(this)) {
            if (!spec.isRuntimeAvailable()) {
                continue;
            }
            voices.add(new Voice(spec.id, Locale.US, Voice.QUALITY_HIGH,
                    Voice.LATENCY_VERY_LOW, false, Collections.<String>emptySet()));
        }
        if (ChibiEngine.isRuntimeAvailable()) {
            voices.add(new Voice(ChibiEngine.VOICE_ID, Locale.JAPAN, Voice.QUALITY_HIGH,
                    Voice.LATENCY_VERY_LOW, false, Collections.<String>emptySet()));
        }
        for (Object[] entry : BACKEND_VOICES) {
            voices.add(new Voice((String) entry[0], (Locale) entry[1], Voice.QUALITY_HIGH,
                    Voice.LATENCY_VERY_LOW, false, Collections.<String>emptySet()));
        }
        return voices;
    }

    @Override
    public int onIsValidVoiceName(String voiceName) {
        if (voiceName == null) {
            return TextToSpeech.ERROR;
        }
        if (ChibiEngine.isRuntimeAvailable()
                && voiceName.equalsIgnoreCase(ChibiEngine.VOICE_ID)) {
            return TextToSpeech.SUCCESS;
        }
        for (MesmVoices.Voice spec : MesmVoices.catalog(this)) {
            if (voiceName.equalsIgnoreCase(spec.id)) {
                return TextToSpeech.SUCCESS;
            }
        }
        for (Object[] entry : BACKEND_VOICES) {
            if (voiceName.equalsIgnoreCase((String) entry[0])) {
                return TextToSpeech.SUCCESS;
            }
        }
        return TextToSpeech.ERROR;
    }

    @Override
    public int onLoadVoice(String voiceName) {
        return onIsValidVoiceName(voiceName) == TextToSpeech.SUCCESS
                ? TextToSpeech.SUCCESS : TextToSpeech.ERROR;
    }

    @Override
    public String onGetDefaultVoiceNameFor(String lang, String country, String variant) {
        String iso = normalizeLanguage(lang);
        if (iso == null || "en".equals(iso)) {
            return MesmVoices.selected(this).id;
        }
        if ("ja".equals(iso) && ChibiEngine.isReady(this)) {
            return ChibiEngine.VOICE_ID;
        }
        String defaultForBackend = "louis";
        for (Object[] entry : BACKEND_VOICES) {
            Locale locale = (Locale) entry[1];
            if (normalizeLanguage(locale.getLanguage()).equals(iso)) {
                return (String) entry[0];
            }
        }
        return defaultForBackend;
    }

    private static String describeError(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        String msg = t.getMessage();
        if (msg != null && !msg.isEmpty()) {
            sb.append(": ").append(msg);
        }
        Throwable cause = t.getCause();
        if (cause != null && cause != t) {
            sb.append(" <- ").append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null && !cause.getMessage().isEmpty()) {
                sb.append(": ").append(cause.getMessage());
            }
        }
        return sb.toString();
    }

    /** Must be called while holding synthesisLock. */
    private MesmEngine getMesmEngine() {
        if (destroyed) {
            return null;
        }
        if (!mesmInitAttempted) {
            mesmInitAttempted = true;
            try {
                mesmEngine = new MesmEngine(this);
            } catch (Throwable t) {
                Log.w(TAG, "mesm-tts engine unavailable, using backend TTS", t);
                lastMesmIssue = "engine init failed: " + describeError(t);
                setStatus("mesm-tts " + lastMesmIssue);
                mesmEngine = null;
            }
        }
        return mesmEngine;
    }

    /** Must be called while holding synthesisLock. */
    private ChibiEngine getChibiEngine() {
        if (destroyed) {
            return null;
        }
        if (!chibiInitAttempted) {
            chibiInitAttempted = true;
            try {
                chibiEngine = new ChibiEngine(this);
            } catch (Throwable t) {
                Log.w(TAG, "chibi-tts engine unavailable, using backend TTS", t);
                lastMesmIssue = "chibi engine init failed: " + describeError(t);
                setStatus("chibi-tts " + lastMesmIssue);
                chibiEngine = null;
            }
        }
        return chibiEngine;
    }

    /**
     * Streams mesm-tts windows directly through the TTS callback as PCM16,
     * without buffering the whole utterance or copying each chunk into a new
     * float array. Normal cancellation (Stop / finished callback) is silent.
     */
    private boolean streamMesm(MesmEngine engine, String text, String desiredVoice,
                               float speed, SynthesisCallback callback, long startedAt,
                               String voiceId, long seq) throws IOException, OrtException,
            MesmEngine.NoSpeechException {
        final int[] maxChunkHolder = {0};
        final byte[][] pcmHolder = {null};
        final long[] totalSamples = {0L};
        final boolean[] completed = {false};
        final boolean[] audioFailed = {false};
        MesmEngine.AudioConsumer consumer = new MesmEngine.AudioConsumer() {
            private boolean started;

            @Override
            public boolean isCancelled() {
                return isNormalCancel(callback, seq);
            }

            @Override
            public boolean onChunk(float[] samples, int offset, int count, boolean isLast) {
                if (isCancelled()) {
                    return false;
                }
                if (!started) {
                    int startRes = callback.start(
                            MesmAudio.SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1);
                    if (startRes != TextToSpeech.SUCCESS) {
                        if (!isCancelled()) {
                            audioFailed[0] = true;
                            Log.w(TAG, "mesm-tts: callback.start failed (" + startRes + ")");
                            setStatus("mesm-tts: audio callback start failed (" + startRes + ")");
                            callback.error();
                        }
                        return false;
                    }
                    started = true;
                    int rawMax = callback.getMaxBufferSize();
                    int chunk = rawMax < 2 ? 4096 : (rawMax & ~1);
                    maxChunkHolder[0] = chunk < 2 ? 4096 : chunk;
                    pcmHolder[0] = new byte[maxChunkHolder[0]];
                }
                int maxChunk = maxChunkHolder[0];
                byte[] pcm = pcmHolder[0];
                int at = 0;
                while (at < count) {
                    if (isCancelled()) {
                        return false;
                    }
                    int n = Math.min(maxChunk / 2, count - at);
                    MesmAudio.toPcm16(samples, offset + at, pcm, 0, n);
                    int res = callback.audioAvailable(pcm, 0, n * 2);
                    if (res != TextToSpeech.SUCCESS) {
                        if (!isCancelled()) {
                            audioFailed[0] = true;
                            Log.w(TAG, "mesm-tts: audioAvailable failed (" + res + ") after "
                                    + totalSamples[0] + " samples");
                            setStatus("mesm-tts: audioAvailable failed (" + res + ") after "
                                    + String.format(java.util.Locale.US, "%.1f",
                                            totalSamples[0] / 24000.0) + " s audio");
                            callback.error();
                        }
                        return false;
                    }
                    totalSamples[0] += n;
                    at += n;
                }
                if (isLast) {
                    if (isCancelled()) {
                        return false;
                    }
                    completed[0] = true;
                    callback.done();
                    return false;
                }
                return true;
            }
        };
        try {
            engine.synthesizeStream(text, desiredVoice, speed, consumer);
        } catch (Throwable t) {
            if (completed[0]) {
                logMesmOk(voiceId, totalSamples[0], startedAt);
                return true;
            }
            if (audioFailed[0]) {
                return true;
            }
            if (isNormalCancel(callback, seq)) {
                logCancelled(voiceId, totalSamples[0]);
                return true;
            }
            if (startedAt >= 0 && totalSamples[0] > 0) {
                // Audio was already delivered; cannot restart the callback on a fallback voice.
                lastMesmIssue = "stream failed after " + (totalSamples[0] / 24000.0)
                        + " s: " + describeError(t);
                setStatus("mesm-tts " + lastMesmIssue);
                Log.w(TAG, lastMesmIssue, t);
                if (!completed[0]) {
                    callback.done();
                }
                return true;
            }
            throw t;
        }
        if (audioFailed[0]) {
            // callback.error() was already reported; never mark this stream as OK.
            return true;
        }
        if (totalSamples[0] > 0) {
            // callback.done() makes hasFinished() true, so completed streams are OK, not cancelled.
            if (!completed[0] && isNormalCancel(callback, seq)) {
                logCancelled(voiceId, totalSamples[0]);
                return true;
            }
            if (!completed[0]) {
                completed[0] = true;
                callback.done();
            }
            logMesmOk(voiceId, totalSamples[0], startedAt);
            return true;
        }
        if (isNormalCancel(callback, seq)) {
            logCancelled(voiceId, 0L);
            return true;
        }
        // No audio was delivered and no cancel was requested: let caller fall back.
        return false;
    }

    private void logMesmOk(String voiceId, long samples, long startedAt) {
        long ms = System.currentTimeMillis() - startedAt;
        String bench = "";
        MesmEngine engine = mesmEngine;
        if (engine != null) {
            long synthMs = engine.lastSynthMs();
            long audioSamples = engine.lastSynthSamples();
            if (synthMs > 0 && audioSamples > 0) {
                double audioMs = audioSamples / 24.0;
                bench = String.format(java.util.Locale.US,
                        " | synth %d ms / %.2fx RT (init %d ms)",
                        synthMs, synthMs / audioMs, engine.lastInitMs());
            }
        }
        setStatus("mesm-tts OK: voice " + voiceId + ", "
                + String.format(java.util.Locale.US, "%.1f", samples / 24000.0)
                + " s audio in " + ms + " ms" + bench
                + (lastCaller != null ? " [" + lastCaller + "]" : ""));
    }

    /** Streams Japanese chibi-tts sentences through the TTS callback as PCM16. */
    private boolean streamChibi(ChibiEngine engine, String text, float speed,
                                SynthesisCallback callback, long startedAt, long seq) {
        final int[] maxChunkHolder = {0};
        final byte[][] pcmHolder = {null};
        final long[] totalSamples = {0L};
        final boolean[] completed = {false};
        final boolean[] audioFailed = {false};
        ChibiEngine.AudioConsumer consumer = new ChibiEngine.AudioConsumer() {
            private boolean started;

            @Override
            public boolean isCancelled() {
                return isNormalCancel(callback, seq);
            }

            @Override
            public boolean onChunk(float[] samples, int offset, int count, boolean isLast) {
                if (isCancelled()) {
                    return false;
                }
                if (!started) {
                    int startRes = callback.start(
                            MesmAudio.SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1);
                    if (startRes != TextToSpeech.SUCCESS) {
                        if (!isCancelled()) {
                            audioFailed[0] = true;
                            Log.w(TAG, "chibi-tts: callback.start failed (" + startRes + ")");
                            setStatus("chibi-tts: audio callback start failed (" + startRes + ")");
                            callback.error();
                        }
                        return false;
                    }
                    started = true;
                    int rawMax = callback.getMaxBufferSize();
                    int chunk = rawMax < 2 ? 4096 : (rawMax & ~1);
                    maxChunkHolder[0] = chunk < 2 ? 4096 : chunk;
                    pcmHolder[0] = new byte[maxChunkHolder[0]];
                }
                int maxChunk = maxChunkHolder[0];
                byte[] pcm = pcmHolder[0];
                int at = 0;
                while (at < count) {
                    if (isCancelled()) {
                        return false;
                    }
                    int n = Math.min(maxChunk / 2, count - at);
                    MesmAudio.toPcm16(samples, offset + at, pcm, 0, n);
                    int res = callback.audioAvailable(pcm, 0, n * 2);
                    if (res != TextToSpeech.SUCCESS) {
                        if (!isCancelled()) {
                            audioFailed[0] = true;
                            Log.w(TAG, "chibi-tts: audioAvailable failed (" + res + ")");
                            setStatus("chibi-tts: audioAvailable failed (" + res + ")");
                            callback.error();
                        }
                        return false;
                    }
                    totalSamples[0] += n;
                    at += n;
                }
                if (isLast) {
                    if (isCancelled()) {
                        return false;
                    }
                    completed[0] = true;
                    callback.done();
                    return false;
                }
                return true;
            }
        };
        try {
            engine.synthesizeStream(text, speed, 0, consumer);
        } catch (Throwable t) {
            if (completed[0]) {
                logChibiOk(totalSamples[0], startedAt);
                return true;
            }
            if (audioFailed[0]) {
                return true;
            }
            if (isNormalCancel(callback, seq)) {
                logCancelled(ChibiEngine.VOICE_ID, totalSamples[0]);
                return true;
            }
            if (totalSamples[0] > 0) {
                lastMesmIssue = "chibi-tts stream failed after " + (totalSamples[0] / 24000.0)
                        + " s: " + describeError(t);
                setStatus("chibi-tts " + lastMesmIssue);
                Log.w(TAG, lastMesmIssue, t);
                callback.done();
                return true;
            }
            throw t;
        }
        if (audioFailed[0]) {
            return true;
        }
        if (totalSamples[0] > 0) {
            if (!completed[0] && isNormalCancel(callback, seq)) {
                logCancelled(ChibiEngine.VOICE_ID, totalSamples[0]);
                return true;
            }
            if (!completed[0]) {
                completed[0] = true;
                callback.done();
            }
            logChibiOk(totalSamples[0], startedAt);
            return true;
        }
        if (isNormalCancel(callback, seq)) {
            logCancelled(ChibiEngine.VOICE_ID, 0L);
            return true;
        }
        return false;
    }

    private void logChibiOk(long samples, long startedAt) {
        long ms = System.currentTimeMillis() - startedAt;
        String bench = "";
        ChibiEngine engine = chibiEngine;
        if (engine != null) {
            long synthMs = engine.lastSynthMs();
            long audioSamples = engine.lastSynthSamples();
            if (synthMs > 0 && audioSamples > 0) {
                double audioMs = audioSamples / 24.0;
                bench = String.format(java.util.Locale.US,
                        " | synth %d ms / %.2fx RT (init %d ms)",
                        synthMs, synthMs / audioMs, engine.lastInitMs());
            }
        }
        setStatus("chibi-tts OK: voice " + ChibiEngine.VOICE_ID + ", "
                + String.format(java.util.Locale.US, "%.1f", samples / 24000.0)
                + " s audio in " + ms + " ms" + bench
                + (lastCaller != null ? " [" + lastCaller + "]" : ""));
    }

    private void logCancelled(String voiceId, long samples) {
        if (samples <= 0) {
            setStatus("mesm-tts: cancelled before audio was emitted (" + voiceId + ")");
        } else {
            setStatus("mesm-tts: cancelled after "
                    + String.format(java.util.Locale.US, "%.1f", samples / 24000.0)
                    + " s audio (" + voiceId + ")");
        }
    }

    private boolean isNormalCancel(SynthesisCallback callback, long seq) {
        return cancelledUtteranceSeq.get() == seq || callback.hasFinished();
    }

    /** True when text contains Hiragana, Katakana or halfwidth Katakana (not bare Hanzi). */
    static boolean containsJapaneseKana(CharSequence text) {
        return ChibiRouting.containsJapaneseKana(text);
    }

    @Override
    protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        if (request == null || callback == null) {
            return;
        }
        final long seq = utteranceSeq.incrementAndGet();
        String text = request.getCharSequenceText() != null
                ? request.getCharSequenceText().toString() : "";
        text = text.trim();
        if (text.isEmpty()) {
            callback.done();
            return;
        }
        int maxInput = TextToSpeech.getMaxSpeechInputLength();
        if (maxInput > 0 && text.length() > maxInput) {
            text = text.substring(0, maxInput - 1);
        }

        // Resolve the calling app's alias, if any.
        int callerUid = request.getCallerUid();
        if (callerUid == Process.myUid()) {
            try {
                callerUid = Binder.getCallingUid();
            } catch (Throwable ignored) {
            }
        }
        String[] callerPackages = null;
        try {
            callerPackages = getPackageManager().getPackagesForUid(callerUid);
        } catch (Throwable ignored) {
        }
        AliasRepository.VoiceAlias alias = AliasRepository.resolveForPackages(aliases, callerPackages);
        lastCaller = (callerPackages != null && callerPackages.length > 0)
                ? callerPackages[0] : ("uid=" + callerUid);

        boolean explicitAliasLocale = alias != null && alias.locale != null
                && !alias.locale.trim().isEmpty();
        boolean explicitAliasVoice = alias != null && alias.voice != null
                && !alias.voice.trim().isEmpty();
        Locale targetLocale = alias != null
                ? parseLocaleTag(alias.locale)
                : requestLocale(request);
        if (targetLocale == null || targetLocale.getLanguage().isEmpty()) {
            targetLocale = Locale.US;
        }
        String desiredVoice;
        boolean english = "en".equalsIgnoreCase(targetLocale.getLanguage());
        boolean japanese = "ja".equalsIgnoreCase(targetLocale.getLanguage());
        // Reading apps like Moon+ Reader Pro often send an English locale even
        // when the passage is Japanese; kana in the text wins unless an alias
        // or an explicit non-English/non-ja locale pinned the language.
        if (!japanese && ChibiRouting.autoDetectJapanese(
                text, targetLocale, explicitAliasLocale, explicitAliasVoice)) {
            japanese = true;
            english = false;
            targetLocale = Locale.JAPAN;
        }
        if (japanese && !explicitAliasVoice) {
            desiredVoice = ChibiEngine.VOICE_ID;
        } else if (explicitAliasVoice) {
            // Explicit per-app alias wins over the global model selection.
            desiredVoice = alias.voice;
        } else if (english) {
            // Android clients cache the Voice name they chose earlier and keep sending
            // it in SynthesisRequest.getVoiceName(). The model switched in the app's
            // switcher must win for unaliased English requests regardless of that cache.
            desiredVoice = MesmVoices.selected(this).id;
        } else if (request.getVoiceName() != null && !request.getVoiceName().isEmpty()) {
            desiredVoice = request.getVoiceName();
        } else {
            desiredVoice = MesmVoices.selected(this).id;
        }
        float speed;
        if (alias != null) {
            speed = alias.speed;
        } else if (request.getSpeechRate() > 0) {
            speed = request.getSpeechRate() / 100.0f;
        } else {
            speed = 1.0f;
        }
        if (speed < 0.1f || speed > 4.0f || Float.isNaN(speed)) {
            speed = 1.0f;
        }
        float pitch = request.getPitch() > 0 ? request.getPitch() / 100.0f : 1.0f;
        if (pitch < 0.25f || pitch > 4.0f || Float.isNaN(pitch)) {
            pitch = 1.0f;
        }

        synchronized (synthesisLock) {
            activeUtteranceSeq.set(seq);
            try {
            // English speech is synthesized on-device with mesm-tts; Japanese
            // uses chibi-tts when libchibi.so and its models are installed.
            // Other languages keep routing to the device's installed TTS backend.
            if (japanese) {
                if (ChibiEngine.isReady(this)
                        && ChibiEngine.VOICE_ID.equalsIgnoreCase(desiredVoice)) {
                    ChibiEngine chibi = getChibiEngine();
                    if (chibi != null) {
                        long t0 = System.currentTimeMillis();
                        try {
                            setStatus("chibi-tts: synthesizing Japanese…");
                            if (streamChibi(chibi, text, speed, callback, t0, seq)) {
                                return;
                            }
                            lastMesmIssue = "returned empty audio";
                            setStatus("chibi-tts " + lastMesmIssue + "; trying backend TTS");
                        } catch (Throwable t) {
                            if (isNormalCancel(callback, seq)) {
                                return;
                            }
                            lastMesmIssue = "synthesis failed: " + describeError(t);
                            setStatus("chibi-tts " + lastMesmIssue + "; trying backend TTS");
                            Log.w(TAG, "chibi-tts synthesis failed; trying backend TTS", t);
                        }
                    } else {
                        lastMesmIssue = "chibi engine init failed";
                        setStatus("chibi-tts " + lastMesmIssue + "; trying backend TTS");
                    }
                } else {
                    if (!ChibiEngine.isRuntimeAvailable()) {
                        lastMesmIssue = "skipped: " + ChibiEngine.unavailableReason();
                    } else if (!ChibiModels.areInstalled(this)) {
                        lastMesmIssue = "skipped: Japanese chibi model files not downloaded";
                    } else {
                        lastMesmIssue = "skipped: explicit voice " + desiredVoice + " requested";
                    }
                    setStatus("chibi-tts " + lastMesmIssue + "; trying backend TTS");
                }
            } else if (english) {
                MesmEngine engine = getMesmEngine();
                if (engine != null) {
                    long t0 = System.currentTimeMillis();
                    engine.syncModelGeneration();
                    try {
                        MesmVoices.Voice chosen = MesmVoices.resolve(desiredVoice, this);
                        setStatus("mesm-tts: synthesizing with " + chosen.id + "…");
                        if (streamMesm(engine, text, desiredVoice, speed, callback, t0, chosen.id, seq)) {
                            return;
                        }
                        lastMesmIssue = "returned empty audio";
                        setStatus("mesm-tts " + lastMesmIssue + "; trying backend TTS");
                    } catch (MesmEngine.NoSpeechException e) {
                        lastMesmIssue = "no pronounceable English words";
                        setStatus("mesm-tts: " + lastMesmIssue + "; trying backend TTS");
                    } catch (Throwable t) {
                        if (isNormalCancel(callback, seq)) {
                            return;
                        }
                        lastMesmIssue = "synthesis failed: " + describeError(t);
                        setStatus("mesm-tts " + lastMesmIssue + "; trying backend TTS");
                        Log.w(TAG, "mesm-tts synthesis failed; trying backend TTS", t);
                    }
                }
            }

            if (!waitForBackend(8000)) {
                callback.error();
                return;
            }

            TextToSpeech tts;
            synchronized (backendLock) {
                if (!backendReady || backend == null) {
                    callback.error();
                    return;
                }
                tts = backend;
                configureBackend(tts, targetLocale, desiredVoice, speed, pitch);
            }

            setStatus("Using backend TTS: " + backendPackage + " (" + desiredVoice + ", " + targetLocale + ")"
                    + (lastMesmIssue != null ? "\nmesm-tts: " + lastMesmIssue : ""));
            final int id = utteranceCounter.incrementAndGet();
            final String utteranceId = "citrus_" + id;
            final File audioFile = new File(workDir, "synth_" + id + ".wav");
            if (audioFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                audioFile.delete();
            }

            final CountDownLatch done = new CountDownLatch(1);
            final AtomicBoolean failed = new AtomicBoolean(false);
            UtteranceProgressListener listener = new UtteranceProgressListener() {
                @Override
                public void onStart(String utterance) {
                }

                @Override
                public void onDone(String utterance) {
                    if (utteranceId.equals(utterance)) {
                        done.countDown();
                    }
                }

                // Kept for Android versions before API 31; newer platforms call onError(String, int).
                @SuppressWarnings("deprecation")
                @Override
                public void onError(String utterance) {
                    if (utteranceId.equals(utterance)) {
                        failed.set(true);
                        done.countDown();
                    }
                }

                @Override
                public void onError(String utterance, int errorCode) {
                    if (utteranceId.equals(utterance)) {
                        failed.set(true);
                        done.countDown();
                    }
                }

                @Override
                public void onStop(String utterance, boolean interrupted) {
                    if (utteranceId.equals(utterance)) {
                        failed.set(true);
                        done.countDown();
                    }
                }
            };

            try {
                tts.setOnUtteranceProgressListener(listener);
                int synthResult = tts.synthesizeToFile(text, new Bundle(), audioFile, utteranceId);
                if (synthResult != TextToSpeech.SUCCESS) {
                    //noinspection ResultOfMethodCallIgnored
                    audioFile.delete();
                    callback.error();
                    return;
                }
                long timeoutSeconds = Math.min(120L, 20L + text.length() / 20L);
                boolean finished;
                try {
                    finished = done.await(timeoutSeconds, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    finished = false;
                }
                if (!finished || failed.get()) {
                    try {
                        tts.stop();
                    } catch (Throwable ignored) {
                    }
                    //noinspection ResultOfMethodCallIgnored
                    audioFile.delete();
                    callback.error();
                    return;
                }
            } catch (Throwable t) {
                //noinspection ResultOfMethodCallIgnored
                audioFile.delete();
                callback.error();
                return;
            }

            WavAudio wav = WavAudio.decode(audioFile);
            //noinspection ResultOfMethodCallIgnored
            audioFile.delete();
            if (wav == null) {
                callback.error();
                return;
            }

            if (callback.start(wav.sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
                    != TextToSpeech.SUCCESS) {
                return;
            }
            int maxChunk = callback.getMaxBufferSize();
            if (maxChunk < 2) {
                maxChunk = 4096;
            }
            maxChunk &= ~1; // keep 16-bit samples whole
            if (maxChunk < 2) {
                maxChunk = 2;
            }
            byte[] pcm = wav.pcm16Mono;
            int offset = 0;
            while (offset < pcm.length) {
                if (callback.hasFinished()) {
                    return;
                }
                int len = Math.min(maxChunk, pcm.length - offset);
                len &= ~1;
                if (len <= 0) {
                    len = Math.min(2, pcm.length - offset);
                }
                int res = callback.audioAvailable(pcm, offset, len);
                if (res != TextToSpeech.SUCCESS) {
                    callback.error();
                    return;
                }
                offset += len;
            }
            callback.done();
            } finally {
                activeUtteranceSeq.compareAndSet(seq, 0L);
            }
        }
    }

    @Override
    protected void onStop() {
        cancelActiveUtterance();
        synchronized (backendLock) {
            if (backend != null) {
                try {
                    backend.stop();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static void configureBackend(TextToSpeech tts, Locale locale, String desiredVoice,
                                         float speed, float pitch) {
        Locale active = locale;
        int langResult = tts.setLanguage(active);
        if (langResult == TextToSpeech.LANG_MISSING_DATA
                || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            Locale languageOnly = new Locale(active.getLanguage());
            langResult = tts.setLanguage(languageOnly);
            if (langResult != TextToSpeech.LANG_MISSING_DATA
                    && langResult != TextToSpeech.LANG_NOT_SUPPORTED) {
                active = languageOnly;
            }
        }
        if (langResult == TextToSpeech.LANG_MISSING_DATA
                || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            Locale fallback = Locale.getDefault();
            langResult = tts.setLanguage(fallback);
            if (langResult == TextToSpeech.LANG_MISSING_DATA
                    || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.US);
            }
        }

        Voice matched = findBackendVoice(tts, desiredVoice, active);
        if (matched != null) {
            try {
                tts.setVoice(matched);
            } catch (Throwable ignored) {
            }
        }
        tts.setSpeechRate(speed);
        tts.setPitch(pitch);
    }

    private static Voice findBackendVoice(TextToSpeech tts, String desiredVoice, Locale locale) {
        if (desiredVoice == null || desiredVoice.isEmpty()) {
            return null;
        }
        Set<Voice> voices;
        try {
            voices = tts.getVoices();
        } catch (Throwable t) {
            return null;
        }
        if (voices == null) {
            return null;
        }
        String wanted = desiredVoice.toLowerCase(Locale.ROOT);
        String wantedLang = locale == null ? null : locale.getLanguage();
        for (Voice voice : voices) {
            if (voice == null || voice.getName() == null) {
                continue;
            }
            Locale vl = voice.getLocale();
            if (wantedLang != null && !wantedLang.isEmpty() && vl != null
                    && !wantedLang.equalsIgnoreCase(vl.getLanguage())) {
                continue;
            }
            String lower = voice.getName().toLowerCase(Locale.ROOT);
            if (lower.equals(wanted) || lower.startsWith(wanted + "-")
                    || lower.startsWith(wanted + "_") || lower.startsWith(wanted + "#")) {
                return voice;
            }
        }
        return null;
    }

    private static String normalizeLanguage(String lang) {
        if (lang == null) {
            return null;
        }
        String s = lang.trim();
        if (s.isEmpty()) {
            return null;
        }
        int cut = s.length();
        int dash = s.indexOf('-');
        int underscore = s.indexOf('_');
        if (dash > 0) {
            cut = Math.min(cut, dash);
        }
        if (underscore > 0) {
            cut = Math.min(cut, underscore);
        }
        String code = s.substring(0, cut).toLowerCase(Locale.ROOT);
        // SynthesisRequest language codes may be ISO 639-2 (three letters) or legacy Android codes.
        switch (code) {
            case "eng": case "en": return "en";
            case "fra": case "fre": case "fr": return "fr";
            case "deu": case "ger": case "de": return "de";
            case "spa": case "es": return "es";
            case "por": case "pt": return "pt";
            case "ita": case "it": return "it";
            case "zho": case "chi": case "cmn": case "zh": return "zh";
            case "jpn": case "ja": return "ja";
            case "kor": case "ko": return "ko";
            case "ind": case "id": return "id";
            default: return code;
        }
    }

    private static String normalizeCountry(String country) {
        if (country == null) {
            return "";
        }
        String c = country.trim().toUpperCase(Locale.ROOT);
        switch (c) {
            case "USA": return "US";
            case "GBR": return "GB";
            case "FRA": return "FR";
            case "DEU": return "DE";
            case "ESP": return "ES";
            case "BRA": return "BR";
            case "ITA": return "IT";
            case "CHN": return "CN";
            case "JPN": return "JP";
            case "KOR": return "KR";
            default: return c;
        }
    }

    /** SynthesisRequest languages/countries may be ISO 639-2/3166 alpha-3 codes (eng/USA). */
    private static Locale requestLocale(SynthesisRequest request) {
        String lang = normalizeLanguage(request.getLanguage());
        if (lang == null) {
            return null;
        }
        String variant = request.getVariant() == null ? "" : request.getVariant();
        return new Locale(lang, normalizeCountry(request.getCountry()), variant);
    }

    private static Locale parseLocaleTag(String tag) {
        if (tag == null) {
            return null;
        }
        String normalized = tag.trim().replace('_', '-');
        if (normalized.isEmpty()) {
            return null;
        }
        String[] parts = normalized.split("-");
        String lang = normalizeLanguage(parts.length > 0 ? parts[0] : null);
        if (lang == null) {
            return null;
        }
        String country = parts.length > 1 ? normalizeCountry(parts[1]) : "";
        String variant = parts.length > 2 ? parts[2] : "";
        return new Locale(lang, country, variant);
    }

}
