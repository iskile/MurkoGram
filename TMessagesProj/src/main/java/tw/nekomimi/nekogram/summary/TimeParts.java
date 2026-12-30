package tw.nekomimi.nekogram.summary;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.function.ToIntFunction;

import tw.nekomimi.nekogram.summary.SearchPlan.Range;

/**
 * Telegram gives only the newest posts that a search finds. News that goes on for days has many more of them, so its
 * time is searched in parts: then there is something from the beginning, from the end and from all that was between.
 * Plain Java without Android dependencies, so it is unit-tested on the JVM (TimePartsTest).
 */
final class TimeParts {

    static final int MAX_PARTS = 12;
    private static final int MAX_EARLIER = 3;
    private static final int MIN_PART = 15 * 60;
    private static final int DAY = 24 * 60 * 60;
    private static final int WEEK = 7 * DAY;
    // when the question names no time: it is rather about these days
    private static final int[] AGES = {365 * DAY, 30 * DAY, 14 * DAY, WEEK, 5 * DAY, 4 * DAY, 3 * DAY, 2 * DAY, DAY, DAY / 2};

    /**
     * A search that has not given all that there is.
     *
     * @param reached the date of the oldest post that it has given
     */
    record Cut(String words, Range time, int reached) {
    }

    record Step(String words, Range time) {
    }

    private TimeParts() {
    }

    /**
     * @param max     that many at most
     * @param present this moment, in seconds
     * @return the oldest first, only one if the time is too short for more
     */
    static List<Range> split(Range time, int max, int present) {
        var parts = new ArrayList<Range>();
        int end = time.before() == 0 ? Math.max(present, time.after() + 1) : time.before();
        if (time.after() == 0) {
            int last = 0;
            for (int age : AGES) {
                if (parts.size() < max - 1) {
                    parts.add(new Range(last, end - age));
                    last = end - age;
                }
            }
            parts.add(new Range(last, time.before()));
            return parts;
        }
        long length = (long) end - time.after();
        int count = (int) Math.max(1, Math.min(max, length / MIN_PART));
        for (int i = 0; i < count; i++) {
            parts.add(new Range((int) (time.after() + length * i / count), i == count - 1 ? time.before() : (int) (time.after() + length * (i + 1) / count)));
        }
        return parts;
    }

    /**
     * The parts of all the times that are searched, see {@link #getSteps}: the ones where nothing is missing stay whole.
     *
     * @return the oldest first
     */
    static List<Range> splitCut(List<Range> times, List<Cut> cuts, int present) {
        return split(times, getTimes(cuts).keySet(), present);
    }

    /**
     * @param longOnes the times that are split, the others stay whole
     * @return the oldest first
     */
    static List<Range> split(List<Range> times, Collection<Range> longOnes, int present) {
        var sorted = new ArrayList<>(times);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.after(), b.after()));
        var parts = new ArrayList<Range>();
        for (var time : sorted) {
            if (longOnes.contains(time)) {
                parts.addAll(split(time, MAX_PARTS / longOnes.size(), present));
            } else {
                parts.add(time);
            }
        }
        return parts;
    }

    /** The oldest first. */
    private static TreeMap<Range, List<Cut>> getTimes(List<Cut> cuts) {
        var times = new TreeMap<Range, List<Cut>>((a, b) -> Integer.compare(a.after(), b.after()));
        for (var cut : cuts) {
            times.computeIfAbsent(cut.time, time -> new ArrayList<>()).add(cut);
        }
        return times;
    }

    /**
     * One search for every part, the words take turns. What has been given already is not looked for again.
     *
     * @param cuts the most telling words first
     * @return the oldest first
     */
    static List<Step> getSteps(List<Cut> cuts, int present) {
        var times = getTimes(cuts);
        var steps = new ArrayList<Step>();
        for (var time : times.entrySet()) {
            var parts = split(time.getKey(), MAX_PARTS / times.size(), present);
            var words = time.getValue();
            for (int i = 0; parts.size() > 1 && i < parts.size(); i++) {
                for (int turn = 0; turn < words.size(); turn++) {
                    // the first part, where it has begun, gets the best words
                    var cut = words.get((i + turn) % words.size());
                    var missing = getMissing(parts.get(i), cut.reached);
                    if (missing != null) {
                        steps.add(new Step(cut.words, missing));
                        break;
                    }
                }
            }
        }
        return steps;
    }

    /** After {@link #getSteps}: the parts give what the only words of a time have not, and of several words only some. */
    static void removeSearched(List<Cut> cuts) {
        for (var searched : getTimes(cuts).values()) {
            if (searched.size() == 1) {
                cuts.remove(searched.get(0));
            }
        }
    }

    /** Whether Telegram still has posts from these times. */
    static boolean hasMore(List<Cut> cuts, List<Range> times) {
        for (var cut : cuts) {
            for (var time : times) {
                if (cut.reached > time.after() && (time.before() == 0 || cut.time.after() < time.before())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What is left of a part when all the posts since this one are there, null if nothing is. */
    private static Range getMissing(Range part, int reached) {
        if (reached <= part.after()) {
            return null;
        }
        // others can have the same second
        int end = part.before() == 0 ? reached + 1 : Math.min(part.before(), reached + 1);
        return new Range(part.after(), end);
    }

    /**
     * Where a long event has begun: before the oldest known post of the first part that has not given all. The time that
     * is left there is halved. Without a time of its own the question is rather about the last event, so it is the first
     * one of the last such parts in a row.
     */
    static final class Beginning {
        // so many times less is without the event, and so many times more is another one; the words are not equally rare
        private static final int OTHER_RATE = 25;
        private final boolean anyTime;
        private boolean ended;
        private String words;
        private Range missing;
        // posts in a second
        private double rate;
        private int steps;

        Beginning(List<Range> times) {
            anyTime = times.size() == 1 && times.get(0).after() == 0;
        }

        /**
         * @param step   the oldest one first
         * @param cut    it has not given all
         * @param found  how many posts it has given
         * @param oldest the date of the oldest one, 0 without any
         */
        void add(Step step, boolean cut, int found, int oldest) {
            if (steps > 0) {
                // what is found there can be about something else, so what comes after it is still unknown
                missing = cut ? new Range(step.time.after(), oldest) : new Range(step.time.before(), missing.before());
            } else if (!cut) {
                ended |= (double) found / Math.max(1, step.time.before() - step.time.after()) * OTHER_RATE < rate;
            } else {
                double newRate = (double) found / Math.max(1, step.time.before() - oldest);
                if (missing == null || anyTime && (ended || newRate > rate * OTHER_RATE)) {
                    missing = new Range(step.time.after(), oldest);
                    words = step.words;
                    rate = newRate;
                }
                ended = false;
            }
        }

        /** @return null if there is nothing to look for, or it is not worth it */
        Step next() {
            if (missing == null || steps == MAX_EARLIER || missing.after() == 0 || missing.before() - missing.after() < 2 * MIN_PART) {
                return null;
            }
            steps++;
            return new Step(words, new Range(missing.after(), missing.after() + (missing.before() - missing.after()) / 2));
        }
    }

    /** How it has begun gets places of its own: the part that this moment is in becomes two. */
    static void divide(List<Range> parts, int moment) {
        for (int i = 0; i < parts.size(); i++) {
            var part = parts.get(i);
            if (part.contains(moment) && part.after() != moment) {
                parts.set(i, new Range(part.after(), moment));
                parts.add(i + 1, new Range(moment, part.before()));
                return;
            }
        }
    }

    /**
     * The places in a prompt, for {@link SearchPlan#share}: how it has begun and how it stands now go first, and a
     * few places are enough for something from all the time. Without a time of its own the question is rather about the
     * last week, so two of three places are for it.
     *
     * @param times all of them get the same, also when only one of them has parts
     * @param parts the oldest first
     */
    static List<Range> getTurns(List<Range> times, List<Range> parts) {
        if (times.size() < 2) {
            return getTurns(parts);
        }
        var all = new ArrayList<List<Range>>();
        int rounds = 0;
        for (var time : times) {
            var own = new ArrayList<Range>();
            for (var part : parts) {
                if (time.contains(part.after())) {
                    own.add(part);
                }
            }
            if (!own.isEmpty()) {
                all.add(getTurns(own));
                rounds = Math.max(rounds, own.size());
            }
        }
        var turns = new ArrayList<Range>();
        for (int i = 0; i < rounds; i++) {
            for (var own : all) {
                turns.add(own.get(i % own.size()));
            }
        }
        return turns;
    }

    private static List<Range> getTurns(List<Range> parts) {
        if (parts.size() < 2) {
            return parts;
        }
        if (parts.get(0).after() > 0) {
            return spread(parts);
        }
        int week = parts.get(parts.size() - 1).after() - WEEK;
        int first = 0;
        while (parts.get(first).after() < week || parts.get(first).after() == 0) {
            first++;
        }
        var recent = spread(parts.subList(first, parts.size()));
        var old = spread(parts.subList(0, first));
        var turns = new ArrayList<Range>();
        for (int i = 0; i < Math.max(old.size(), (recent.size() + 1) / 2); i++) {
            turns.add(recent.get(2 * i % recent.size()));
            turns.add(recent.get((2 * i + 1) % recent.size()));
            turns.add(old.get(i % old.size()));
        }
        return turns;
    }

    /** The first ones of any number are from everywhere: the first, the last, the one in the middle and so on. */
    static <T> List<T> spread(List<T> list) {
        if (list.size() < 3) {
            return new ArrayList<>(list);
        }
        var spread = new ArrayList<T>();
        spread.add(list.get(0));
        spread.add(list.get(list.size() - 1));
        var gaps = new ArrayDeque<int[]>();
        gaps.add(new int[]{0, list.size() - 1});
        while (!gaps.isEmpty()) {
            var gap = gaps.poll();
            int middle = (gap[0] + gap[1]) / 2;
            if (middle > gap[0]) {
                spread.add(list.get(middle));
                gaps.add(new int[]{gap[0], middle});
                gaps.add(new int[]{middle, gap[1]});
            }
        }
        return spread;
    }

    /**
     * What belongs to each part. The oldest one goes first, and in the last part the newest one, whatever their weight is:
     * how it has begun and what is known now. Then the ones with the most weight, and those with the same weight are from
     * all its time.
     */
    static <T> List<List<T>> sort(Collection<T> all, ToIntFunction<T> date, ToIntFunction<T> weight, List<Range> parts) {
        var sorted = new ArrayList<>(all);
        Collections.sort(sorted, (a, b) -> Integer.compare(date.applyAsInt(a), date.applyAsInt(b)));
        var best = new ArrayList<List<T>>();
        for (var part : parts) {
            var own = new ArrayList<T>();
            var others = new ArrayList<T>();
            for (var one : sorted) {
                (part.contains(date.applyAsInt(one)) ? own : others).add(one);
            }
            sorted = others;
            var spread = spread(own);
            Collections.sort(spread, (a, b) -> Integer.compare(weight.applyAsInt(b), weight.applyAsInt(a)));
            if (own.size() > 1) {
                moveFirst(spread, own.get(0));
                if (best.size() == parts.size() - 1) {
                    moveFirst(spread, own.get(own.size() - 1));
                }
            }
            best.add(spread);
        }
        return best;
    }

    private static <T> void moveFirst(List<T> list, T one) {
        list.remove(one);
        list.add(0, one);
    }

    /**
     * Every part gets some places, see {@link #sort}. A few are for the best ones whatever their time is: the answer to
     * a question about one fact can be in a part with many others.
     *
     * @param score more than 1 if it is better than usual
     * @param best  that many at most
     * @param parts of all the times, the oldest first
     */
    static <T> List<T> share(Collection<T> all, ToIntFunction<T> date, ToIntFunction<T> weight, ToIntFunction<T> score, int best, List<Range> times, List<Range> parts) {
        var shared = share(all, date, weight, times, parts);
        var good = new ArrayList<T>();
        for (var one : shared) {
            if (score.applyAsInt(one) > 1) {
                good.add(one);
            }
        }
        Collections.sort(good, (a, b) -> Integer.compare(score.applyAsInt(b), score.applyAsInt(a)));
        var first = new LinkedHashSet<>(good.subList(0, Math.min(best, good.size())));
        first.addAll(shared);
        return new ArrayList<>(first);
    }

    static <T> List<T> share(Collection<T> all, ToIntFunction<T> date, ToIntFunction<T> weight, List<Range> times, List<Range> parts) {
        var best = new ArrayList<T>();
        for (var part : sort(all, date, weight, parts)) {
            best.addAll(part);
        }
        return SearchPlan.share(best, date, getTurns(times, parts));
    }
}
