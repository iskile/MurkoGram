package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

import tw.nekomimi.nekogram.summary.People.Person;

public class PeopleTest {

    private static final List<Person> PEOPLE = List.of(new Person(1, "Степан"), new Person(2, "Андрій Лісовий 🌵"), new Person(3, "Q 🎈"), new Person(4, "Степан #2"),
            new Person(5, "@user_42"), new Person(6, "Amber"), new Person(7, "Олена"), new Person(8, "Олег"), new Person(9, "Без імені «-»"));

    /** "text|id:name,…" */
    private static String read(String text, boolean marked) {
        var read = People.read(text, PEOPLE, marked);
        var result = new StringBuilder(read.text()).append('|');
        for (var name : read.names()) {
            result.append(name.id()).append(':').append(read.text(), name.start(), name.end()).append(',');
        }
        return result.toString();
    }

    @Test
    public void markedNames() {
        assertEquals("Q каже Степану|3:Q,1:Степану,", read("[[Q]] каже [[Степану]]", true));
        assertEquals("Степан #2 і @user_42|4:Степан #2,5:@user_42,", read("[[Степан #2]] і [[@user_42]]", true));
        // without the surname and the emoji, or with an ending
        assertEquals("Андрія та Amber 🌧|2:Андрія,6:Amber 🌧,", read("[[Андрія]] та [[Amber 🌧]]", true));
        assertEquals("Оленою, Олегом|7:Оленою,8:Олегом,", read("[[Оленою]], [[Олегом]]", true));
        assertEquals("Без імені «-» пише|9:Без імені «-»,", read("[[Без імені «-»]] пише", true));
    }

    @Test
    public void strangersAreOnlyMarked() {
        assertEquals("Зеленський|0:Зеленський,", read("[[Зеленський]]", true));
        // nobody knows which of the two
        assertEquals("Оле|0:Оле,", read("[[Оле]]", true));
        assertEquals("a[[i] = [1]|", read("a[[i] = [1]", true));
    }

    @Test
    public void unmarkedNamesAreExact() {
        assertEquals("Степан і Amber, Amberly|1:Степан,6:Amber,", read("Степан і Amber, Amberly", false));
        assertEquals("Степан #2 проти|4:Степан #2,", read("Степан #2 проти", false));
        assertEquals("Без імені «-» пише|9:Без імені «-»,", read("Без імені «-» пише", false));
        // one letter can be a word
        assertEquals("Q каже|", read("Q каже", false));
    }

    @Test
    public void authorsOfTheMessagesAreFound() {
        var people = List.of(new Person(1, "Q", true), new Person(2, "Оля Петренко", true), new Person(3, "Марія", true), new Person(4, "В", true), new Person(5, "Олег", true), new Person(6, "Ann", false), new Person(7, "W²", true));
        var text = "Q питає Олю, Марією й Олегом, а Оля Петренко в Олесі, Олександр і Q. Annie";
        var found = new StringBuilder();
        for (var name : People.read(text, people, false).names()) {
            found.append(name.id()).append(':').append(text, name.start(), name.end()).append(',');
        }
        assertEquals("1:Q,2:Олю,3:Марією,5:Олегом,2:Оля Петренко,1:Q,", found.toString());
        // a name that the model has not marked, next to one that it has
        assertEquals("[Name[start=0, end=3, id=0], Name[start=10, end=13, id=2]]", People.read("[[Ада]] кличе Олю, Q", people, true).names().toString());
    }

    @Test
    public void textWithoutMarks() {
        assertEquals("Ann і Bob", People.plain("[[Ann]] і [[ Bob ]]"));
        assertEquals("**Ann** і Bob", People.bold("**[[Ann]]** і Bob"));
        assertTrue(People.isMarked("• [[Ann]]"));
        assertFalse(People.isMarked("if [[ ]]"));
    }

    @Test
    public void namesWithoutLetters() {
        for (var name : new String[]{"-", "", "\u3164", "\u2800\u2800", "🦊", "_ _", null}) {
            assertFalse(name, People.isReadable(name));
        }
        assertTrue(People.isReadable("Q"));
        assertEquals("", People.getSigns("\u3164 \u2800\u200b"));
        assertEquals("-🦊", People.getSigns("- 🦊"));
        assertEquals("Ann (x)", People.clean("\uD835\uDC00nn [x]"));
    }

    @Test
    public void signsOfPeopleWithoutNameStay() {
        assertEquals("Без імені «🔥»", People.clean("Без імені «🔥»"));
        assertEquals("Ann", People.clean("Ann 🔥"));
        assertEquals("Без імені «🔥»|7:Без імені «🔥»,", readNoName("Без імені «🔥»"));
    }

    private static String readNoName(String text) {
        var read = People.read(text, List.of(new Person(7, text), new Person(8, "Без імені «-»")), false);
        var found = new StringBuilder(read.text()).append('|');
        for (var name : read.names()) {
            found.append(name.id()).append(':').append(read.text(), name.start(), name.end()).append(',');
        }
        return found.toString();
    }
}
