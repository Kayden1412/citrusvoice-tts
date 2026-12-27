package app.citrusvoice.tts;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Runs a mesmertech mesm-tts pdn v3 model (web/v3/models/*.pdn) inside the
 * bundled pdn v3 engine precompiled to {@code assets/mesm/pdn/pdn.aot} and
 * executed by the native libpdnwasm.so bridge (WAMR AOT runtime, arm64-v8a).
 *
 * Protocol mirrors web/v3/engine/pdn.mjs with paradee's defaults
 * (int8Mode=2, q8Mask=0x7f):
 *   PDN1 header + raw blob -> 64-byte tensor descriptors + cfg.icfg/fcfg
 *   -> pdn_init_opt -> per window the native side runs
 *      pdn_noise_mode(0, seed++) -> pdn_text(ids, speed) -> pdn_dec_begin()
 *      -> pdn_dec_step(16, 40, 40, ...) -> pdn_wave() in one JNI call.
 *
 * The AOT module is the only engine (no interpreter or WebView fallback);
 * if libpdnwasm.so or pdn.aot is missing, isRuntimeAvailable() is false and
 * callers mark pdn v3 voices unavailable.
 */
final class PdnV3Engine implements AutoCloseable {
    private static final String AOT_ASSET = "mesm/pdn/pdn.aot";
    private static final int INT8_MODE = 2;
    private static final int Q8_MASK = 0x7f;
    /** WAMR runtime state is process-global; serialize every native call. */
    private static final Object NATIVE_LOCK = new Object();

    private static final boolean NATIVE_AVAILABLE;
    private static final String LOAD_ERROR;

    static {
        boolean ok = false;
        String error = "";
        try {
            System.loadLibrary("pdnwasm");
            ok = true;
        } catch (Throwable t) {
            error = t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
        }
        NATIVE_AVAILABLE = ok;
        LOAD_ERROR = error;
    }

    private static native long nativeCreate(byte[] aotBytes);
    private static native void nativeDestroy(long handle);
    private static native boolean nativeHasFunction(long handle, String name);
    private static native int nativeCall(long handle, String name, int[] args);
    private static native void nativeWrite(long handle, int ptr, byte[] src, int off, int len);
    private static native float[] nativeSynthWindow(long handle, int idsPtr, int[] ids, float speed);
    private static native String nativeReadString(long handle, int ptr, int maxLen);
    private static native String nativeLastError();

    private long handle;
    private final int maxPos;
    private final int idsPtr;

    static boolean isRuntimeAvailable() {
        return NATIVE_AVAILABLE;
    }

    static String unavailableReason() {
        if (NATIVE_AVAILABLE) {
            return "";
        }
        return LOAD_ERROR.isEmpty() ? "libpdnwasm.so missing" : LOAD_ERROR;
    }

    PdnV3Engine(Context context, File pdnFile) throws IOException {
        if (!NATIVE_AVAILABLE) {
            throw new IOException("pdn v3 native WASM runtime unavailable (" + LOAD_ERROR + ")");
        }
        PdnModel model = PdnModel.read(pdnFile);
        byte[] aot = readAsset(context, AOT_ASSET);
        synchronized (NATIVE_LOCK) {
            long h = nativeCreate(aot);
            if (h == 0) {
                throw new IOException("pdn.aot init failed: " + safeLastError());
            }
            this.handle = h;
            this.maxPos = model.maxPos;
            boolean ok = false;
            try {
                int blobPtr = alloc(model.blob.length, "tensor blob");
                nativeWrite(h, blobPtr, model.blob, 0, model.blob.length);

                int descPtr = alloc(model.descriptors.length, "tensor descriptors");
                nativeWrite(h, descPtr, model.descriptors, 0, model.descriptors.length);

                byte[] icfgBytes = littleEndianInts(model.icfg);
                int icfgPtr = alloc(icfgBytes.length, "icfg");
                nativeWrite(h, icfgPtr, icfgBytes, 0, icfgBytes.length);

                byte[] fcfgBytes = littleEndianFloats(model.fcfg);
                int fcfgPtr = alloc(fcfgBytes.length, "fcfg");
                nativeWrite(h, fcfgPtr, fcfgBytes, 0, fcfgBytes.length);

                int tokenPtr = alloc(4 * model.maxPos, "token ids");
                this.idsPtr = tokenPtr;

                int miss;
                if (nativeHasFunction(h, "pdn_init_opt")) {
                    miss = nativeCall(h, "pdn_init_opt",
                            new int[]{blobPtr, descPtr, model.tensorCount, icfgPtr, fcfgPtr,
                                    INT8_MODE, Q8_MASK});
                } else {
                    miss = nativeCall(h, "pdn_init",
                            new int[]{blobPtr, descPtr, model.tensorCount, icfgPtr, fcfgPtr});
                    if (miss == 0) {
                        if (nativeHasFunction(h, "pdn_set_int8_mask")) {
                            nativeCall(h, "pdn_set_int8_mask", new int[]{Q8_MASK});
                        } else {
                            throw new IOException("pdn.aot lacks int8 support (pdn_init_opt/pdn_set_int8_mask)");
                        }
                    }
                }
                if (miss != 0) {
                    String names = missingNames(h);
                    throw new IOException("pdn_init: " + miss + " tensors missing: " + names);
                }
                ok = true;
            } finally {
                if (!ok) {
                    nativeDestroy(h);
                    this.handle = 0;
                }
            }
        }
    }

    private int alloc(int size, String what) throws IOException {
        if (size <= 0) {
            throw new IOException("pdn_alloc invalid size for " + what + ": " + size);
        }
        int[] arg = {size};
        int ptr = nativeCall(handle, "pdn_alloc", arg);
        if (ptr <= 0) {
            throw new IOException("pdn_alloc(" + size + ") failed for " + what + " -> " + ptr);
        }
        return ptr;
    }

    private String missingNames(long h) {
        StringBuilder sb = new StringBuilder();
        try {
            int ptr = nativeCall(h, "pdn_missing", new int[0]);
            if (ptr > 0) {
                sb.append(nativeReadString(h, ptr, 300));
            }
        } catch (RuntimeException e) {
            sb.append("(").append(e.getMessage()).append(')');
        }
        return sb.toString();
    }

    /**
     * Synthesizes one phoneme-id window (ids include the leading/trailing 0)
     * and returns the untrimmed 24 kHz float waveform for that window.
     * Runs the complete window inside the native AOT engine in one JNI call.
     */
    synchronized float[] synthesize(int[] ids, float speed) {
        if (handle == 0) {
            throw new IllegalStateException("PDN engine is closed");
        }
        if (ids == null || ids.length == 0) {
            return new float[0];
        }
        if (ids.length > maxPos) {
            throw new IllegalArgumentException("at most " + maxPos + " phoneme ids per call");
        }
        synchronized (NATIVE_LOCK) {
            if (handle == 0) {
                throw new IllegalStateException("PDN engine is closed");
            }
            float[] wave = nativeSynthWindow(handle, idsPtr, ids, speed);
            return wave != null ? wave : new float[0];
        }
    }

    private static String safeLastError() {
        try {
            String err = nativeLastError();
            return err == null ? "" : err;
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private static byte[] littleEndianInts(int[] values) {
        ByteBuffer buf = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : values) {
            buf.putInt(v);
        }
        return buf.array();
    }

    private static byte[] littleEndianFloats(float[] values) {
        ByteBuffer buf = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : values) {
            buf.putFloat(v);
        }
        return buf.array();
    }

    private static byte[] readAsset(Context context, String name) throws IOException {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    @Override
    public synchronized void close() {
        synchronized (NATIVE_LOCK) {
            long h = handle;
            handle = 0;
            if (h != 0) {
                try {
                    nativeDestroy(h);
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
