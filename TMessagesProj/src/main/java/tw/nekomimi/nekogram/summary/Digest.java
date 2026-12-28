package tw.nekomimi.nekogram.summary;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * One of the daily digests as the settings keep it, see {@link DailyDigest}.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (DigestTest).
 */
public final class Digest {

    public static final int DEFAULT_TIME = 8 * 60;
    static final int MAX_NAME = 64;
    private static final int MAX_TAGS = 5;

    public final int id;
    /** The id of the user in whose account it is made: the chats and the folders are of that account. */
    public final long user;
    /** Empty for the usual title. */
    public String name = "";
    public boolean on;
    /** Minutes since midnight. */
    public int minutes = DEFAULT_TIME;
    /** When the last one was made, or the digest was turned on. */
    public long last;
    /** Chosen one by one. Without chats and folders the digest is about all the chats. */
    public final LinkedHashSet<Long> chats = new LinkedHashSet<>();
    public final LinkedHashSet<Integer> folders = new LinkedHashSet<>();
    /** The chat that gets the digest as a post, 0 if it stays on the phone. */
    public long postTo;
    public long postTopic;
    /** Hashtags without the sign, with spaces between them. */
    public String tags = "";
    public boolean pictures = true;
    /** The last post: a tap on the notification opens it. */
    public int posted;

    public Digest(int id, long user) {
        this.id = id;
        this.user = user;
    }

    public void setName(String text) {
        name = text.length() > MAX_NAME ? text.substring(0, MAX_NAME).trim() : text;
    }

    public boolean isPosted() {
        return postTo != 0;
    }

    public boolean isAboutAll() {
        return chats.isEmpty() && folders.isEmpty();
    }

    static int nextId(List<Digest> digests) {
        int id = 0;
        for (var digest : digests) {
            id = Math.max(id, digest.id);
        }
        return id + 1;
    }

    public static String write(List<Digest> digests) {
        var array = new JSONArray();
        try {
            for (var digest : digests) {
                array.put(new JSONObject()
                        .put("id", digest.id)
                        .put("user", digest.user)
                        .put("name", digest.name)
                        .put("on", digest.on)
                        .put("minutes", digest.minutes)
                        .put("last", digest.last)
                        .put("chats", new JSONArray(digest.chats))
                        .put("folders", new JSONArray(digest.folders))
                        .put("postTo", digest.postTo)
                        .put("postTopic", digest.postTopic)
                        .put("tags", digest.tags)
                        .put("pictures", digest.pictures)
                        .put("posted", digest.posted));
            }
        } catch (JSONException e) {
            // only for numbers that are not finite
            throw new IllegalStateException(e);
        }
        return array.toString();
    }

    /** What cannot be read is left out. */
    public static ArrayList<Digest> read(String text) {
        var digests = new ArrayList<Digest>();
        if (text == null || text.isEmpty()) {
            return digests;
        }
        JSONArray array;
        try {
            array = new JSONArray(text);
        } catch (JSONException e) {
            return digests;
        }
        for (int i = 0; i < array.length(); i++) {
            var json = array.optJSONObject(i);
            if (json == null || json.optInt("id") <= 0 || json.optLong("user") == 0) {
                continue;
            }
            var digest = new Digest(json.optInt("id"), json.optLong("user"));
            digest.name = json.optString("name");
            digest.on = json.optBoolean("on");
            digest.minutes = Math.max(0, Math.min(24 * 60 - 1, json.optInt("minutes", DEFAULT_TIME)));
            digest.last = json.optLong("last");
            var chats = json.optJSONArray("chats");
            for (int j = 0; chats != null && j < chats.length(); j++) {
                if (chats.optLong(j) != 0) {
                    digest.chats.add(chats.optLong(j));
                }
            }
            var folders = json.optJSONArray("folders");
            for (int j = 0; folders != null && j < folders.length(); j++) {
                digest.folders.add(folders.optInt(j));
            }
            digest.postTo = json.optLong("postTo");
            digest.postTopic = json.optLong("postTopic");
            digest.tags = json.optString("tags");
            digest.pictures = json.optBoolean("pictures", true);
            digest.posted = json.optInt("posted");
            digests.add(digest);
        }
        return digests;
    }

    /** The only one there was in the first version, null if it was never set up. */
    public static Digest readFirst(boolean on, String user, int minutes, String folders, long last) {
        long id;
        try {
            id = Long.parseLong(user);
        } catch (NumberFormatException e) {
            return null;
        }
        if (id == 0 || !on && folders.isEmpty()) {
            return null;
        }
        var digest = new Digest(1, id);
        digest.on = on;
        digest.minutes = minutes;
        digest.last = last;
        for (var folder : folders.split(",")) {
            if (!folder.isEmpty()) {
                digest.folders.add(Integer.parseInt(folder));
            }
        }
        return digest;
    }

    /** What the user has typed as hashtags: only letters, digits and "_" can be in one. */
    public static String cleanTags(String text) {
        var tags = new LinkedHashSet<String>();
        for (var word : text.split("[\\s,;#]+")) {
            var tag = word.replaceAll("[^\\p{L}\\p{M}\\p{N}_]+", "_").replaceAll("^_+|_+$", "");
            // digits alone are not a hashtag
            if (!tag.isEmpty() && !tag.matches("\\p{N}+") && tags.size() < MAX_TAGS) {
                tags.add(tag);
            }
        }
        return String.join(" ", tags);
    }

    /** "#news #morning" */
    public String getHashtags() {
        return tags.isEmpty() ? "" : "#" + tags.replace(" ", " #");
    }
}
