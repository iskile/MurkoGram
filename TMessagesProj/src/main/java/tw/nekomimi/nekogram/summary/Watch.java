package tw.nekomimi.nekogram.summary;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * A subscription to posts about something: what to look for, where, and how to tell about it, see {@link Watcher}.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (WatchTest).
 */
public final class Watch {

    /** Which of the own chats are read. */
    public static final int OWN_ALL = 0;
    public static final int OWN_CHANNELS = 1;
    public static final int OWN_CHOSEN = 2;
    /** Only {@link #channels}. */
    public static final int OWN_NONE = 3;

    /** The connection is kept all the time. */
    public static final int INSTANT = 0;
    public static final int DEFAULT_MINUTES = 30;
    public static final int DEFAULT_SURE = 50;

    private static final int MAX_NAME = 64;
    private static final int MAX_GROUPS = 6;
    private static final int MAX_VARIANTS = 60;
    private static final int MAX_VARIANT_CHARS = 80;

    /** A public channel that the user has not joined. */
    public record Channel(long id, long hash, String username, String title) {
        public long getDialogId() {
            return -id;
        }
    }

    public final int id;
    /** The id of the user whose chats these are. */
    public final long user;
    public String name = "";
    public boolean on;
    /** What the user wants to know about, in their words. */
    public String interest = "";
    /** At least one of every group has to be in a post, see {@link WordRule}. */
    public final List<List<String>> words = new ArrayList<>();
    /** None of them may be in a post. */
    public final List<String> without = new ArrayList<>();
    /** Names of the place that the user wants to know about. */
    public final List<String> places = new ArrayList<>();
    /** Names of other places: a post about them in a {@link #local} chat does not count. */
    public final List<String> otherPlaces = new ArrayList<>();
    /** Parts of the name of a file, one of them has to be in it. */
    public final List<String> files = new ArrayList<>();
    public int own = OWN_ALL;
    public final LinkedHashSet<Long> chats = new LinkedHashSet<>();
    /** The only topic of a chosen forum that is read. */
    public final LinkedHashMap<Long, Long> topics = new LinkedHashMap<>();
    /** The chats about this place: a post there does not need to name it. */
    public final LinkedHashSet<Long> local = new LinkedHashSet<>();
    public final List<Channel> channels = new ArrayList<>();
    /** How often the chats are checked while the app is closed, or {@link #INSTANT}. */
    public int minutes = DEFAULT_MINUTES;
    /** A model reads what the words have found. */
    public boolean ai;
    /** With fast decisions: a post counts if they are so sure of it, in percent. */
    public int sure = DEFAULT_SURE;
    /** In seconds: older posts do not count. */
    public int since;
    /** In milliseconds, the last check in the background. */
    public long checked;

    private Rules rules;

    public Watch(int id, long user) {
        this.id = id;
        this.user = user;
    }

    /** The words are ready to look for. */
    private static final class Rules {
        final List<List<WordRule>> words = new ArrayList<>();
        final List<WordRule> without;
        final List<WordRule> places;
        final List<WordRule> otherPlaces;
        final List<String> files = new ArrayList<>();

        Rules(Watch watch) {
            for (var group : watch.words) {
                var rules = WordRule.of(group);
                if (!rules.isEmpty()) {
                    words.add(rules);
                }
            }
            without = WordRule.of(watch.without);
            places = WordRule.of(watch.places);
            otherPlaces = WordRule.of(watch.otherPlaces);
            for (var file : watch.files) {
                var mask = WordRule.normalize(file.replace("\"", "").trim()).replaceAll("[\\s_-]+", "*");
                if (!mask.replace("*", "").isEmpty()) {
                    files.add("*" + mask + "*");
                }
            }
        }
    }

    public enum Verdict {
        FOUND, NO_WORDS, NO_FILE, EXCLUDED, NO_PLACE, OTHER_PLACE
    }

    /** @param words what has been found in the post, or what speaks against it */
    public record Match(Verdict verdict, String words) {
        public boolean isFound() {
            return verdict == Verdict.FOUND;
        }

        /** The post is about it, and still it does not count. */
        public boolean isRejected() {
            return verdict == Verdict.EXCLUDED || verdict == Verdict.NO_PLACE || verdict == Verdict.OTHER_PLACE;
        }
    }

    /** After a change of the words. */
    public void onRulesChanged() {
        rules = null;
    }

    private Rules getRules() {
        if (rules == null) {
            rules = new Rules(this);
        }
        return rules;
    }

    /** This chat and no other, it does not matter how it is read. */
    public boolean isAboutOnly(long dialogId, long topicId) {
        if (own == OWN_CHOSEN) {
            Long topic = topics.get(dialogId);
            return channels.isEmpty() && chats.size() == 1 && chats.contains(dialogId) && (topic == null ? 0 : topic) == topicId;
        }
        return own == OWN_NONE && channels.size() == 1 && channels.get(0).getDialogId() == dialogId;
    }

    /** The hashtag that a link in a message stands for, "#tag@channel" as well; null if it is no hashtag. */
    public static String getTag(String link) {
        String tag = link.replaceFirst("@.*$", "").trim();
        return tag.length() <= MAX_VARIANT_CHARS && WordRule.isTag(tag) ? tag : null;
    }

    /** All the posts with this hashtag fit. */
    public boolean isAboutTag(String tag) {
        return words.size() == 1 && WordRule.of(words.get(0)).stream().anyMatch(rule -> rule.isSameTag(tag)) && without.isEmpty() && places.isEmpty() && files.isEmpty();
    }

    /** All the posts with this hashtag fit, and no others. */
    public boolean isAboutOnlyTag(String tag) {
        return isAboutTag(tag) && words.get(0).size() == 1;
    }

    /** There is something to look for. */
    public boolean hasRules() {
        var rules = getRules();
        return !rules.words.isEmpty() || !rules.files.isEmpty() || !rules.places.isEmpty();
    }

    /** @param file the name of the file in the post, empty if there is none */
    public Match match(String post, String file, boolean isLocal) {
        var rules = getRules();
        var hits = new LinkedHashSet<String>();
        if (!hasRules()) {
            return new Match(Verdict.NO_WORDS, "");
        }
        if (!rules.files.isEmpty()) {
            String name = WordRule.normalize(file);
            if (name.isEmpty() || rules.files.stream().noneMatch(mask -> WordRule.matchesMask(mask, name))) {
                return new Match(Verdict.NO_FILE, "");
            }
            hits.add(file);
        }
        var text = new WordRule.Text(post + "\n" + file);
        for (var group : rules.words) {
            var hit = WordRule.find(group, text);
            if (hit == null) {
                return new Match(Verdict.NO_WORDS, "");
            }
            hits.add(hit);
        }
        var excluded = WordRule.find(rules.without, text);
        if (excluded != null) {
            return new Match(Verdict.EXCLUDED, excluded);
        }
        if (!rules.places.isEmpty()) {
            var place = WordRule.find(rules.places, text);
            if (place != null) {
                hits.add(place);
            } else {
                var other = WordRule.find(rules.otherPlaces, isLocal ? text.withoutOrigins() : text);
                // in a chat about the place a model understands better which of the two it is about
                if (other != null && !(isLocal && ai)) {
                    return new Match(Verdict.OTHER_PLACE, other);
                }
                if (!isLocal) {
                    return new Match(Verdict.NO_PLACE, "");
                }
            }
        }
        return new Match(Verdict.FOUND, String.join(", ", hits));
    }

    public boolean isInstant() {
        return minutes == INSTANT;
    }

    public void setName(String text) {
        name = text.length() > MAX_NAME ? text.substring(0, MAX_NAME).trim() : text;
    }

    public Channel findChannel(long dialogId) {
        for (var channel : channels) {
            if (channel.getDialogId() == dialogId) {
                return channel;
            }
        }
        return null;
    }

    // --- the words as the user edits them ---

    /** Separated by commas or line breaks; a comma in quotes does not count. */
    public static List<String> parseList(String text) {
        var list = new LinkedHashSet<String>();
        var one = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i <= text.length(); i++) {
            char c = i == text.length() ? '\n' : text.charAt(i);
            if ("\"“”„«»".indexOf(c) >= 0) {
                // inside of a word it is an apostrophe or inches: м"ясо, 14"
                quoted = !quoted && one.toString().trim().isEmpty();
                one.append('"');
            } else if (c == '\n' || c == '\r' || (c == ',' || c == ';') && !quoted) {
                quoted = false;
                var value = one.toString().trim();
                one.setLength(0);
                if (!value.replaceAll("[^\\p{L}\\p{N}]", "").isEmpty() && value.length() <= MAX_VARIANT_CHARS && list.size() < MAX_VARIANTS) {
                    list.add(value);
                }
            } else {
                one.append(c);
            }
        }
        return new ArrayList<>(list);
    }

    /** Every line is a group. */
    public static List<List<String>> parseGroups(String text) {
        var groups = new ArrayList<List<String>>();
        for (var line : text.split("\n")) {
            var group = parseList(line);
            if (!group.isEmpty() && groups.size() < MAX_GROUPS) {
                groups.add(group);
            }
        }
        return groups;
    }

    public static String joinGroups(List<List<String>> groups) {
        var lines = new ArrayList<String>();
        for (var group : groups) {
            lines.add(String.join(", ", group));
        }
        return String.join("\n", lines);
    }

    public static void set(List<String> list, Collection<String> values) {
        var copy = new ArrayList<>(values);
        list.clear();
        list.addAll(copy);
    }

    // --- the settings ---

    static int nextId(List<Watch> watches) {
        int id = 0;
        for (var watch : watches) {
            id = Math.max(id, watch.id);
        }
        return id + 1;
    }

    public static String write(List<Watch> watches) {
        var array = new JSONArray();
        try {
            for (var watch : watches) {
                var groups = new JSONArray();
                for (var group : watch.words) {
                    groups.put(new JSONArray(group));
                }
                var topics = new JSONObject();
                for (var topic : watch.topics.entrySet()) {
                    topics.put(String.valueOf(topic.getKey()), topic.getValue());
                }
                var channels = new JSONArray();
                for (var channel : watch.channels) {
                    channels.put(new JSONObject().put("id", channel.id).put("hash", channel.hash).put("username", channel.username).put("title", channel.title));
                }
                array.put(new JSONObject()
                        .put("id", watch.id)
                        .put("user", watch.user)
                        .put("name", watch.name)
                        .put("on", watch.on)
                        .put("interest", watch.interest)
                        .put("words", groups)
                        .put("without", new JSONArray(watch.without))
                        .put("places", new JSONArray(watch.places))
                        .put("otherPlaces", new JSONArray(watch.otherPlaces))
                        .put("files", new JSONArray(watch.files))
                        .put("own", watch.own)
                        .put("chats", new JSONArray(watch.chats))
                        .put("topics", topics)
                        .put("local", new JSONArray(watch.local))
                        .put("channels", channels)
                        .put("minutes", watch.minutes)
                        .put("ai", watch.ai)
                        .put("sure", watch.sure)
                        .put("since", watch.since)
                        .put("checked", watch.checked));
            }
        } catch (JSONException e) {
            // only for numbers that are not finite
            throw new IllegalStateException(e);
        }
        return array.toString();
    }

    /** What cannot be read is left out. */
    public static ArrayList<Watch> read(String text) {
        var watches = new ArrayList<Watch>();
        if (text == null || text.isEmpty()) {
            return watches;
        }
        JSONArray array;
        try {
            array = new JSONArray(text);
        } catch (JSONException e) {
            return watches;
        }
        for (int i = 0; i < array.length(); i++) {
            var json = array.optJSONObject(i);
            if (json == null || json.optInt("id") <= 0 || json.optLong("user") == 0) {
                continue;
            }
            var watch = new Watch(json.optInt("id"), json.optLong("user"));
            watch.name = json.optString("name");
            watch.on = json.optBoolean("on");
            watch.interest = json.optString("interest");
            var groups = json.optJSONArray("words");
            for (int j = 0; groups != null && j < groups.length(); j++) {
                var group = readList(groups.optJSONArray(j));
                if (!group.isEmpty()) {
                    watch.words.add(group);
                }
            }
            watch.without.addAll(readList(json.optJSONArray("without")));
            watch.places.addAll(readList(json.optJSONArray("places")));
            watch.otherPlaces.addAll(readList(json.optJSONArray("otherPlaces")));
            watch.files.addAll(readList(json.optJSONArray("files")));
            watch.own = Math.max(OWN_ALL, Math.min(OWN_NONE, json.optInt("own")));
            readIds(json.optJSONArray("chats"), watch.chats);
            readIds(json.optJSONArray("local"), watch.local);
            readTopics(json.optJSONObject("topics"), watch.topics);
            var channels = json.optJSONArray("channels");
            for (int j = 0; channels != null && j < channels.length(); j++) {
                var channel = channels.optJSONObject(j);
                if (channel != null && channel.optLong("id") != 0 && !channel.optString("username").isEmpty()) {
                    watch.channels.add(new Channel(channel.optLong("id"), channel.optLong("hash"), channel.optString("username"), channel.optString("title")));
                }
            }
            watch.minutes = Math.max(INSTANT, json.optInt("minutes", DEFAULT_MINUTES));
            watch.ai = json.optBoolean("ai");
            watch.sure = Math.max(1, Math.min(99, json.optInt("sure", DEFAULT_SURE)));
            watch.since = json.optInt("since");
            watch.checked = json.optLong("checked");
            watches.add(watch);
        }
        return watches;
    }

    private static List<String> readList(JSONArray array) {
        var list = new ArrayList<String>();
        for (int i = 0; array != null && i < array.length(); i++) {
            var value = array.optString(i);
            if (!value.isEmpty()) {
                list.add(value);
            }
        }
        return list;
    }

    private static void readIds(JSONArray array, Collection<Long> ids) {
        for (int i = 0; array != null && i < array.length(); i++) {
            if (array.optLong(i) != 0) {
                ids.add(array.optLong(i));
            }
        }
    }

    private static void readTopics(JSONObject json, Map<Long, Long> topics) {
        if (json == null) {
            return;
        }
        for (var keys = json.keys(); keys.hasNext(); ) {
            var key = keys.next();
            try {
                topics.put(Long.parseLong(key), json.optLong(key));
            } catch (NumberFormatException e) {
                // not written by the app
            }
        }
    }
}
