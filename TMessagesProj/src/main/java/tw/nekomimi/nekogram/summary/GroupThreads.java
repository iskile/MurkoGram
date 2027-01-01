package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which messages of a group belong to one that a search has found: the answers to "who knows a good dentist" mostly have
 * none of its words.
 */
final class GroupThreads {

    /** @param replyToId 0 if it is no reply, also for a message that only belongs to a topic */
    record Line(int id, int replyToId, long topicId, int date) {
    }

    // those who answer without a reply do it soon, and right under the question
    private static final int MAX_NEXT = 12;
    private static final int NEXT_SECONDS = 60 * 60;
    private static final int MAX_BEFORE = 2;
    private static final int BEFORE_SECONDS = 10 * 60;

    private GroupThreads() {
    }

    /**
     * @param lines the messages around it, in any order
     * @param max   how many messages there may be, with the found one
     * @return the ids, the oldest first; none if the found one is not there
     */
    static List<Integer> getIds(int foundId, List<Line> lines, int max) {
        var sorted = new ArrayList<>(lines);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.id, b.id));
        var byId = new HashMap<Integer, Line>();
        for (var line : sorted) {
            byId.put(line.id, line);
        }
        var found = byId.get(foundId);
        if (found == null) {
            return Collections.emptyList();
        }
        // what it answers to comes first: without the question an advice says nothing
        var kept = new ArrayList<Integer>();
        kept.add(foundId);
        var first = found;
        while (first.replyToId != 0 && byId.containsKey(first.replyToId) && !kept.contains(first.replyToId)) {
            first = byId.get(first.replyToId);
            kept.add(first.id);
        }
        Set<Integer> thread = new HashSet<>(kept);
        for (var line : sorted) {
            // the oldest first, so an answer to an answer is found too
            if (line.replyToId != 0 && thread.contains(line.replyToId) && thread.add(line.id)) {
                kept.add(line.id);
            }
        }
        addNext(first, sorted, thread, kept);
        if (found != first) {
            addNext(found, sorted, thread, kept);
        }
        addBefore(first, sorted, thread, kept);
        var ids = new ArrayList<>(kept.subList(0, Math.min(max, kept.size())));
        Collections.sort(ids);
        return ids;
    }

    /** A reply to something else belongs to another talk. */
    private static boolean canBelong(Line line, Line to, Set<Integer> thread) {
        return line.topicId == to.topicId && line.replyToId == 0 && !thread.contains(line.id);
    }

    private static void addNext(Line to, List<Line> sorted, Set<Integer> thread, List<Integer> kept) {
        int next = 0;
        for (var line : sorted) {
            if (line.id > to.id && line.date - to.date <= NEXT_SECONDS && next < MAX_NEXT && canBelong(line, to, thread)) {
                thread.add(line.id);
                kept.add(line.id);
                next++;
            }
        }
    }

    /** A question is often written in two messages. */
    private static void addBefore(Line to, List<Line> sorted, Set<Integer> thread, List<Integer> kept) {
        int before = 0;
        for (int i = sorted.size() - 1; i >= 0 && before < MAX_BEFORE; i--) {
            var line = sorted.get(i);
            if (line.id < to.id && to.date - line.date <= BEFORE_SECONDS && canBelong(line, to, thread)) {
                thread.add(line.id);
                kept.add(line.id);
                before++;
            }
        }
    }
}
