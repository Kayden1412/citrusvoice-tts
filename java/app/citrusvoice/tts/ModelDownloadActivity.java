package app.citrusvoice.tts;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java Activity to select, download, verify, or remove public Apache-2.0
 * mesm-tts voices: Heart v2 ONNX (int8 and fp32 twins), Phonon ONNX voices and
 * Heart v3/v4 pdn v3 models. Heart v2f-lite is built into the APK and cannot
 * be removed. Rows are grouped and labelled by format ("ONNX", "ONNX fp32",
 * "pdn v3"); pdn v3 rows are marked unavailable when libpdnwasm.so is missing.
 */
public final class ModelDownloadActivity extends Activity {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private MesmModelDownloader downloader;
    private TextView statusText;
    private ProgressBar progressBar;
    private LinearLayout listLayout;
    private volatile boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        downloader = new MesmModelDownloader(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Switch mesm-tts English Model / Japanese chibi-tts");
        title.setTextSize(20f);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setTextSize(14f);
        statusText.setPadding(0, dp(6), 0, dp(10));
        root.addView(statusText);
        updateStatus("Heart v2f-lite is built in and works offline. Extra voices are public ONNX and "
                + "pdn v3 files from huggingface.co/mesmertech/mesm-tts (no token needed). "
                + "pdn v3 models need the bundled native WASM runtime.");

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        root.addView(progressBar);

        Button cancelBtn = new Button(this);
        cancelBtn.setText("Cancel active download");
        cancelBtn.setAllCaps(false);
        cancelBtn.setOnClickListener(v -> cancelled.set(true));
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.topMargin = dp(8);
        cancelLp.bottomMargin = dp(12);
        root.addView(cancelBtn, cancelLp);

        ScrollView scroll = new ScrollView(this);
        listLayout = new LinearLayout(this);
        listLayout.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listLayout);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        renderVoiceList();
    }

    private void updateStatus(String message) {
        String active = MesmVoices.selected(this).label;
        statusText.setText("Active model: " + active + "\n" + message);
    }

    private void renderVoiceList() {
        if (listLayout == null) return;
        listLayout.removeAllViews();
        String activeId = MesmVoices.selected(this).id;
        String currentFormat = null;
        for (MesmVoices.Voice spec : MesmVoices.catalog(this)) {
            boolean installed = downloader.isInstalled(spec);
            boolean runtimeOk = spec.isRuntimeAvailable();
            boolean active = installed && runtimeOk && spec.id.equals(activeId);

            if (!spec.formatLabel.equals(currentFormat)) {
                currentFormat = spec.formatLabel;
                TextView section = new TextView(this);
                if ("ONNX".equals(currentFormat)) {
                    section.setText("ONNX models (compact int8)");
                } else if ("ONNX fp32".equals(currentFormat)) {
                    section.setText("ONNX fp32 models (full precision, larger)");
                } else {
                    section.setText("pdn v3 models (WebAssembly runtime)"
                            + (PdnV3Engine.isRuntimeAvailable() ? ""
                                    : " — runtime missing: " + PdnV3Engine.unavailableReason()));
                }
                section.setTextSize(13f);
                section.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                section.setTextColor(0xFF5F6368);
                section.setPadding(0, dp(12), 0, dp(2));
                listLayout.addView(section);
            }

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            TextView label = new TextView(this);
            String mb = String.format(Locale.US, "%.1f MB", spec.approxBytes / 1_000_000.0);
            String state = !runtimeOk ? " (unavailable: runtime missing)"
                    : active ? " (active)" : (spec.builtin ? " (built in)"
                    : (installed ? " (installed)" : ""));
            label.setText(spec.label + "  •  " + spec.formatLabel + "  •  " + mb + state);
            label.setTextSize(14f);
            if (!runtimeOk) {
                label.setTextColor(0xFF80868B);
            }
            row.addView(label);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.START);
            LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            actionsLp.topMargin = dp(4);
            row.addView(actions, actionsLp);

            if (installed) {
                Button useBtn = new Button(this);
                useBtn.setText(active ? "Active" : (runtimeOk ? "Use this model" : "Unavailable"));
                useBtn.setAllCaps(false);
                useBtn.setEnabled(!active && !busy && runtimeOk);
                useBtn.setOnClickListener(v -> {
                    if (busy || !MesmVoices.select(this, spec.id)) return;
                    updateStatus("Switched to " + spec.label + ". New English speech uses this model.");
                    renderVoiceList();
                });
                actions.addView(useBtn, buttonLp());
            }

            if (!spec.builtin) {
                Button action = new Button(this);
                action.setText(installed ? "Remove" : (runtimeOk ? "Download" : "Unavailable"));
                action.setAllCaps(false);
                action.setEnabled(!busy && (installed || runtimeOk));
                action.setOnClickListener(v -> {
                    if (busy) return;
                    if (installed) {
                        if (downloader.deleteVoice(spec)) {
                            updateStatus("Removed " + spec.label + "."
                                    + (active ? " Active model reverted to " + MesmVoices.selected(this).label + "." : ""));
                        } else {
                            updateStatus("Could not remove " + spec.label + ".");
                        }
                        renderVoiceList();
                    } else {
                        startDownload(spec);
                    }
                });
                actions.addView(action, buttonLp());
            }
            listLayout.addView(row);
        }

        // Japanese chibi-tts + chibi-yomi bundle (downloaded on demand, never bundled in the APK).
        TextView jaSection = new TextView(this);
        jaSection.setText("chibi-tts (Japanese)"
                + (ChibiEngine.isRuntimeAvailable() ? " — on-device native runtime"
                        : " — runtime missing: " + ChibiEngine.unavailableReason()));
        jaSection.setTextSize(13f);
        jaSection.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        jaSection.setTextColor(0xFF5F6368);
        jaSection.setPadding(0, dp(14), 0, dp(2));
        listLayout.addView(jaSection);

        boolean jaInstalled = ChibiModels.areInstalled(this);
        boolean jaRuntimeOk = ChibiEngine.isRuntimeAvailable();
        LinearLayout jaRow = new LinearLayout(this);
        jaRow.setOrientation(LinearLayout.VERTICAL);
        jaRow.setPadding(0, dp(8), 0, dp(8));

        TextView jaLabel = new TextView(this);
        String jaMb = String.format(Locale.US, "%.1f MB", ChibiModels.TOTAL_BYTES / 1_000_000.0);
        String jaState = !jaRuntimeOk ? " (unavailable: runtime missing)"
                : jaInstalled ? " (installed — used for ja* requests)" : "";
        jaLabel.setText("chibi-tts int4 + chibi-yomi int4 + words.tsv  •  "
                + jaMb + jaState);
        jaLabel.setTextSize(14f);
        if (!jaRuntimeOk) {
            jaLabel.setTextColor(0xFF80868B);
        }
        jaRow.addView(jaLabel);

        LinearLayout jaActions = new LinearLayout(this);
        jaActions.setOrientation(LinearLayout.HORIZONTAL);
        jaActions.setGravity(Gravity.START);
        LinearLayout.LayoutParams jaActionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        jaActionsLp.topMargin = dp(4);
        jaRow.addView(jaActions, jaActionsLp);

        Button jaAction = new Button(this);
        jaAction.setText(jaInstalled ? "Remove Japanese models"
                : (jaRuntimeOk ? "Download Japanese models" : "Unavailable"));
        jaAction.setAllCaps(false);
        jaAction.setEnabled(!busy && (jaInstalled || jaRuntimeOk));
        jaAction.setOnClickListener(v -> {
            if (busy) return;
            if (jaInstalled) {
                if (ChibiModels.deleteAll(this)) {
                    updateStatus("Removed chibi-tts Japanese models. English voices are untouched.");
                } else {
                    updateStatus("Could not remove chibi-tts Japanese models.");
                }
                renderVoiceList();
            } else {
                startChibiDownload();
            }
        });
        jaActions.addView(jaAction, buttonLp());
        listLayout.addView(jaRow);
    }

    private void startChibiDownload() {
        if (busy) return;
        busy = true;
        cancelled.set(false);
        progressBar.setProgress(0);
        updateStatus("Downloading chibi-tts + chibi-yomi Japanese models…");
        renderVoiceList();

        executor.execute(() -> {
            try {
                ChibiModels.downloadAll(downloader, cancelled, (label, read, total) -> {
                    int pct = total > 0 ? (int) Math.min(100, (read * 100L) / total) : 0;
                    mainHandler.post(() -> {
                        progressBar.setProgress(pct);
                        updateStatus(label + ": " + pct + "% (SHA-256 verified on completion)");
                    });
                });
                mainHandler.post(() -> {
                    busy = false;
                    progressBar.setProgress(100);
                    updateStatus("Installed chibi-tts Japanese models. Japanese (ja*) requests now use "
                            + ChibiEngine.VOICE_ID + " on-device.");
                    renderVoiceList();
                });
            } catch (IOException e) {
                mainHandler.post(() -> {
                    busy = false;
                    boolean wasCancelled = cancelled.get();
                    updateStatus(wasCancelled ? "Download cancelled. Tap Download to resume."
                            : "Download error: " + e.getMessage());
                    renderVoiceList();
                });
            }
        });
    }

    private LinearLayout.LayoutParams buttonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        return lp;
    }

    private void startDownload(MesmVoices.Voice spec) {
        if (busy) return;
        busy = true;
        cancelled.set(false);
        progressBar.setProgress(0);
        updateStatus("Downloading " + spec.label + "…");
        renderVoiceList();

        executor.execute(() -> {
            try {
                downloader.downloadVoice(spec, cancelled, (label, read, total) -> {
                    int pct = total > 0 ? (int) Math.min(100, (read * 100L) / total) : 0;
                    mainHandler.post(() -> {
                        progressBar.setProgress(pct);
                        updateStatus(label + ": " + pct + "%");
                    });
                });
                mainHandler.post(() -> {
                    busy = false;
                    progressBar.setProgress(100);
                    updateStatus("Installed " + spec.label + ". Tap “Use this model” to switch.");
                    renderVoiceList();
                });
            } catch (IOException e) {
                mainHandler.post(() -> {
                    busy = false;
                    boolean wasCancelled = cancelled.get();
                    updateStatus(wasCancelled ? "Download cancelled. Tap Download to resume."
                            : "Download error: " + e.getMessage());
                    renderVoiceList();
                });
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        cancelled.set(true);
        executor.shutdownNow();
        super.onDestroy();
    }
}
