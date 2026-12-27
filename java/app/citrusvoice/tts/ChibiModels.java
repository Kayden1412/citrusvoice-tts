package app.citrusvoice.tts;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pinned Hugging Face files for the Japanese chibi-tts + chibi-yomi runtime
 * (from simulacra-inc/chibi-runtime/js/catalog.mjs at commit
 * 5108208f8384fe90f5bcc4cec58a6d9a9b08fb5d). Files are downloaded on demand
 * into filesDir/mesm-models/chibi/ and verified by SHA-256; they are never
 * bundled in the APK and never touch the English mesm models.
 */
final class ChibiModels {

    static final String TTS_REPO = "simulacra-inc/chibi-tts";
    static final String TTS_REV = "f1d97065f3bd87586e2af41aef24e9acc8569c95";
    static final String TTS_FILE = "chibi-runtime/chibi-tts-int4.gguf";
    static final long TTS_BYTES = 3_100_096L;
    static final String TTS_SHA256 = "1679d028b8a70e3fe5838b1b96be94ec3f97dd375dfd7122b038b9cdd1004fe2";

    static final String YOMI_REPO = "simulacra-inc/chibi-yomi";
    static final String YOMI_REV = "d76d99c3c193db5bdd3086cb1723e80fb70749fd";
    static final String YOMI_FILE = "chibi-runtime/chibi-yomi-int4.gguf";
    static final long YOMI_BYTES = 6_764_960L;
    static final String YOMI_SHA256 = "a3257c28c7c8666c9918bcd59e9865098d94382af58bb515198816bade85a873";

    static final String WORDS_FILE = "words.tsv";
    static final long WORDS_BYTES = 193_974L;
    static final String WORDS_SHA256 = "81fe65501b38d1428b8b23b721163d4cd80a2add9789f30fa1b66f799c0e5c3e";

    static final long TOTAL_BYTES = TTS_BYTES + YOMI_BYTES + WORDS_BYTES;

    /** Local names inside filesDir/mesm-models/chibi/. */
    static final String TTS_LOCAL = "chibi-tts-int4.gguf";
    static final String YOMI_LOCAL = "chibi-yomi-int4.gguf";

    private ChibiModels() {
    }

    static File directory(Context context) {
        return new File(new File(context.getFilesDir(), "mesm-models"), "chibi");
    }

    static File[] requiredFiles(Context context) {
        File dir = directory(context);
        return new File[]{
                new File(dir, TTS_LOCAL),
                new File(dir, YOMI_LOCAL),
                new File(dir, WORDS_FILE)
        };
    }

    static boolean areInstalled(Context context) {
        for (File f : requiredFiles(context)) {
            if (!f.isFile() || f.length() == 0) {
                return false;
            }
        }
        return true;
    }

    static boolean deleteAll(Context context) {
        File[] files = requiredFiles(context);
        boolean ok = true;
        for (File f : files) {
            if (f.exists() && !f.delete()) {
                ok = false;
            }
        }
        return ok;
    }

    /** Downloads the three pinned files with SHA-256 checks; resumable and safe to restart. */
    static void downloadAll(MesmModelDownloader downloader, AtomicBoolean cancelled,
                            MesmModelDownloader.ProgressListener listener) throws IOException {
        downloader.downloadPinnedFile(TTS_REPO, TTS_REV, TTS_FILE, TTS_LOCAL, "chibi-tts int4",
                TTS_SHA256, cancelled, listener);
        downloader.downloadPinnedFile(YOMI_REPO, YOMI_REV, YOMI_FILE, YOMI_LOCAL, "chibi-yomi int4",
                YOMI_SHA256, cancelled, listener);
        downloader.downloadPinnedFile(YOMI_REPO, YOMI_REV, WORDS_FILE, WORDS_FILE, "chibi-yomi words.tsv",
                WORDS_SHA256, cancelled, listener);
    }
}
