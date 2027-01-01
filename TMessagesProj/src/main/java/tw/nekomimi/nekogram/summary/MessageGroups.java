package tw.nekomimi.nekogram.summary;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;

/**
 * More messages than one request holds: they are read in groups at the same time, every group gives notes, and the
 * answer is written from the notes. The messages keep their numbers, so the answer has the same links as always.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (MessageGroupsTest).
 */
public final class MessageGroups {

    /** What a prompt is for. */
    enum Stage {
        /** All the messages are in one request. */
        WHOLE,
        /** A part of them, for notes. */
        GROUP,
        /** The notes about all the parts. */
        NOTES
    }

    public static final int MAX = 4;

    static final String ABOUT_GROUP = "The other parts are read by others at the same time, and then all the notes are put together by somebody who does not see the messages. "
            + "So leave out nothing that matters there, and do not judge from your part how everything has begun or ended. "
            + "If something has to be counted, count it in your part for every day and write what you have counted: the parts are added up later. Say then what was already going on when your part begins and what still goes on when it ends, so that it is not counted twice. ";
    static final String ABOUT_NOTES = "There are too many messages for one request, so the input holds notes about them: each part of the messages, one after another in time, was read by another assistant, "
            + "and a line \"=== Notes 1 of 3, from ... to ... ===\" begins the notes about each. In curly brackets are the numbers of the messages. "
            + "Write as if you had read the messages yourself, in whole and clear sentences and not in the short form of the notes, and never mention the notes, the parts or the assistants. If a part has not been read, conclude nothing about its time. "
            + "What goes on in the next part is one thing and told once; when the notes differ, the later message is the newer one. What was counted in the parts is added up, but what goes on from one part to the next is counted once. ";

    static final String LINKS_OF_GROUP = "Write one matter in one line, and end every line with the numbers of the messages that say just this, copied from the input in their curly brackets, like {12} or {12} {15}: "
            + "ten at most, the one that tells the most first. The answer gets its links from them.\n";
    static final String LINKS_OF_NOTES = "End every line with the numbers that the notes give for what it tells, in curly brackets as there, like {12} or {12} {15}: "
            + "ten at most, the one that tells the most first, and never a number that belongs to something else. The user sees them as links; do not mention them otherwise.\n";

    private static final String REPLY = " (reply to )";
    // the size of a message is an estimate: if a group comes out too long, all of them become smaller by so much
    private static final double SMALLER = 1.07;
    // of the characters, the titles and the days are not counted in the volume
    private static final double MAX_OVER = 1.2;
    // about one request: only its text tells whether it is enough
    private static final double MAX_CLOSE = 1.3;
    private static final int MAX_NOTES_CHARS = 16000;
    private static final int MIN_NOTES_CHARS = 500;

    private record Placed(int chat, SummaryPrompt.Entry entry, double size) {
    }

    private MessageGroups() {
    }

    /**
     * Divides the messages of all the chats by time, into as few groups as hold them.
     *
     * @param limits  of one request
     * @param popular whether popular messages are marked, see {@link PopularPosts}; there is only one chat then
     * @return the oldest group first, empty if one request is enough
     */
    static List<SummaryPrompt.Result> split(List<SummaryPrompt.Chat> chats, TimeZone timeZone, SummaryPrompt.Limits limits, int maxGroups, boolean popular) {
        if (maxGroups < 2) {
            return Collections.emptyList();
        }
        SummaryPrompt.setNumbers(chats);
        var placed = place(chats, limits, SummaryPrompt.LONG_MESSAGE_CHARS);
        if (getSize(placed) > MAX_CLOSE) {
            // rather shorter messages than fewer of them
            var shorter = place(chats, limits, SummaryPrompt.MAX_MESSAGE_CHARS);
            if (getSize(placed) > maxGroups || getSize(shorter) <= MAX_CLOSE) {
                placed = shorter;
            }
        }
        double size = getSize(placed);
        if (size <= MAX_CLOSE) {
            var whole = SummaryPrompt.buildAll(chats, timeZone, limits);
            // with a limit in tokens every chat has got all the characters
            if (whole.isEmpty() || whole.size() == 1 && !whole.get(0).truncated && (limits.maxTokens() <= 0 || !SummaryPrompt.build(chats, timeZone, limits.maxChars()).truncated)) {
                return Collections.emptyList();
            }
        }
        int first = 0;
        for (double times = 1; ; times *= SMALLER) {
            while (size * times > maxGroups && first < placed.size() - 1) {
                // the newest ones are kept
                size -= placed.get(first++).size();
            }
            var groups = divide(chats, placed.subList(first, placed.size()), size, Math.max(2, Math.min(maxGroups, (int) Math.ceil(size * times))), timeZone, limits, popular);
            if (groups != null) {
                return groups;
            }
        }
    }

    /** @return null if a group is too long: what does not fit would be missing in the middle of the messages */
    private static List<SummaryPrompt.Result> divide(List<SummaryPrompt.Chat> chats, List<Placed> placed, double size, int count, TimeZone timeZone, SummaryPrompt.Limits limits, boolean popular) {
        if (popular) {
            var entries = new ArrayList<SummaryPrompt.Entry>();
            for (var one : placed) {
                entries.add(one.entry);
            }
            PopularPosts.mark(entries, chats.get(0).type);
        }
        var groups = new ArrayList<SummaryPrompt.Result>();
        int from = 0;
        for (int i = 1; i <= count && from < placed.size(); i++) {
            int to = i == count ? placed.size() : getEnd(placed, from, size * i / count, size / count / 12);
            var group = build(chats, placed.subList(from, to), timeZone, limits);
            if (group.messages > 1 && (group.truncated || group.text.length() > limits.maxChars() * MAX_OVER
                    || limits.maxTokens() > 0 && SummaryPrompt.estimateTokens(group.text) > limits.maxTokens())) {
                return null;
            }
            groups.add(group);
            from = to;
        }
        return groups;
    }

    private static List<Placed> place(List<SummaryPrompt.Chat> chats, SummaryPrompt.Limits limits, int maxMessageChars) {
        var placed = new ArrayList<Placed>();
        for (int i = 0; i < chats.size(); i++) {
            var chat = chats.get(i);
            for (var entry : chat.entries) {
                // the posts of a channel have no name in the prompt
                var sender = "channel".equals(chat.type) && Objects.equals(entry.sender, chat.title) ? "" : entry.getSender();
                int chars = Math.min(entry.body.length(), entry.context || entry.aside ? SummaryPrompt.CONTEXT_CHARS : maxMessageChars);
                // the name of who is replied to is about as long as that of who writes
                var line = sender + (entry.replyToId != 0 ? REPLY + sender : "") + entry.body.substring(0, chars);
                double size = SummaryPrompt.getSize(line, false) / limits.maxChars();
                if (limits.maxTokens() > 0) {
                    size = Math.max(size, SummaryPrompt.getSize(line, true) / limits.maxTokens());
                }
                placed.add(new Placed(i, entry, size));
            }
        }
        // the numbers of messages tell their order in one chat only
        Collections.sort(placed, (a, b) -> a.entry.date != b.entry.date ? Integer.compare(a.entry.date, b.entry.date) : Integer.compare(a.entry.id, b.entry.id));
        return placed;
    }

    private static double getSize(List<Placed> placed) {
        double size = 0;
        for (var one : placed) {
            size += one.size;
        }
        return size;
    }

    /** Where a group ends: at the longest pause near its size, a conversation is rather not torn in two. */
    private static int getEnd(List<Placed> placed, int from, double end, double near) {
        double size = getSize(placed.subList(0, from));
        int best = from + 1;
        int longest = -1;
        for (int i = from; i + 1 < placed.size(); i++) {
            size += placed.get(i).size;
            if (size > end + near && longest >= 0) {
                break;
            }
            int pause = placed.get(i + 1).entry.date - placed.get(i).entry.date;
            if (size < end - near || pause > longest) {
                best = i + 1;
                longest = size < end - near ? -1 : pause;
            }
        }
        return best;
    }

    private static SummaryPrompt.Result build(List<SummaryPrompt.Chat> chats, List<Placed> placed, TimeZone timeZone, SummaryPrompt.Limits limits) {
        var parts = new ArrayList<SummaryPrompt.Chat>();
        var posts = new HashSet<SummaryPrompt.Entry>();
        for (int i = 0; i < chats.size(); i++) {
            var entries = new ArrayList<SummaryPrompt.Entry>();
            for (var one : placed) {
                if (one.chat == i) {
                    entries.add(one.entry);
                }
            }
            var chat = chats.get(i);
            if (!entries.isEmpty()) {
                var missing = getMissingPosts(chat, entries);
                posts.addAll(missing);
                entries.addAll(missing);
                parts.add(new SummaryPrompt.Chat(chat, entries));
            }
        }
        var result = SummaryPrompt.build(parts, timeZone, limits.maxChars());
        if (limits.maxTokens() > 0 && SummaryPrompt.estimateTokens(result.text) > limits.maxTokens()) {
            // rather shorter messages than fewer of them
            result = SummaryPrompt.build(parts, timeZone, limits.maxChars(), SummaryPrompt.MIN_CHAT_CHARS);
        }
        // they belong to the group of their time
        result.included.removeAll(posts);
        result.messages = result.included.size();
        return result;
    }

    /** The posts of a channel that the comments of a group are about, but that are from the time of an earlier group. */
    private static Set<SummaryPrompt.Entry> getMissingPosts(SummaryPrompt.Chat chat, List<SummaryPrompt.Entry> entries) {
        var posts = new HashMap<Integer, SummaryPrompt.Entry>();
        for (var entry : chat.entries) {
            if (entry.context) {
                posts.put(entry.id, entry);
            }
        }
        var missing = new LinkedHashSet<SummaryPrompt.Entry>();
        for (var entry : entries) {
            var post = posts.get(entry.replyToId);
            if (post != null) {
                missing.add(post);
            }
        }
        for (var entry : entries) {
            missing.remove(entry);
        }
        return missing;
    }

    /** What the answer is about: all the messages that the groups have read. */
    static SummaryPrompt.Result join(List<SummaryPrompt.Result> groups) {
        var all = new SummaryPrompt.Result();
        all.text = "";
        for (var group : groups) {
            all.chats = Math.max(all.chats, group.chats);
            all.messages += group.messages;
            all.truncated |= group.truncated;
            all.included.addAll(group.included);
        }
        return all;
    }

    /** The numbers of the messages that the notes name: any other number in the answer is a mistake. */
    static Set<Integer> getNumbers(List<SummaryPrompt.Result> groups, List<String> notes) {
        var numbers = new HashSet<Integer>();
        for (int i = 0; i < groups.size(); i++) {
            if (notes.get(i) != null) {
                var named = MessageMarks.find(notes.get(i));
                for (var entry : groups.get(i).included) {
                    if (named.contains(entry.number)) {
                        numbers.add(entry.number);
                    }
                }
            }
        }
        return numbers;
    }

    /** From when to when nobody has read the messages, in pairs. */
    static List<int[]> getMissing(List<SummaryPrompt.Result> groups, List<String> notes) {
        var missing = new ArrayList<int[]>();
        int[] last = null;
        for (int i = 0; i < groups.size(); i++) {
            if (notes.get(i) != null) {
                last = null;
                continue;
            }
            if (last == null) {
                last = new int[]{Integer.MAX_VALUE, 0};
                missing.add(last);
            }
            for (var entry : groups.get(i).included) {
                last[0] = Math.min(last[0], entry.date);
                last[1] = Math.max(last[1], entry.date);
            }
        }
        return missing;
    }

    /**
     * @param notes     of every group, null if it could not be read
     * @param maxTokens that they may take together, 0 without a limit
     */
    static String write(List<SummaryPrompt.Result> groups, List<String> notes, TimeZone timeZone, int maxTokens) {
        int maxChars = MAX_NOTES_CHARS;
        var text = writeAll(groups, notes, timeZone, maxChars);
        for (int tokens; maxTokens > 0 && maxChars > MIN_NOTES_CHARS && (tokens = SummaryPrompt.estimateTokens(text)) > maxTokens; ) {
            int longest = 0;
            for (var note : notes) {
                longest = Math.max(longest, note == null ? 0 : note.length());
            }
            maxChars = Math.max(MIN_NOTES_CHARS, (int) (Math.min(maxChars, longest) * Math.min(0.9, (double) maxTokens / tokens)));
            text = writeAll(groups, notes, timeZone, maxChars);
        }
        return text;
    }

    private static String writeAll(List<SummaryPrompt.Result> groups, List<String> notes, TimeZone timeZone, int maxChars) {
        var format = new SimpleDateFormat(AiPrompts.DAY_FORMAT + " HH:mm", Locale.US);
        format.setTimeZone(timeZone);
        var text = new StringBuilder();
        for (int i = 0; i < groups.size(); i++) {
            int from = Integer.MAX_VALUE;
            int to = 0;
            for (var entry : groups.get(i).included) {
                from = Math.min(from, entry.date);
                to = Math.max(to, entry.date);
            }
            text.append("=== Notes ").append(i + 1).append(" of ").append(groups.size()).append(", from ").append(format.format(new Date(from * 1000L)))
                    .append(" to ").append(format.format(new Date(to * 1000L))).append(" ===\n");
            var note = notes.get(i);
            if (note == null) {
                text.append("(This part has not been read.)\n");
            } else if (AiPrompts.isNoAnswer(note)) {
                text.append("(Nothing about it in this part.)\n");
            } else {
                // a line of a message cannot look like the end of the notes
                note = SummaryPrompt.withoutHeadings(AiPrompts.withoutNoAnswer(note));
                text.append(SummaryPrompt.shorten(note, maxChars)).append('\n');
            }
        }
        return text.append("=== End of the notes ===\n").toString();
    }
}
