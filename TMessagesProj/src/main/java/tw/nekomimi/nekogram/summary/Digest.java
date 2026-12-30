package tw.nekomimi.nekogram.summary;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * One of the daily digests as the settings keep it, see {@link DailyDigest}.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (DigestTest).
 */
public final class Digest {

    public static final int DEFAULT_TIME = 8 * 60;
    static final int MAX_NAME = 64;
    /** The id of a digest that is not saved: of the posts that a search has found. */
    static final int ONCE = 0;
    /** Of a digest that is made with a search: there is nothing unread to begin with. */
    static final Period SEARCH_PERIOD = Period.ofLast(Period.DAY);
    private static final int MAX_TAGS = 5;
    private static final int MAX_REACHED = 400;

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
    /** One point for what several chats write about the same thing, and not one chat after another. */
    public boolean topics = true;
    /** The only thing it is about, empty for everything. */
    public String query = "";
    /** Null for the unread messages. */
    public Period period;
    /** The user has chosen the period for this query, only for {@link #ONCE}: it is not saved. */
    boolean timed;
    /** The last post: a tap on the notification opens it. */
    public int posted;
    /** The post is being sent. After a restart of the app it must not be sent again. */
    public boolean posting;
    /** The newest messages of the chats that have been in a post: the next one is about later ones, also if nobody has read these. */
    private final LinkedHashMap<String, Integer> reached = new LinkedHashMap<>();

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

    /** The user can change the settings while the digest is made. */
    Digest copy() {
        return read(write(Collections.singletonList(this))).get(0);
    }

    static String getKey(long dialogId, long topicId) {
        return topicId == 0 ? String.valueOf(dialogId) : dialogId + "_" + topicId;
    }

    /** 0 if the chat has not been in a post. */
    int getReached(long dialogId, long topicId) {
        var id = reached.get(getKey(dialogId, topicId));
        return id == null ? 0 : id;
    }

    Map<String, Integer> getReached() {
        return new LinkedHashMap<>(reached);
    }

    /** @param ids by {@link #getKey} */
    void addReached(Map<String, Integer> ids) {
        for (var id : ids.entrySet()) {
            // the last ones stay the longest
            reached.remove(id.getKey());
            reached.put(id.getKey(), id.getValue());
        }
        var oldest = reached.keySet().iterator();
        for (int extra = reached.size() - MAX_REACHED; extra > 0; extra--) {
            oldest.next();
            oldest.remove();
        }
    }

    void setReached(Map<String, Integer> ids) {
        reached.clear();
        addReached(ids);
    }

    /** Another chat gets everything that is unread. */
    public void setDestination(long dialogId, long topicId) {
        postTo = dialogId;
        postTopic = topicId;
        posted = 0;
        posting = false;
        reached.clear();
    }

    public boolean isAboutAll() {
        return chats.isEmpty() && folders.isEmpty();
    }

    /** One subject in all the channels: the posts are found by words, and not chat by chat. */
    public boolean isSearch() {
        return !query.isEmpty() && isAboutAll();
    }

    /** Null for the unread messages, or for the posts of all the time if the digest is made only once. */
    public Period getPeriod() {
        return period == null && isSearch() && id != ONCE ? SEARCH_PERIOD : period;
    }

    public void setQuery(String text) {
        query = text.length() > AiPrompts.MAX_QUESTION_CHARS ? text.substring(0, AiPrompts.MAX_QUESTION_CHARS).trim() : text.trim();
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
                        .put("topics", digest.topics)
                        .put("query", digest.query)
                        .put("period", digest.period == null ? "" : digest.period.write())
                        .put("posted", digest.posted)
                        .put("posting", digest.posting)
                        .put("reached", new JSONObject(digest.reached)));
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
            digest.topics = json.optBoolean("topics", true);
            digest.query = json.optString("query");
            digest.period = Period.read(json.optString("period"));
            digest.posted = json.optInt("posted");
            digest.posting = json.optBoolean("posting");
            var reached = json.optJSONObject("reached");
            for (var keys = reached == null ? Collections.<String>emptyIterator() : reached.keys(); keys.hasNext(); ) {
                var key = keys.next();
                digest.reached.put(key, reached.optInt(key));
            }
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
