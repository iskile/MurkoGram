package tw.nekomimi.nekogram.picker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** What a list to choose chats from shows. Without Android, so that it can be tested. */
final class ChatRows {

    private ChatRows() {
    }

    /** The chats that are listed already keep their places while others are loaded: a row must not leave from under a finger. */
    static ArrayList<ChatRow> merge(List<ChatRow> shown, Collection<ChatRow> now) {
        var left = new LinkedHashMap<Long, ChatRow>();
        for (var row : now) {
            left.put(row.id(), row);
        }
        var merged = new ArrayList<ChatRow>(left.size());
        for (var row : shown) {
            var fresh = left.remove(row.id());
            if (fresh != null) {
                merged.add(fresh);
            }
        }
        merged.addAll(left.values());
        return merged;
    }

    /**
     * @param first the chats that were chosen when the list was opened: they stand first and are not hidden as read ones
     * @param query looks through all the chats, whatever the folder is and read ones too; empty for no search
     */
    static ArrayList<ChatRow> select(List<ChatRow> rows, Set<Long> first, Predicate<ChatRow> inFolder, boolean onlyUnread, String query) {
        boolean search = !query.trim().isEmpty();
        var top = new ArrayList<ChatRow>();
        var others = new ArrayList<ChatRow>();
        for (var row : rows) {
            boolean chosen = first.contains(row.id());
            if (search ? row.matches(query) : inFolder.test(row) && (chosen || !onlyUnread || row.unread())) {
                (chosen ? top : others).add(row);
            }
        }
        top.addAll(others);
        return top;
    }

    /**
     * The list after something has changed in the chats. What is shown stays where it is, also a chat that has been read since
     * then, and the new rows come after it.
     *
     * @param selected what {@link #select} says now
     */
    static ArrayList<ChatRow> keep(List<ChatRow> shown, List<ChatRow> rows, List<ChatRow> selected) {
        var known = new HashMap<Long, ChatRow>();
        for (var row : rows) {
            known.put(row.id(), row);
        }
        var kept = new LinkedHashMap<Long, ChatRow>();
        for (var row : shown) {
            var fresh = known.get(row.id());
            if (fresh != null) {
                kept.put(row.id(), fresh);
            }
        }
        for (var row : selected) {
            kept.putIfAbsent(row.id(), row);
        }
        return new ArrayList<>(kept.values());
    }

    static boolean areAllChosen(List<ChatRow> rows, Set<Long> chosen) {
        for (var row : rows) {
            if (!chosen.contains(row.id())) {
                return false;
            }
        }
        return !rows.isEmpty();
    }

    /** Chooses all of them, or none when all are chosen already. The other chosen chats are left as they are. */
    static void toggleAll(List<ChatRow> rows, Set<Long> chosen) {
        boolean all = areAllChosen(rows, chosen);
        for (var row : rows) {
            if (all) {
                chosen.remove(row.id());
            } else {
                chosen.add(row.id());
            }
        }
    }
}
