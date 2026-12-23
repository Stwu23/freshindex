package freshindex;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteAheadLogTest {
    @TempDir Path directory;
    private Path path;
    private byte[] threeFrames;
    private int secondFrame;
    private int thirdFrame;

    @BeforeEach void writeThreeFrames() throws IOException {
        path = directory.resolve("wal.log");
        try (var log = new WriteAheadLog(LogFile.open(path), true, p -> {})) {
            log.append("one".getBytes());
            log.append("two two".getBytes());
            log.append("three".getBytes());
        }
        threeFrames = Files.readAllBytes(path);
        secondFrame = WriteAheadLog.HEADER + 3;
        thirdFrame = secondFrame + WriteAheadLog.HEADER + 7;
    }

    private List<String> reopen() throws IOException {
        var payloads = new ArrayList<String>();
        try (LogFile file = LogFile.open(path)) {
            new WriteAheadLog(file, true, p -> payloads.add(new String(p)));
        }
        return payloads;
    }

    @Test void readsBackInOrder() throws IOException {
        assertEquals(List.of("one", "two two", "three"), reopen());
    }

    @Test void cutsOffAnUnfinishedLastFrameAtEveryLength() throws IOException {
        for (int size = thirdFrame; size < threeFrames.length; size++) {
            Files.write(path, Arrays.copyOf(threeFrames, size));
            assertEquals(List.of("one", "two two"), reopen(), "size " + size);
            assertEquals(thirdFrame, Files.size(path));
        }
    }

    @Test void refusesADamagedEndInAFinishedLog() throws IOException {
        Files.write(path, Arrays.copyOf(threeFrames, threeFrames.length - 1));
        try (LogFile file = LogFile.open(path)) {
            assertThrows(IOException.class, () -> new WriteAheadLog(file, false, p -> {}));
        }
        assertEquals(threeFrames.length - 1, Files.size(path));
    }

    @Test void canAppendAfterCuttingOffATail() throws IOException {
        Files.write(path, Arrays.copyOf(threeFrames, threeFrames.length - 1));
        try (var log = new WriteAheadLog(LogFile.open(path), true, p -> {})) {
            log.append("new".getBytes());
        }
        assertEquals(List.of("one", "two two", "new"), reopen());
    }

    /** Cutting here would silently delete the acknowledged frames that follow. */
    @Test void refusesToStartWhenAnyEarlierByteIsDamaged() throws IOException {
        for (int i = 0; i < thirdFrame; i++) {
            byte[] damaged = threeFrames.clone();
            damaged[i] ^= 0x10;
            Files.write(path, damaged);
            var error = assertThrows(IOException.class, this::reopen, "byte " + i);
            assertTrue(error.getMessage().contains("corrupt"), error.getMessage());
            assertArrayEquals(damaged, Files.readAllBytes(path), "the damaged file must be kept");
        }
    }

    @Test void refusesToStartWhenDamageReachesTheEnd() throws IOException {
        byte[] damaged = threeFrames.clone();
        damaged[thirdFrame - 1] ^= 1;
        damaged[damaged.length - 1] ^= 1;
        Files.write(path, damaged);
        assertThrows(IOException.class, this::reopen);
    }

    @Test void refusesToCutMoreThanOneFrame() throws IOException {
        Files.write(path, new byte[WriteAheadLog.HEADER + WriteAheadLog.MAX_PAYLOAD + 1]);
        assertThrows(IOException.class, this::reopen);
    }

    @Test void findsAFrameBeyondTheFirstSearchWindow() throws IOException {
        Files.delete(path);
        try (var log = new WriteAheadLog(LogFile.open(path), true, p -> {})) {
            log.append(new byte[(1 << 20) - 2]);
            log.append("after".getBytes());
        }
        byte[] damaged = Files.readAllBytes(path);
        damaged[100] = 1;
        Files.write(path, damaged);
        assertThrows(IOException.class, this::reopen);
    }

    @Test void neverWritesAgainAfterAFailure() throws IOException {
        var disk = new SimulatedStorage(4, true, new java.util.Random(0));
        var log = new WriteAheadLog(disk.openLog("log"), true, p -> {});
        assertThrows(IOException.class, () -> log.append("a".getBytes()));
        assertTrue(assertThrows(IOException.class, () -> log.append("b".getBytes())).getMessage().contains("reopened"));
    }
}
