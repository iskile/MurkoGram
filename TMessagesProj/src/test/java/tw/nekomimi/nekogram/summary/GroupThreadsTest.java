package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class GroupThreadsTest {

    private static GroupThreads.Line line(int id, int replyToId, int minute) {
        return new GroupThreads.Line(id, replyToId, 0, minute * 60);
    }

    @Test
    public void answersBelongToTheQuestion() {
        // 5 asks, 7 and 9 answer with a reply, 10 answers to 7 much later, 8 is a reply to another talk
        var lines = List.of(line(1, 0, 0), line(5, 0, 100), line(7, 5, 110), line(8, 1, 111), line(9, 5, 112), line(10, 7, 1000), line(11, 0, 1100));
        assertEquals(List.of(5, 7, 9, 10), GroupThreads.getIds(5, lines, 40));
        // an answer is found: the question and the other answers are needed
        assertEquals(List.of(5, 7, 9, 10), GroupThreads.getIds(10, lines, 40));
    }

    @Test
    public void nextMessagesAnswerWithoutAReply() {
        var lines = new ArrayList<GroupThreads.Line>();
        lines.add(line(1, 0, 0));
        lines.add(line(2, 0, 95));
        lines.add(line(3, 0, 100));
        for (int i = 4; i <= 30; i++) {
            lines.add(line(i, 0, 100 + i));
        }
        // the first part of the question, and the twelve next ones
        assertEquals(List.of(2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15), GroupThreads.getIds(3, lines, 40));
        // those of the next day are about something else
        assertEquals(List.of(1), GroupThreads.getIds(1, List.of(line(1, 0, 0), line(2, 0, 1440)), 40));
    }

    @Test
    public void otherTopicsAreLeftOut() {
        var lines = List.of(new GroupThreads.Line(1, 0, 10, 0), new GroupThreads.Line(2, 0, 11, 60), new GroupThreads.Line(3, 0, 10, 120));
        assertEquals(List.of(1, 3), GroupThreads.getIds(1, lines, 40));
    }

    @Test
    public void thereAreNotTooMany() {
        var lines = new ArrayList<GroupThreads.Line>();
        lines.add(line(1, 0, 0));
        for (int i = 2; i <= 50; i++) {
            lines.add(line(i, 1, i));
        }
        var ids = GroupThreads.getIds(40, lines, 10);
        assertEquals(10, ids.size());
        // the found one and the question stay
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 40), ids);
        assertEquals(List.of(), GroupThreads.getIds(99, lines, 10));
        // a circle of broken data ends
        assertEquals(List.of(1, 2), GroupThreads.getIds(1, List.of(line(1, 2, 0), line(2, 1, 0)), 10));
    }
}
