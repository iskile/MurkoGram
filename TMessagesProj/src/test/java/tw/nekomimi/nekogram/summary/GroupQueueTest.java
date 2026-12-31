package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GroupQueueTest {

    private static void start(GroupQueue queue, int... expected) {
        for (int index : expected) {
            assertEquals(index, queue.next());
        }
        assertEquals(-1, queue.next());
    }

    @Test
    public void allAreReadAtOnce() {
        var queue = new GroupQueue(4, 4);
        start(queue, 0, 1, 2, 3);
        for (int i = 0; i < 4; i++) {
            assertFalse(queue.isFinished());
            queue.read(i);
        }
        assertTrue(queue.isFinished());
        assertEquals(4, queue.getRead());
    }

    @Test
    public void serverAtHomeGetsThemOneByOne() {
        var queue = new GroupQueue(3, 1);
        for (int i = 0; i < 3; i++) {
            start(queue, i);
            queue.read(i);
        }
        assertTrue(queue.isFinished());
    }

    @Test
    public void failedOneIsAskedOnceMoreAlone() {
        var queue = new GroupQueue(3, 3);
        start(queue, 0, 1, 2);
        queue.failed(1, 0);
        // the others are still at work
        start(queue);
        queue.read(0);
        start(queue);
        queue.read(2);
        start(queue, 1);
        queue.failed(1, 0);
        start(queue);
        assertTrue(queue.isFinished());
        assertEquals(2, queue.getRead());
    }

    @Test
    public void whatIsOfNoUseIsNotAskedAgain() {
        var queue = new GroupQueue(2, 2);
        start(queue, 0, 1);
        queue.failed(0, -1);
        queue.read(1);
        assertTrue(queue.isFinished());
        assertEquals(1, queue.getRead());
    }

    @Test
    public void nobodyWaitsForEveryGroupWithoutAConnection() {
        var queue = new GroupQueue(4, 1);
        start(queue, 0);
        queue.failed(0, GroupQueue.OFFLINE);
        start(queue, 1);
        queue.failed(1, GroupQueue.OFFLINE);
        assertTrue(queue.isFinished());
        // at the same time: the last one tells that nobody gets through
        queue = new GroupQueue(3, 3);
        start(queue, 0, 1, 2);
        queue.failed(0, GroupQueue.OFFLINE);
        queue.failed(1, GroupQueue.OFFLINE);
        assertFalse(queue.isFinished());
        queue.failed(2, GroupQueue.OFFLINE);
        assertTrue(queue.isFinished());
        assertEquals(0, queue.getRead());
    }

    @Test
    public void lostConnectionIsTriedAgainWhenAnotherOneIsRead() {
        var queue = new GroupQueue(3, 3);
        start(queue, 0, 1, 2);
        queue.failed(0, GroupQueue.OFFLINE);
        queue.failed(1, GroupQueue.OFFLINE);
        queue.read(2);
        start(queue, 0);
        queue.read(0);
        start(queue, 1);
        queue.failed(1, GroupQueue.OFFLINE);
        assertTrue(queue.isFinished());
        assertEquals(2, queue.getRead());
    }

    @Test
    public void busyProviderGetsThemOneByOneAfterAPause() {
        var queue = new GroupQueue(4, 4);
        start(queue, 0, 1, 2, 3);
        queue.read(0);
        queue.failed(1, 12);
        queue.failed(2, 30);
        assertEquals(30, queue.getPause());
        start(queue);
        queue.read(3);
        queue.endPause();
        start(queue, 1);
        queue.read(1);
        start(queue, 2);
        queue.read(2);
        assertTrue(queue.isFinished());
        assertEquals(4, queue.getRead());
    }

    @Test
    public void waitingHasAnEnd() {
        var queue = new GroupQueue(2, 2);
        start(queue, 0, 1);
        queue.failed(0, 20);
        queue.failed(1, 20);
        int pauses = 0;
        while (!queue.isFinished()) {
            assertEquals(20, queue.getPause());
            queue.endPause();
            pauses++;
            queue.failed(queue.next(), 20);
        }
        assertEquals(4, pauses);
        assertEquals(0, queue.getPause());
        assertEquals(0, queue.getRead());
    }

    @Test
    public void longLimitIsNotWaitedFor() {
        var queue = new GroupQueue(4, 1);
        start(queue, 0);
        queue.read(0);
        start(queue, 1);
        queue.failed(1, 3600);
        assertTrue(queue.isFinished());
        assertEquals(1, queue.getRead());
        // the user tries again later
        queue.again();
        assertFalse(queue.isFinished());
        start(queue, 1);
        queue.read(1);
        start(queue, 2);
        queue.stop();
        start(queue, 2);
    }
}
