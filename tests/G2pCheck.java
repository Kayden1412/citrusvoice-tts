package app.citrusvoice.tts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Quick desktop check for compound/acronym G2P handling in MisakiG2p. */
public final class G2pCheck {

    public static void main(String[] args) throws Exception {
        Path plx = Paths.get(args.length > 0 ? args[0] : "assets/mesm/us.plx2");
        MisakiG2p g2p = new MisakiG2p(Plx2Lexicon.parse(Files.readAllBytes(plx)));

        String sentence = "Pushed to Kayden1412/citrusvoice-tts on main as 3f8a5b7.";
        String out = g2p.g2p(sentence);
        System.out.println("compound: " + out);
        check(!out.isEmpty(), "compound sentence produced no phonemes");
        for (String part : new String[]{"Kayden", "1412", "citrusvoice", "tts"}) {
            String partOut = g2p.g2p(part);
            System.out.println("  " + part + " => " + partOut);
            check(!partOut.isEmpty(), part + " produced no phonemes");
            check(out.contains(partOut), "compound output is missing " + part + " (" + partOut + ")");
        }

        String acronyms = g2p.g2p("tts apk sdk src cfg btn txt xml");
        System.out.println("acronyms: " + acronyms);
        for (String part : new String[]{"tts", "apk", "sdk", "src", "cfg", "btn", "txt", "xml"}) {
            check(!g2p.g2p(part).isEmpty(), part + " produced no phonemes");
        }

        assertEqual("Hello world, this is a normal English sentence.",
                "həlˈO wˈɜɹld, ðɪs ɪz ɐ nˈɔɹmᵊl ˈɪŋɡlɪʃ sˈɛntᵊns.", g2p.g2p(
                        "Hello world, this is a normal English sentence."));
        assertEqual("未知の単語", "", g2p.g2p("未知の単語"));
        assertEqual("日本語 only", "ˈOnli", g2p.g2p("日本語 only"));
        assertEqual("1945-1960", "nˌIntˈin fˈɔɹTi fˈIv tə nˌIntˈin sˈɪksti",
                g2p.g2p("1945-1960"));
        assertEqual("1945–1960", "nˌIntˈin fˈɔɹTi fˈIv tə nˌIntˈin sˈɪksti",
                g2p.g2p("1945–1960"));
        assertEqual("10-20", "tˈɛn tə twˈɛnti", g2p.g2p("10-20"));
        assertEqual("citrusvoice-tts", "sˌɪtɹəsvˈYstitiˌɛs", g2p.g2p("citrusvoice-tts"));
        assertEqual("-5", "mˈInəs fˈIv", g2p.g2p("-5"));

        System.out.println("G2P checks passed.");
    }

    private static void assertEqual(String label, String expected, String actual) {
        check(expected.equals(actual),
                label + ": expected [" + expected + "] but got [" + actual + "]");
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
