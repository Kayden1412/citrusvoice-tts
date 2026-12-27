package app.citrusvoice.tts;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java parser for the mesmertech mesm-tts "PDN1" model container used by
 * the pdn v3 WebAssembly engine (web/v3/engine/pdn.mjs).
 *
 * Layout: 4-byte "PDN1" magic, uint32 little-endian header length, UTF-8 JSON
 * header { version, cfg, tensors }, then the raw tensor blob. This class also
 * packs the tensors into the 64-byte descriptors pdn_init/pdn_init_opt expect.
 * It has no Android dependencies and is covered by PdnModelCheck on the desktop.
 */
final class PdnModel {
    static final int DESCRIPTOR_BYTES = 64;
    static final int NAME_BYTES = 23;

    private static final int DTYPE_F32 = 0;
    private static final int DTYPE_F16 = 1;
    private static final int DTYPE_Q8 = 2;
    private static final int DTYPE_Q4 = 3;
    private static final int DTYPE_I32 = 4;
    private static final int DTYPE_Q6 = 5;

    final int headerLength;
    final int blobOffset;
    final int blobLength;
    final int maxPos;
    final int nToken;
    final int tensorCount;
    /** cfg.icfg followed by the eight trailing zero slots the engine expects. */
    final int[] icfg;
    final float[] fcfg;
    final byte[] descriptors;
    final byte[] blob;

    private PdnModel(int headerLength, int blobOffset, int blobLength, int maxPos, int nToken,
                     int[] icfg, float[] fcfg, byte[] descriptors, byte[] blob) {
        this.headerLength = headerLength;
        this.blobOffset = blobOffset;
        this.blobLength = blobLength;
        this.maxPos = maxPos;
        this.nToken = nToken;
        this.tensorCount = descriptors.length / DESCRIPTOR_BYTES;
        this.icfg = icfg;
        this.fcfg = fcfg;
        this.descriptors = descriptors;
        this.blob = blob;
    }

    static PdnModel read(File file) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("PDN model not found: " + file);
        }
        long size = file.length();
        if (size < 8 || size > Integer.MAX_VALUE) {
            throw new IOException("Invalid PDN model size: " + size);
        }
        byte[] data = new byte[(int) size];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    throw new IOException("Unexpected end of PDN model: " + file);
                }
                off += n;
            }
        }
        return parse(data);
    }

    static PdnModel parse(byte[] data) throws IOException {
        if (data == null || data.length < 8) {
            throw new IOException("PDN file is too short");
        }
        if (data[0] != 'P' || data[1] != 'D' || data[2] != 'N' || data[3] != '1') {
            throw new IOException("not a PDN1 file");
        }
        long headerLenLong = u32(data, 4);
        if (headerLenLong <= 0 || headerLenLong > data.length - 8L) {
            throw new IOException("Invalid PDN1 header length: " + headerLenLong);
        }
        int headerLen = (int) headerLenLong;
        int blobOffset = 8 + headerLen;
        int blobLength = data.length - blobOffset;

        Map<String, Object> root;
        try {
            root = asMap(new MesmJson(new String(data, 8, headerLen, StandardCharsets.UTF_8)).parse());
        } catch (RuntimeException e) {
            throw new IOException("Invalid PDN1 header JSON: " + e.getMessage(), e);
        }
        Object version = root.get("version");
        if (version instanceof Number && ((Number) version).intValue() != 1) {
            throw new IOException("Unsupported PDN version: " + version);
        }
        Map<String, Object> cfg = asMap(root.get("cfg"));
        if (cfg.isEmpty()) {
            throw new IOException("PDN1 header has no cfg object");
        }
        int[] icfgBase = intArray(cfg.get("icfg"), "cfg.icfg");
        float[] fcfg = floatArray(cfg.get("fcfg"), "cfg.fcfg");
        if (icfgBase.length == 0) {
            throw new IOException("PDN1 cfg.icfg is empty");
        }
        if (fcfg.length == 0) {
            throw new IOException("PDN1 cfg.fcfg is empty");
        }
        int[] icfg = Arrays.copyOf(icfgBase, icfgBase.length + 8);

        Map<String, Object> text = asMap(cfg.get("text"));
        int maxPos = intValue(text.get("max_pos"), 0);
        if (maxPos <= 0) {
            throw new IOException("PDN1 cfg.text.max_pos is missing or invalid");
        }
        int nToken = intValue(text.get("n_token"), 0);

        List<?> tensors = asList(root.get("tensors"));
        if (tensors.isEmpty()) {
            throw new IOException("PDN1 header has no tensors");
        }
        int count = tensors.size();
        byte[] descriptors = new byte[count * DESCRIPTOR_BYTES];
        ByteBuffer desc = ByteBuffer.wrap(descriptors).order(ByteOrder.LITTLE_ENDIAN);
        for (int t = 0; t < count; t++) {
            Map<String, Object> tensor = asMap(tensors.get(t));
            if (tensor.isEmpty()) {
                throw new IOException("PDN1 tensor " + t + " is not an object");
            }
            String name = str(tensor.get("name"));
            if (name.isEmpty()) {
                throw new IOException("PDN1 tensor " + t + " has no name");
            }
            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            int nameLen = Math.min(NAME_BYTES, nameBytes.length);
            int base = t * DESCRIPTOR_BYTES;
            System.arraycopy(nameBytes, 0, descriptors, base, nameLen);

            int dtype = dtypeCode(str(tensor.get("dtype")));
            long numelLong;
            Object shapeObj = tensor.get("shape");
            if (shapeObj instanceof List) {
                long product = 1;
                for (Object dim : (List<?>) shapeObj) {
                    product = Math.multiplyExact(product, numberLong(dim, "shape dimension"));
                }
                numelLong = product;
            } else {
                numelLong = Math.multiplyExact(numberLong(tensor.get("rows"), "rows"),
                        numberLong(tensor.get("cols"), "cols"));
            }
            int numel = checkedInt(numelLong, "numel");
            long rowsRaw = numberLong(tensor.get("rows"), "rows");
            int rows;
            int cols;
            if (rowsRaw != 0) {
                rows = checkedInt(rowsRaw, "rows");
                cols = checkedInt(numberLong(tensor.get("cols"), "cols"), "cols");
            } else {
                rows = 1;
                cols = numel;
            }
            int off = checkedInt(numberLong(tensor.get("off"), "off"), "off");
            int bits = checkedInt(numberLong(tensor.get("bits"), "bits"), "bits");
            int group = checkedInt(numberLong(tensor.get("group"), "group"), "group");
            int ngroups = checkedInt(numberLong(tensor.get("ngroups"), "ngroups"), "ngroups");
            int soff = checkedInt(numberLong(tensor.get("soff"), "soff"), "soff");

            int at = base + 24;
            desc.putInt(at, dtype);
            desc.putInt(at + 4, rows);
            desc.putInt(at + 8, cols);
            desc.putInt(at + 12, off);
            desc.putInt(at + 16, bits);
            desc.putInt(at + 20, group);
            desc.putInt(at + 24, ngroups);
            desc.putInt(at + 28, soff);
            desc.putInt(at + 32, numel);
            // Bytes 60..63 stay zero, matching the Uint8Array descriptor buffer.
        }
        byte[] blob = Arrays.copyOfRange(data, blobOffset, data.length);
        return new PdnModel(headerLen, blobOffset, blobLength, maxPos, nToken,
                icfg, fcfg, descriptors, blob);
    }

    private static int dtypeCode(String dtype) throws IOException {
        switch (dtype) {
            case "f32": return DTYPE_F32;
            case "f16": return DTYPE_F16;
            case "q8": return DTYPE_Q8;
            case "q4": return DTYPE_Q4;
            case "i32": return DTYPE_I32;
            case "q6": return DTYPE_Q6;
            default: throw new IOException("Unsupported PDN tensor dtype: " + dtype);
        }
    }

    private static long u32(byte[] data, int off) {
        return (data[off] & 0xffL)
                | ((data[off + 1] & 0xffL) << 8)
                | ((data[off + 2] & 0xffL) << 16)
                | ((data[off + 3] & 0xffL) << 24);
    }

    private static int checkedInt(long value, String what) throws IOException {
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IOException("PDN " + what + " out of int32 range: " + value);
        }
        return (int) value;
    }

    private static long numberLong(Object o, String what) throws IOException {
        if (o == null) {
            return 0L;
        }
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        throw new IOException("PDN " + what + " is not a number");
    }

    private static int intValue(Object o, int fallback) {
        return o instanceof Number ? ((Number) o).intValue() : fallback;
    }

    private static int[] intArray(Object o, String what) throws IOException {
        if (!(o instanceof List)) {
            return new int[0];
        }
        List<?> list = (List<?>) o;
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = checkedInt(numberLong(list.get(i), what), what);
        }
        return out;
    }

    private static float[] floatArray(Object o, String what) throws IOException {
        if (!(o instanceof List)) {
            return new float[0];
        }
        List<?> list = (List<?>) o;
        float[] out = new float[list.size()];
        for (int i = 0; i < out.length; i++) {
            Object v = list.get(i);
            if (!(v instanceof Number)) {
                throw new IOException("PDN " + what + " contains a non-number");
            }
            out[i] = ((Number) v).floatValue();
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new HashMap<String, Object>();
    }

    private static List<?> asList(Object o) {
        return o instanceof List ? (List<?>) o : java.util.Collections.emptyList();
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : "";
    }
}
