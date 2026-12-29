package tw.nekomimi.nekogram.picker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * The chats of the share window and what is shown of them. The window finds a chat by its place a moment after the finger
 * has left the screen, so a shown chat must stay where it is: what is loaded later comes only after the others.
 * Without Android, so that it can be tested.
 */
final class ShareChats<T> {

    private final ToLongFunction<T> getId;
    private LinkedHashMap<Long, T> all = new LinkedHashMap<>();
    // by the search of the window: which folder they are in is known only when they are loaded
    private final HashSet<Long> found = new HashSet<>();

    ShareChats(ToLongFunction<T> getId) {
        this.getId = getId;
    }

    int size() {
        return all.size();
    }

    /**
     * What to show in a folder that has just been opened. The chosen chats of other folders stand first:
     * the message is sent to them too.
     *
     * @param shown what is shown now
     */
    List<T> open(List<T> shown, Predicate<T> inFolder, Predicate<T> chosen) {
        learn(shown);
        var now = new ArrayList<T>();
        var inside = new ArrayList<T>();
        for (T chat : all.values()) {
            if (inFolder.test(chat)) {
                inside.add(chat);
            } else if (chosen.test(chat)) {
                now.add(chat);
            }
        }
        now.addAll(inside);
        return now;
    }

    /** The shown chats, and after them those of the folder that have been loaded since then. */
    List<T> add(List<T> shown, List<T> loaded, Predicate<T> inFolder) {
        learn(shown);
        var now = new ArrayList<>(shown);
        var ids = new HashSet<Long>();
        for (T chat : shown) {
            ids.add(getId.applyAsLong(chat));
        }
        for (T chat : loaded) {
            long id = getId.applyAsLong(chat);
            boolean isNew = all.putIfAbsent(id, chat) == null;
            if ((found.remove(id) || isNew) && !ids.contains(id) && inFolder.test(chat)) {
                now.add(all.get(id));
            }
        }
        return now;
    }

    /** The window itself puts a chat that has been found right after the first one. */
    private void learn(List<T> shown) {
        var fresh = new LinkedHashMap<Long, T>();
        for (T chat : shown) {
            long id = getId.applyAsLong(chat);
            if (!all.containsKey(id)) {
                fresh.put(id, chat);
            }
        }
        if (fresh.isEmpty()) {
            return;
        }
        if (!all.isEmpty()) {
            found.addAll(fresh.keySet());
        }
        var now = new LinkedHashMap<Long, T>();
        for (var entry : all.entrySet()) {
            now.put(entry.getKey(), entry.getValue());
            now.putAll(fresh);
        }
        now.putAll(fresh);
        all = now;
    }
}
