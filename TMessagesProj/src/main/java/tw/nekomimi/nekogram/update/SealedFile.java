package tw.nekomimi.nekogram.update;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The APK of an update as it lies in the public releases: encrypted, and with a code that only the build on GitHub can
 * make. The same file is run there by itself to make it ({@link #main}), so it uses nothing but the Java library.
 * <p>
 * Mark, number of the build, IV, AES-256-CTR of the APK, HMAC-SHA256 of everything before it.
 */
public final class SealedFile {

    private static final byte[] MARK = "NEKOAPK1".getBytes(StandardCharsets.US_ASCII);
    private static final int IV_SIZE = 16;
    private static final int HEADER_SIZE = MARK.length + 4 + IV_SIZE;
    private static final int CODE_SIZE = 32;
    private static final int KEY_SIZE = 32;
    // the password is long and random, but the files can be guessed at offline
    private static final int ITERATIONS = 600_000;

    /** What is in the file is not what the build has written. */
    static final class DamagedException extends IOException {
        DamagedException(String message) {
            super(message);
        }
    }

    private SealedFile() {
    }

    /**
     * The app holds this key and not the password, which stays unknown to those who take the app apart.
     * The name of the repository tells apart forks with the same password. A renamed repository gets another key,
     * so its next build has to be installed by hand.
     */
    static byte[] deriveKey(String password, String repository) throws GeneralSecurityException {
        var spec = new PBEKeySpec(password.toCharArray(), ("update:" + repository).getBytes(StandardCharsets.UTF_8), ITERATIONS, KEY_SIZE * 8);
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    }

    private static Mac createMac(byte[] key) throws GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac;
    }

    private static byte[] getPart(byte[] key, String name) throws GeneralSecurityException {
        return createMac(key).doFinal(name.getBytes(StandardCharsets.US_ASCII));
    }

    private static Cipher createCipher(int mode, byte[] key, byte[] iv) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(mode, new SecretKeySpec(getPart(key, "encryption"), "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    static void seal(InputStream input, OutputStream output, byte[] key, int build) throws IOException, GeneralSecurityException {
        var iv = new byte[IV_SIZE];
        new SecureRandom().nextBytes(iv);
        var header = ByteBuffer.allocate(HEADER_SIZE).put(MARK).putInt(build).put(iv).array();
        var mac = createMac(getPart(key, "authentication"));
        mac.update(header);
        output.write(header);
        var cipher = createCipher(Cipher.ENCRYPT_MODE, key, iv);
        var buffer = new byte[256 * 1024];
        int count;
        while ((count = input.read(buffer)) >= 0) {
            var part = cipher.update(buffer, 0, count);
            if (part != null) {
                mac.update(part);
                output.write(part);
            }
        }
        var rest = cipher.doFinal();
        mac.update(rest);
        output.write(rest);
        output.write(mac.doFinal());
    }

    /** Size of what is inside. */
    static long getContentSize(File file) {
        return file.length() - HEADER_SIZE - CODE_SIZE;
    }

    /**
     * What is written to the output must not be used before this method has returned: it throws at the end if the file
     * was not made by the build with this number.
     */
    static void open(File file, OutputStream output, byte[] key, int build) throws IOException, GeneralSecurityException {
        long left = getContentSize(file);
        if (left < 0) {
            throw new DamagedException("The file is too short");
        }
        try (var input = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            var header = new byte[HEADER_SIZE];
            input.readFully(header);
            var fields = ByteBuffer.wrap(header);
            var mark = new byte[MARK.length];
            fields.get(mark);
            if (!MessageDigest.isEqual(mark, MARK)) {
                throw new DamagedException("Not a file of an update");
            }
            if (fields.getInt() != build) {
                throw new DamagedException("The file is of another build");
            }
            var iv = new byte[IV_SIZE];
            fields.get(iv);
            var mac = createMac(getPart(key, "authentication"));
            mac.update(header);
            var cipher = createCipher(Cipher.DECRYPT_MODE, key, iv);
            var buffer = new byte[256 * 1024];
            while (left > 0) {
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (count < 0) {
                    throw new DamagedException("The file has changed");
                }
                left -= count;
                mac.update(buffer, 0, count);
                var part = cipher.update(buffer, 0, count);
                if (part != null) {
                    output.write(part);
                }
            }
            output.write(cipher.doFinal());
            var code = new byte[CODE_SIZE];
            input.readFully(code);
            if (!MessageDigest.isEqual(code, mac.doFinal())) {
                throw new DamagedException("The file is damaged or was not made by this build");
            }
        }
    }

    static String toHex(byte[] bytes) {
        var text = new StringBuilder();
        for (byte b : bytes) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    /** Null if it is not a key. */
    static byte[] parseKey(String text) {
        if (text == null || !text.matches("[0-9a-f]{" + KEY_SIZE * 2 + "}")) {
            return null;
        }
        var bytes = new byte[KEY_SIZE];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    private static byte[] getKey() {
        var key = parseKey(System.getenv("UPDATE_KEY"));
        if (key == null) {
            throw new IllegalArgumentException("No UPDATE_KEY");
        }
        return key;
    }

    /** Reads the file as the app will, with the same code, and keeps nothing. */
    private static void check(File file, byte[] key, int build) throws IOException, GeneralSecurityException {
        open(file, new OutputStream() {
            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] bytes, int offset, int count) {
            }
        }, key, build);
    }

    /**
     * For the build on GitHub, the secrets come in the environment:
     * {@code key} prints the key for APK_PASSWORD and GITHUB_REPOSITORY;
     * {@code seal <apk> <file> <build>} makes the file with UPDATE_KEY;
     * {@code check <file> <build>} ends with 1 if UPDATE_KEY does not open the file.
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("key")) {
            var repository = System.getenv("GITHUB_REPOSITORY");
            if (repository == null || repository.isEmpty()) {
                // "update:null" makes a key too, one that no build on GitHub has
                throw new IllegalArgumentException("No GITHUB_REPOSITORY");
            }
            System.out.println(toHex(deriveKey(System.getenv("APK_PASSWORD"), repository)));
        } else if (args.length == 4 && args[0].equals("seal")) {
            var key = getKey();
            int build = Integer.parseInt(args[3]);
            var file = new File(args[2]);
            try (var input = new FileInputStream(args[1]); var output = new FileOutputStream(file)) {
                seal(input, output, key, build);
            }
            check(file, key, build);
        } else if (args.length == 3 && args[0].equals("check")) {
            try {
                check(new File(args[1]), getKey(), Integer.parseInt(args[2]));
            } catch (DamagedException e) {
                System.out.println(e.getMessage());
                System.exit(1);
            }
        } else {
            throw new IllegalArgumentException("key | seal <apk> <file> <build> | check <file> <build>");
        }
    }
}
