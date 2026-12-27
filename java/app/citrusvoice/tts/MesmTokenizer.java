package app.citrusvoice.tts;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Character-map tokenizer for mesmertech/mesm-tts: drops phoneme characters
 * outside tokenizer.json's vocabulary, prepends/appends '$' (id 0), and caps
 * each window at 512 ids. Pure Java so it is also testable on the desktop JVM.
 */
final class MesmTokenizer {

    static final int MAX_IDS = 512;
    private static final int BMP_SIZE = 65536;
    private final int[] bmpVocab = new int[BMP_SIZE];
    private final Map<Integer, Integer> wideVocab = new HashMap<>();

    MesmTokenizer(byte[] tokenizerJson) {
        parse(new String(tokenizerJson, StandardCharsets.UTF_8));
    }

    MesmTokenizer(String tokenizerJson) {
        parse(tokenizerJson);
    }

    private void parse(String json) {
        Arrays.fill(bmpVocab, -1);
        int key = json.indexOf("\"vocab\"");
        if (key < 0) {
            throw new IllegalArgumentException("tokenizer.json has no vocab");
        }
        int i = json.indexOf('{', key + 7);
        if (i < 0) {
            throw new IllegalArgumentException("tokenizer.json vocab is not an object");
        }
        i++;
        int n = json.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(json.charAt(i)) || json.charAt(i) == ',')) i++;
            if (i >= n || json.charAt(i) == '}') break;
            if (json.charAt(i) != '"') break;
            int[] next = new int[1];
            String k = readJsonString(json, i, next);
            i = next[0];
            while (i < n && Character.isWhitespace(json.charAt(i))) i++;
            if (i >= n || json.charAt(i) != ':') break;
            i++;
            while (i < n && Character.isWhitespace(json.charAt(i))) i++;
            int start = i;
            if (i < n && json.charAt(i) == '-') i++;
            while (i < n && Character.isDigit(json.charAt(i))) i++;
            int id = Integer.parseInt(json.substring(start, i));
            if (k.codePointCount(0, k.length()) == 1) {
                int cp = k.codePointAt(0);
                if (cp >= 0 && cp < BMP_SIZE) {
                    bmpVocab[cp] = id;
                } else {
                    wideVocab.put(cp, id);
                }
            }
        }
    }

    private static String readJsonString(String s, int start, int[] next) {
        StringBuilder sb = new StringBuilder();
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') break;
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 <= s.length()) {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        break;
                    default: sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        next[0] = i;
        return sb.toString();
    }

    int[] tokenizeIds(String ps) {
        int[] ids = new int[Math.min(MAX_IDS, ps.codePointCount(0, ps.length()) + 2)];
        int n = 0;
        ids[n++] = 0;
        for (int i = 0; i < ps.length(); ) {
            int cp = ps.codePointAt(i);
            i += Character.charCount(cp);
            int id;
            if (cp < BMP_SIZE) {
                id = bmpVocab[cp];
            } else {
                Integer wide = wideVocab.get(cp);
                id = wide != null ? wide : -1;
            }
            if (id != -1 && n < MAX_IDS) {
                ids[n++] = id;
            }
        }
        if (n < MAX_IDS) {
            ids[n++] = 0;
        }
        if (n == ids.length) return ids;
        int[] out = new int[n];
        System.arraycopy(ids, 0, out, 0, n);
        return out;
    }
}
