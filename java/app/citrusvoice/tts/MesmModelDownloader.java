package app.citrusvoice.tts;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java HTTPS-only resumable downloader for public Apache-2.0
 * mesmertech/mesm-tts ONNX voice files. No Hugging Face token is required.
 * All writes stay inside app-private filesDir/mesm-models/.
 */
final class MesmModelDownloader {

    static final String BASE_URL = "https://huggingface.co/mesmertech/mesm-tts/resolve/main/";
    private static final String ALLOWED_HOST = "huggingface.co";
    private static final String ALLOWED_PREFIX = "/mesmertech/mesm-tts/resolve/main/";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;

    interface ProgressListener {
        void onProgress(String label, long bytesRead, long totalBytes);
    }

    private final File modelRoot;

    MesmModelDownloader(Context context) {
        this.modelRoot = new File(context.getFilesDir(), "mesm-models");
        if (!this.modelRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            this.modelRoot.mkdirs();
        }
    }

    File getModelRoot() {
        return modelRoot;
    }

    File resolveSafeFile(String repoPath) throws IOException {
        if (repoPath == null || repoPath.isEmpty() || repoPath.contains("..") || repoPath.startsWith("/")) {
            throw new IOException("Invalid model path: " + repoPath);
        }
        File target = new File(modelRoot, repoPath.replace('/', File.separatorChar));
        String rootCanonical = modelRoot.getCanonicalPath() + File.separator;
        String targetCanonical = target.getCanonicalPath();
        if (!targetCanonical.startsWith(rootCanonical)) {
            throw new IOException("Path escapes model storage directory");
        }
        return target;
    }

    boolean isInstalled(MesmVoices.Voice spec) {
        return MesmVoices.isInstalled(spec, modelRoot);
    }

    boolean deleteVoice(MesmVoices.Voice spec) {
        if (spec.builtin) {
            return false;
        }
        try {
            File f = resolveSafeFile(spec.repoPath);
            return !f.exists() || f.delete();
        } catch (IOException e) {
            return false;
        }
    }

    File downloadVoice(MesmVoices.Voice spec, AtomicBoolean cancelled, ProgressListener listener)
            throws IOException {
        if (spec.builtin) {
            return null;
        }
        return downloadRepoFile(spec.repoPath, spec.label, spec.sha256, cancelled, listener);
    }

    private File downloadRepoFile(String repoPath, String label, String expectedSha256,
                                  AtomicBoolean cancelled, ProgressListener listener) throws IOException {
        File dest = resolveSafeFile(repoPath);
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        if (dest.isFile() && dest.length() > 0) {
            if (expectedSha256 == null || expectedSha256.isEmpty() || verifySha256(dest, expectedSha256)) {
                return dest;
            }
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
        }

        String rawUrl = BASE_URL + repoPath;
        URL url = new URL(rawUrl);
        if (!"https".equalsIgnoreCase(url.getProtocol())
                || !ALLOWED_HOST.equalsIgnoreCase(url.getHost())
                || !url.getPath().startsWith(ALLOWED_PREFIX)) {
            throw new IOException("Disallowed download URL");
        }

        File part = new File(dest.getPath() + ".part");
        long existing = part.isFile() ? part.length() : 0L;

        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/octet-stream");
        if (existing > 0) {
            conn.setRequestProperty("Range", "bytes=" + existing + "-");
        }

        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            conn.disconnect();
            throw new IOException("Download failed with HTTP " + code);
        }

        boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existing > 0);
        long contentLength = conn.getContentLengthLong();
        long total = contentLength > 0 ? (append ? existing + contentLength : contentLength) : -1L;
        long downloaded = append ? existing : 0L;

        try (InputStream in = new BufferedInputStream(conn.getInputStream());
             FileOutputStream out = new FileOutputStream(part, append)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (cancelled != null && cancelled.get()) {
                    throw new IOException("Download cancelled");
                }
                out.write(buf, 0, n);
                downloaded += n;
                if (listener != null) {
                    listener.onProgress(label, downloaded, total);
                }
            }
            out.getFD().sync();
        } finally {
            conn.disconnect();
        }

        if (expectedSha256 != null && !expectedSha256.isEmpty() && !verifySha256(part, expectedSha256)) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new IOException("SHA-256 verification failed for " + label);
        }

        if (dest.exists() && !dest.delete()) {
            throw new IOException("Could not replace existing model file");
        }
        if (!part.renameTo(dest)) {
            throw new IOException("Could not finalize downloaded model file");
        }
        return dest;
    }

    static boolean verifySha256(File file, String expectedHex) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = is.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString().equalsIgnoreCase(expectedHex.trim());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable on this device", e);
        }
    }
}
