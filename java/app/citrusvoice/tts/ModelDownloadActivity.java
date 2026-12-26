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
 * mesm-tts ONNX voices. Heart v3 is built into the APK and cannot be removed.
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
        title.setText("Switch mesm-tts English Model");
        title.setTextSize(20f);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setTextSize(14f);
        statusText.setPadding(0, dp(6), 0, dp(10));
        root.addView(statusText);
        updateStatus("Heart v3 is built in and works offline. Extra voices are public ONNX files "
                + "from huggingface.co/mesmertech/mesm-tts (no token needed).");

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
        for (MesmVoices.Voice spec : MesmVoices.catalog(this)) {
            boolean installed = downloader.isInstalled(spec);
            boolean active = installed && spec.id.equals(activeId);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            TextView label = new TextView(this);
            String mb = String.format(Locale.US, "%.1f MB", spec.approxBytes / 1_000_000.0);
            String state = active ? " (active)" : (spec.builtin ? " (built in)"
                    : (installed ? " (installed)" : ""));
            label.setText(spec.label + "  •  " + mb + state);
            label.setTextSize(14f);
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
                useBtn.setText(active ? "Active" : "Use this model");
                useBtn.setAllCaps(false);
                useBtn.setEnabled(!active && !busy);
                useBtn.setOnClickListener(v -> {
                    if (busy || !MesmVoices.select(this, spec.id)) return;
                    updateStatus("Switched to " + spec.label + ". New English speech uses this model.");
                    renderVoiceList();
                });
                actions.addView(useBtn, buttonLp());
            }

            if (!spec.builtin) {
                Button action = new Button(this);
                action.setText(installed ? "Remove" : "Download");
                action.setAllCaps(false);
                action.setEnabled(!busy);
                action.setOnClickListener(v -> {
                    if (busy) return;
                    if (installed) {
                        if (downloader.deleteVoice(spec)) {
                            MesmVoices.bumpModelGeneration();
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
                    MesmVoices.bumpModelGeneration();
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
