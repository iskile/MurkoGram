package tw.nekomimi.nekogram.summary;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * A message of a summary that is kept on the storage until the user opens it, see {@link DailyDigest}.
 * It has been in a prompt, so that the albums are merged already.
 */
final class EntryJson {

    private EntryJson() {
    }

    static JSONObject write(SummaryPrompt.Entry entry) throws JSONException {
        return new JSONObject()
                .put("id", entry.id)
                .put("date", entry.date)
                .put("replyToId", entry.replyToId)
                .put("senderId", entry.senderId)
                .put("sender", entry.sender == null ? "" : entry.sender)
                .put("name", entry.name == null ? "" : entry.name)
                .put("own", entry.own)
                .put("toUser", entry.toUser)
                .put("body", entry.body == null ? "" : entry.body)
                .put("service", entry.service)
                .put("albumFirstId", entry.albumFirstId)
                .put("views", entry.views)
                .put("forwards", entry.forwards)
                .put("reactions", entry.reactions)
                .put("replies", entry.replies)
                .put("dialogId", entry.dialogId)
                .put("topicId", entry.topicId)
                .put("context", entry.context)
                .put("number", entry.number)
                .put("popular", entry.popular)
                .put("aside", entry.aside)
                .put("copies", entry.copies)
                // null is left out
                .put("alias", entry.alias);
    }

    static SummaryPrompt.Entry read(JSONObject json) throws JSONException {
        var entry = new SummaryPrompt.Entry();
        entry.id = json.getInt("id");
        entry.date = json.getInt("date");
        entry.replyToId = json.getInt("replyToId");
        entry.senderId = json.getLong("senderId");
        entry.sender = json.getString("sender");
        // not in the digests of older versions
        entry.name = json.optString("name", entry.sender);
        entry.own = json.getBoolean("own");
        entry.toUser = json.getBoolean("toUser");
        entry.body = json.getString("body");
        entry.service = json.getBoolean("service");
        entry.albumFirstId = json.getInt("albumFirstId");
        entry.views = json.getInt("views");
        entry.forwards = json.getInt("forwards");
        entry.reactions = json.getInt("reactions");
        entry.replies = json.getInt("replies");
        entry.dialogId = json.getLong("dialogId");
        entry.topicId = json.getLong("topicId");
        entry.context = json.getBoolean("context");
        entry.number = json.getInt("number");
        entry.popular = json.getBoolean("popular");
        entry.aside = json.optBoolean("aside");
        entry.copies = json.optInt("copies");
        entry.alias = json.has("alias") ? json.getString("alias") : null;
        return entry;
    }
}
