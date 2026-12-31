package tw.nekomimi.nekogram.summary;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What {@link Decisions} are asked by the other features, and what is made of the answers.
 * The question is for the instructions, the input for the text of strangers: nothing written by them may be in a question.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (DecisionPromptsTest).
 */
final class DecisionPrompts {

    private static final int MAX_QUESTION_CHARS = 1000;
    private static final int MAX_WORDS_CHARS = 300;
    private static final int MAX_ABOUT_CHARS = 700;

    /** Below this a message has nothing to do with the question. Low: what is left out by mistake cannot be answered from. */
    private static final double MIN_USEFUL = 0.2;
    // nobody knows
    static final double UNKNOWN = 0.5;
    /** An old post is there only for this subject, and none of them is needed as a chance find would be misleading. */
    private static final double MIN_SAME = 0.5;
    /** That many stay, whatever is thought of them. */
    static final int MIN_KEPT = 5;

    private DecisionPrompts() {
    }

    // --- posts of an alert ---

    /** With only the name of a file nobody could tell what a "yes" means. */
    static boolean canAsk(Watch watch) {
        return !watch.interest.isEmpty() || !watch.name.isEmpty() || !watch.words.isEmpty() || !watch.places.isEmpty();
    }

    static String wanted(Watch watch, boolean isLocal) {
        var question = new StringBuilder("The user wants to be told about new Telegram posts on this subject: ")
                .append(SummaryPrompt.singleLine(watch.interest.isEmpty() ? watch.name : watch.interest, MAX_QUESTION_CHARS)).append('\n');
        if (!watch.words.isEmpty()) {
            // the user can have changed them after the wish
            question.append("The words that the user looks for: ").append(SummaryPrompt.singleLine(Watch.joinGroups(watch.words), MAX_QUESTION_CHARS)).append('\n');
        }
        if (!watch.places.isEmpty()) {
            question.append("The place: ").append(SummaryPrompt.singleLine(String.join(", ", watch.places), MAX_WORDS_CHARS)).append('\n');
            if (isLocal) {
                question.append("The post is from a chat of this place, so it is about it if it names no other.\n");
            }
        }
        if (!watch.files.isEmpty()) {
            question.append("The user looks for a post with a file whose name has: ").append(SummaryPrompt.singleLine(String.join(", ", watch.files), MAX_WORDS_CHARS)).append(". This post has such a file.\n");
        }
        return question.append("The input is one post, found by the words. Does it tell about the subject now: an event, a warning, a message or an offer that the user asks for? ")
                .append("The answer is no if the words mean something else in it, if it is about another place, a joke, an advertisement or a memory, unless the user asks for these.").toString();
    }

    static String post(String chat, String text, String words) {
        return "Chat: " + SummaryPrompt.singleLine(chat, 64) + "\n" + WatchPlan.getExcerpt(text, words);
    }

    // --- messages for an answer ---

    /**
     * @param lookedFor what a model has made of the question: it knows the earlier questions too
     * @param about     the question is about one message, and the input begins with it
     * @param selected  the question is about a part of this message, and the part follows it
     */
    static String useful(String question, String lookedFor, boolean about, boolean selected) {
        var text = new StringBuilder(about ? "The user asks about the first message of the input: " : "The user asks about a Telegram chat or channels: ")
                .append(SummaryPrompt.singleLine(question, MAX_QUESTION_CHARS)).append('\n');
        if (selected) {
            text.append("The user has selected a part of the first message, it is given after it. Only this part matters.\n");
        }
        if (!lookedFor.isEmpty()) {
            text.append("What is looked for: ").append(clean(SummaryPrompt.singleLine(lookedFor, MAX_WORDS_CHARS))).append('\n');
        }
        return text.append(about ? "The second message of the input was found by words. Does it help to answer, or is it about the same subject?"
                : "The input is one message, found by words. Does it help to answer, or is it about the same subject?")
                .append(" The time of the message has been checked already.").toString();
    }

    /**
     * @param about    the message that the question is about, null if there is none
     * @param selected the part of it that the question is about, empty for all of it
     */
    static String found(String author, String date, String text, String about, String selected) {
        String message = clean(SummaryPrompt.singleLine(author, 64)) + ", " + date + ":\n" + clean(text);
        if (about == null) {
            return message;
        }
        return "=== The first message ===\n" + clean(shorten(about))
                + (selected.isEmpty() ? "" : "\n=== The selected part of it ===\n" + clean(shorten(selected)))
                + "\n=== The second message ===\n" + message;
    }

    private static String shorten(String text) {
        return text.length() > MAX_ABOUT_CHARS ? text.substring(0, MAX_ABOUT_CHARS) + "…" : text;
    }

    /** It cannot look like a heading of the input. */
    private static String clean(String text) {
        return SummaryPrompt.withoutHidden(text).replaceAll("={3,}", "=");
    }

    /**
     * The useful ones first. What is clearly about something else is left out, but never so much that nothing is left.
     *
     * @param probabilities of the first ones, NaN where there is no answer; the others have not been judged
     * @param count         of all of them, the best first as the search sees them
     * @param max           that many can be read
     * @return positions
     */
    static List<Integer> pick(double[] probabilities, int count, int max) {
        var sorted = new ArrayList<Integer>();
        for (int i = 0; i < Math.min(probabilities.length, count); i++) {
            sorted.add(i);
        }
        sorted.sort((a, b) -> Double.compare(get(probabilities, b), get(probabilities, a)));
        var picked = new ArrayList<Integer>();
        for (int i : sorted) {
            if (picked.size() < MIN_KEPT || get(probabilities, i) >= MIN_USEFUL) {
                picked.add(i);
            }
        }
        // they would have been read without the decisions
        for (int i = probabilities.length; i < Math.min(count, max); i++) {
            picked.add(i);
        }
        return new ArrayList<>(picked.subList(0, Math.min(Math.max(0, max), picked.size())));
    }

    /**
     * As above, but only some of them have been looked for, and the others are there by chance, see {@link FewerWords}:
     * these go last and are left out if they are not useful.
     *
     * @param own that many of the first ones have been looked for
     */
    static List<Integer> pick(double[] probabilities, int own, int count, int max) {
        if (own == 0) {
            return pick(probabilities, count, max);
        }
        var picked = pick(Arrays.copyOf(probabilities, Math.min(probabilities.length, own)), own, max);
        for (int i : pick(probabilities, count, count)) {
            if (i >= own && picked.size() < max && (i >= probabilities.length || get(probabilities, i) >= MIN_USEFUL)) {
                picked.add(i);
            }
        }
        return picked;
    }

    /** Whether an old post is about the same subject. */
    static boolean isSame(double probability) {
        return Double.isNaN(probability) || probability >= MIN_SAME;
    }

    static double get(double[] probabilities, int i) {
        return Double.isNaN(probabilities[i]) ? UNKNOWN : probabilities[i];
    }
}
