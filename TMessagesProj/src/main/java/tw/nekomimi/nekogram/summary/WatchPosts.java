package tw.nekomimi.nekogram.summary;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** What the subscriptions have found, and how far the chats are read. Stays on the phone. UI thread. */
final class WatchPosts {

    private static final int MAX_POSTS = 50;
    private static final int MAX_TEXT_CHARS = 600;

    enum State {
        FITS,
        // a model should have read it and could not
        UNCHECKED,
        // for a model it is about something else: the user is not told, but can look at it
        REJECTED
    }

    /**
     * @param username of the channel if the user has not joined it, else empty
     * @param words    what has been found in it
     * @param percent  how sure the fast decisions are that it fits, {@link #UNKNOWN} without them
     */
    record Post(long dialogId, long topicId, int id, int date, String chat, String username, String text, String words, State state, int percent) {

        static final int UNKNOWN = -1;

        Post with(State state) {
            return with(state, percent);
        }

        Post with(State state, int percent) {
            return new Post(dialogId, topicId, id, date, chat, username, text, words, state, percent);
        }

        /** For the list and the notifications. */
        String getShownText() {
            return text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS).trim() + "…" : text;
        }

        boolean isSame(long dialogId, int id) {
            return this.dialogId == dialogId && this.id == id;
        }

        private JSONObject write() throws JSONException {
            return new JSONObject().put("dialog", dialogId).put("topic", topicId).put("id", id).put("date", date).put("chat", chat)
                    .put("username", username).put("text", getShownText()).put("words", words).put("state", state.ordinal()).put("percent", percent);
        }

        private static Post read(JSONObject json) {
            return new Post(json.optLong("dialog"), json.optLong("topic"), json.optInt("id"), json.optInt("date"), json.optString("chat"),
                    json.optString("username"), json.optString("text"), json.optString("words"), State.values()[Math.min(json.optInt("state"), State.values().length - 1)], json.optInt("percent", UNKNOWN));
        }
    }

    private static final Map<Integer, List<Post>> found = new HashMap<>();
    private static final Map<Long, Map<Long, Integer>> read = new HashMap<>();

    private WatchPosts() {
    }

    private static SharedPreferences getPreferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("nekowatch", Context.MODE_PRIVATE);
    }

    /** The newest ones first. */
    static List<Post> get(int watchId) {
        var posts = found.get(watchId);
        if (posts == null) {
            posts = new ArrayList<>();
            try {
                var array = new JSONArray(getPreferences().getString("found_" + watchId, "[]"));
                for (int i = 0; i < array.length(); i++) {
                    posts.add(Post.read(array.getJSONObject(i)));
                }
            } catch (JSONException e) {
                FileLog.e(e);
            }
            found.put(watchId, posts);
        }
        return posts;
    }

    static void add(int watchId, List<Post> fresh) {
        var posts = get(watchId);
        posts.addAll(fresh);
        posts.sort((a, b) -> Integer.compare(b.date, a.date));
        while (posts.size() > MAX_POSTS) {
            // first the ones that the user does not need
            int last = posts.size() - 1;
            for (int i = last; i >= 0; i--) {
                if (posts.get(i).state == State.REJECTED) {
                    last = i;
                    break;
                }
            }
            posts.remove(last);
        }
        var array = new JSONArray();
        try {
            for (var post : posts) {
                array.put(post.write());
            }
        } catch (JSONException e) {
            FileLog.e(e);
            return;
        }
        getPreferences().edit().putString("found_" + watchId, array.toString()).apply();
    }

    static void clear(int watchId) {
        found.remove(watchId);
        getPreferences().edit().remove("found_" + watchId).apply();
    }

    private static Map<Long, Integer> getRead(long user) {
        var ids = read.get(user);
        if (ids == null) {
            ids = new HashMap<>();
            try {
                var json = new JSONObject(getPreferences().getString("read_" + user, "{}"));
                for (var keys = json.keys(); keys.hasNext(); ) {
                    var key = keys.next();
                    ids.put(Long.parseLong(key), json.getInt(key));
                }
            } catch (JSONException | NumberFormatException e) {
                FileLog.e(e);
            }
            read.put(user, ids);
        }
        return ids;
    }

    /** The newest message of the chat that the subscriptions have seen, 0 if none. */
    static int getReadId(long user, long dialogId) {
        var id = getRead(user).get(dialogId);
        return id == null ? 0 : id;
    }

    /** Is kept in memory until {@link #saveRead}. */
    static void setReadId(long user, long dialogId, int id) {
        getRead(user).merge(dialogId, id, Math::max);
    }

    static void saveRead(long user) {
        getPreferences().edit().putString("read_" + user, new JSONObject(toKeys(getRead(user))).toString()).apply();
    }

    private static Map<String, Integer> toKeys(Map<Long, Integer> ids) {
        var keys = new HashMap<String, Integer>();
        for (var id : ids.entrySet()) {
            keys.put(String.valueOf(id.getKey()), id.getValue());
        }
        return keys;
    }

    static void forgetUser(long user) {
        read.remove(user);
        getPreferences().edit().remove("read_" + user).apply();
    }
}
