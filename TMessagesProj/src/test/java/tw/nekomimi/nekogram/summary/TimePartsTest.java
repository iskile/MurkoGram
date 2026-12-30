package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import tw.nekomimi.nekogram.summary.SearchPlan.Range;
import tw.nekomimi.nekogram.summary.TimeParts.Cut;
import tw.nekomimi.nekogram.summary.TimeParts.Step;

public class TimePartsTest {

    private static final int HOUR = 60 * 60;
    private static final int DAY = 24 * HOUR;
    // 2026-12-29 00:00 UTC
    private static final int START = 1798502400;
    private static final Range THREE_DAYS = new Range(START, START + 3 * DAY);

    @Test
    public void threeDaysAreTwelvePartsOfSixHours() {
        var parts = TimeParts.split(THREE_DAYS, 12, START + 10 * DAY);
        assertEquals(12, parts.size());
        for (int i = 0; i < 12; i++) {
            assertEquals(new Range(START + i * 6 * HOUR, START + (i + 1) * 6 * HOUR), parts.get(i));
        }
        // up to now: the last part has no end, new posts belong to it
        parts = TimeParts.split(new Range(START, 0), 12, START + 3 * DAY);
        assertEquals(12, parts.size());
        assertEquals(new Range(START + 66 * HOUR, 0), parts.get(11));
        // an hour is not worth more than four searches
        assertEquals(4, TimeParts.split(new Range(START, 0), 12, START + HOUR).size());
        assertEquals(List.of(new Range(START, 0)), TimeParts.split(new Range(START, 0), 12, START + 60));
        // a clock that is wrong
        assertEquals(List.of(new Range(START, 0)), TimeParts.split(new Range(START, 0), 12, START - 60));
    }

    @Test
    public void allTheTimeIsSplitByAge() {
        var parts = TimeParts.split(new Range(0, 0), 12, START);
        assertEquals(11, parts.size());
        assertEquals(new Range(0, START - 365 * DAY), parts.get(0));
        assertEquals(new Range(START - 7 * DAY, START - 5 * DAY), parts.get(4));
        assertEquals(new Range(START - 12 * HOUR, 0), parts.get(10));
        // "until the summer"
        assertEquals(new Range(START - 12 * HOUR, START), TimeParts.split(new Range(0, START), 12, START + 100 * DAY).get(10));
    }

    @Test
    public void whatIsKnownIsNotLookedForAgain() {
        // the last 100 posts reach back to 14:00 of the last day
        int reached = START + 2 * DAY + 14 * HOUR;
        var steps = TimeParts.getSteps(List.of(new Cut("обстріл", THREE_DAYS, reached), new Cut("вибухи", THREE_DAYS, START + DAY)), START + 3 * DAY);
        // the last one begins at 18:00, the part before it is searched up to 14:00
        assertEquals(11, steps.size());
        assertEquals(new Step("обстріл", new Range(START, START + 6 * HOUR)), steps.get(0));
        assertEquals(new Step("вибухи", new Range(START + 6 * HOUR, START + 12 * HOUR)), steps.get(1));
        // the second words have given all since the second day
        assertEquals("обстріл", steps.get(5).words());
        assertEquals(new Step("обстріл", new Range(START + 2 * DAY + 12 * HOUR, reached + 1)), steps.get(10));
        assertTrue(TimeParts.getSteps(List.of(), START).isEmpty());
        // too short to split
        assertTrue(TimeParts.getSteps(List.of(new Cut("a", new Range(START, 0), START + 30)), START + 60).isEmpty());
    }

    @Test
    public void severalDaysShareTheParts() {
        var friday = new Range(START, START + DAY);
        var other = new Range(START - 7 * DAY, START - 6 * DAY);
        var quiet = new Range(START - 14 * DAY, START - 13 * DAY);
        var cuts = List.of(new Cut("a", friday, START + 20 * HOUR), new Cut("a", other, START - 7 * DAY + 20 * HOUR));
        var steps = TimeParts.getSteps(cuts, START + 2 * DAY);
        assertTrue(steps.toString(), steps.size() <= TimeParts.MAX_PARTS);
        var parts = TimeParts.splitCut(List.of(friday, other, quiet), cuts, START + 2 * DAY);
        assertEquals(13, parts.size());
        assertTrue(parts.contains(quiet));
    }

    @Test
    public void beginningAndEndGoFirst() {
        var parts = TimeParts.split(THREE_DAYS, 12, START + 10 * DAY);
        var turns = TimeParts.getTurns(List.of(), parts);
        assertEquals(new HashSet<>(parts), new HashSet<>(turns));
        assertEquals(12, turns.size());
        assertEquals(List.of(parts.get(0), parts.get(11), parts.get(5)), turns.subList(0, 3));
        assertEquals(List.of(THREE_DAYS), TimeParts.getTurns(List.of(THREE_DAYS), List.of(THREE_DAYS)));
        // ten posts for a model on the phone leave no hole of a day
        var first = new ArrayList<Integer>();
        for (var part : turns.subList(0, 10)) {
            first.add(parts.indexOf(part));
        }
        Collections.sort(first);
        for (int i = 1; i < first.size(); i++) {
            assertTrue(first.toString(), first.get(i) - first.get(i - 1) <= 2);
        }
    }

    @Test
    public void withoutATimeThisWeekMattersTheMost() {
        var parts = TimeParts.split(new Range(0, 0), 12, START);
        var turns = TimeParts.getTurns(List.of(), parts);
        assertEquals(new HashSet<>(parts), new HashSet<>(turns));
        int recent = 0;
        for (var part : turns) {
            recent += part.after() >= START - 7 * DAY ? 1 : 0;
        }
        assertEquals(turns.toString(), 2 * turns.size() / 3, recent);
        assertEquals(List.of(parts.get(4), parts.get(10), parts.get(0)), turns.subList(0, 3));
        // also when the last one has become two
        TimeParts.divide(parts, START - HOUR);
        assertEquals(parts.get(4), TimeParts.getTurns(List.of(), parts).get(0));
    }

    @Test
    public void theFirstOnesAreFromEverywhere() {
        assertEquals(List.of(0, 8, 4, 2, 6, 1, 3, 5, 7), TimeParts.spread(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8)));
        assertEquals(List.of(), TimeParts.spread(List.of()));
        assertEquals(List.of(1, 2), TimeParts.spread(List.of(1, 2)));
        for (int size = 3; size < 40; size++) {
            var list = new ArrayList<Integer>();
            for (int i = 0; i < size; i++) {
                list.add(i);
            }
            var spread = TimeParts.spread(list);
            assertEquals(size, spread.size());
            assertEquals(size, new HashSet<>(spread).size());
        }
    }

    @Test
    public void inAPartWhatWeighsMoreGoesFirst() {
        var parts = List.of(new Range(100, 200), new Range(200, 0));
        var all = new ArrayList<Integer>();
        for (int i = 100; i < 300; i++) {
            all.add(i);
        }
        var shared = TimeParts.share(all, date -> date, date -> date == 150 ? 2 : 1, List.of(), parts);
        assertEquals(200, new HashSet<>(shared).size());
        // but after how it has begun
        assertEquals(List.of(100, 299, 150, 200, 199, 249), shared.subList(0, 6));
        // times that overlap do not make copies
        assertEquals(200, TimeParts.share(all, date -> date, date -> 1, List.of(), List.of(new Range(100, 250), new Range(200, 0))).size());
    }

    /** Telegram as it is: a hundred of the newest posts in the time that is asked for. */
    private static List<Integer> search(TreeSet<Integer> posts, Range time) {
        var found = new ArrayList<Integer>();
        for (int date : posts.descendingSet()) {
            if (time.contains(date) && found.size() < 100) {
                found.add(date);
            }
        }
        return found;
    }

    private static int count(TreeSet<Integer> posts, Range time) {
        int count = 0;
        for (int date : posts) {
            count += time.contains(date) ? 1 : 0;
        }
        return count;
    }

    /**
     * The whole way of PostSearch: how far after the beginning the model starts to read.
     *
     * @param shares of the posts that every set of words is in
     */
    private static int getFirstRead(TreeSet<Integer> posts, double[] shares, Range time, int begins, int present, int places) {
        var byWords = new HashMap<String, TreeSet<Integer>>();
        var known = new TreeSet<Integer>();
        var cuts = new ArrayList<Cut>();
        for (int i = 0; i < shares.length; i++) {
            var own = new TreeSet<Integer>();
            var random = new Random(i);
            for (int date : posts) {
                if (random.nextDouble() < shares[i]) {
                    own.add(date);
                }
            }
            byWords.put("words" + i, own);
            var found = search(own, time);
            known.addAll(found);
            if (count(own, time) > found.size()) {
                cuts.add(new Cut("words" + i, time, Collections.min(found)));
            }
        }
        var beginning = new TimeParts.Beginning(List.of(time));
        var steps = new ArrayDeque<>(TimeParts.getSteps(cuts, present));
        var parts = TimeParts.splitCut(List.of(time), cuts, present);
        int searches = 0;
        while (true) {
            boolean earlier = steps.isEmpty();
            var step = earlier ? beginning.next() : steps.poll();
            if (step == null) {
                break;
            }
            searches++;
            var own = byWords.get(step.words());
            var found = search(own, step.time());
            known.addAll(found);
            beginning.add(step, count(own, step.time()) > found.size(), found.size(), found.isEmpty() ? 0 : Collections.min(found));
            if (earlier && !found.isEmpty()) {
                TimeParts.divide(parts, step.time().before());
            }
        }
        assertTrue("" + searches, searches <= 15);
        var shared = TimeParts.share(known, date -> date, date -> 1, List.of(time), parts).subList(0, places);
        for (var part : parts) {
            if (part.after() >= begins && count(known, part) > 0) {
                assertTrue(part + " of " + parts, places < 20 || shared.stream().anyMatch(part::contains));
            }
        }
        return shared.stream().filter(date -> date >= begins).min(Integer::compare).orElseThrow() - begins;
    }

    @Test
    public void manyWordsAndTimesFindTheBeginningToo() {
        var report = new StringBuilder();
        int worst = 0;
        for (var shares : new double[][]{{1}, {.4, .4}, {.4, .4, .4, .4, .4}, {.5, .05, .3, .05, .2}, {.05, .5, .05, .4, .05}, {.4, .4, .4, .4, .4, .4, .4, .4}}) {
            for (int days : new int[]{0, 3, 7, 14}) {
                for (double ago : new double[]{1.4, 2.9, 3.9}) {
                    int begins = START - (int) (ago * DAY);
                    if (days > 0 && days < ago) {
                        continue;
                    }
                    var posts = new TreeSet<Integer>();
                    for (int date = START - 700 * DAY; date < begins; date += 9 * HOUR) {
                        posts.add(date);
                    }
                    for (int date = begins; date < START; date += 60) {
                        posts.add(date);
                    }
                    int first = getFirstRead(posts, shares, new Range(days == 0 ? 0 : START - days * DAY, 0), begins, START, 100);
                    report.append(Arrays.toString(shares)).append(", ").append(days).append(" days, began ").append(ago).append(" days ago: ").append(first / 60).append(" min\n");
                    worst = Math.max(worst, first);
                }
            }
        }
        assertTrue(report.toString(), worst < 4 * HOUR);
    }

    @Test
    public void aLongShellingIsToldFromTheBeginning() {
        // it begins at 04:12 on the first day and goes on, two posts a minute
        int begins = START + 4 * HOUR + 12 * 60;
        var posts = new TreeSet<Integer>();
        for (int i = 0; i < 4000; i++) {
            posts.add(begins + i * 60);
            posts.add(begins + i * 60 + 30);
        }
        int present = START + 3 * DAY;
        assertTrue(getFirstRead(posts, new double[]{1}, new Range(START, 0), begins, present, 100) < 40 * 60);
        assertTrue(getFirstRead(posts, new double[]{1}, new Range(START, 0), begins, present, 10) < 40 * 60);
        // there are always some posts about the same place, they are not the beginning
        for (int date = START - 700 * DAY; date < begins; date += 7 * HOUR) {
            posts.add(date);
        }
        assertTrue(getFirstRead(posts, new double[]{1}, new Range(START - 4 * DAY, 0), begins, present, 100) < 90 * 60);
        // without a time it is still told from the first day
        assertTrue("" + getFirstRead(posts, new double[]{1}, new Range(0, 0), begins, present, 100), getFirstRead(posts, new double[]{1}, new Range(0, 0), begins, present, 100) < 3 * HOUR);
    }

    @Test
    public void whatIsNotCutIsReadFromTheBeginningToo() {
        // a month with 80 posts in every part
        var posts = new ArrayList<Integer>();
        for (int i = 0; i < 1000; i++) {
            posts.add(START + i * 2592);
        }
        var shared = TimeParts.share(posts, date -> date, date -> 1, List.of(), TimeParts.split(new Range(START, START + 30 * DAY), 12, START + 30 * DAY)).subList(0, 40);
        assertTrue(shared.contains(posts.get(0)));
        assertTrue(shared.contains(posts.get(999)));
    }

    @Test
    public void everyDayGetsTheSame() {
        var times = new ArrayList<Range>();
        for (int i = 0; i < 4; i++) {
            times.add(new Range(START - 7 * i * DAY, START - (7 * i - 1) * DAY));
        }
        // there is much more on one of them
        var loud = times.get(2);
        var parts = TimeParts.splitCut(times, List.of(new Cut("a", loud, loud.after() + 20 * HOUR)), START + 30 * DAY);
        assertEquals(15, parts.size());
        var posts = new ArrayList<Integer>();
        for (var time : times) {
            for (int i = 0; i < (time == loud ? 900 : 90); i++) {
                posts.add(time.after() + i * 90);
            }
        }
        var shared = TimeParts.share(posts, date -> date, date -> 1, times, parts);
        for (var time : times) {
            assertEquals(25, shared.subList(0, 100).stream().filter(time::contains).count());
            assertTrue(shared.subList(0, 10).stream().filter(time::contains).count() >= 2);
        }
    }

    @Test
    public void theFirstAndTheLastPostAreReadWhateverOthersAreBetter() {
        var random = new Random(1);
        var posts = new ArrayList<Integer>();
        var scores = new HashMap<Integer, Integer>();
        for (int i = 0; i < 280; i++) {
            posts.add(START + i * 900);
            scores.put(START + i * 900, 2 + random.nextInt(5));
        }
        int first = posts.get(0);
        int last = posts.get(279);
        scores.put(first, 1);
        scores.put(last, 1);
        var parts = TimeParts.split(THREE_DAYS, 12, START + 3 * DAY);
        for (int places : new int[]{10, 40, 100}) {
            var read = TimeParts.share(posts, date -> date, scores::get, scores::get, places / 3, List.of(THREE_DAYS), parts).subList(0, places);
            assertTrue(read.contains(first));
            assertTrue(read.contains(last));
        }
    }

    @Test
    public void theBestOnesAreNotLostInTheCrowd() {
        var posts = new ArrayList<Integer>();
        for (int i = 0; i < 300; i++) {
            posts.add(START + i * 860);
        }
        int best = posts.get(171);
        int good = posts.get(20);
        var parts = TimeParts.split(THREE_DAYS, 12, START + 3 * DAY);
        var shared = TimeParts.share(posts, date -> date, date -> 1, date -> date == best ? 4 : date == good ? 2 : 1, 3, List.of(THREE_DAYS), parts);
        assertEquals(List.of(best, good, posts.get(0)), shared.subList(0, 3));
        assertEquals(300, new HashSet<>(shared).size());
        assertEquals(300, shared.size());
    }

    @Test
    public void theTimeBeforeTheFirstKnownPostIsHalved() {
        var beginning = new TimeParts.Beginning(List.of(THREE_DAYS));
        assertNull(beginning.next());
        beginning.add(new Step("a", new Range(START, START + 6 * HOUR)), false, 0, 0);
        beginning.add(new Step("b", new Range(START + 6 * HOUR, START + 12 * HOUR)), true, 100, START + 10 * HOUR);
        beginning.add(new Step("a", new Range(START + 12 * HOUR, START + 18 * HOUR)), true, 100, START + 17 * HOUR);
        assertEquals(new Step("b", new Range(START + 6 * HOUR, START + 8 * HOUR)), beginning.next());
        // one post about something else is not the beginning
        beginning.add(new Step("b", new Range(START + 6 * HOUR, START + 8 * HOUR)), false, 1, START + 7 * HOUR);
        assertEquals(new Step("b", new Range(START + 8 * HOUR, START + 9 * HOUR)), beginning.next());
        beginning.add(new Step("b", new Range(START + 8 * HOUR, START + 9 * HOUR)), true, 100, START + 8 * HOUR + HOUR / 2);
        assertEquals(new Step("b", new Range(START + 8 * HOUR, START + 8 * HOUR + HOUR / 4)), beginning.next());
        assertNull(beginning.next());
    }

    @Test
    public void withoutATimeTheLastEventMatters() {
        var beginning = new TimeParts.Beginning(List.of(new Range(0, 0)));
        // so many posts of the past years
        beginning.add(new Step("a", new Range(0, START - 365 * DAY)), true, 100, START - 400 * DAY);
        beginning.add(new Step("b", new Range(START - 365 * DAY, START - 30 * DAY)), false, 20, START - 100 * DAY);
        beginning.add(new Step("a", new Range(START - 30 * DAY, START - 14 * DAY)), true, 100, START - 20 * DAY);
        // rarer words of the same event
        beginning.add(new Step("b", new Range(START - 14 * DAY, START - 7 * DAY)), false, 60, START - 14 * DAY);
        beginning.add(new Step("a", new Range(START - 7 * DAY, START)), true, 100, START - DAY);
        assertEquals(new Step("a", new Range(START - 30 * DAY, START - 25 * DAY)), beginning.next());
        // it has always been there
        beginning = new TimeParts.Beginning(List.of(new Range(0, 0)));
        beginning.add(new Step("a", new Range(0, START - 365 * DAY)), true, 100, START - 400 * DAY);
        assertNull(beginning.next());
    }

    @Test
    public void whatIsStillMissingIsTold() {
        var one = new ArrayList<>(List.of(new Cut("a", THREE_DAYS, START + 2 * DAY)));
        assertTrue(TimeParts.hasMore(one, List.of(THREE_DAYS)));
        // "now" is only the last day of what has been searched
        assertFalse(TimeParts.hasMore(one, List.of(new Range(START + 2 * DAY, 0))));
        // a cut of another day
        assertFalse(TimeParts.hasMore(one, List.of(new Range(START - DAY, START))));
        TimeParts.removeSearched(one);
        assertFalse(TimeParts.hasMore(one, List.of(THREE_DAYS)));
        // a part is searched with only one of them
        var two = new ArrayList<>(List.of(new Cut("a", THREE_DAYS, START + 2 * DAY), new Cut("b", THREE_DAYS, START + DAY)));
        TimeParts.removeSearched(two);
        assertTrue(TimeParts.hasMore(two, List.of(THREE_DAYS)));
    }

    @Test
    public void aPartBecomesTwo() {
        var parts = new ArrayList<>(List.of(new Range(100, 200), new Range(200, 0)));
        TimeParts.divide(parts, 150);
        assertEquals(List.of(new Range(100, 150), new Range(150, 200), new Range(200, 0)), parts);
        TimeParts.divide(parts, 200);
        assertEquals(3, parts.size());
        TimeParts.divide(parts, 300);
        assertEquals(new Range(300, 0), parts.get(3));
        TimeParts.divide(parts, 50);
        assertEquals(4, parts.size());
    }

    @Test
    public void theBeginningIsNotLookedForInMinutes() {
        var beginning = new TimeParts.Beginning(List.of(THREE_DAYS));
        beginning.add(new Step("a", new Range(START, START + 6 * HOUR)), true, 100, START + 20 * 60);
        assertNull(beginning.next());
    }
}
