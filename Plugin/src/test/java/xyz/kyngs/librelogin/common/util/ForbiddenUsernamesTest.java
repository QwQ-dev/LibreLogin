/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package xyz.kyngs.librelogin.common.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pillage: the forbidden-usernames.txt matcher.
 */
class ForbiddenUsernamesTest {

    @TempDir
    Path dir;
    private final List<String> warnings = new ArrayList<>();

    private ForbiddenUsernames list(String template) {
        return new ForbiddenUsernames(dir.resolve(ForbiddenUsernames.FILE_NAME),
                () -> new ByteArrayInputStream(template.getBytes(StandardCharsets.UTF_8)), m -> {}, warnings::add);
    }

    private ForbiddenUsernames bundled() {
        return new ForbiddenUsernames(dir.resolve(ForbiddenUsernames.FILE_NAME),
                () -> ForbiddenUsernames.class.getClassLoader().getResourceAsStream(ForbiddenUsernames.TEMPLATE), m -> {}, warnings::add);
    }

    @Test
    void theReportedNamesAreAllCaught() {
        var names = bundled();
        for (var name : List.of("nigga", "1232nigga", "nigga_232", "NIGGA", "N1gga", "n_i_g_g_a", "niiiggaaa", "xXniggerXx", "nibba69", "Faggot_1", "h1tler"))
            assertTrue(names.forbidden(name), name);
    }

    @Test
    void ordinaryNamesPass() {
        var names = bundled();
        for (var name : List.of("Steve", "Notch", "9_nian", "Yukk1o", "_TryLoveMe_", "QwQdev", "ClaudeBot1", "Nightingale", "knight_77", "Niagara", "PillageAuthCheck", "Michael", "Retro_Cat"))
            assertFalse(names.forbidden(name), name);
    }

    @Test
    void commentsAndBlankLinesAreIgnoredAndTheTemplateIsWrittenOnce() throws Exception {
        var names = list("# nigga\n\n  badword  \n");
        assertFalse(names.forbidden("nigga"));
        assertTrue(names.forbidden("x_BADW0RD_x"));
        assertEquals(1, names.size());
        assertTrue(Files.readString(dir.resolve(ForbiddenUsernames.FILE_NAME)).contains("badword"));
    }

    @Test
    void anEditAppliesWithoutARestart() throws Exception {
        var file = dir.resolve(ForbiddenUsernames.FILE_NAME);
        var names = list("badword\n");
        assertFalse(names.forbidden("Steve"));
        Files.writeString(file, "steve\n");
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        assertTrue(names.forbidden("Steve"));
        assertFalse(names.forbidden("badword"));
    }

    @Test
    void regexEntriesAndBadRegexes() {
        var names = list("regex:^admin\nregex:([\n");
        assertTrue(names.forbidden("Admin_1"));
        assertFalse(names.forbidden("NotAdmin"));
        assertEquals(1, warnings.size());
    }

    @Test
    void anUnreadableFileKeepsTheLastList() throws Exception {
        var file = dir.resolve(ForbiddenUsernames.FILE_NAME);
        var names = list("badword\n");
        Files.delete(file);
        Files.createDirectory(file); // now a directory: reading fails
        assertTrue(names.forbidden("badword"));
        assertFalse(warnings.isEmpty());
    }
}
