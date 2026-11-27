/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package xyz.kyngs.librelogin.common.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pillage: words a new offline (cracked) name may not contain, read from {@code forbidden-usernames.txt}.
 * <p>
 * One entry a line, {@code #} starts a comment. A plain entry is matched as a substring after both the entry and the
 * name are folded: lower case, digits read as letters (0=o 1=i 3=e 4=a 5=s 7=t 8=b 9=g) or dropped, everything that is
 * not a letter dropped, and runs of one letter squeezed to one. So {@code nigga} also catches {@code 1232nigga},
 * {@code Nigga_232}, {@code n1gga} and {@code niiigaa}. An entry starting with {@code regex:} is a Java regex tried,
 * case-insensitively, against the raw name and both folded forms.
 * <p>
 * The file is re-read when its modification time changes, so an edit applies to the next registration without a
 * restart. When the file is missing the bundled template is written; a file that cannot be read keeps the last
 * good list.
 */
public final class ForbiddenUsernames {

    public static final String FILE_NAME = "forbidden-usernames.txt";
    public static final String TEMPLATE = "forbidden-usernames-template.txt";
    private static final String REGEX = "regex:";

    private final Path file;
    private final Supplier<InputStream> template;
    private final Consumer<String> info;
    private final Consumer<String> warn;

    private FileTime loadedAt;
    private volatile Rules rules = new Rules(List.of(), List.of());

    public ForbiddenUsernames(Path file, Supplier<InputStream> template, Consumer<String> info, Consumer<String> warn) {
        this.file = file;
        this.template = template;
        this.info = info;
        this.warn = warn;
        refresh();
    }

    /**
     * Whether this name contains a forbidden word.
     */
    public boolean forbidden(String name) {
        refresh();
        return rules.matches(name);
    }

    public int size() {
        var current = rules;
        return current.words.size() + current.patterns.size();
    }

    private synchronized void refresh() {
        try {
            if (Files.notExists(file)) {
                try (var in = template.get()) {
                    if (in == null) return;
                    Files.copy(in, file);
                }
                info.accept("Wrote the default " + FILE_NAME);
            }
            var modified = Files.getLastModifiedTime(file);
            if (modified.equals(loadedAt)) return;
            rules = parse(Files.readAllLines(file, StandardCharsets.UTF_8));
            loadedAt = modified;
            info.accept("Loaded %d forbidden username entries".formatted(size()));
        } catch (IOException e) {
            warn.accept("Could not read %s, keeping the last list: %s".formatted(FILE_NAME, e));
        }
    }

    Rules parse(List<String> lines) {
        var words = new ArrayList<String>();
        var patterns = new ArrayList<Pattern>();
        for (var raw : lines) {
            var line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.regionMatches(true, 0, REGEX, 0, REGEX.length())) {
                try {
                    patterns.add(Pattern.compile(line.substring(REGEX.length()).strip(), Pattern.CASE_INSENSITIVE));
                } catch (PatternSyntaxException e) {
                    warn.accept("Skipping a bad regex in %s: %s".formatted(FILE_NAME, e.getDescription()));
                }
                continue;
            }
            // An entry is folded like a name; digits in an entry are read as letters.
            var word = fold(line, true);
            if (!word.isEmpty()) words.add(word);
        }
        return new Rules(List.copyOf(words), List.copyOf(patterns));
    }

    /**
     * Lower case, letters only, runs squeezed. {@code leet} reads digits as letters instead of dropping them.
     */
    static String fold(String text, boolean leet) {
        var out = new StringBuilder(text.length());
        char last = 0;
        for (var c : text.toLowerCase(Locale.ROOT).toCharArray()) {
            if (leet) c = switch (c) {
                case '0' -> 'o';
                case '1' -> 'i';
                case '3' -> 'e';
                case '4' -> 'a';
                case '5' -> 's';
                case '7' -> 't';
                case '8' -> 'b';
                case '9' -> 'g';
                default -> c;
            };
            if (c < 'a' || c > 'z' || c == last) continue;
            out.append(c);
            last = c;
        }
        return out.toString();
    }

    record Rules(List<String> words, List<Pattern> patterns) {
        boolean matches(String name) {
            var leet = fold(name, true);
            var plain = fold(name, false);
            for (var word : words) {
                if (leet.contains(word) || plain.contains(word)) return true;
            }
            for (var pattern : patterns) {
                if (pattern.matcher(name).find() || pattern.matcher(leet).find() || pattern.matcher(plain).find()) return true;
            }
            return false;
        }
    }
}
