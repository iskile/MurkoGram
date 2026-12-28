package tw.nekomimi.nekogram.update;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

public class SealedFileTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final byte[] key = new byte[32];

    private File seal(byte[] content, int build) throws Exception {
        var output = new ByteArrayOutputStream();
        SealedFile.seal(new ByteArrayInputStream(content), output, key, build);
        var file = folder.newFile();
        Files.write(file.toPath(), output.toByteArray());
        return file;
    }

    private static byte[] open(File file, byte[] key, int build) throws Exception {
        var output = new ByteArrayOutputStream();
        SealedFile.open(file, output, key, build);
        return output.toByteArray();
    }

    private static byte[] getRandom(int size) {
        var bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    @Test
    public void opensWhatWasSealed() throws Exception {
        for (int size : new int[]{0, 1, 16, 1000, 256 * 1024, 700_001}) {
            var content = getRandom(size);
            var file = seal(content, 17);
            assertEquals(size, SealedFile.getContentSize(file));
            assertArrayEquals(content, open(file, key, 17));
        }
    }

    @Test
    public void hidesContent() throws Exception {
        var text = "PK classes.dex api hash";
        var first = Files.readAllBytes(seal(text.getBytes(StandardCharsets.US_ASCII), 17).toPath());
        var second = Files.readAllBytes(seal(text.getBytes(StandardCharsets.US_ASCII), 17).toPath());
        assertFalse(new String(first, StandardCharsets.ISO_8859_1).contains("api"));
        assertFalse(Arrays.equals(first, second));
    }

    @Test
    public void refusesAnyChange() throws Exception {
        var file = seal(getRandom(100), 17);
        var bytes = Files.readAllBytes(file.toPath());
        for (int i = 0; i < bytes.length; i++) {
            var changed = bytes.clone();
            changed[i] ^= 1;
            Files.write(file.toPath(), changed);
            assertThrows("byte " + i, SealedFile.DamagedException.class, () -> open(file, key, 17));
        }
        for (int length : new int[]{0, 10, 59, 60, bytes.length - 1}) {
            Files.write(file.toPath(), Arrays.copyOf(bytes, length));
            assertThrows("length " + length, SealedFile.DamagedException.class, () -> open(file, key, 17));
        }
        Files.write(file.toPath(), Arrays.copyOf(bytes, bytes.length + 1));
        assertThrows(SealedFile.DamagedException.class, () -> open(file, key, 17));
    }

    @Test
    public void refusesAnotherKeyOrBuild() throws Exception {
        var file = seal(getRandom(100), 17);
        assertThrows(SealedFile.DamagedException.class, () -> open(file, key, 18));
        var other = new byte[32];
        other[31] = 1;
        assertThrows(SealedFile.DamagedException.class, () -> open(file, other, 17));
    }

    @Test
    public void keys() throws Exception {
        var derived = SealedFile.deriveKey("correct horse battery staple", "owner/name");
        assertEquals(32, derived.length);
        assertArrayEquals(derived, SealedFile.deriveKey("correct horse battery staple", "owner/name"));
        assertFalse(Arrays.equals(derived, SealedFile.deriveKey("correct horse battery staple", "owner/other")));
        assertArrayEquals(derived, SealedFile.parseKey(SealedFile.toHex(derived)));
        assertNull(SealedFile.parseKey(null));
        assertNull(SealedFile.parseKey(""));
        assertNull(SealedFile.parseKey("null"));
        assertNull(SealedFile.parseKey("zz".repeat(32)));
    }
}
