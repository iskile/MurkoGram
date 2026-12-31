package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

public class PostPlacesTest {

    private static final String SHORT = "a".repeat(350);
    private static final String LONG = "a".repeat(351);

    private static int take(int posts, List<String> all) {
        return new PostPlaces(posts).take(all, text -> text).size();
    }

    @Test
    public void fourShortPostsAreAsOne() {
        assertEquals(10, take(10, Collections.nCopies(50, LONG)));
        assertEquals(40, take(10, Collections.nCopies(50, SHORT)));
        assertEquals(3, take(10, Collections.nCopies(3, LONG)));
        assertEquals(0, take(0, List.of(SHORT)));
    }

    @Test
    public void whatIsLeftIsForShortOnes() {
        var places = new PostPlaces(2);
        assertTrue(places.take(LONG));
        assertTrue(places.take(SHORT));
        assertFalse(places.take(LONG));
        assertTrue(places.take(SHORT));
        assertTrue(places.take(SHORT));
        assertTrue(places.take(SHORT));
        assertFalse(places.take(SHORT));
    }
}
