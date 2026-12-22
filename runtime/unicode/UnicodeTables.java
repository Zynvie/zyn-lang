// Writes the Unicode tables of Zyn's C runtime into runtime/zyn_std.c, between its "Unicode tables" markers, from
// what the JDK knows, so native programs (and zyn run) agree with JVM ones on letters, digits, spaces and case:
//
//     java runtime/unicode/UnicodeTables.java runtime/zyn_std.c
//
// Run it with the newest JDK when Java adds a Unicode version, then compiler/src/embed.zyn and the bootstrap.

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class UnicodeTables {
    static final int LETTER = 1, DIGIT = 2, SPACE = 4, CASED = 8, WORD = 16;
    static final String BEGIN = "/* ---- Unicode tables (runtime/unicode/UnicodeTables.java writes them: don't change them here) ---- */";
    static final String END = "/* ---- End of the Unicode tables ---- */";

    static int props(int c) {
        int p = 0;
        if (Character.isLetter(c)) p |= LETTER;
        if (Character.isDigit(c)) p |= DIGIT;
        if (Character.isWhitespace(c)) p |= SPACE;
        if (Character.isLowerCase(c) || Character.isUpperCase(c) || Character.isTitleCase(c)) p |= CASED;
        int type = Character.getType(c);
        // What a word is made of, for the final sigma: letters, digits and the marks on them
        if (Character.isLetterOrDigit(c) || type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
            || type == Character.COMBINING_SPACING_MARK) p |= WORD;
        return p;
    }

    // Runs of code points whose mapping adds the same number, one after another or every other one
    static List<int[]> mapping(boolean upper) {
        List<int[]> runs = new ArrayList<>();
        int[] run = null;
        for (int c = 0x80; c <= 0x10FFFF; c++) {
            int m = upper ? Character.toUpperCase(c) : Character.toLowerCase(c);
            if (m == c) continue;
            int delta = m - c;
            if (run != null && run[2] == delta) {
                int last = run[0] + (run[1] - 1) * run[3];
                int step = c - last;
                if (run[1] == 1 && (step == 1 || step == 2)) { run[3] = step; run[1]++; continue; }
                if (step == run[3]) { run[1]++; continue; }
            }
            run = new int[] { c, 1, delta, 1 };
            runs.add(run);
        }
        return runs;
    }

    public static void main(String[] args) throws Exception {
        StringBuilder out = new StringBuilder(BEGIN).append("\n");
        out.append("/* From Java ").append(System.getProperty("java.version")).append(": Character.isLetter, isDigit, isWhitespace, toUpperCase and\n");
        out.append(" * toLowerCase, and String.toUpperCase(Locale.ROOT) where one character becomes several */\n");
        out.append("enum { UNI_LETTER = 1, UNI_DIGIT = 2, UNI_SPACE = 4, UNI_CASED = 8, UNI_WORD = 16 };\n\n");

        out.append("/* From, to (both included), what they are */\n");
        out.append("static const uint32_t uni_props[][3] = {\n");
        int start = -1, current = 0, count = 0;
        StringBuilder line = new StringBuilder("   ");
        for (int c = 0x80; c <= 0x110000; c++) {
            int p = c <= 0x10FFFF ? props(c) : -1;
            if (p != current || c == 0x110000) {
                if (current != 0 && start >= 0) {
                    String item = String.format(" {0x%X, 0x%X, %d},", start, c - 1, current);
                    if (line.length() + item.length() > 118) { out.append(line).append("\n"); line = new StringBuilder("   "); }
                    line.append(item);
                    count++;
                }
                start = c;
                current = p;
            }
        }
        out.append(line).append("\n};\n\n");

        for (boolean upper : new boolean[] { true, false }) {
            String name = upper ? "uni_upper" : "uni_lower";
            out.append("/* First, how many, what's added, the step between them */\n");
            out.append("static const int32_t ").append(name).append("[][4] = {\n");
            line = new StringBuilder("   ");
            for (int[] r : mapping(upper)) {
                String item = String.format(" {0x%X, %d, %d, %d},", r[0], r[1], r[2], r[3]);
                if (line.length() + item.length() > 118) { out.append(line).append("\n"); line = new StringBuilder("   "); }
                line.append(item);
            }
            out.append(line).append("\n};\n\n");
        }

        for (boolean upper : new boolean[] { true, false }) {
            String name = upper ? "uni_upper_full" : "uni_lower_full";
            out.append("/* Characters that become several: the character, then what it becomes (0 after the last) */\n");
            out.append("static const uint32_t ").append(name).append("[][4] = {\n");
            line = new StringBuilder("   ");
            int n = 0;
            for (int c = 0x80; c <= 0x10FFFF; c++) {
                String s = new String(Character.toChars(c));
                String m = upper ? s.toUpperCase(Locale.ROOT) : s.toLowerCase(Locale.ROOT);
                if (m.codePointCount(0, m.length()) <= 1) continue;
                int[] cps = m.codePoints().toArray();
                if (cps.length > 3) throw new IllegalStateException("U+" + Integer.toHexString(c) + " becomes more than 3 characters");
                StringBuilder item = new StringBuilder(String.format(" {0x%X", c));
                for (int i = 0; i < 3; i++) item.append(String.format(", 0x%X", i < cps.length ? cps[i] : 0));
                item.append("},");
                if (line.length() + item.length() > 118) { out.append(line).append("\n"); line = new StringBuilder("   "); }
                line.append(item);
                n++;
            }
            out.append(line).append("\n};\n\n");
        }
        out.append(END);

        Path file = Path.of(args[0]);
        String text = Files.readString(file);
        int a = text.indexOf(BEGIN), b = text.indexOf(END);
        if (a < 0 || b < 0) throw new IllegalStateException(file + " has no Unicode tables markers");
        Files.writeString(file, text.substring(0, a) + out + text.substring(b + END.length()));
        System.out.println("Wrote " + count + " ranges of character properties to " + file);
    }
}
