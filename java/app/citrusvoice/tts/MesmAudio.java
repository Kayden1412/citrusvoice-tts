package app.citrusvoice.tts;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sentence splitting, long-window splitting, natural sentence joins and
 * per-voice levelling from mesmertech/mesm-tts (Apache-2.0), ported from
 * tts.py / web/pv/flow.mjs.
 */
final class MesmAudio {

    static final int SAMPLE_RATE = 24000;
    static final int MAX_IDS = 512;
    private static final int FR = 240; // 10 ms frames
    private static final float[] FADE = new float[FR];

    static {
        for (int i = 0; i < FR; i++) {
            FADE[i] = (float) (i / (double) (FR - 1));
        }
    }

    private static final Pattern WS_RUN = Pattern.compile("\\s+");
    private static final Pattern ABBREV = Pattern.compile(
            "(?:^|[\\s\"“(])(?:Mr|Mrs|Ms|Dr|St|Jr|Sr|Prof|Rev|Gen|Gov|Sen|Rep|Capt|Lt|Col|Sgt|Adm|Mt|Ft|No|Nos|vs|etc|"
                    + "Inc|Ltd|Co|Corp|Bros|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec|[A-Z]|(?:[A-Za-z]\\.)+[A-Za-z])\\.$");
    private static final Pattern END = Pattern.compile("[.!?…][\"”’')\\]]*$");
    private static final Pattern BREAK = Pattern.compile("\\s+(?=[A-Z\"“(\\(\\d])");

    private MesmAudio() {
    }

    static List<String> splitSentences(String text) {
        String t = WS_RUN.matcher(text).replaceAll(" ").trim();
        List<String> pieces = new ArrayList<>();
        Matcher br = BREAK.matcher(t);
        int start = 0;
        while (br.find()) {
            int ms = br.start();
            if (ms > 0 && END.matcher(t.substring(0, ms)).find()) {
                pieces.add(t.substring(start, ms));
                start = br.end();
            }
        }
        pieces.add(t.substring(start));
        List<String> out = new ArrayList<>();
        for (String p : pieces) {
            if (!out.isEmpty() && ABBREV.matcher(out.get(out.size() - 1)).find()) {
                out.set(out.size() - 1, out.get(out.size() - 1) + " " + p);
            } else {
                out.add(p);
            }
        }
        List<String> res = new ArrayList<>();
        for (String s : out) {
            String st = s.trim();
            if (!st.isEmpty()) {
                res.add(st);
            }
        }
        return res;
    }

    static List<String> splitPhonemes(String ps) {
        return splitPhonemes(ps, MAX_IDS - 12);
    }

    static List<String> splitPhonemes(String ps, int limit) {
        List<String> out = new ArrayList<>();
        String cur = ps == null ? "" : ps;
        final String[] breaks = {", ", "; ", ": ", "— ", "… "};
        while (cur.length() > limit) {
            String head = cur.substring(0, limit);
            int k = -1;
            for (String p : breaks) {
                k = Math.max(k, head.lastIndexOf(p));
            }
            if (k > limit / 3.0) {
                k = k + 1;
            } else {
                k = head.lastIndexOf(' ');
            }
            if (k <= 0) {
                k = head.length();
            }
            out.add(cur.substring(0, k).trim());
            cur = cur.substring(k).trim();
        }
        if (!cur.isEmpty()) {
            out.add(cur);
        }
        return out;
    }

    /** [first speech sample, end of last speech frame] using 10 ms frames within 35 dB of the loudest. */
    private static int[] speechEdges(float[] y) {
        int n = y.length / FR;
        if (n == 0) {
            return new int[]{0, y.length};
        }
        float[] db = new float[n];
        float maxDb = Float.NEGATIVE_INFINITY;
        for (int f = 0; f < n; f++) {
            double sum = 0;
            int base = f * FR;
            for (int i = 0; i < FR; i++) {
                float v = y[base + i];
                sum += (double) v * v;
            }
            float d = (float) (10.0 * Math.log10(sum / FR + 1e-12));
            db[f] = d;
            if (d > maxDb) maxDb = d;
        }
        int first = -1, last = -1;
        float threshold = maxDb - 35f;
        for (int f = 0; f < n; f++) {
            if (db[f] > threshold) {
                if (first < 0) first = f;
                last = f;
            }
        }
        if (first < 0) {
            return new int[]{0, 0};
        }
        return new int[]{first * FR, (last + 1) * FR};
    }

    static float[] join(List<float[]> parts, float gapScale, float leadKeepSeconds) {
        if (parts == null || parts.isEmpty()) {
            return new float[0];
        }
        if (gapScale == 1.0f) {
            int total = 0;
            for (float[] p : parts) total += p.length;
            float[] out = new float[total];
            int at = 0;
            for (float[] p : parts) {
                System.arraycopy(p, 0, out, at, p.length);
                at += p.length;
            }
            return out;
        }
        int lead = Math.round(leadKeepSeconds * SAMPLE_RATE);
        List<float[]> out = new ArrayList<>();
        int total = 0;
        for (int idx = 0; idx < parts.size(); idx++) {
            float[] y = Arrays.copyOf(parts.get(idx), parts.get(idx).length);
            if (idx > 0) {
                int[] e = speechEdges(y);
                int a = e[0];
                if (a > lead) {
                    y = Arrays.copyOfRange(y, a - lead, y.length);
                    int fl = Math.min(FR, y.length);
                    for (int i = 0; i < fl; i++) y[i] *= FADE[i];
                }
            }
            int[] e2 = speechEdges(y);
            int b = e2[1];
            int tail = y.length - b;
            int keep = (int) (tail * gapScale);
            if (idx < parts.size() - 1 && keep < tail) {
                int newLen = Math.min(y.length, b + Math.max(0, keep));
                if (newLen >= FR) {
                    y = Arrays.copyOf(y, newLen);
                    for (int i = 0; i < FR; i++) {
                        y[newLen - FR + i] *= FADE[FR - 1 - i];
                    }
                } else {
                    y = Arrays.copyOf(y, newLen);
                }
            }
            out.add(y);
            total += y.length;
        }
        float[] joined = new float[total];
        int at = 0;
        for (float[] p : out) {
            System.arraycopy(p, 0, joined, at, p.length);
            at += p.length;
        }
        return joined;
    }

    static float[] level(float[] y, float gainDb) {
        float gain = (float) Math.pow(10.0, gainDb / 20.0);
        float[] out = new float[y.length];
        for (int i = 0; i < y.length; i++) {
            float v = y[i] * gain;
            float a = Math.abs(v);
            if (a <= 0.9f) {
                out[i] = v;
            } else {
                double shaped = 0.9 + 0.1 * Math.tanh((a - 0.9) / 0.1);
                out[i] = (float) (v < 0 ? -shaped : shaped);
            }
        }
        return out;
    }

    static void toPcm16(float[] samples, byte[] out, int offsetSamples, int count) {
        int b = offsetSamples * 2;
        for (int i = 0; i < count; i++) {
            float v = samples[i];
            if (v > 1f) v = 1f;
            else if (v < -1f) v = -1f;
            short pcm = (short) Math.round(v * 32767.0);
            out[b++] = (byte) (pcm & 0xff);
            out[b++] = (byte) ((pcm >>> 8) & 0xff);
        }
    }
}
