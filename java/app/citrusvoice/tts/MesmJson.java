package app.citrusvoice.tts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal dependency-free JSON reader for small trusted metadata documents:
 * assets/mesm/voices.json and the JSON header inside a PDN1 model file.
 */
final class MesmJson {
    private final String s;
    private int i;

    MesmJson(String s) {
        this.s = s;
    }

    Object parse() {
        skipWs();
        Object v = value();
        skipWs();
        return v;
    }

    private Object value() {
        skipWs();
        if (i >= s.length()) {
            return null;
        }
        char c = s.charAt(i);
        if (c == '{') {
            return object();
        }
        if (c == '[') {
            return array();
        }
        if (c == '"') {
            return string();
        }
        if (c == 't' && s.startsWith("true", i)) {
            i += 4;
            return Boolean.TRUE;
        }
        if (c == 'f' && s.startsWith("false", i)) {
            i += 5;
            return Boolean.FALSE;
        }
        if (c == 'n' && s.startsWith("null", i)) {
            i += 4;
            return null;
        }
        int start = i;
        while (i < s.length() && "-+.eE0123456789".indexOf(s.charAt(i)) >= 0) {
            i++;
        }
        String token = s.substring(start, i);
        if (token.isEmpty()) {
            throw new IllegalArgumentException("Bad JSON at " + i);
        }
        if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
            return Double.valueOf(token);
        }
        return Long.valueOf(token);
    }

    private Map<String, Object> object() {
        Map<String, Object> map = new HashMap<>();
        i++; // '{'
        skipWs();
        while (i < s.length() && s.charAt(i) != '}') {
            skipWs();
            String key = string();
            skipWs();
            if (i < s.length() && s.charAt(i) == ':') {
                i++;
            }
            map.put(key, value());
            skipWs();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
            }
        }
        if (i < s.length()) {
            i++; // '}'
        }
        return map;
    }

    private List<Object> array() {
        List<Object> list = new ArrayList<>();
        i++; // '['
        skipWs();
        while (i < s.length() && s.charAt(i) != ']') {
            list.add(value());
            skipWs();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
            }
        }
        if (i < s.length()) {
            i++; // ']'
        }
        return list;
    }

    private String string() {
        StringBuilder sb = new StringBuilder();
        if (i < s.length() && s.charAt(i) == '"') {
            i++;
        }
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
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
        return sb.toString();
    }

    private void skipWs() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
    }
}
