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
        assertEquals(List.of(new People.Name(0, 3, 0), new People.Name(10, 13, 2)), People.read("[[Ада]] кличе Олю, Q", people, true).names());
    }

    /** The names as "id:text;…", channels have negative ids. */
    private static String find(String text, Person... authors) {
        var found = new StringBuilder();
        for (var name : People.read(text, List.of(authors), false).names()) {
            found.append(name.id()).append(':').append(text, name.start(), name.end()).append(';');
        }
        return found.toString();
    }

    private static String findChannels(String text) {
        return find(text, new Person(-1, "Українська правда", true), new Person(-2, "Вінницький Вечір 🎈", true), new Person(-3, "Канал 24", true), new Person(-4, "Суспільне Новини", true), new Person(-5, "єПогода", true),
                new Person(-6, "Одеса новини", true), new Person(-7, "Перший канал", true), new Person(-8, "Новини. Львів", true), new Person(-9, "Kyiv news", true), new Person(-10, "УНІАН", true));
    }

    @Test
    public void titlesAreFoundWhole() {
        assertEquals("-1:Української правди;", findChannels("За повідомленням «Української правди», 12–13 травня заплановано ярмарок"));
        assertEquals("-1:Українською правдою;-1:Українській правді;", findChannels("Українською правдою, в Українській правді"));
        assertEquals("-1:Українська Правда;-4:Суспільне новини;", findChannels("«Українська Правда» і Суспільне новини"));
        assertEquals("-2:Вінницький Вечір;-2:Вінницького Вечора;-2:Вінницьким вечором;", findChannels("«Вінницький Вечір», з Вінницького Вечора, за Вінницьким вечором"));
        assertEquals("-4:Суспільним Новинам;-4:Суспільного Новин;", findChannels("Дякуємо Суспільним Новинам, за даними Суспільного Новин"));
        assertEquals("-5:єПогода;-7:Першого каналу;-8:Новини. Львів;", findChannels("«єПогода» і глядачі Першого каналу, а також Новини. Львів"));
        assertEquals("-3:Канал 24;-9:Kyiv news;-10:УНІАН;", findChannels("Канал 24, Kyiv news та УНІАН"));
    }

    @Test
    public void usualWordsAreNoTitles() {
        assertEquals("", findChannels("Українська делегація. Українська пропозиція. Канал 25. Перший міст"));
        assertEquals("", findChannels("В Одесі нову школу відкрили, в Одесі новий міст. In Kyiv new restrictions, Kyiv next week"));
        // a short form of the title
        assertEquals("-4:Суспільне;", findChannels("«Суспільне» пише про Суспільне надбання"));
    }

    @Test
    public void nextPersonIsNoSurname() {
        var olena = new Person(1, "Олена Іванова", true);
        var ivan = new Person(2, "Іван", true);
        assertEquals("1:Олени;2:Іван;", find("На запитання Олени Іван відповів", olena, ivan));
        assertEquals("1:Олена;2:Івану;", find("Олена Івану нагадала", olena, ivan));
        assertEquals("1:Олени Іванової;", find("слова Олени Іванової", olena, ivan));
        assertEquals("1:Юрій;2:Роману;", find("Юрій Роману пояснив", new Person(1, "Юрій Романюк", true), new Person(2, "Роман", true)));
        assertEquals("1:Марії Нечуй-Левицької;", find("слова Марії Нечуй-Левицької", new Person(1, "Марія Нечуй-Левицька", true)));
        assertEquals("1:Макс;", find("Макс програму показав", new Person(1, "Макс програміст", true)));
        assertEquals("1:Ann;", find("Ann makes", new Person(1, "Ann may", true)));
        assertEquals("1:Tom;2:Jack;", find("Thanks to Tom Jack fixed it", new Person(1, "Tom Jackson", true), new Person(2, "Jack", true)));
    }

    @Test
    public void nameThatBeginsLikeAnother() {
        var victor = new Person(1, "Віктор", true);
        assertEquals("2:Вікторія;", find("Вікторія каже", victor, new Person(2, "Вікторія Коваль", true)));
        assertEquals("2:Вікторії;2:Вікторією;1:Віктору;", find("слова Вікторії, з Вікторією, Віктору", victor, new Person(2, "Вікторія", true)));
        assertEquals("2:Максима;1:Макса;2:Максим;", find("Максима, Макса, Максим", new Person(1, "Макс", true), new Person(2, "Максим Ткач", true)));
        assertEquals("2:Daniel;1:Dan;", find("Daniel said, Dan too", new Person(1, "Dan", true), new Person(2, "Daniel Craig", true)));
        assertEquals("2:Олександри;2:Олександрою;1:Олександром;", find("Олександри, Олександрою, Олександром", new Person(1, "Олександр", true), new Person(2, "Олександра", true)));
        // the surname is a form of the name of another one
        assertEquals("1:Іван;2:Петрові;", find("Іван Петрові відповів", new Person(1, "Іван Петрів", true), new Person(2, "Петро", true)));
    }

    @Test
    public void surnameThatIsAName() {
        assertEquals("1:Олександра Коваля;", find("слова Олександра Коваля про ремонт", new Person(1, "Олександр Коваль", true), new Person(2, "Коваль Олена", true)));
        assertEquals("1:Андрія Лиса;3:Лису Микиті;", find("Андрія Лиса, Лису Микиті", new Person(1, "Андрій Лис", true), new Person(2, "Олександр Лис", true), new Person(3, "Лис Микита", true)));
        // the first name is the same word as a form of the other one, the surname tells who it is
        var people = List.of(new Person(1, "Олександр Ткач", true), new Person(2, "Олександра", true));
        assertEquals(List.of(new People.Name(6, 22, 1), new People.Name(24, 34, 2)), People.read("слова Олександра Ткача, Олександра пише", people, true).names().stream().map(name -> new People.Name(name.start(), name.end(), name.id())).toList());
    }

    @Test
    public void usualWordsAreNoPeople() {
        assertEquals("1:Надії;", find("Над Києвом збили 12 дронів. Людей евакуювали. До Вас прийде майстер. Захід. Дім. Мирні переговори. Тема дня. Надії", new Person(1, "Надія", true), new Person(2, "Надя", true),
                new Person(3, "Люда", true), new Person(4, "Вася", true), new Person(5, "Захар", true), new Person(6, "Діма", true), new Person(7, "Мирон", true), new Person(8, "Тім", true)));
        assertEquals("", find("Наш під'їзд. Час збору о 9. У Києві тривога. Першого січня. У Харкові сьогодні вибухи", new Person(-1, "НАШ", true), new Person(-2, "ЧАС", true), new Person(-3, "Київ", true), new Person(-4, "Перший", true), new Person(-5, "Харків сьогодні", true)));
    }

    @Test
    public void russianTitles() {
        assertEquals("-1:Комсомольской правды;-2:Первого канала;-3:Последних новостей;-4:Радио Свободы;-5:Медузы;", find("По данным Комсомольской правды, Первого канала, Последних новостей, Радио Свободы и Медузы",
                new Person(-1, "Комсомольская правда", true), new Person(-2, "Первый канал", true), new Person(-3, "Последние новости", true), new Person(-4, "Радио Свобода", true), new Person(-5, "Медуза", true)));
    }

    @Test
    public void shortTitles() {
        assertEquals("-1:УНІАН;-2:ТСН;-3:SPRAVDI;", find("УНІАН повідомляє, ТСН пише, SPRAVDI теж", new Person(-1, "УНІАН - новини України", true), new Person(-2, "ТСН.ua", true), new Person(-3, "SPRAVDI — Стратком", true)));
        assertEquals("-1:Трухи Україна;-2:Громадського радіо;", find("з Трухи Україна та Громадського радіо", new Person(-1, "Труха⚡️Україна", true), new Person(-2, "Громадське радіо", true)));
    }

    @Test
    public void titlesWithUnchangedWords() {
        assertEquals("-1:Центру протидії дезінформації;-2:Дзеркала тижня;-3:Міністерства оборони;", find("За даними Центру протидії дезінформації, Дзеркала тижня та Міністерства оборони",
                new Person(-1, "Центр протидії дезінформації", true), new Person(-2, "Дзеркало тижня", true), new Person(-3, "Міністерство оборони", true)));
        assertEquals("-1:Медузы;-2:Главкому;-3:УНІАНу;", find("По данным Медузы, Главкому, УНІАНу", new Person(-1, "Медуза — LIVE", true), new Person(-2, "Главком | Новини", true), new Person(-3, "УНІАН - новини України", true)));
        // only a preposition is the same
        assertEquals("-1:Погоди в Києві;", find("Погода в суботу буде дощовою. Все про новий тариф. The new law. З Погоди в Києві", new Person(-1, "Погода в Києві", true), new Person(-2, "Все про Одесу", true), new Person(-3, "The New York Times", true)));
        assertEquals("-1:Gazety Wyborczej;", find("według Gazety Wyborczej", new Person(-1, "Gazeta Wyborcza", true)));
    }

    @Test
    public void apostrophes() {
        assertEquals("1:Дем'яна;1:Дем’яном;2:В'ячеслава;-3:П'ятого каналу;", find("Дем'яна і Дем’яном та В'ячеслава з П'ятого каналу", new Person(1, "Дем'ян", true), new Person(2, "В’ячеслав", true), new Person(-3, "П'ятий канал", true)));
        assertEquals("1:dan;2:Vlad;", find("dan'у відповіли, Vlad'ові теж", new Person(1, "dan", true), new Person(2, "Vlad Kovalenko", true)));
        assertEquals("1:Olena;2:O'Brien;", find("Olena's text for O'Brien", new Person(1, "Olena", true), new Person(2, "O'Brien", true)));
    }

    @Test
    public void sameFirstWord() {
        var people = new Person[]{new Person(1, "Олена Петренко", true), new Person(2, "Олена Іванова", true)};
        assertEquals("2:Олени Іванової;1:Олену Петренко;", find("слова Олени Іванової про Олену Петренко", people));
        // nobody knows which of the two
        assertEquals("0:Олена;", find("Олена питає", people));
        assertEquals("-1:Української правди;-2:Української служби ВВС;", find("За даними Української правди та Української служби ВВС", new Person(-1, "Українська правда", true), new Person(-2, "Українська служба ВВС", true)));
        assertEquals("4:Степану;5:Степан #2;", find("Степану відповів Степан #2", new Person(4, "Степан", true), new Person(5, "Степан #2", true)));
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
