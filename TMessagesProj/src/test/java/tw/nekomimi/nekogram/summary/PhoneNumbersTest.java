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
}
