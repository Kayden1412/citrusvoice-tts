package app.citrusvoice.tts;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Desktop checks for PDN1 header parsing and 64-byte descriptor packing. */
public final class PdnModelCheck {

    public static void main(String[] args) throws Exception {
        checkValidModel();
        checkErrors();
        System.out.println("PDN model checks passed.");
    }

    private static void checkValidModel() throws Exception {
        String json = "{"
                + "\"version\":1,"
                + "\"cfg\":{"
                + "\"text\":{\"max_pos\":32,\"n_token\":64},"
                + "\"icfg\":[7,8,9],"
                + "\"fcfg\":[0.5,-1.25,3.0]"
                + "},"
                + "\"tensors\":["
                + "{\"name\":\"tok_emb\",\"dtype\":\"f32\",\"shape\":[2,3],\"off\":0},"
                + "{\"name\":\"very_long_tensor_name_abcdef\",\"dtype\":\"q4\","
                + "\"rows\":2,\"cols\":5,\"off\":8,\"bits\":4,\"group\":32,"
                + "\"ngroups\":1,\"soff\":16},"
                + "{\"name\":\"f16w\",\"dtype\":\"f16\",\"shape\":[4],\"off\":100},"
                + "{\"name\":\"q8w\",\"dtype\":\"q8\",\"rows\":1,\"cols\":3,\"off\":20,"
                + "\"bits\":8,\"group\":16,\"ngroups\":1},"
                + "{\"name\":\"idx\",\"dtype\":\"i32\",\"rows\":2,\"cols\":2,\"off\":24},"
                + "{\"name\":\"q6w\",\"dtype\":\"q6\",\"rows\":1,\"cols\":2,\"off\":32,"
                + "\"bits\":6,\"group\":16,\"ngroups\":1}"
                + "]}";
        byte[] blob = new byte[]{1, 2, 3, 4, 5};
        PdnModel model = PdnModel.parse(buildPdn(json, blob));

        assertEqual("headerLength", json.getBytes(StandardCharsets.UTF_8).length,
                model.headerLength);
        assertEqual("blobOffset", 8 + json.getBytes(StandardCharsets.UTF_8).length,
                model.blobOffset);
        assertEqual("blobLength", blob.length, model.blobLength);
        assertEqual("maxPos", 32, model.maxPos);
        assertEqual("nToken", 64, model.nToken);
        assertEqual("tensorCount", 6, model.tensorCount);
        assertEqual("descriptorBytes", 6 * 64, model.descriptors.length);
        assertBytes("blob", blob, model.blob);

        int[] expectedIcfg = {7, 8, 9, 0, 0, 0, 0, 0, 0, 0, 0};
        assertEqual("icfg.length", expectedIcfg.length, model.icfg.length);
        for (int i = 0; i < expectedIcfg.length; i++) {
            assertEqual("icfg[" + i + "]", expectedIcfg[i], model.icfg[i]);
        }
        float[] expectedFcfg = {0.5f, -1.25f, 3.0f};
        assertEqual("fcfg.length", expectedFcfg.length, model.fcfg.length);
        for (int i = 0; i < expectedFcfg.length; i++) {
            check(Float.compare(expectedFcfg[i], model.fcfg[i]) == 0,
                    "fcfg[" + i + "] mismatch: " + model.fcfg[i]);
        }

        ByteBuffer desc = ByteBuffer.wrap(model.descriptors).order(ByteOrder.LITTLE_ENDIAN);
        checkTensor(model.descriptors, desc, 0, "tok_emb", 0, 1, 6, 0, 0, 0, 0, 0, 6);
        checkTensor(model.descriptors, desc, 1, "very_long_tensor_name_a", 3, 2, 5, 8,
                4, 32, 1, 16, 10);
        checkTensor(model.descriptors, desc, 2, "f16w", 1, 1, 4, 100, 0, 0, 0, 0, 4);
        checkTensor(model.descriptors, desc, 3, "q8w", 2, 1, 3, 20, 8, 16, 1, 0, 3);
        checkTensor(model.descriptors, desc, 4, "idx", 4, 2, 2, 24, 0, 0, 0, 0, 4);
        checkTensor(model.descriptors, desc, 5, "q6w", 5, 1, 2, 32, 6, 16, 1, 0, 2);
    }

    private static void checkTensor(byte[] bytes, ByteBuffer desc, int index, String expectedName,
                                    int dtype, int rows, int cols, int off, int bits, int group,
                                    int ngroups, int soff, int numel) {
        int base = index * 64;
        byte[] expectedNameBytes = expectedName.getBytes(StandardCharsets.UTF_8);
        check(expectedNameBytes.length <= 23, "test name too long");
        for (int i = 0; i < 23; i++) {
            byte want = i < expectedNameBytes.length ? expectedNameBytes[i] : 0;
            assertEqual("tensor " + index + " name byte " + i, want, bytes[base + i]);
        }
        assertEqual("tensor " + index + " dtype", dtype, desc.getInt(base + 24));
        assertEqual("tensor " + index + " rows", rows, desc.getInt(base + 28));
        assertEqual("tensor " + index + " cols", cols, desc.getInt(base + 32));
        assertEqual("tensor " + index + " off", off, desc.getInt(base + 36));
        assertEqual("tensor " + index + " bits", bits, desc.getInt(base + 40));
        assertEqual("tensor " + index + " group", group, desc.getInt(base + 44));
        assertEqual("tensor " + index + " ngroups", ngroups, desc.getInt(base + 48));
        assertEqual("tensor " + index + " soff", soff, desc.getInt(base + 52));
        assertEqual("tensor " + index + " numel", numel, desc.getInt(base + 56));
        for (int i = 60; i < 64; i++) {
            assertEqual("tensor " + index + " pad byte " + i, 0, bytes[base + i]);
        }
    }

    private static void checkErrors() throws Exception {
        String validCfg = "\"cfg\":{\"text\":{\"max_pos\":8},\"icfg\":[1],\"fcfg\":[1.0]}";
        String validTensors = "\"tensors\":[{\"name\":\"w\",\"dtype\":\"f32\",\"rows\":1,\"cols\":1,\"off\":0}]";

        expectIOException("empty", new byte[0]);
        byte[] wrongMagic = buildPdn("{\"version\":1," + validCfg + "," + validTensors + "}", new byte[]{1});
        wrongMagic[0] = 'X';
        expectIOException("bad magic", wrongMagic);

        byte[] zeroHeader = new byte[]{'P', 'D', 'N', '1', 0, 0, 0, 0};
        expectIOException("zero header length", zeroHeader);

        byte[] hugeHeader = new byte[]{'P', 'D', 'N', '1', (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x7f};
        expectIOException("huge header length", hugeHeader);

        expectIOException("invalid json", buildPdn("{not json", new byte[0]));
        expectIOException("unsupported version", buildPdn(
                "{\"version\":2," + validCfg + "," + validTensors + "}", new byte[0]));
        expectIOException("missing cfg", buildPdn(
                "{\"version\":1,\"tensors\":[]}", new byte[0]));
        expectIOException("empty icfg", buildPdn(
                "{\"version\":1,\"cfg\":{\"text\":{\"max_pos\":8},\"icfg\":[],\"fcfg\":[1.0]},"
                        + validTensors + "}", new byte[0]));
        expectIOException("empty fcfg", buildPdn(
                "{\"version\":1,\"cfg\":{\"text\":{\"max_pos\":8},\"icfg\":[1],\"fcfg\":[]},"
                        + validTensors + "}", new byte[0]));
        expectIOException("missing max_pos", buildPdn(
                "{\"version\":1,\"cfg\":{\"text\":{},\"icfg\":[1],\"fcfg\":[1.0]},"
                        + validTensors + "}", new byte[0]));
        expectIOException("no tensors", buildPdn(
                "{\"version\":1," + validCfg + ",\"tensors\":[]}", new byte[0]));
        expectIOException("unsupported dtype", buildPdn(
                "{\"version\":1," + validCfg + ",\"tensors\":"
                        + "[{\"name\":\"w\",\"dtype\":\"bf16\",\"shape\":[1]}]}", new byte[0]));
        expectIOException("missing tensor name", buildPdn(
                "{\"version\":1," + validCfg + ",\"tensors\":"
                        + "[{\"dtype\":\"f32\",\"shape\":[1]}]}", new byte[0]));
        expectIOException("bad shape dimension", buildPdn(
                "{\"version\":1," + validCfg + ",\"tensors\":"
                        + "[{\"name\":\"w\",\"dtype\":\"f32\",\"shape\":[\"x\"]}]}", new byte[0]));
    }

    private static byte[] buildPdn(String json, byte[] blob) {
        byte[] header = json.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(8 + header.length + blob.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[]{'P', 'D', 'N', '1'});
        buf.putInt(header.length);
        buf.put(header);
        buf.put(blob);
        return buf.array();
    }

    private static void expectIOException(String label, byte[] data) {
        try {
            PdnModel.parse(data);
        } catch (IOException expected) {
            check(expected.getMessage() != null && !expected.getMessage().isEmpty(),
                    label + " produced an empty error message");
            return;
        }
        throw new AssertionError(label + ": expected IOException");
    }

    private static void assertBytes(String label, byte[] expected, byte[] actual) {
        assertEqual(label + ".length", expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEqual(label + "[" + i + "]", expected[i], actual[i]);
        }
    }

    private static void assertEqual(String label, int expected, int actual) {
        check(expected == actual, label + ": expected " + expected + " but got " + actual);
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
