package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Set;

public class EntryJsonTest {

    // they are not needed after the prompt is made
    private static final Set<String> SKIPPED = Set.of("albumId", "captioned");

    @Test
    public void allFieldsComeBack() throws Exception {
        var entry = new SummaryPrompt.Entry();
        int value = 1;
        for (var field : SummaryPrompt.Entry.class.getFields()) {
            if (field.getType() == int.class) {
                field.setInt(entry, value++);
            } else if (field.getType() == long.class) {
                field.setLong(entry, -5000000000L - value++);
            } else if (field.getType() == boolean.class) {
                field.setBoolean(entry, true);
            } else {
                field.set(entry, "text \"" + value++ + "\"\n");
            }
        }
        var copy = EntryJson.read(new JSONObject(EntryJson.write(entry).toString()));
        for (var field : SummaryPrompt.Entry.class.getFields()) {
            if (!SKIPPED.contains(field.getName())) {
                assertEquals(field.getName(), field.get(entry), field.get(copy));
            }
        }
    }

    @Test
    public void emptyEntryComesBack() throws Exception {
        assertEquals("", EntryJson.read(new JSONObject(EntryJson.write(new SummaryPrompt.Entry()).toString())).body);
    }
}
