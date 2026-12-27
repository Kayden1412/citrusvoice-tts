package app.citrusvoice.tts;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure Java port of the PLX2 compact lexicon + built-in out-of-vocabulary
 * neural G2P runtime used by mesmertech/mesm-tts (Apache-2.0).
 *
 * The binary format and network layout mirror web/v3/frontend/plx2.mjs.
 * No WebAssembly is required: the small character-level network runs
 * directly on the CPU using the same float32/double arithmetic as the JS
 * reference implementation.
 */
final class Plx2Lexicon {

    private static final String US_TAUS = "AIOWYiuæɑəɛɪɹʊʌ";

    private static final String[][] SUFFIX_RULES = {
            {"ness", "nəs"}, {"less", "ləs"}, {"ment", "mənt"}, {"ly", "li"}, {"ful", "fəl"},
            {"ship", "ʃɪp"}, {"like", "lIk"}, {"hood", "hʊd"}, {"ward", "wəɹd"}, {"wards", "wəɹdz"},
            {"wise", "wIz"}, {"able", "əbəl"}, {"ist", "ɪst"}, {"ism", "ɪzəm"}, {"est", "əst"},
            {"er", "əɹ"}, {"ers", "əɹz"}, {"ing", "ɪŋ"}, {"ings", "ɪŋz"}, {"ed", "d"},
    };

    private static final String[][] PREFIX_RULES = {
            {"un", "ʌn"}, {"non", "nɑn"}, {"re", "ɹi"}, {"pre", "pɹi"}, {"dis", "dɪs"},
            {"mis", "mɪs"}, {"over", "ˌOvəɹ"}, {"under", "ˌʌndəɹ"}, {"out", "ˌWt"},
            {"sub", "sʌb"}, {"anti", "ˌænti"}, {"semi", "sˌɛmi"}, {"super", "sˌupəɹ"},
            {"inter", "ˌɪntəɹ"}, {"multi", "mˌʌlti"}, {"post", "pˌOst"}, {"auto", "ˌɔtO"},
    };

    // Parsed PLX2 fields.
    private byte[] ksufsBytes;
    private final int[] alpha;
    private final int[] plens;
    private final int[] ksufs;
    private final int[] modes;
    private final int[] pres;
    private final int[] sufs;
    private final int[] mids;
    private final Object[] jsons;
    private final int N;
    private final int[] bkoff;
    private final int[] bmoff;
    private final int[] bpoff;
    private final String[] headK;
    private final String[] headLo;
    private final boolean loCap;
    private final CompactG2P nn;

    private final Map<Integer, Block> bcache =
            new LinkedHashMap<Integer, Block>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, Block> eldest) {
                    return size() > 512;
                }
            };
    private final Map<String, Object> rcache =
            new LinkedHashMap<String, Object>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                    return size() > 4096;
                }
            };

    private static final class Block {
        final String[] ks;
        final int[] moffs;
        final int[] pidxs;
        final int i0;

        Block(String[] ks, int[] moffs, int[] pidxs, int i0) {
            this.ks = ks;
            this.moffs = moffs;
            this.pidxs = pidxs;
            this.i0 = i0;
        }
    }

    private Plx2Lexicon(byte[] data) {
        if (data.length < 60 || data[0] != 'P' || data[1] != 'L' || data[2] != 'X' || data[3] != '2') {
            throw new IllegalArgumentException("not a PLX2 lexicon");
        }
        int flags = (int) u32(data, 4);
        int ver = (flags >>> 8) & 0xff;
        if (ver != 2) {
            throw new IllegalArgumentException("unsupported PLX2 version " + ver);
        }
        boolean qEmb = (flags & 1) != 0;
        this.loCap = (flags & 2) != 0;
        int dilMode = (flags >>> 2) & 1;
        int dim = (int) u32(data, 8);
        int blocks = (int) u32(data, 12);
        int nChars = (int) u32(data, 16);
        int nPhons = (int) u32(data, 20);
        this.N = (int) u32(data, 24);
        int cLen = (int) u32(data, 28);
        int pLen = (int) u32(data, 32);
        int aLen = (int) u32(data, 36);
        int nnLen = (int) u32(data, 40);
        int kLen = (int) u32(data, 44);
        int nPatch = (int) u32(data, 48);
        int midLen = (int) u32(data, 52);
        int jLen = (int) u32(data, 56);

        int off = 60;
        String charsStr = new String(data, off, cLen, StandardCharsets.UTF_8);
        off += cLen;
        String phonsStr = new String(data, off, pLen, StandardCharsets.UTF_8);
        off += pLen;
        String alphaStr = new String(data, off, aLen, StandardCharsets.UTF_8);
        off += aLen;

        int[] chars = charsStr.codePoints().toArray();
        int[] phons = phonsStr.codePoints().toArray();
        this.alpha = alphaStr.codePoints().toArray();

        int p = off;
        int[] pos = {p};
        int D = dim;
        int V = nPhons + 1;
        float[] emb = qEmb ? readQi8(data, pos, nChars + 3, D) : readF16(data, pos, (nChars + 3) * D);
        float[] upW = readQi8(data, pos, 2 * D, 3 * D);
        float[] upB = readF16(data, pos, 2 * D);
        float[][] dww = new float[blocks][];
        float[][] dwb = new float[blocks][];
        float[][] lng = new float[blocks][];
        float[][] lnb = new float[blocks][];
        float[][] pw1w = new float[blocks][];
        float[][] pw1b = new float[blocks][];
        float[][] pw2w = new float[blocks][];
        float[][] pw2b = new float[blocks][];
        for (int i = 0; i < blocks; i++) {
            dww[i] = readF16(data, pos, D * 5);
            dwb[i] = readF16(data, pos, D);
            lng[i] = readF16(data, pos, D);
            lnb[i] = readF16(data, pos, D);
            pw1w[i] = readQi8(data, pos, 2 * D, D);
            pw1b[i] = readF16(data, pos, 2 * D);
            pw2w[i] = readQi8(data, pos, D, 2 * D);
            pw2b[i] = readF16(data, pos, D);
        }
        float[] ng = readF16(data, pos, D);
        float[] nb = readF16(data, pos, D);
        float[] outW = readQi8(data, pos, V, D);
        float[] outB = readF16(data, pos, V);
        pos[0] = off + nnLen;

        this.nn = new CompactG2P(D, blocks, chars, phons, dilMode, loCap,
                emb, upW, upB, dww, dwb, lng, lnb, pw1w, pw1b, pw2w, pw2b,
                ng, nb, outW, outB);

        this.plens = readBytes(data, pos, N);
        int ksStart = pos[0];
        this.ksufsBytes = new byte[kLen];
        System.arraycopy(data, ksStart, this.ksufsBytes, 0, kLen);
        this.ksufs = readBytes(data, pos, kLen);
        this.modes = readBytes(data, pos, N);
        this.pres = readBytes(data, pos, nPatch);
        this.sufs = readBytes(data, pos, nPatch);
        this.mids = readBytes(data, pos, midLen);
        String jsonText = jLen > 0 ? new String(data, pos[0], jLen, StandardCharsets.UTF_8) : "";
        String[] lines = jsonText.isEmpty() ? new String[0] : jsonText.split("\n", -1);
        this.jsons = new Object[lines.length];
        for (int i = 0; i < lines.length; i++) {
            this.jsons[i] = parseEntry(lines[i]);
        }

        int nBlk = (N + 31) >> 5;
        this.bkoff = new int[nBlk];
        this.bmoff = new int[nBlk];
        this.bpoff = new int[nBlk];
        this.headK = new String[nBlk];
        this.headLo = new String[nBlk];

        int kp = 0, mp = 0, pi = 0;
        for (int i = 0; i < N; i++) {
            if ((i & 31) == 0) {
                int bi = i >> 5;
                bkoff[bi] = kp;
                bmoff[bi] = mp;
                bpoff[bi] = pi;
                int ke = kp;
                while (ksufs[ke] != 0) {
                    ke++;
                }
                String k = decodeKsufs(kp, ke);
                headK[bi] = k;
                headLo[bi] = k.toLowerCase(Locale.ROOT);
                kp = ke + 1;
            } else {
                while (ksufs[kp++] != 0) {
                    // skip suffix
                }
            }
            int md = modes[i] & 0xff;
            if (md == 255) {
                mp += 2;
            } else if (md == 254) {
                while (mids[mp++] != 0) {
                    // skip literal phoneme bytes
                }
            } else {
                pi++;
                mp += md;
            }
        }
    }

    private String decodeKsufs(int from, int to) {
        return new String(ksufsBytes, from, to - from, StandardCharsets.UTF_8);
    }

    static Plx2Lexicon parse(byte[] data) {
        return new Plx2Lexicon(data);
    }

    private static final class CompactG2P {
        final int D, D2, blocks, dilMode, V;
        final boolean loCap;
        final int[] phons;
        final int[] c2i = new int[65536];
        final float[] emb, upW, upB, ng, nb, outW, outB;
        final float[][] dww, dwb, lng, lnb, pw1w, pw1b, pw2w, pw2b;
        final Map<String, String> cache =
                new LinkedHashMap<String, String>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                        return size() > 4096;
                    }
                };
        int cap;
        float[] e, h, dw;
        final float[] mid;
        final float[] tmp;

        CompactG2P(int D, int blocks, int[] chars, int[] phons, int dilMode, boolean loCap,
                   float[] emb, float[] upW, float[] upB,
                   float[][] dww, float[][] dwb, float[][] lng, float[][] lnb,
                   float[][] pw1w, float[][] pw1b, float[][] pw2w, float[][] pw2b,
                   float[] ng, float[] nb, float[] outW, float[] outB) {
            this.D = D;
            this.D2 = 2 * D;
            this.blocks = blocks;
            this.dilMode = dilMode;
            this.loCap = loCap;
            this.phons = phons;
            this.V = phons.length + 1;
            this.emb = emb;
            this.upW = upW;
            this.upB = upB;
            this.dww = dww;
            this.dwb = dwb;
            this.lng = lng;
            this.lnb = lnb;
            this.pw1w = pw1w;
            this.pw1b = pw1b;
            this.pw2w = pw2w;
            this.pw2b = pw2b;
            this.ng = ng;
            this.nb = nb;
            this.outW = outW;
            this.outB = outB;
            java.util.Arrays.fill(c2i, -1);
            for (int i = 0; i < chars.length; i++) {
                int cp = chars[i];
                if (cp >= 0 && cp < c2i.length) {
                    c2i[cp] = i + 3;
                }
            }
            this.mid = new float[2 * D];
            this.tmp = new float[D];
        }

        String predict(String word) {
            if (word.length() < 2) {
                return null;
            }
            boolean hasVowel = false;
            for (int i = 0; i < word.length(); i++) {
                char c = Character.toLowerCase(word.charAt(i));
                if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') {
                    hasVowel = true;
                    break;
                }
            }
            if (!hasVowel) {
                return null;
            }
            String cached = cache.get(word);
            if (cached != null) {
                return cached;
            }
            int[] ids = new int[word.length() + 2];
            ids[0] = 1;
            int n = 0;
            for (int i = 0; i < word.length(); ) {
                int cp = word.codePointAt(i);
                i += Character.charCount(cp);
                int id = (cp >= 0 && cp < c2i.length) ? c2i[cp] : -1;
                if (id < 0) {
                    return null;
                }
                ids[++n] = id;
            }
            int L = n + 2;
            ids[++n] = 2;
            int T = 2 * L;
            if (L > cap) {
                cap = Math.max(L, 32);
                e = new float[cap * D];
                h = new float[2 * cap * D];
                dw = new float[2 * cap * D];
            }
            int d = D;
            int d2 = D2;
            for (int t = 0; t < L; t++) {
                System.arraycopy(emb, ids[t] * d, e, t * d, d);
            }
            for (int t = 0; t < L; t++) {
                int tL = t > 0 ? (t - 1) * d : -1;
                int tC = t * d;
                int tR = t + 1 < L ? (t + 1) * d : -1;
                for (int oc = 0; oc < d2; oc++) {
                    double s0 = upB[oc];
                    double s1 = 0;
                    int row = oc * 3 * d;
                    if (tL >= 0) {
                        for (int ic = 0, wi = row; ic < d; ic += 2, wi += 6) {
                            s0 += e[tL + ic] * upW[wi];
                            s1 += e[tL + ic + 1] * upW[wi + 3];
                        }
                    }
                    for (int ic = 0, wi = row + 1; ic < d; ic += 2, wi += 6) {
                        s0 += e[tC + ic] * upW[wi];
                        s1 += e[tC + ic + 1] * upW[wi + 3];
                    }
                    if (tR >= 0) {
                        for (int ic = 0, wi = row + 2; ic < d; ic += 2, wi += 6) {
                            s0 += e[tR + ic] * upW[wi];
                            s1 += e[tR + ic + 1] * upW[wi + 3];
                        }
                    }
                    h[(2 * t + (oc & 1)) * d + (oc >> 1)] = (float) gelu(s0 + s1);
                }
            }
            for (int bi = 0; bi < blocks; bi++) {
                float[] bdww = dww[bi], bdwb = dwb[bi], blng = lng[bi], blnb = lnb[bi];
                float[] bpw1w = pw1w[bi], bpw1b = pw1b[bi], bpw2w = pw2w[bi], bpw2b = pw2b[bi];
                int dil = dilMode != 0 ? (1 << (bi % 3)) : ((bi & 1) != 0 ? 2 : 1);
                for (int t = 0; t < T; t++) {
                    int off = t * d;
                    for (int c = 0; c < d; c++) {
                        double s = bdwb[c];
                        int w0 = c * 5;
                        int ti = t - 2 * dil;
                        if (ti >= 0 && ti < T) s += h[ti * d + c] * bdww[w0];
                        ti += dil;
                        if (ti >= 0 && ti < T) s += h[ti * d + c] * bdww[w0 + 1];
                        ti += dil;
                        s += h[ti * d + c] * bdww[w0 + 2];
                        ti += dil;
                        if (ti >= 0 && ti < T) s += h[ti * d + c] * bdww[w0 + 3];
                        ti += dil;
                        if (ti >= 0 && ti < T) s += h[ti * d + c] * bdww[w0 + 4];
                        dw[off + c] = (float) s;
                    }
                }
                for (int t = 0; t < T; t++) {
                    int off = t * d;
                    double mu = 0;
                    for (int c = 0; c < d; c++) mu += dw[off + c];
                    mu /= d;
                    double va = 0;
                    for (int c = 0; c < d; c++) {
                        double x = dw[off + c] - mu;
                        va += x * x;
                    }
                    double rs = 1.0 / Math.sqrt(va / d + 1e-5);
                    for (int c = 0; c < d; c++) {
                        dw[off + c] = (float) ((dw[off + c] - mu) * rs * blng[c] + blnb[c]);
                    }
                    for (int o = 0; o < d2; o++) {
                        double s0 = bpw1b[o], s1 = 0, s2 = 0, s3 = 0;
                        int r = o * d;
                        for (int c = 0; c < d; c += 4) {
                            s0 += dw[off + c] * bpw1w[r + c];
                            s1 += dw[off + c + 1] * bpw1w[r + c + 1];
                            s2 += dw[off + c + 2] * bpw1w[r + c + 2];
                            s3 += dw[off + c + 3] * bpw1w[r + c + 3];
                        }
                        mid[o] = (float) gelu((s0 + s1) + (s2 + s3));
                    }
                    for (int o = 0; o < d; o++) {
                        double s0 = bpw2b[o], s1 = 0, s2 = 0, s3 = 0;
                        int r = o * d2;
                        for (int c = 0; c < d2; c += 4) {
                            s0 += mid[c] * bpw2w[r + c];
                            s1 += mid[c + 1] * bpw2w[r + c + 1];
                            s2 += mid[c + 2] * bpw2w[r + c + 2];
                            s3 += mid[c + 3] * bpw2w[r + c + 3];
                        }
                        h[off + o] = (float) (h[off + o] + ((s0 + s1) + (s2 + s3)));
                    }
                }
            }
            int prev = 0;
            StringBuilder out = new StringBuilder();
            for (int t = 0; t < T; t++) {
                int off = t * d;
                double mu = 0;
                for (int c = 0; c < d; c++) mu += h[off + c];
                mu /= d;
                double va = 0;
                for (int c = 0; c < d; c++) {
                    double x = h[off + c] - mu;
                    va += x * x;
                }
                double rs = 1.0 / Math.sqrt(va / d + 1e-5);
                for (int c = 0; c < d; c++) {
                    tmp[c] = (float) ((h[off + c] - mu) * rs * ng[c] + nb[c]);
                }
                int bestI = 0;
                double bestV = -1e30;
                for (int v = 0; v < V; v++) {
                    double s0 = outB[v], s1 = 0, s2 = 0, s3 = 0;
                    int r = v * d;
                    for (int c = 0; c < d; c += 4) {
                        s0 += tmp[c] * outW[r + c];
                        s1 += tmp[c + 1] * outW[r + c + 1];
                        s2 += tmp[c + 2] * outW[r + c + 2];
                        s3 += tmp[c + 3] * outW[r + c + 3];
                    }
                    double s = (s0 + s1) + (s2 + s3);
                    if (s > bestV) {
                        bestV = s;
                        bestI = v;
                    }
                }
                if (bestI != 0 && bestI != prev) {
                    out.appendCodePoint(phons[bestI - 1]);
                }
                prev = bestI;
            }
            String result = out.toString();
            cache.put(word, result);
            return result;
        }

        private static double erf(double x) {
            double s = x < 0 ? -1 : 1;
            x = Math.abs(x);
            double t = 1.0 / (1.0 + 0.3275911 * x);
            double y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-x * x);
            return s * y;
        }

        private static double gelu(double x) {
            return 0.5 * x * (1.0 + erf(x * 0.7071067811865475));
        }
    }

    String rawExact(String w) {
        Object v = rawExactValue(w);
        return v instanceof String ? (String) v : null;
    }

    String plain(String w) {
        return rawExact(w);
    }

    private Object rawExactValue(String w) {
        String wl = w.toLowerCase(Locale.ROOT);
        int lo = 0, hi = headLo.length - 1, bi = -1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            String xl = headLo[m];
            int cmp = xl.compareTo(wl);
            if (cmp < 0 || (cmp == 0 && headK[m].compareTo(w) <= 0)) {
                bi = m;
                lo = m + 1;
            } else {
                hi = m - 1;
            }
        }
        if (bi < 0) {
            return null;
        }
        Block blk = decodeBlock(bi);
        for (int j = 0; j < blk.ks.length; j++) {
            if (!blk.ks[j].equals(w)) {
                continue;
            }
            int i = blk.i0 + j;
            int md = modes[i] & 0xff;
            int mp = blk.moffs[j];
            if (md == 255) {
                int jidx = (mids[mp] & 0xff) | ((mids[mp + 1] & 0xff) << 8);
                return jsons[jidx];
            }
            if (md == 254) {
                StringBuilder s = new StringBuilder();
                while (true) {
                    int b = mids[mp++] & 0xff;
                    if (b == 0) break;
                    s.appendCodePoint(alpha[b - 1]);
                }
                return s.toString();
            }
            int pi = blk.pidxs[j];
            int pre = pres[pi] & 0xff;
            int suf = sufs[pi] & 0xff;
            StringBuilder mid = new StringBuilder();
            for (int q = 0; q < md; q++) {
                mid.appendCodePoint(alpha[(mids[mp + q] & 0xff) - 1]);
            }
            String pr = nn.predict(nnKey(w));
            if (pr == null) {
                return null;
            }
            String prefix = pr.substring(0, Math.min(pre, pr.length()));
            String suffix = suf > 0 ? pr.substring(Math.max(0, pr.length() - suf)) : "";
            return prefix + mid + suffix;
        }
        return null;
    }

    private String nnKey(String w) {
        if (this.loCap && w.length() >= 2) {
            String lo = w.toLowerCase(Locale.ROOT);
            String cap = w.substring(0, 1).toUpperCase(Locale.ROOT) + w.substring(1).toLowerCase(Locale.ROOT);
            if (w.equals(cap) && !w.equals(lo)) {
                return lo;
            }
        }
        return w;
    }

    private Block decodeBlock(int bi) {
        Block cached = bcache.get(bi);
        if (cached != null) {
            return cached;
        }
        int i0 = bi << 5;
        int i1 = Math.min(i0 + 32, N);
        int cnt = i1 - i0;
        String[] ks = new String[cnt];
        int[] moffs = new int[cnt];
        int[] pidxs = new int[cnt];
        int kp = bkoff[bi], mp = bmoff[bi], pi = bpoff[bi];
        String prevK = "";
        for (int j = 0; j < cnt; j++) {
            int i = i0 + j;
            int ke = kp;
            while (ksufs[ke] != 0) {
                ke++;
            }
            String suf = new String(ksufsBytes, kp, ke - kp, StandardCharsets.UTF_8);
            kp = ke + 1;
            int pl = plens[i] & 0xff;
            String k = pl != 0 ? prevK.substring(0, pl) + suf : suf;
            ks[j] = k;
            prevK = k;
            int md = modes[i] & 0xff;
            moffs[j] = mp;
            if (md == 255) {
                pidxs[j] = -1;
                mp += 2;
            } else if (md == 254) {
                pidxs[j] = -1;
                while (mids[mp++] != 0) {
                    // skip
                }
            } else {
                pidxs[j] = pi++;
                mp += md;
            }
        }
        Block blk = new Block(ks, moffs, pidxs, i0);
        bcache.put(bi, blk);
        return blk;
    }

    String morph(String w) {
        int n = w.length();
        if (n >= 3 && w.endsWith("s")) {
            if (!w.endsWith("ss")) {
                String b = plain(w.substring(0, n - 1));
                if (b != null) return suffixS(b);
            }
            if (w.endsWith("'s") || (n > 4 && w.endsWith("es") && !w.endsWith("ies"))) {
                String b = plain(w.substring(0, n - 2));
                if (b != null) return suffixS(b);
            }
            if (n > 4 && w.endsWith("ies")) {
                String b = plain(w.substring(0, n - 3) + "y");
                if (b != null) return suffixS(b);
            }
        }
        if (n >= 4 && w.endsWith("d")) {
            if (!w.endsWith("dd")) {
                String b = plain(w.substring(0, n - 1));
                if (b != null) return suffixEd(b);
            }
            if (n > 4 && w.endsWith("ed") && !w.endsWith("eed")) {
                String b = plain(w.substring(0, n - 2));
                if (b != null) return suffixEd(b);
            }
            if (n > 5 && w.endsWith("ied")) {
                String b = plain(w.substring(0, n - 3) + "y");
                if (b != null) return suffixEd(b);
            }
        }
        if (n >= 5 && w.endsWith("ing")) {
            if (n > 5) {
                String b = plain(w.substring(0, n - 3));
                if (b != null) return suffixIng(b);
            }
            String b2 = plain(w.substring(0, n - 3) + "e");
            if (b2 != null) return suffixIng(b2);
            if (n > 6 && w.charAt(n - 4) == w.charAt(n - 5)) {
                String b3 = plain(w.substring(0, n - 4));
                if (b3 != null) return suffixIng(b3);
            }
        }
        for (String[] rule : SUFFIX_RULES) {
            String suf = rule[0], psuf = rule[1];
            if (n > suf.length() + 2 && w.endsWith(suf)) {
                String bk = w.substring(0, n - suf.length());
                String b = plain(bk);
                if (b != null) return b + psuf;
                if (bk.endsWith("i") && (suf.equals("ness") || suf.equals("ly") || suf.equals("less")
                        || suf.equals("ful") || suf.equals("ment") || suf.equals("est") || suf.equals("er"))) {
                    String b2 = plain(bk.substring(0, bk.length() - 1) + "y");
                    if (b2 != null) return b2 + psuf;
                }
            }
        }
        for (String[] rule : PREFIX_RULES) {
            String pre = rule[0], ppre = rule[1];
            if (n > pre.length() + 2 && w.startsWith(pre)) {
                String b = plain(w.substring(pre.length()));
                if (b != null) return ppre + b;
            }
        }
        return null;
    }

    String raw(String w) {
        Object v = rawExactValue(w);
        if (v != null) {
            return v instanceof String ? (String) v : null;
        }
        String m = morph(w);
        if (m != null) {
            return m;
        }
        return nn.predict(nnKey(w));
    }

    Object getEntry(String w) {
        Object hit = rcache.get(w);
        if (hit != null) {
            return hit == NULL_MARKER ? null : hit;
        }
        Object v = rawExactValue(w);
        if (v != null) {
            rcache.put(w, v);
            return v;
        }
        String twin = null;
        if (w.length() >= 2) {
            String lo = w.toLowerCase(Locale.ROOT);
            String cap = w.substring(0, 1).toUpperCase(Locale.ROOT) + w.substring(1).toLowerCase(Locale.ROOT);
            if (w.equals(cap) && !w.equals(lo)) {
                twin = lo;
            } else if (w.equals(lo) && !w.equals(cap)) {
                twin = cap;
            }
            if (twin != null) {
                v = rawExactValue(twin);
                if (v != null) {
                    rcache.put(w, v);
                    return v;
                }
            }
        }
        String sv;
        if (twin != null && w.charAt(0) != Character.toLowerCase(w.charAt(0))) {
            sv = morph(twin);
            if (sv == null) {
                sv = morph(w);
            }
        } else {
            sv = morph(w);
            if (sv == null && twin != null) {
                sv = morph(twin);
            }
        }
        if (sv == null) {
            sv = nn.predict(nnKey(w));
        }
        if (sv != null) {
            rcache.put(w, sv);
            return sv;
        }
        // Cache misses too, as a marker, so repeated lookups do not rerun the network.
        rcache.put(w, NULL_MARKER);
        return null;
    }

    String get(String w) {
        Object v = getEntry(w);
        return v instanceof String ? (String) v : null;
    }

    boolean has(String w) {
        if (rawExactValue(w) != null) {
            return true;
        }
        if (w.length() > 1 && w.equals(w.toUpperCase(Locale.ROOT)) && !w.equals(w.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (!hasVowel(w)) {
            return false;
        }
        if (w.length() < 2) {
            return false;
        }
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '\'')) {
                return false;
            }
        }
        return true;
    }

    private static final Object NULL_MARKER = new Object();

    private static boolean hasVowel(String w) {
        for (int i = 0; i < w.length(); i++) {
            char c = Character.toLowerCase(w.charAt(i));
            if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') {
                return true;
            }
        }
        return false;
    }

    static String suffixS(String st) {
        if (st == null) return null;
        char c = st.charAt(st.length() - 1);
        if ("ptkfθ".indexOf(c) >= 0) return st + "s";
        if ("szʃʒʧʤ".indexOf(c) >= 0) return st + "ᵻz";
        return st + "z";
    }

    static String suffixEd(String st) {
        if (st == null) return null;
        char c = st.charAt(st.length() - 1);
        if ("pkfθʃsʧ".indexOf(c) >= 0) return st + "t";
        if (c == 'd') return st + "ᵻd";
        if (c != 't') return st + "d";
        if (st.length() < 2) return st + "ɪd";
        return US_TAUS.indexOf(st.charAt(st.length() - 2)) >= 0
                ? st.substring(0, st.length() - 1) + "ɾᵻd" : st + "ᵻd";
    }

    static String suffixIng(String st) {
        if (st == null) return null;
        if (st.length() > 1 && st.charAt(st.length() - 1) == 't'
                && US_TAUS.indexOf(st.charAt(st.length() - 2)) >= 0) {
            return st.substring(0, st.length() - 1) + "ɾɪŋ";
        }
        return st + "ɪŋ";
    }

    // ------------------------------------------------------------------
    // Binary parsing helpers
    // ------------------------------------------------------------------

    private static float[] readF16(byte[] data, int[] pos, int n) {
        float[] out = new float[n];
        int p = pos[0];
        for (int i = 0; i < n; i++, p += 2) {
            int h = (data[p] & 0xff) | ((data[p + 1] & 0xff) << 8);
            out[i] = (float) f16ToF32(h);
        }
        pos[0] = p;
        return out;
    }

    private static float[] readQi8(byte[] data, int[] pos, int R, int C) {
        int p = pos[0];
        double[] sc = new double[R];
        for (int r = 0; r < R; r++, p += 2) {
            int h = (data[p] & 0xff) | ((data[p + 1] & 0xff) << 8);
            sc[r] = f16ToF32(h);
        }
        float[] out = new float[R * C];
        for (int r = 0; r < R; r++) {
            double s = sc[r];
            int base = r * C;
            for (int c = 0; c < C; c++, p++) {
                out[base + c] = (float) (((byte) data[p]) * s);
            }
        }
        pos[0] = p;
        return out;
    }

    private static double f16ToF32(int h) {
        int s = (h & 0x8000) >>> 15;
        int e = (h >>> 10) & 0x1f;
        int f = h & 0x3ff;
        if (e == 0) return (s != 0 ? -1 : 1) * (f / 1024.0) * 6.103515625e-5;
        if (e == 31) return f != 0 ? Double.NaN : (s != 0 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY);
        return (s != 0 ? -1 : 1) * (1.0 + f / 1024.0) * Math.pow(2.0, e - 15);
    }

    private static int[] readBytes(byte[] data, int[] pos, int n) {
        int[] out = new int[n];
        int p = pos[0];
        for (int i = 0; i < n; i++, p++) {
            out[i] = data[p] & 0xff;
        }
        pos[0] = p;
        return out;
    }

    private static long u32(byte[] d, int off) {
        return (d[off] & 0xffL) | ((d[off + 1] & 0xffL) << 8)
                | ((d[off + 2] & 0xffL) << 16) | ((d[off + 3] & 0xffL) << 24);
    }

    /** Parses one of the small flat JSON entries stored in PLX2 (DEFAULT/None/NOUN). */
    private static Object parseEntry(String line) {
        if (line.isEmpty()) {
            return null;
        }
        if (line.charAt(0) == '{') {
            Map<String, String> map = new HashMap<>();
            int i = 0;
            while (true) {
                int q1 = line.indexOf('"', i);
                if (q1 < 0) break;
                int q2 = line.indexOf('"', q1 + 1);
                if (q2 < 0) break;
                String key = line.substring(q1 + 1, q2);
                int colon = line.indexOf(':', q2 + 1);
                if (colon < 0) break;
                int j = colon + 1;
                while (j < line.length() && Character.isWhitespace(line.charAt(j))) j++;
                if (line.startsWith("null", j)) {
                    map.put(key, null);
                    i = j + 4;
                } else if (j < line.length() && line.charAt(j) == '"') {
                    StringBuilder sb = new StringBuilder();
                    j++;
                    while (j < line.length()) {
                        char c = line.charAt(j++);
                        if (c == '"') break;
                        if (c == '\\' && j < line.length()) {
                            char esc = line.charAt(j++);
                            switch (esc) {
                                case 'n': sb.append('\n'); break;
                                case 't': sb.append('\t'); break;
                                case 'r': sb.append('\r'); break;
                                case 'b': sb.append('\b'); break;
                                case 'f': sb.append('\f'); break;
                                case 'u':
                                    if (j + 4 <= line.length()) {
                                        sb.append((char) Integer.parseInt(line.substring(j, j + 4), 16));
                                        j += 4;
                                    }
                                    break;
                                default: sb.append(esc);
                            }
                        } else {
                            sb.append(c);
                        }
                    }
                    map.put(key, sb.toString());
                    i = j;
                } else {
                    int comma = line.indexOf(',', j);
                    int end = comma < 0 ? line.length() : comma;
                    map.put(key, line.substring(j, end).trim());
                    i = end;
                }
                if (i >= line.length()) break;
            }
            return map;
        }
        if (line.charAt(0) == '"') {
            return line.substring(1, line.length() - 1);
        }
        return line;
    }
}
