package app.citrusvoice.tts;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java port of misaki-lite (American-English G2P) from mesmertech/mesm-tts
 * (Apache-2.0). Produces the same phoneme string as web/v3/frontend/misaki_lite.mjs
 * when no eSpeak fallback is available: out-of-lexicon words are skipped.
 */
final class MisakiG2p {

    private static final String STRESSES = "ˌˈ";
    private static final char PRIMARY = 'ˈ';
    private static final char SECONDARY = 'ˌ';
    private static final Set<Integer> VOWELS = cpSet("AIOQWYaiuæɑɒɔəɛɜɪʊʌᵻ");
    private static final Set<Integer> CONSONANTS = cpSet("bdfhjklmnpstvwzðŋɡɹɾʃʒʤʧθ");
    private static final String US_TAUS = "AIOWYiuæɑəɛɪɹʊʌ";
    private static final Set<Integer> PUNCTS = cpSet(";:,.!?—…\"“”");
    private static final Set<Integer> NON_QUOTE_PUNCTS = cpSet(";:,.!?—…");
    private static final Set<Integer> DIPHTHONGS = cpSet("AIOQWYʤʧ");
    private static final Set<Integer> SUBTOKEN_JUNKS = cpSet("',-._‘’/");
    private static final Map<String, String> SYMBOLS = new HashMap<>();
    private static final Map<String, String[]> CURRENCIES = new HashMap<>();
    private static final List<String> ORDINALS = Arrays.asList("st", "nd", "rd", "th");
    private static final Set<String> ABBREVS = new HashSet<>(Arrays.asList((
            "Adm Ala Apr Ariz Ark Aug Bros Calif Capt Cmdr Co Col Colo Conn Corp Dec Del Dr Feb Fla Ft Ga Gen Gov Ill Inc Ind " +
            "Jan Jr Jul Jun Kan Kans Ky La Lt Ltd Mar Mass Md Messrs Mfg Mich Minn Miss Mo Mont Mr Mrs Ms Mt Neb Nebr Nev Nov Oct Okla Ore Pa " +
            "Ph Prof Rep Rev Sen Sep Sept Sgt Sr St Tenn Va Wash Wis co vs etc").split(" ")));

    private static final Pattern SUBTOKEN = Pattern.compile(
            "^['‘’]+|\\p{Lu}(?=\\p{Lu}\\p{Ll})|(?:^-)?(?:\\d?[,.]?\\d)+|[-_]+|['‘’]{2,}|" +
            "\\p{L}*?(?:['‘’]\\p{L})*?\\p{Ll}(?=\\p{Lu})|\\p{L}+(?:['‘’]\\p{L})*|" +
            "[^-_\\p{L}'‘’\\d]|['‘’]+$");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("(\\S+)(\\s*)");
    private static final Pattern WS_RUN = Pattern.compile("\\s+");
    private static final Pattern INITIALISM = Pattern.compile("^(?:[A-Za-z]{1,2}\\.)+[A-Za-z]{1,2}$");
    private static final Pattern SINGLE_LETTER = Pattern.compile("^[A-Za-z]$");
    private static final Pattern VS = Pattern.compile("^vs\\.?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PREFIX_DOT = Pattern.compile("^\\.+");
    private static final Pattern SUFFIX_DOT = Pattern.compile("\\.+$");
    private static final Pattern LETTER = Pattern.compile("\\p{L}");
    private static final Pattern LETTER_RUN = Pattern.compile("^\\p{L}+$");
    private static final Pattern DIGIT_RUN = Pattern.compile("^[0-9]+$");
    private static final Pattern NUMBER_SUFFIX = Pattern.compile("[a-z']+$");
    private static final Pattern DOUBLE_LETTER_ING = Pattern.compile("([bcdgklmnprstvxz])\\1ing$|cking$");
    private static final Pattern ENDS_WS = Pattern.compile("\\s$");
    private static final Pattern OPEN_DOUBLE_QUOTE_THEN_NONWORD = Pattern.compile("^\"[^\\p{L}\\d]*$");
    private static final Pattern LINE_SPLIT = Pattern.compile("(—|–|…|--)");

    static {
        SYMBOLS.put("%", "percent");
        SYMBOLS.put("&", "and");
        SYMBOLS.put("+", "plus");
        SYMBOLS.put("@", "at");
        CURRENCIES.put("$", new String[]{"dollar", "cent"});
        CURRENCIES.put("£", new String[]{"pound", "pence"});
        CURRENCIES.put("€", new String[]{"euro", "cent"});
    }

    private static Set<Integer> cpSet(String s) {
        Set<Integer> set = new HashSet<>();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            set.add(cp);
            i += Character.charCount(cp);
        }
        return set;
    }

    private final Plx2Lexicon gold;

    MisakiG2p(Plx2Lexicon gold) {
        this.gold = gold;
    }

    private static final class Ctx {
        Boolean futureVowel;
        boolean futureTo;
        boolean nextIsWord;

        Ctx(Boolean futureVowel, boolean futureTo, boolean nextIsWord) {
            this.futureVowel = futureVowel;
            this.futureTo = futureTo;
            this.nextIsWord = nextIsWord;
        }
    }

    private static final class Tok {
        boolean punct;
        String text;
        String ps;
        String currency;
        String ws = "";
        List<String> subs;

        static Tok word() {
            Tok t = new Tok();
            t.subs = new ArrayList<>();
            return t;
        }
    }

    // ------------------------------------------------------------------
    // Stress
    // ------------------------------------------------------------------

    private static String applyStress(String ps, Float stressObj) {
        if (stressObj == null || ps == null) {
            return ps;
        }
        float stress = stressObj;
        if (stress < -1) {
            return ps.replace(String.valueOf(PRIMARY), "").replace(String.valueOf(SECONDARY), "");
        }
        if (stress == -1f || ((stress == 0f || stress == -0.5f) && ps.indexOf(PRIMARY) >= 0)) {
            return ps.replace(String.valueOf(SECONDARY), "").replace(String.valueOf(PRIMARY), String.valueOf(SECONDARY));
        }
        boolean hasS = false, hasV = false;
        for (int i = 0; i < ps.length(); ) {
            int cp = ps.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 'ˌ' || cp == 'ˈ') hasS = true;
            if (VOWELS.contains(cp)) hasV = true;
        }
        if ((stress == 0f || stress == 0.5f || stress == 1f) && !hasS) {
            return hasV ? restress(SECONDARY + ps) : ps;
        }
        if (stress >= 1f && ps.indexOf(PRIMARY) < 0 && ps.indexOf(SECONDARY) >= 0) {
            return ps.replace(String.valueOf(SECONDARY), String.valueOf(PRIMARY));
        }
        if (stress > 1f && !hasS) {
            return hasV ? restress(PRIMARY + ps) : ps;
        }
        return ps;
    }

    private static String restress(String ps) {
        int n = ps.codePointCount(0, ps.length());
        int[] cps = ps.codePoints().toArray();
        double[] pos = new double[n];
        for (int i = 0; i < n; i++) {
            pos[i] = i;
            int p = cps[i];
            if (p == 'ˌ' || p == 'ˈ') {
                for (int j = i; j < n; j++) {
                    if (VOWELS.contains(cps[j])) {
                        pos[i] = j - 0.5;
                        break;
                    }
                }
            }
        }
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        final double[] fpos = pos;
        Arrays.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Double.compare(fpos[a], fpos[b]);
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int idx : order) {
            sb.appendCodePoint(cps[idx]);
        }
        return sb.toString();
    }

    private static int stressWeight(String ps) {
        if (ps == null || ps.isEmpty()) return 0;
        int w = 0;
        for (int i = 0; i < ps.length(); ) {
            int cp = ps.codePointAt(i);
            i += Character.charCount(cp);
            w += DIPHTHONGS.contains(cp) ? 2 : 1;
        }
        return w;
    }

    // ------------------------------------------------------------------
    // Lexicon
    // ------------------------------------------------------------------

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    private static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    private static boolean isAlpha(String w) {
        return LETTER_RUN.matcher(w).matches();
    }

    private static boolean isDigit(String w) {
        return DIGIT_RUN.matcher(w).matches();
    }

    private String getNNP(String word) {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            i += Character.charCount(cp);
            String ch = new String(Character.toChars(cp));
            if (!LETTER.matcher(ch).find()) {
                continue;
            }
            Object v = gold.getEntry(upper(ch));
            if (!(v instanceof String)) {
                return null;
            }
            ps.add((String) v);
        }
        String s = applyStress(String.join("", ps), 0f);
        if (s == null) return null;
        int k = s.lastIndexOf(SECONDARY);
        return k < 0 ? s : s.substring(0, k) + PRIMARY + s.substring(k + 1);
    }

    private String lookup(String word, Float stress, Ctx ctx) {
        if (word.equals(upper(word)) && !gold.has(word)) {
            word = lower(word);
        }
        Object ps = gold.getEntry(word);
        if (ps != null && ps instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, String> m = (Map<String, String>) ps;
            if (word.equals(upper(word)) && word.length() > 1 && m.containsKey("NOUN") && m.get("NOUN") == null) {
                ps = null;
            } else if (ctx != null && ctx.futureVowel == null && m.containsKey("None")) {
                ps = m.get("None");
            } else {
                ps = m.get("DEFAULT");
            }
        }
        if (ps == null) {
            return getNNP(word);
        }
        if (ps instanceof String) {
            return applyStress((String) ps, stress);
        }
        return null;
    }

    private boolean isKnown(String word) {
        if (gold.has(word) || SYMBOLS.containsKey(word)) {
            return true;
        }
        if (!isAsciiLetters(word)) {
            return false;
        }
        if (word.length() == 1) {
            return true;
        }
        if (word.equals(upper(word)) && gold.has(lower(word))) {
            return true;
        }
        return word.substring(1).equals(upper(word.substring(1)));
    }

    private static boolean isAsciiLetters(String w) {
        if (w.isEmpty()) return false;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) return false;
        }
        return true;
    }

    /** Short ASCII acronym-like subtokens without vowels (e.g. tts, sdk, xml) can be spelled out. */
    private static boolean isShortVowellessAscii(String w) {
        if (w == null || w.length() < 2 || w.length() > 5 || !isAsciiLetters(w)) return false;
        for (int i = 0; i < w.length(); i++) {
            char lc = Character.toLowerCase(w.charAt(i));
            if (lc == 'a' || lc == 'e' || lc == 'i' || lc == 'o' || lc == 'u' || lc == 'y') {
                return false;
            }
        }
        return true;
    }

    private String stemS(String w, Float stress, Ctx ctx) {
        if (w.length() < 3 || !w.endsWith("s")) return null;
        String st;
        if (!w.endsWith("ss") && isKnown(w.substring(0, w.length() - 1))) {
            st = w.substring(0, w.length() - 1);
        } else if ((w.endsWith("'s") || (w.length() > 4 && w.endsWith("es") && !w.endsWith("ies")))
                && isKnown(w.substring(0, w.length() - 2))) {
            st = w.substring(0, w.length() - 2);
        } else if (w.length() > 4 && w.endsWith("ies") && isKnown(w.substring(0, w.length() - 3) + "y")) {
            st = w.substring(0, w.length() - 3) + "y";
        } else {
            return null;
        }
        String b = lookup(st, stress, ctx);
        return b == null ? null : Plx2Lexicon.suffixS(b);
    }

    private String stemEd(String w, Float stress, Ctx ctx) {
        if (w.length() < 4 || !w.endsWith("d")) return null;
        String st;
        if (!w.endsWith("dd") && isKnown(w.substring(0, w.length() - 1))) {
            st = w.substring(0, w.length() - 1);
        } else if (w.length() > 4 && w.endsWith("ed") && !w.endsWith("eed")
                && isKnown(w.substring(0, w.length() - 2))) {
            st = w.substring(0, w.length() - 2);
        } else {
            return null;
        }
        String b = lookup(st, stress, ctx);
        return b == null ? null : Plx2Lexicon.suffixEd(b);
    }

    private String stemIng(String w, Float stress, Ctx ctx) {
        if (w.length() < 5 || !w.endsWith("ing")) return null;
        String st;
        if (w.length() > 5 && isKnown(w.substring(0, w.length() - 3))) {
            st = w.substring(0, w.length() - 3);
        } else if (isKnown(w.substring(0, w.length() - 3) + "e")) {
            st = w.substring(0, w.length() - 3) + "e";
        } else if (w.length() > 5 && DOUBLE_LETTER_ING.matcher(w).find()
                && isKnown(w.substring(0, w.length() - 4))) {
            st = w.substring(0, w.length() - 4);
        } else {
            return null;
        }
        String b = lookup(st, stress, ctx);
        return b == null ? null : Plx2Lexicon.suffixIng(b);
    }

    private String specialCase(String word, Ctx ctx) {
        if (SYMBOLS.containsKey(word)) {
            return lookup(SYMBOLS.get(word), null, ctx);
        }
        String[] parts = word.split("\\.", -1);
        String trimmed = PREFIX_DOT.matcher(SUFFIX_DOT.matcher(word).replaceAll("")).replaceAll("");
        if (trimmed.indexOf('.') >= 0) {
            String noDots = word.replace(".", "");
            if (isAlpha(noDots)) {
                int maxLen = 0;
                for (String p : parts) maxLen = Math.max(maxLen, p.length());
                if (maxLen < 3) {
                    return getNNP(word);
                }
            }
        }
        if (word.equals("a") || word.equals("A")) return ctx.nextIsWord ? "ɐ" : "ˈA";
        if (word.equals("am") || word.equals("Am") || word.equals("AM")) {
            return ctx.futureVowel == null || !word.equals("am") ? goldDefault("am") : "ɐm";
        }
        if (word.equals("an") || word.equals("An") || word.equals("AN")) return "ɐn";
        if (word.equals("I")) return SECONDARY + "I";
        if (word.equals("to") || word.equals("To")) {
            return ctx.futureVowel == null ? goldDefault("to") : (ctx.futureVowel ? "tʊ" : "tə");
        }
        if (word.equals("in") || word.equals("In") || word.equals("IN")) {
            return (ctx.futureVowel == null ? String.valueOf(PRIMARY) : "") + "ɪn";
        }
        if (word.equals("the") || word.equals("The") || word.equals("THE")) {
            return ctx.futureVowel != null && ctx.futureVowel ? "ði" : "ðə";
        }
        if (VS.matcher(word).matches()) return lookup("versus", null, ctx);
        if (word.equals("used") || word.equals("Used") || word.equals("USED")) {
            Object v = gold.getEntry("used");
            if (v instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, String> m = (Map<String, String>) v;
                return m.get("DEFAULT");
            }
            return v instanceof String ? (String) v : null;
        }
        return null;
    }

    private String goldDefault(String key) {
        Object v = gold.getEntry(key);
        if (v instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, String> m = (Map<String, String>) v;
            return m.get("DEFAULT");
        }
        return v instanceof String ? (String) v : null;
    }

    private String getWord(String word, Float stress, Ctx ctx) {
        String sc = specialCase(word, ctx);
        if (sc != null) return sc;
        String wl = lower(word);
        if (word.length() > 1 && isAlpha(word.replace("'", "")) && !word.equals(wl)
                && !gold.has(word)
                && (word.equals(upper(word)) || word.substring(1).equals(lower(word.substring(1))))
                && (gold.has(wl) || stemS(wl, stress, ctx) != null || stemEd(wl, stress, ctx) != null
                || stemIng(wl, stress, ctx) != null)) {
            word = wl;
        }
        if (isKnown(word)) return lookup(word, stress, ctx);
        if (word.endsWith("s'") && isKnown(word.substring(0, word.length() - 2) + "'s")) {
            return lookup(word.substring(0, word.length() - 2) + "'s", stress, ctx);
        }
        if (word.endsWith("'") && isKnown(word.substring(0, word.length() - 1))) {
            return lookup(word.substring(0, word.length() - 1), stress, ctx);
        }
        String r = stemS(word, stress, ctx);
        if (r == null) r = stemEd(word, stress, ctx);
        Float ingStress = stress == null ? Float.valueOf(0.5f) : stress;
        if (r == null) r = stemIng(word, ingStress, ctx);
        return r;
    }

    // ------------------------------------------------------------------
    // Numbers (num2words English port)
    // ------------------------------------------------------------------

    private static final String[] ONES = ("zero one two three four five six seven eight nine ten eleven twelve " +
            "thirteen fourteen fifteen sixteen seventeen eighteen nineteen").split(" ");
    private static final String[] TENS = (" ,,twenty,thirty,forty,fifty,sixty,seventy,eighty,ninety").split(",");
    private static final long[][] SCALES = {{1_000_000_000_000L, 0}, {1_000_000_000L, 0}, {1_000_000L, 0}, {1_000L, 0}};
    private static final String[] SCALE_NAMES = {"trillion", "billion", "million", "thousand"};

    private static List<String> cardinal(long n) {
        List<String> out = new ArrayList<>();
        if (n < 0) n = -n; // callers handle the minus sign
        if (n < 20) {
            out.add(ONES[(int) n]);
            return out;
        }
        if (n < 100) {
            if (n % 10 != 0) {
                out.add(TENS[(int) (n / 10)]);
                out.add(ONES[(int) (n % 10)]);
            } else {
                out.add(TENS[(int) (n / 10)]);
            }
            return out;
        }
        if (n < 1000) {
            out.add(ONES[(int) (n / 100)]);
            out.add("hundred");
            if (n % 100 != 0) out.addAll(cardinal(n % 100));
            return out;
        }
        if (n < 1_000_000_000_000_000L) {
            for (int i = 0; i < SCALES.length; i++) {
                long v = SCALES[i][0];
                if (n >= v) {
                    long h = n / v;
                    long r = n - h * v;
                    out.addAll(cardinal(h));
                    out.add(SCALE_NAMES[i]);
                    if (r != 0) out.addAll(cardinal(r));
                    return out;
                }
            }
        }
        String s = Long.toString(n);
        for (int i = 0; i < s.length(); i++) out.add(ONES[s.charAt(i) - '0']);
        return out;
    }

    private static List<String> ordinal(long n) {
        List<String> w = cardinal(n);
        if (w.isEmpty()) return w;
        String l = w.remove(w.size() - 1);
        String irr = null;
        if ("one".equals(l)) irr = "first";
        else if ("two".equals(l)) irr = "second";
        else if ("three".equals(l)) irr = "third";
        else if ("five".equals(l)) irr = "fifth";
        else if ("eight".equals(l)) irr = "eighth";
        else if ("nine".equals(l)) irr = "ninth";
        else if ("twelve".equals(l)) irr = "twelfth";
        if (irr == null) irr = l.endsWith("y") ? l.substring(0, l.length() - 1) + "ieth" : l + "th";
        w.add(irr);
        return w;
    }

    private static List<String> year(long n) {
        long hi = n / 100;
        long lo = n % 100;
        if (hi == 0 || (hi % 10 == 0 && lo < 10) || hi >= 100) return cardinal(n);
        List<String> out = new ArrayList<>(cardinal(hi));
        if (lo == 0) {
            out.add("hundred");
        } else if (lo < 10) {
            out.add("oh");
            out.addAll(cardinal(lo));
        } else {
            out.addAll(cardinal(lo));
        }
        return out;
    }

    private static boolean isNumber(String word, boolean isHead) {
        boolean hasDigit = false;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c >= '0' && c <= '9') {
                hasDigit = true;
                break;
            }
        }
        if (!hasDigit) return false;
        String[] suffixes = {"ing", "'d", "ed", "'s", "st", "nd", "rd", "th", "s"};
        for (String s : suffixes) {
            if (word.endsWith(s)) {
                word = word.substring(0, word.length() - s.length());
                break;
            }
        }
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if ((c >= '0' && c <= '9') || c == ',' || c == '.') continue;
            if (isHead && i == 0 && c == '-') continue;
            return false;
        }
        return true;
    }

    private String lookupNumberWord(String w, Float stress, Ctx ctx) {
        return lookup(w, stress, ctx);
    }

    private void ext(List<String> res, List<String> words, Float stress, Ctx ctx) {
        for (String w : words) {
            Float s = "point".equals(w) ? Float.valueOf(-2f) : stress;
            res.add(lookupNumberWord(w, s, ctx));
        }
    }

    private void digitsOf(List<String> res, String s) {
        for (int i = 0; i < s.length(); i++) {
            ext(res, cardinal(s.charAt(i) - '0'), null, null);
        }
    }

    private String getNumber(String word, String currency, boolean isHead) {
        Matcher m = NUMBER_SUFFIX.matcher(word);
        String suffix = m.find() ? m.group() : null;
        if (suffix != null) {
            word = word.substring(0, word.length() - suffix.length());
        }
        List<String> res = new ArrayList<>();
        if (word.startsWith("-")) {
            res.add(lookup("minus", null, null));
            word = word.substring(1);
        }
        boolean hasCurrency = currency != null && CURRENCIES.containsKey(currency);
        if (isDigit(word) && suffix != null && ORDINALS.contains(suffix)) {
            ext(res, ordinal(Long.parseLong(word)), null, null);
        } else if (res.isEmpty() && word.length() == 4 && !hasCurrency && isDigit(word)) {
            ext(res, year(Long.parseLong(word)), null, null);
        } else if (!isHead && !word.contains(".")) {
            String num = word.replace(",", "");
            if (num.startsWith("0") || num.length() > 3) {
                digitsOf(res, num);
            } else if (num.length() == 3 && !num.endsWith("00")) {
                ext(res, cardinal(Long.parseLong(num.substring(0, 1))), null, null);
                if (num.charAt(1) == '0') {
                    res.add(lookup("O", -2f, null));
                    ext(res, cardinal(Long.parseLong(num.substring(2))), null, null);
                } else {
                    ext(res, cardinal(Long.parseLong(num.substring(1))), null, null);
                }
            } else {
                ext(res, cardinal(Long.parseLong(num)), null, null);
            }
        } else if (countDots(word) > 1 || !isHead) {
            for (String num : word.replace(",", "").split("\\.", -1)) {
                if (num.isEmpty()) continue;
                boolean anyNonZero = false;
                for (int i = 1; i < num.length(); i++) {
                    if (num.charAt(i) != '0') {
                        anyNonZero = true;
                        break;
                    }
                }
                if (num.charAt(0) == '0' || (num.length() != 2 && anyNonZero)) {
                    digitsOf(res, num);
                } else {
                    ext(res, cardinal(parseLongSafe(num)), null, null);
                }
            }
        } else if (hasCurrency && (!word.contains(".") || word.split("\\.", -1)[1].length() < 3)) {
            String[] rawParts = word.replace(",", "").split("\\.", -1);
            List<long[]> pairs = new ArrayList<>();
            List<String> units = new ArrayList<>();
            String[] unitsForCurrency = CURRENCIES.get(currency);
            for (int i = 0; i < rawParts.length; i++) {
                if (i >= unitsForCurrency.length) break;
                String n = rawParts[i];
                long val = n.isEmpty() ? 0 : parseLongSafe(n);
                if (unitsForCurrency[i] != null) {
                    pairs.add(new long[]{val});
                    units.add(unitsForCurrency[i]);
                }
            }
            if (pairs.size() > 1) {
                if (pairs.get(1)[0] == 0) {
                    pairs = pairs.subList(0, 1);
                    units = units.subList(0, 1);
                } else if (pairs.get(0)[0] == 0) {
                    pairs = pairs.subList(1, pairs.size());
                    units = units.subList(1, units.size());
                }
            }
            for (int i = 0; i < pairs.size(); i++) {
                if (i > 0) res.add(lookup("and", null, null));
                long n = pairs.get(i)[0];
                String unit = units.get(i);
                ext(res, cardinal(n), null, null);
                if (Math.abs(n) != 1 && !"pence".equals(unit)) {
                    res.add(stemS(unit + "s", null, null));
                } else {
                    res.add(lookup(unit, null, null));
                }
            }
        } else if (!word.contains(".")) {
            long n = parseLongSafe(word.replace(",", ""));
            ext(res, suffix != null && ORDINALS.contains(suffix) ? ordinal(n) : cardinal(n), null, null);
        } else {
            String clean = word.replace(",", "");
            double val = Double.parseDouble(clean);
            String jsNum = jsNumberToString(val);
            String[] sp = jsNum.split("\\.", -1);
            String ip = sp.length > 0 ? sp[0] : "0";
            String fp = sp.length > 1 ? sp[1] : null;
            List<String> words = new ArrayList<>();
            if (word.charAt(0) != '.') {
                words.addAll(cardinal(parseLongSafe(ip)));
            }
            words.add("point");
            String frac = word.charAt(0) == '.' ? word.substring(1) : (fp != null ? fp : "0");
            for (int i = 0; i < frac.length(); i++) {
                char c = frac.charAt(i);
                if (c >= '0' && c <= '9') words.addAll(cardinal(c - '0'));
            }
            ext(res, words, null, null);
        }
        if (res.isEmpty()) return null;
        for (String p : res) if (p == null) return null;
        String ps = String.join(" ", res);
        if ("s".equals(suffix) || "'s".equals(suffix)) return Plx2Lexicon.suffixS(ps);
        if ("ed".equals(suffix) || "'d".equals(suffix)) return Plx2Lexicon.suffixEd(ps);
        if ("ing".equals(suffix)) return Plx2Lexicon.suffixIng(ps);
        return ps;
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(s);
            } catch (Exception e2) {
                return 0;
            }
        }
    }

    private static int countDots(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '.') n++;
        return n;
    }

    /** Approximates JS Number.prototype.toString for typical non-scientific speech numbers. */
    private static String jsNumberToString(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v);
        }
        String s = Double.toString(v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    private String lexicon(String text, boolean isHead, String currency, Ctx ctx) {
        String w = text.replace('‘', '\'').replace('’', '\'');
        w = Normalizer.normalize(w, Normalizer.Form.NFKC);
        Float stress;
        if (w.equals(lower(w))) stress = null;
        else if (w.equals(upper(w))) stress = 2f;
        else stress = 0.5f;
        String ps = getWord(w, stress, ctx);
        if (ps != null) {
            if (currency != null && CURRENCIES.containsKey(currency)) {
                String currencyWord = CURRENCIES.get(currency)[0] + "s";
                String cs = stemS(currencyWord, null, null);
                return ps + " " + cs;
            }
            return ps;
        }
        if (isNumber(w, isHead)) return getNumber(w, currency, isHead);
        return null;
    }

    // ------------------------------------------------------------------
    // Tokenizer
    // ------------------------------------------------------------------

    private static boolean isPre(char c) {
        return c == '"' || c == '“' || c == '‘' || c == '(' || c == '[' || c == '{'
                || c == '$' || c == '£' || c == '€';
    }

    private static boolean isPost(char c) {
        return c == '"' || c == '”' || c == ')' || c == ']' || c == '}' || c == '.'
                || c == ',' || c == ';' || c == ':' || c == '!' || c == '?' || c == '…';
    }

    /** Equivalent to JavaScript String.split(/(—|–|…|--)/): separators are kept as pieces. */
    private static List<String> splitKeepDelimiters(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = LINE_SPLIT.matcher(s);
        int last = 0;
        while (m.find()) {
            out.add(s.substring(last, m.start()));
            out.add(m.group(1));
            last = m.end();
        }
        out.add(s.substring(last));
        return out;
    }

    private static List<Tok> tokenize(String text) {
        List<Tok> toks = new ArrayList<>();
        boolean[] quoteOpen = {false};

        // Java lacks easy closures with non-final mutation; a tiny holder mirrors the JS state.
        final QuoteState qs = new QuoteState();
        Matcher mm = TOKEN_PATTERN.matcher(text);
        while (mm.find()) {
            String c = mm.group(1);
            String ws = mm.group(2);
            List<String[]> tail = new ArrayList<>();

            while (!c.isEmpty() && isPre(c.charAt(0))) {
                char ch = c.charAt(0);
                if (CURRENCIES.containsKey(String.valueOf(ch))) {
                    Tok t = new Tok();
                    t.punct = true;
                    t.text = String.valueOf(ch);
                    t.ps = "";
                    t.currency = String.valueOf(ch);
                    t.ws = "";
                    toks.add(t);
                } else {
                    String ps;
                    if (ch == '"') {
                        boolean open = !(qs.open && OPEN_DOUBLE_QUOTE_THEN_NONWORD.matcher(c).matches());
                        ps = qs.quote(open);
                    } else if (ch == '“' || ch == '‘') {
                        ps = qs.quote(true);
                    } else if (ch == '(' || ch == '[' || ch == '{') {
                        ps = "(";
                    } else {
                        ps = "";
                    }
                    Tok t = new Tok();
                    t.punct = true;
                    t.text = String.valueOf(ch);
                    t.ps = ps;
                    t.ws = "";
                    toks.add(t);
                }
                c = c.substring(1);
            }

            while (!c.isEmpty() && isPost(c.charAt(c.length() - 1))) {
                char l = c.charAt(c.length() - 1);
                String withoutLast = c.substring(0, c.length() - 1);
                if (l == '.' && (INITIALISM.matcher(withoutLast).matches()
                        || SINGLE_LETTER.matcher(withoutLast).matches()
                        || ABBREVS.contains(withoutLast))) {
                    break;
                }
                if (l == '.' && c.endsWith("...")) {
                    tail.add(0, new String[]{"...", "..."});
                    c = c.substring(0, c.length() - 3);
                    continue;
                }
                String ps;
                if (l == '"' || l == '”') ps = null;
                else if (l == ')' || l == ']' || l == '}') ps = ")";
                else if (PUNCTS.contains((int) l)) ps = String.valueOf(l);
                else ps = "";
                tail.add(0, new String[]{String.valueOf(l), ps});
                c = c.substring(0, c.length() - 1);
            }

            List<String> pieces = splitKeepDelimiters(c);
            for (String piece : pieces) {
                if (piece.isEmpty()) continue;
                if (piece.equals("—") || piece.equals("–") || piece.equals("…") || piece.equals("--")) {
                    Tok t = new Tok();
                    t.punct = true;
                    t.text = piece;
                    t.ps = piece.equals("…") ? "…" : "—";
                    t.ws = "";
                    toks.add(t);
                    continue;
                }
                if (piece.equals("-")) {
                    Tok t = new Tok();
                    t.punct = true;
                    t.text = "-";
                    t.ps = "—";
                    t.ws = "";
                    toks.add(t);
                    continue;
                }
                List<String> subs = new ArrayList<>();
                Matcher sm = SUBTOKEN.matcher(piece);
                while (sm.find()) {
                    if (!sm.group().isEmpty()) subs.add(sm.group());
                }
                Tok last = toks.isEmpty() ? null : toks.get(toks.size() - 1);
                Tok g;
                if (last != null && !last.punct && (last.ws == null || last.ws.isEmpty())) {
                    g = last;
                } else {
                    g = Tok.word();
                    toks.add(g);
                }
                g.subs.addAll(subs);
            }

            for (String[] tp : tail) {
                Tok t = new Tok();
                t.punct = true;
                t.text = tp[0];
                t.ps = tp[1] != null ? tp[1] : qs.quote(false);
                t.ws = "";
                toks.add(t);
            }
            if (!ws.isEmpty() && !toks.isEmpty()) {
                toks.get(toks.size() - 1).ws = " ";
            }
        }

        // Currency: the last number-like token after $ / £ / €.
        for (int i = 0; i < toks.size(); i++) {
            Tok ti = toks.get(i);
            if (ti.punct && ti.currency != null) {
                int j = i + 1;
                while (j + 1 < toks.size() && isNumToken(toks.get(j + 1))) j++;
                if (j < toks.size() && isNumToken(toks.get(j))) {
                    toks.get(j).currency = ti.currency;
                }
            }
        }
        return toks;
    }

    private static final class QuoteState {
        boolean open;

        String quote(boolean open) {
            this.open = open;
            return open ? "“" : "”";
        }
    }

    private static boolean isNumToken(Tok t) {
        if (t == null || t.punct) return false;
        if (!t.subs.isEmpty()) {
            String first = t.subs.get(0);
            for (int i = 0; i < first.length(); i++) {
                char c = first.charAt(i);
                if (c >= '0' && c <= '9') return true;
            }
        }
        String j = lower(String.join("", t.subs));
        return j.equals("hundred") || j.equals("thousand") || j.equals("million")
                || j.equals("billion") || j.equals("trillion");
    }

    private static boolean isRangeDash(String s) {
        return "-".equals(s) || "–".equals(s);
    }

    private static boolean isNumericRangeDash(List<String> subs, int i) {
        return i > 0 && i + 1 < subs.size()
                && isRangeDash(subs.get(i))
                && isNumber(subs.get(i - 1), true)
                && isNumber(subs.get(i + 1), true);
    }

    /** Converts standalone "-" or "–" tokens between two numeric tokens into the word "to". */
    private static void markStandaloneNumericRanges(List<Tok> toks) {
        for (int i = 1; i + 1 < toks.size(); i++) {
            Tok prev = toks.get(i - 1);
            Tok cur = toks.get(i);
            Tok next = toks.get(i + 1);
            if (!cur.punct || cur.currency != null || !isRangeDash(cur.text)) continue;
            if (prev.punct || next.punct || !isNumToken(prev) || !isNumToken(next)) continue;
            cur.punct = false;
            cur.text = "to";
            cur.ps = null;
            cur.subs = new ArrayList<>();
            cur.subs.add("to");
            if (prev.ws == null || prev.ws.isEmpty()) prev.ws = " ";
            if (cur.ws == null || cur.ws.isEmpty()) cur.ws = " ";
        }
    }

    private static Ctx nextContext(Ctx ctx, String ps, String text) {
        Boolean fv = ctx.futureVowel;
        if (ps != null && !ps.isEmpty()) {
            for (int i = 0; i < ps.length(); ) {
                int c = ps.codePointAt(i);
                i += Character.charCount(c);
                if (VOWELS.contains(c) || CONSONANTS.contains(c) || NON_QUOTE_PUNCTS.contains(c)) {
                    fv = NON_QUOTE_PUNCTS.contains(c) ? null : Boolean.valueOf(VOWELS.contains(c));
                    break;
                }
            }
        }
        return new Ctx(fv, text.equals("to") || text.equals("To"), false);
    }

    private static String resolveGroup(List<String> subs, String[] ps) {
        String text = String.join("", subs);
        boolean hasSlash = text.indexOf('/') >= 0;
        boolean[] seenKind = new boolean[3];
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (SUBTOKEN_JUNKS.contains(c)) continue;
            int kind = Character.isLetter(c) ? 0 : (c >= '0' && c <= '9' ? 1 : 2);
            seenKind[kind] = true;
        }
        int kinds = (seenKind[0] ? 1 : 0) + (seenKind[1] ? 1 : 0) + (seenKind[2] ? 1 : 0);
        boolean hasRangeDash = false;
        for (int i = 1; i + 1 < subs.size(); i++) {
            if (isNumericRangeDash(subs, i)) {
                hasRangeDash = true;
                break;
            }
        }
        boolean prespace = hasSlash || kinds > 1 || hasRangeDash;
        if (!prespace) {
            List<int[]> idx = new ArrayList<>();
            for (int i = 0; i < ps.length; i++) {
                String p = ps[i];
                if (p == null || p.isEmpty()) continue;
                int primary = p.indexOf(PRIMARY) >= 0 ? 1 : 0;
                idx.add(new int[]{primary, stressWeight(p), i});
            }
            if (idx.size() == 2 && subs.get(idx.get(0)[2]).length() == 1) {
                int i = idx.get(1)[2];
                ps[i] = applyStress(ps[i], -0.5f);
            } else if (idx.size() >= 2) {
                int sum = 0;
                for (int[] e : idx) sum += e[0];
                if (sum > ((idx.size() + 1) / 2)) {
                    Collections.sort(idx, new Comparator<int[]>() {
                        @Override
                        public int compare(int[] a, int[] b) {
                            if (a[0] != b[0]) return Integer.compare(a[0], b[0]);
                            if (a[1] != b[1]) return Integer.compare(a[1], b[1]);
                            return Integer.compare(a[2], b[2]);
                        }
                    });
                    int half = idx.size() >> 1;
                    for (int k = 0; k < half; k++) {
                        int i = idx.get(k)[2];
                        ps[i] = applyStress(ps[i], -0.5f);
                    }
                }
            }
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < ps.length; i++) {
            String p = ps[i];
            if (i > 0 && prespace && out.length() > 0 && p != null && !p.isEmpty()
                    && !ENDS_WS.matcher(out).find()) {
                out.append(' ');
            }
            if (p != null) out.append(p);
        }
        return out.toString();
    }

    private String g2pOnce(String text) {
        String normalized = WS_RUN.matcher(text).replaceAll(" ").trim();
        List<Tok> toks = tokenize(normalized);
        markStandaloneNumericRanges(toks);
        Ctx ctx = new Ctx(null, false, false);
        for (int ti = toks.size() - 1; ti >= 0; ti--) {
            Tok t = toks.get(ti);
            if (t.punct) {
                ctx = nextContext(ctx, t.ps, t.text);
                ctx.nextIsWord = false;
                continue;
            }
            List<String> w = t.subs;
            String[] ps = new String[w.size()];
            int left = 0, right = w.size();
            while (left < right) {
                StringBuilder mergedSb = new StringBuilder();
                for (int k = left; k < right; k++) mergedSb.append(w.get(k));
                String merged = mergedSb.toString();
                String p = lexicon(merged, left == 0,
                        right == w.size() ? t.currency : null, ctx);
                if (p != null) {
                    ps[left] = p;
                    for (int k = left + 1; k < right; k++) ps[k] = "";
                    ctx = nextContext(ctx, p, merged);
                    ctx.nextIsWord = true;
                    right = left;
                    left = 0;
                } else if (left + 1 < right) {
                    left++;
                } else {
                    right--;
                    if (ps[right] == null) {
                        if (isNumericRangeDash(w, right)) {
                            String toPs = lexicon("to", false, null, ctx);
                            ps[right] = toPs != null ? toPs : "to";
                            ctx = nextContext(ctx, ps[right], "to");
                        } else {
                            boolean allJunk = true;
                            for (int q = 0; q < w.get(right).length(); ) {
                                int c = w.get(right).codePointAt(q);
                                q += Character.charCount(c);
                                if (!SUBTOKEN_JUNKS.contains(c)) {
                                    allJunk = false;
                                    break;
                                }
                            }
                            if (allJunk) {
                                ps[right] = "";
                            } else {
                                String sub = w.get(right);
                                if (isShortVowellessAscii(sub)) {
                                    String spelled = getNNP(sub);
                                    ps[right] = spelled != null ? spelled : "";
                                } else {
                                    // No eSpeak fallback is bundled: skip just this unknown
                                    // subtoken and keep resolving the rest of the token.
                                    ps[right] = "";
                                }
                            }
                        }
                    }
                    left = 0;
                }
            }
            String resolved = w.size() == 1 ? ps[0] : resolveGroup(w, ps);
            t.ps = resolved != null ? resolved : "";
        }
        StringBuilder out = new StringBuilder();
        for (Tok t : toks) {
            if (t.ps != null) out.append(t.ps);
            if (t.ws != null) out.append(t.ws);
        }
        String s = out.toString().trim();
        return s.replace("ɾ", "T").replace("ʔ", "t");
    }

    String g2p(String text) {
        return g2pOnce(text);
    }
}
