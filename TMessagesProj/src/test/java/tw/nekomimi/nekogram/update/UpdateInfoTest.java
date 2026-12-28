package tw.nekomimi.nekogram.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdateInfoTest {

    private static final String JSON = """
            {"build": 17, "version": "13.4.6", "version_code": 7421, "min_sdk": 23, "abi": "arm64-v8a",
             "file": "Nekogram-13.4.6-7421-build17-arm64-v8a.sealed", "size": 75530355,
             "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "commit": "abc",
             "changes": [{"build": 17, "lines": ["Third", "Second"]}, {"build": 16, "lines": ["First"]}]}""";
    private static final String[] ABIS = {"arm64-v8a", "armeabi-v7a"};

    @Test
    public void addresses() {
        var info = UpdateInfo.parse(JSON);
        assertNotNull(info);
        assertEquals("https://github.com/owner/name/releases/download/build-17/Nekogram-13.4.6-7421-build17-arm64-v8a.sealed", info.getUrl("owner/name"));
        assertEquals("https://github.com/owner/name/releases/latest/download/update.json", UpdateInfo.getLatestUrl("owner/name"));
    }

    @Test
    public void onlyNewerThatInstalls() {
        var info = UpdateInfo.parse(JSON);
        assertTrue(info.isFor(16, 7421, 36, ABIS));
        assertTrue(info.isFor(16, 7400, 36, ABIS));
        assertFalse(info.isFor(17, 7421, 36, ABIS));
        assertFalse(info.isFor(18, 7421, 36, ABIS));
        assertFalse(info.isFor(16, 7422, 36, ABIS));
        assertFalse(info.isFor(16, 7421, 22, ABIS));
        assertFalse(info.isFor(16, 7421, 36, new String[]{"x86_64"}));
    }

    @Test
    public void refusesOtherText() {
        assertNull(UpdateInfo.parse(null));
        assertNull(UpdateInfo.parse(""));
        assertNull(UpdateInfo.parse("Not Found"));
        assertNull(UpdateInfo.parse("[]"));
        assertNull(UpdateInfo.parse("{}"));
        assertNull(UpdateInfo.parse(JSON.replace("\"abi\"", "\"other\"")));
        assertNull(UpdateInfo.parse(JSON.replace("\"size\": 75530355", "\"size\": 0")));
        assertNull(UpdateInfo.parse(JSON.replace("\"size\": 75530355", "\"size\": 99999999999")));
        assertNull(UpdateInfo.parse(JSON.replace("Nekogram-13.4.6-7421", "../../other/releases/x")));
        assertNull(UpdateInfo.parse(JSON.replace("Nekogram-13.4.6-7421", "..")));
        assertNull(UpdateInfo.parse(JSON.replace("0123456789abcdef0", "xyz")));
        assertNull(UpdateInfo.parse(JSON.replace("\"13.4.6\"", "\"13 <b>\"")));
    }

    @Test
    public void changesSinceTheInstalledBuild() {
        var info = UpdateInfo.parse(JSON);
        assertEquals("• Third\n• Second\n• First", info.getChanges(15));
        assertEquals("• Third\n• Second", info.getChanges(16));
        assertEquals("", info.getChanges(17));
        assertEquals("", UpdateInfo.parse(JSON.replace("\"changes\"", "\"other\"")).getChanges(1));
        assertEquals("• Third", UpdateInfo.parse(JSON.replace("\"Second\"", "null, \" \\n\"")).getChanges(16));
        var many = new StringBuilder("\"Third\"");
        for (int i = 0; i < 40; i++) {
            many.append(", \"").append("long ".repeat(100)).append("\"");
        }
        var changes = UpdateInfo.parse(JSON.replace("\"Third\"", many)).getChanges(1);
        assertEquals(16, changes.split("\n").length);
        assertTrue(changes.endsWith("\n…"));
        assertTrue(changes.length() < 3200);
    }
}
