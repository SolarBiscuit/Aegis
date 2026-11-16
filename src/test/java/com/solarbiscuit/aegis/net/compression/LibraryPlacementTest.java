package com.solarbiscuit.aegis.net.compression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Placing the extracted libdeflate DLL (0.5.4). Runs on every platform and Java version: the move is replaced by one that
 * fails the way Windows does when another JVM has already loaded the target.
 */
class LibraryPlacementTest {
    private static final byte[] LIBRARY = {1, 2, 3, 4};
    private static final FfmLibdeflate.Mover LOCKED_TARGET = (from, to) -> {
        throw new AccessDeniedException(to.toString());
    };

    @TempDir
    Path dir;

    @Test
    void identicalCopyPutThereByAnotherJvmIsUsed() throws Exception {
        Path tmp = Files.write(this.dir.resolve("x.tmp"), LIBRARY);
        Path target = Files.write(this.dir.resolve("libdeflate.dll"), LIBRARY); // the other JVM won the race
        assertEquals(target, FfmLibdeflate.place(tmp, target, LIBRARY, LOCKED_TARGET));
    }

    @Test
    void failedMoveIsStillAnErrorWhenTheTargetDiffers() throws Exception {
        Path tmp = Files.write(this.dir.resolve("x.tmp"), LIBRARY);
        Path target = Files.write(this.dir.resolve("libdeflate.dll"), new byte[] {9});
        assertThrows(AccessDeniedException.class, () -> FfmLibdeflate.place(tmp, target, LIBRARY, LOCKED_TARGET));
        Path missing = this.dir.resolve("missing.dll");
        assertThrows(AccessDeniedException.class, () -> FfmLibdeflate.place(tmp, missing, LIBRARY, LOCKED_TARGET));
    }

    @Test
    void normalMovePlacesTheLibrary() throws Exception {
        Path tmp = Files.write(this.dir.resolve("x.tmp"), LIBRARY);
        Path target = this.dir.resolve("libdeflate.dll");
        FfmLibdeflate.Mover move = (from, to) -> Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        assertEquals(target, FfmLibdeflate.place(tmp, target, LIBRARY, move));
        FfmLibdeflate.Mover corrupting = (from, to) -> Files.write(to, new byte[] {7});
        assertThrows(IOException.class, () -> FfmLibdeflate.place(tmp, this.dir.resolve("other.dll"), LIBRARY, corrupting));
    }
}
