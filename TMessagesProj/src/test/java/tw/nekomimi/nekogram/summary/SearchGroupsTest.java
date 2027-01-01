package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Set;

public class SearchGroupsTest {

    @Test
    public void closedGroupsAreReadOnlyIfChosen() {
        var groups = SearchGroups.read("");
        assertTrue(groups.isOn(-1, true));
        assertFalse(groups.isOn(-2, false));
        // -1 and -3 are public; the user leaves -3 out and adds the closed -2
        groups = SearchGroups.choose(groups, Set.of(-1L, -2L), List.of(-1L, -2L, -3L, -4L), Set.of(-1L, -3L));
        groups = SearchGroups.read(groups.write());
        assertTrue(groups.isOn(-1, true));
        assertTrue(groups.isOn(-2, false));
        assertFalse(groups.isOn(-3, true));
        assertFalse(groups.isOn(-4, false));
        // it has become public, but nobody has wanted it
        assertFalse(groups.isOn(-4, true));
        // one that has come later
        assertTrue(groups.isOn(-5, true));
        assertFalse(groups.isOn(-5, false));
    }

    @Test
    public void groupThatIsNotOfferedStaysAsItWas() {
        var groups = SearchGroups.choose(SearchGroups.read("-2;-3"), Set.of(-1L), List.of(-1L), Set.of());
        assertEquals("-2,-1;-3", groups.write());
        assertEquals(";", SearchGroups.read("x;,y").write());
        assertEquals(";", SearchGroups.read(null).write());
    }

    @Test
    public void townIsFoundInEveryForm() {
        var stem = SearchGroups.getStem(" Вінниця ");
        assertTrue(SearchGroups.isOfTown("Підслухано у Вінниці", stem));
        assertTrue(SearchGroups.isOfTown("ВІННИЦЯ чат", stem));
        assertFalse(SearchGroups.isOfTown("Львів чат", stem));
        assertTrue(SearchGroups.isOfTown("Львів чат", SearchGroups.getStem("Львів")));
        assertFalse(SearchGroups.isOfTown("Львів чат", SearchGroups.getStem("")));
    }
}
