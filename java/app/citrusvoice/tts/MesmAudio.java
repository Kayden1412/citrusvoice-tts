package app.citrusvoice.tts;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sentence splitting, long-window splitting, natural sentence joins and
 * per-voice levelling from mesmertech/mesm-tts (Apache-2.0), ported from
 * tts.py / web/pv/flow.mjs. Edge scanning is single-pass and allocation-light
 * so windows can be streamed as they are synthesized.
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
            if (ms > 0 && END.matcher(t).region(start, ms).find()) {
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
        float[] energy = new float[n];
        float maxE = 0f;
        for (int f = 0; f < n; f++) {
            double sum = 0;
            int base = f * FR;
            for (int i = 0; i < FR; i++) {
                float v = y[base + i];
                sum += (double) v * v;
            }
            float e = (float) (sum / FR);
            energy[f] = e;
            if (e > maxE) {
                maxE = e;
            }
        }
        int first = -1, last = -1;
        // 35 dB below the loudest frame -> linear mean-square threshold.
        float threshold = maxE * 0.000316227766f;
        for (int f = 0; f < n; f++) {
            if (energy[f] > threshold) {
                if (first < 0) {
                    first = f;
                }
                last = f;
            }
        }
        if (first < 0) {
            return new int[]{0, 0};
        }
        return new int[]{first * FR, (last + 1) * FR};
    }

    /**
     * Single-pass edge trim for consecutive audio pieces. Returns
     * {from, to, fadeIn, fadeOut}: the usable slice is y[from..to), with a
     * fade-in/out when the slice was shortened at that end. No array copy.
     */
    static int[] trimRange(float[] y, boolean first, boolean last,
                           float gapScale, float leadKeepSeconds) {
        int len = y.length;
        if (gapScale == 1.0f || len == 0) {
            return new int[]{0, len, 0, 0};
        }
        int[] edges = speechEdges(y);
        int from = 0;
        int to = len;
        int fadeIn = 0;
        int fadeOut = 0;
        int lead = Math.round(leadKeepSeconds * SAMPLE_RATE);
        if (!first) {
            int a = edges[0];
            if (a > lead) {
                from = a - lead;
                fadeIn = 1;
            }
        }
        if (!last) {
            int b = edges[1];
            int tail = len - b;
            int keep = (int) (tail * gapScale);
            if (keep < tail) {
                to = Math.min(len, b + Math.max(0, keep));
                if (to > from) {
                    fadeOut = 1;
                }
            }
        }
        if (to < from) {
            to = from;
        }
        if (to - from < FR) {
            fadeIn = 0;
            fadeOut = 0;
        }
        return new int[]{from, to, fadeIn, fadeOut};
    }

    /** Applies levelling (linear gain + soft knee above 0.9) directly to y[from..to). */
    static void levelInPlace(float[] y, int from, int to, float gain) {
        for (int i = from; i < to; i++) {
            float v = y[i] * gain;
            float a = Math.abs(v);
            if (a > 0.9f) {
                double shaped = 0.9 + 0.1 * Math.tanh((a - 0.9) / 0.1);
                v = (float) (v < 0 ? -shaped : shaped);
            }
            y[i] = v;
        }
    }

    static float[] level(float[] y, float gainDb) {
        levelInPlace(y, 0, y.length, (float) Math.pow(10.0, gainDb / 20.0));
        return y;
    }

    /** Applies fade-in and/or fade-out on y[from..to) in place. */
    static void applyFade(float[] y, int from, int to, int fadeIn, int fadeOut) {
        int count = to - from;
        if (count <= 0) {
            return;
        }
        if (fadeIn != 0) {
            int fl = Math.min(FR, count);
            for (int i = 0; i < fl; i++) {
                y[from + i] *= FADE[i];
            }
        }
        if (fadeOut != 0) {
            int fl = Math.min(FR, count);
            for (int i = 0; i < fl; i++) {
                y[to - fl + i] *= FADE[fl - 1 - i];
            }
        }
    }

    /** Copies y[from..to) to dest[start..] and applies any fade-in/out in dest. */
    private static void copyTrimmed(float[] y, int[] trim, float[] dest, int start) {
        int from = trim[0];
        int to = trim[1];
        int count = to - from;
        if (count <= 0) {
            return;
        }
        System.arraycopy(y, from, dest, start, count);
        applyFade(dest, start, start + count, trim[2], trim[3]);
    }

    static float[] join(List<float[]> parts, float gapScale, float leadKeepSeconds) {
        if (parts == null || parts.isEmpty()) {
            return new float[0];
        }
        if (parts.size() == 1 && gapScale == 1.0f) {
            return parts.get(0);
        }
        int total = 0;
        int[][] trims = new int[parts.size()][];
        for (int idx = 0; idx < parts.size(); idx++) {
            trims[idx] = trimRange(parts.get(idx), idx == 0, idx == parts.size() - 1,
                    gapScale, leadKeepSeconds);
            total += trims[idx][1] - trims[idx][0];
        }
        float[] joined = new float[total];
        int at = 0;
        for (int idx = 0; idx < parts.size(); idx++) {
            copyTrimmed(parts.get(idx), trims[idx], joined, at);
            at += trims[idx][1] - trims[idx][0];
        }
        return joined;
    }

    /**
     * Converts count float samples starting at samples[startOffset] into
     * little-endian PCM16 bytes starting at out[outOffsetSamples * 2].
     */
    static void toPcm16(float[] samples, int startOffset, byte[] out,
                        int outOffsetSamples, int count) {
        int b = outOffsetSamples * 2;
        for (int i = 0; i < count; i++) {
            float v = samples[startOffset + i];
            if (v > 1f) {
                v = 1f;
            } else if (v < -1f) {
                v = -1f;
            }
            short pcm = (short) Math.round(v * 32767.0);
            out[b++] = (byte) (pcm & 0xff);
            out[b++] = (byte) ((pcm >>> 8) & 0xff);
        }
    }
}
