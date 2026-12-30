package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LettersTest {

    @Test
    public void lettersOfTwoCharsAreOne() {
        assertEquals(2, Letters.count("a\uD835\uDC00 1", Character::isLetter));
        assertEquals("a\uD835\uDC00", Letters.filter("a\uD835\uDC00 1", Character::isLetter));
        assertTrue(Letters.any("ab\uD835\uDC00", letter -> letter >= 0x10000));
        assertFalse(Letters.any("ab", letter -> letter >= 0x10000));
        assertTrue(Letters.all("ABC", Character::isUpperCase));
        assertFalse(Letters.all("ABc", Character::isUpperCase));
        assertEquals(0, Letters.count("", Character::isLetter));
    }
}
