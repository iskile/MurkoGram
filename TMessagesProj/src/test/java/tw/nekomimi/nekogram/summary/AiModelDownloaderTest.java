package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import okhttp3.OkHttpClient;

public class AiModelDownloaderTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final byte[] content = new byte[1_000_000];
    private String sha256;
    private ServerSocket server;
    private File part;
    private File target;
    // the Range header of every request, "" without one
    private final List<String> ranges = Collections.synchronizedList(new ArrayList<>());
    // what the server does with the next requests: "ok", "ignoreRange", "cut:<bytes>", "status:<code>", "wrongRange"
    private final ArrayDeque<String> plan = new ArrayDeque<>();

    private static class TestListener implements AiModelDownloader.Listener {
        long cancelAt = Long.MAX_VALUE;
        long done;
        boolean verified;

        @Override
        public boolean isCanceled() {
            return done >= cancelAt;
        }

        @Override
        public void onProgress(long done, boolean verifying) {
            this.done = done;
            verified |= verifying;
        }
    }

    @Before
    public void setUp() throws Exception {
        new Random(1).nextBytes(content);
        sha256 = hash(content);
        part = new File(folder.getRoot(), "part");
        target = new File(folder.getRoot(), "model");
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        var thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (var socket = server.accept()) {
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    String range = "";
                    for (String line = reader.readLine(); line != null && !line.isEmpty(); line = reader.readLine()) {
                        if (line.toLowerCase().startsWith("range:")) {
                            range = line.substring(6).trim();
                        }
                    }
                    ranges.add(range);
                    String action = plan.isEmpty() ? "ok" : plan.poll();
                    int from = range.isEmpty() || action.equals("ignoreRange") ? 0 : Integer.parseInt(range.replaceAll("\\D", ""));
                    String head;
                    if (action.startsWith("status:")) {
                        head = "HTTP/1.1 " + action.substring(7) + " Error\r\nContent-Length: 0\r\n";
                    } else {
                        head = (from == 0 ? "HTTP/1.1 200 OK" : "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes "
                                + (action.equals("wrongRange") ? from - 1 : from) + "-" + (content.length - 1) + "/" + content.length)
                                + "\r\nContent-Length: " + (content.length - from) + "\r\n";
                    }
                    var output = socket.getOutputStream();
                    output.write((head + "Connection: close\r\n\r\n").getBytes());
                    if (!action.startsWith("status:")) {
                        int length = content.length - from;
                        if (action.startsWith("cut:")) {
                            length = Math.min(length, Integer.parseInt(action.substring(4)));
                        }
                        output.write(content, from, length);
                    }
                    output.flush();
                } catch (IOException ignore) {
                    // the client closed the connection
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @After
    public void tearDown() throws Exception {
        server.close();
    }

    private static String hash(byte[] data) throws Exception {
        var result = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
            result.append(String.format("%02x", b));
        }
        return result.toString();
    }

    private void download(TestListener listener) throws IOException {
        new AiModelDownloader(new OkHttpClient(), 1).download("http://127.0.0.1:" + server.getLocalPort() + "/m", content.length, sha256, part, target, listener);
    }

    private void assertDownloaded() throws IOException {
        assertArrayEquals(content, Files.readAllBytes(target.toPath()));
        assertFalse(part.exists());
    }

    @Test
    public void downloadsAndVerifies() throws Exception {
        var listener = new TestListener();
        download(listener);
        assertDownloaded();
        assertTrue(listener.verified);
        assertEquals(List.of(""), ranges);
    }

    @Test
    public void continuesAfterLostConnections() throws Exception {
        plan.addAll(List.of("cut:300000", "status:503", "cut:200000", "ok"));
        download(new TestListener());
        assertDownloaded();
        assertEquals(4, ranges.size());
        assertEquals("", ranges.get(0));
        assertTrue(ranges.get(1), ranges.get(1).startsWith("bytes="));
        assertEquals(ranges.get(1), ranges.get(2));
    }

    @Test
    public void continuesAfterPause() throws Exception {
        var listener = new TestListener();
        listener.cancelAt = 400_000;
        assertThrows(AiModelDownloader.CanceledException.class, () -> download(listener));
        long received = part.length();
        assertTrue(received >= 400_000 && received < content.length);
        assertFalse(target.exists());
        download(new TestListener());
        assertDownloaded();
        assertEquals("bytes=" + received + "-", ranges.get(1));
    }

    @Test
    public void startsAgainWhenTheServerIgnoresTheRange() throws Exception {
        Files.write(part.toPath(), Arrays.copyOf(content, 1000));
        plan.add("ignoreRange");
        download(new TestListener());
        assertDownloaded();
    }

    @Test
    public void doesNotJoinAnotherRange() throws Exception {
        Files.write(part.toPath(), Arrays.copyOf(content, 1000));
        plan.add("wrongRange");
        download(new TestListener());
        assertDownloaded();
        assertEquals(List.of("bytes=1000-", ""), ranges);
    }

    @Test
    public void rejectsDamagedFile() throws Exception {
        // the same size, other bytes: only the checksum can tell
        Files.write(part.toPath(), new byte[500_000]);
        assertThrows(IOException.class, () -> download(new TestListener()));
        assertFalse(part.exists());
        assertFalse(target.exists());
        download(new TestListener());
        assertDownloaded();
    }

    @Test
    public void givesUp() {
        for (int i = 0; i < 20; i++) {
            plan.add("status:500");
        }
        assertThrows(IOException.class, () -> download(new TestListener()));
        assertEquals(6, ranges.size());
    }

    @Test
    public void doesNotRepeatWhatCannotSucceed() {
        plan.add("status:404");
        var error = assertThrows(IOException.class, () -> download(new TestListener()));
        assertTrue(error.getMessage(), error.getMessage().contains("404"));
        assertEquals(1, ranges.size());
    }

    @Test
    public void dropsPartThatIsTooLong() throws Exception {
        Files.write(part.toPath(), new byte[content.length + 1]);
        download(new TestListener());
        assertDownloaded();
    }
}
