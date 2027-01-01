package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.List;

public class PhoneNumbersTest {

    private static String hide(String text, String... sources) {
        return PhoneNumbers.hideUnknown(text, List.of(sources), "[?]");
    }

    @Test
    public void numberOfAMessageStays() {
        assertEquals("Таксі: 050 123 45 67", hide("Таксі: 050 123 45 67", "пишіть на 0501234567"));
        assertEquals("+38 (050) 123-45-67 {3}", hide("+38 (050) 123-45-67 {3}", "тел. 050-123-45-67, 095 765 43 21"));
        assertEquals("095.765.43.21", hide("095.765.43.21", "тел. 050-123-45-67, 095 765 43 21"));
    }

    @Test
    public void madeUpNumberIsHidden() {
        assertEquals("Таксі: [?] або 050 123 45 67.", hide("Таксі: 050 123 45 76 або 050 123 45 67.", "0501234567"));
        assertEquals("[?]", hide("+48 601 234 567"));
        assertEquals("Марина [?], [?]", hide("Марина (050) 1112233, 380671112233", "Марина, 050 111 22 34"));
    }

    @Test
    public void otherNumbersAreNoPhones() {
        for (var text : new String[]{"Зібрали 1 500 000 грн", "01.01.2027 18:00", "2027-01-01 08", "Працює 08.00-20.00", "Рахунок 4149 4999 1234 5678", "{12} {15} {1234567}", "о 08:00, 09:30", "пів 0,5 кг"}) {
            assertEquals(text, hide(text));
        }
    }

    @Test
    public void figureNextToANumberIsNoPartOfIt() {
        for (var number : new String[]{"+380501234567", "+380 50 123 45 67", "(050) 123-45-67", "050 123 45 67"}) {
            for (var rest : new String[]{" (3 учасники)", " – 3 учасники", " 24/7", " - 100 грн", "\n2. Таксі", " 095 765 43 21"}) {
                assertEquals(number + rest, hide(number + rest, "таксі +380501234567, 095-765-43-21"));
                assertEquals("1. " + number + rest, hide("1. " + number + rest, "таксі +380501234567, 095-765-43-21"));
            }
        }
    }

    @Test
    public void madeUpNumberNextToAFigureIsHidden() {
        var known = "050 123 45 67";
        assertEquals("Таксі [?] (3 учасники)", hide("Таксі 050 123 45 99 (3 учасники)", known));
        assertEquals("[?] – 2 учасники", hide("050 123 45 99 – 2 учасники", known));
        assertEquals("[?] 24/7", hide("050 123 45 99 24/7", known));
        assertEquals("1. [?]", hide("1. 050 123 45 99", known));
        assertEquals("[?] [?]", hide("050 123 45 99 067 765 43 99", known));
        assertEquals("[?]\n[?]", hide("050 123 45 99\n(067) 765-43-99", known));
        assertEquals("050 123 45 67, [?]", hide("050 123 45 67, +380671234567", known));
        assertEquals("(Марина [?])", hide("(Марина 050 123 45 99)", known));
        assertEquals("([?], Марина)", hide("(050 123 45 99, Марина)", known));
        assertEquals("[?] або", hide("+49 30 1234567 або", known));
    }

    @Test
    public void numbersAreWrittenInManyWays() {
        for (var source : new String[]{"066/123/45/67", "066/1234567", "066_123_45_67", "066—123—45—67", "066*123*45*67", "066\u200b1234567", "+38 (066) 123.45.67", "ТАКСІ0661234567",
                "0\ufe0f\u20e36\ufe0f\u20e36\ufe0f\u20e31\ufe0f\u20e32\ufe0f\u20e33\ufe0f\u20e34\ufe0f\u20e35\ufe0f\u20e36\ufe0f\u20e37\ufe0f\u20e3", "０６６１２３４５６７"}) {
            assertEquals(source, "066 123 45 67", hide("066 123 45 67", source));
            assertEquals(source, "[?]", hide("066 123 45 76", source));
        }
    }

    @Test
    public void hoursAndSumsStay() {
        for (var text : new String[]{"Світла не буде 08.00-12.00 24 грудня", "08.00–12.00 (15 вулиць)", "+25 (08.00-18.00)", "+1 500 000 грн", "80 000 000 000 грн", "0 800 1200", "24.12.2026 08.00 – 25.12.2026 12.00", "з 08.00 до 12.00 і 15.00-18.00 27/12/2026",
                "4149 4999 0501 2345"}) {
            assertEquals(text, hide(text));
        }
    }

    @Test
    public void figuresBeforeANumberDoNotSpoilIt() {
        for (var text : new String[]{"Таксі «Люкс» (07–22) 050 123 45 67", "Таксі «Люкс» 08-20 050-123-45-67", "Таксі 5-05-05 / 050 123 45 67 {3} {7}", "каб. 05 050 123 45 67", "до 20 0501234567", "24/7 +380 50 123 45 67"}) {
            assertEquals(text, hide(text, "Люкс, 0501234567", "в них ще є 5-05-05", "вони з 8 до 20"));
            var wrong = text.replaceFirst("67(?= \\{|$)", "76");
            assertEquals(wrong, 1, hide(wrong, "Люкс, 0501234567").split("\\[\\?]", -1).length - 1);
            assertEquals(wrong, -1, hide(wrong, "Люкс, 0501234567").indexOf("76"));
        }
    }

    @Test
    public void numberWithADigitTooManyOrTooFewIsHidden() {
        for (var text : new String[]{"+380 50 555 555 55", "+38 (050) 555-555-55", "+380 50 123 45 678", "+380 50 123 45 6", "050 555 555 55", "050 123 45 6", "05012345678", "+380501234567 8".replace(" ", "")}) {
            assertEquals(text, "[?]", hide(text, "050 555 55 55", "0501234567"));
        }
        // the message itself has it so
        assertEquals("050 123 45 678", hide("050 123 45 678", "тел. 050 123 45 678"));
    }

    @Test
    public void foreignNumberIsComparedToItsEnd() {
        for (var number : new String[]{"+375 29 123-45-67", "+420 601 123 456", "+48 60 123 45 67", "+49 151 234 567 89", "+972 50 123 45 67", "+90 532 123 45 67", "+33 6 12 34 56 78", "+34 612 34 56 78", "+421 901 123 456", "+995 555 12 34 56", "+48 601 234 567", "+1 212 555 01 23", "+49 (30) 1234 5678"}) {
            int length = number.length();
            var wrong = number.substring(0, length - 2) + number.charAt(length - 1) + number.charAt(length - 2);
            for (var rest : new String[]{"", " (3 учасники)", " – 3 учасники", " 24/7", ", Марина"}) {
                assertEquals(number + rest, hide(number + rest, "Марина " + number + ", пишіть"));
                assertEquals("[?]" + rest, hide(wrong + rest, "Марина " + number + ", пишіть"));
                assertEquals("[?]" + rest, hide(number + rest));
            }
            // without the code of the country
            assertEquals(number, hide(number, number.replaceAll("[^\\d]", "").substring(1) + " Марина"));
        }
    }

    @Test
    public void spacesAndLinesOfAnAdvertisement() {
        for (var source : new String[]{"(067) - 123-45-67", "(067) - 123 - 45 - 67", "+38 (067) - 123 - 45 - 67", "067 -- 123 -- 4567", "067 .. 123 45 67", "67 123 45 67"}) {
            assertEquals(source, "067 123 45 67", hide("067 123 45 67", source));
            assertEquals(source, "[?]", hide("067 123 45 76", source));
        }
    }

    @Test
    public void hoursWithoutMinutesAndRangesStay() {
        for (var text : new String[]{"Світла не буде: 01-04 / 07-10 / 13-16 / 19-22", "02-06 10-14 18-22", "Зарплата +20 000 – 25 000 грн", "80 000 – 120 500 грн", "380 000 000 000 грн", "UA21 3223 1300 0002 6007 2335 66001", "№ 000123456", "автобуси 1, 3, 5/7"}) {
            assertEquals(text, hide(text));
        }
    }

    @Test
    public void aLongListIsNoProblem() {
        var text = "1 2 ".repeat(20000);
        assertEquals(text, hide(text, text));
    }

    @Test
    public void wrongNumberBeforeARealOneIsHidden() {
        assertEquals("[?] / 095 111 22 33", hide("067 123 45 38 / 095 111 22 33", "067 123 45 83", "095 111 22 33"));
        assertEquals("38 095 111 22 33, 8 (095) 111-22-33", hide("38 095 111 22 33, 8 (095) 111-22-33", "095 111 22 33"));
        // no date
        assertEquals("[?]", hide("074-1123-45-67", "0741234567"));
        assertEquals("2026-12-24 08-20 095 111 22 33", hide("2026-12-24 08-20 095 111 22 33", "0951112233"));
    }
}
