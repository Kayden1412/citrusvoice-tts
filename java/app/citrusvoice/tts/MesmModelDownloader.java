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
 * mesmertech/mesm-tts model files (Heart/Phonon ONNX graphs including the
 * fp32 *_noint8.onnx twins, and Heart v3/v4 pdn v3 bundles). No Hugging Face
 * token is required. Redirects are checked manually; all writes stay inside
 * app-private filesDir/mesm-models/.
 */
final class MesmModelDownloader {

    static final String BASE_URL = "https://huggingface.co/mesmertech/mesm-tts/resolve/main/";
    private static final String ALLOWED_HOST = "huggingface.co";
    private static final String ALLOWED_PREFIX = "/mesmertech/mesm-tts/resolve/main/";
    private static final int MAX_REDIRECTS = 5;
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
            modelRoot.mkdirs();
        }
    }

    File getModelRoot() {
        return modelRoot;
    }

    File resolveSafeFile(String repoPath) throws IOException {
        if (repoPath == null || repoPath.isEmpty() || repoPath.contains("..") || repoPath.startsWith("/")) {
            throw new IOException("Invalid model path: " + repoPath);
        }
        String lower = repoPath.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".onnx") && !lower.endsWith(".pdn")) {
            throw new IOException("Unsupported model file type: " + repoPath);
        }
        File target = new File(modelRoot, repoPath.replace('/', File.separatorChar));
        String rootCanonical = modelRoot.getCanonicalPath() + File.separator;
        String targetCanonical = target.getCanonicalPath();
        if (!targetCanonical.startsWith(rootCanonical)) {
            throw new IOException("Path escapes model storage directory");
        }
        return target;
    }

    /** Chibi Japanese model files live under filesDir/mesm-models/chibi/. */
    File resolveSafeChibiFile(String name) throws IOException {
        if (name == null || name.isEmpty() || name.contains("..") || name.contains("/") || name.contains("\\")) {
            throw new IOException("Invalid chibi file name: " + name);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".gguf") && !lower.endsWith(".tsv")) {
            throw new IOException("Unsupported chibi file type: " + name);
        }
        File dir = new File(modelRoot, "chibi");
        File target = new File(dir, name);
        String rootCanonical = dir.getCanonicalPath() + File.separator;
        if (!target.getCanonicalPath().startsWith(rootCanonical)) {
            throw new IOException("Path escapes chibi model storage directory");
        }
        return target;
    }

    /** Downloads a pinned Hugging Face file (e.g. simulacra-inc/chibi-tts) into chibi/. */
    File downloadPinnedFile(String repo, String revision, String remotePath, String localName,
                            String label, String expectedSha256,
                            AtomicBoolean cancelled, ProgressListener listener) throws IOException {
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                || !revision.matches("[0-9a-f]{40}")
                || !remotePath.matches("[A-Za-z0-9_./-]+")
                || remotePath.contains("..")) {
            throw new IOException("Invalid pinned repository, revision or path");
        }
        File dest = resolveSafeChibiFile(localName);
        URL url = new URL("https://huggingface.co/" + repo + "/resolve/" + revision + "/" + remotePath);
        return downloadTo(url, "/", dest, label, expectedSha256, cancelled, listener);
    }

    /** Only huggingface.co and its HF / LFS CDN subdomains over HTTPS. */
    private static boolean isAllowedHfHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("huggingface.co") || h.endsWith(".huggingface.co")
                || h.equals("hf.co") || h.endsWith(".hf.co");
    }

    private static void validateInitialUrl(URL url, String allowedPrefix) throws IOException {
        if (!"https".equalsIgnoreCase(url.getProtocol())
                || !ALLOWED_HOST.equalsIgnoreCase(url.getHost())
                || !url.getPath().startsWith(allowedPrefix)) {
            throw new IOException("Disallowed download URL");
        }
    }

    private static void validateRedirectUrl(URL url) throws IOException {
        if (!"https".equalsIgnoreCase(url.getProtocol()) || !isAllowedHfHost(url.getHost())) {
            throw new IOException("Disallowed redirect host: " + url.getHost());
        }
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
            boolean deleted = !f.exists() || f.delete();
            if (deleted) {
                MesmVoices.bumpModelGeneration();
            }
            return deleted;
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

    /** Opens a connection following at most MAX_REDIRECTS validated HTTPS redirects. */
    private static HttpURLConnection openValidated(URL initial, String allowedPrefix, long resumeFrom) throws IOException {
        validateInitialUrl(initial, allowedPrefix);
        URL current = initial;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = (HttpURLConnection) current.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/octet-stream");
            if (resumeFrom > 0) {
                conn.setRequestProperty("Range", "bytes=" + resumeFrom + "-");
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty() || hop == MAX_REDIRECTS) {
                    throw new IOException("Too many or empty redirects");
                }
                current = new URL(current, location);
                validateRedirectUrl(current);
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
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

        return downloadTo(new URL(BASE_URL + repoPath), ALLOWED_PREFIX, dest, label,
                expectedSha256, cancelled, listener);
    }

    private File downloadTo(URL url, String allowedPrefix, File dest, String label,
                            String expectedSha256, AtomicBoolean cancelled,
                            ProgressListener listener) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File part = new File(dest.getPath() + ".part");
        long existing = part.isFile() ? part.length() : 0L;
        boolean rangeRetryDone = false;

        while (true) {
            HttpURLConnection conn = openValidated(url, allowedPrefix, existing);
            int code = conn.getResponseCode();
            if (code == 416 && existing > 0 && !rangeRetryDone) {
                // Stale .part from a previous version of the model: drop it and restart from byte 0.
                conn.disconnect();
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                existing = 0L;
                rangeRetryDone = true;
                continue;
            }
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
            break;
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
        MesmVoices.bumpModelGeneration();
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
