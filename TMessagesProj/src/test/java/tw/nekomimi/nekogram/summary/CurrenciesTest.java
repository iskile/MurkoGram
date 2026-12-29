package tw.nekomimi.nekogram.summary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Set;

public class CurrenciesTest {

    private static final String JSON = "[{\"r030\":840,\"txt\":\"Долар США\",\"rate\":44.969,\"cc\":\"USD\",\"exchangedate\":\"29.12.2026\",\"special\":null},"
            + "{\"rate\":48.029,\"cc\":\"EUR\",\"exchangedate\":\"29.12.2026\"},{\"rate\":0.28761,\"cc\":\"JPY\"},{\"rate\":6.5,\"cc\":\"CNY\"},{\"rate\":1.03,\"cc\":\"TRY\"},"
            + "{\"rate\":4300,\"cc\":\"XAU\"},{\"rate\":0,\"cc\":\"GBP\"},{\"rate\":0.0017,\"cc\":\"VND\"}]";

    private static Set<String> find(String text) {
        return Currencies.find(text, List.of(), List.of("USD", "EUR", "UAH", "GBP", "PLN", "CAD", "CZK", "JPY", "CNY", "TRY", "CHF", "MDL", "RON", "ILS"));
    }

    @Test
    public void ratesAreRead() throws Exception {
        var rates = Currencies.parse(JSON);
        assertEquals("29.12.2026", rates.date());
        assertEquals(44.969, rates.rates().get("USD"), 0);
        assertEquals(1, rates.rates().get("UAH"), 0);
        assertFalse(rates.rates().containsKey("XAU"));
        assertFalse(rates.rates().containsKey("GBP"));
        assertTrue(Currencies.parse("[]").isEmpty());
    }

    @Test
    public void currenciesAreFoundByCodesSignsAndWords() {
        assertEquals(Set.of("USD"), find("коштує $100"));
        assertEquals(Set.of("USD"), find("100 доларів на місяць"));
        assertEquals(Set.of("USD"), find("десь 20 баксів"));
        assertEquals(Set.of("USD"), find("US$5"));
        assertEquals(Set.of("EUR"), find("Квиток 30€ або тридцять євро"));
        assertEquals(Set.of("UAH"), find("500 грн"));
        assertEquals(Set.of("PLN"), find("50 zł, тобто п'ятдесят злотих"));
        assertEquals(Set.of("CAD"), find("C$10"));
        assertEquals(Set.of("JPY", "CNY"), find("¥3000"));
        assertEquals(Set.of("CNY"), find("CN¥3000"));
        assertEquals(Set.of("TRY"), find("100 TRY"));
        assertEquals(Set.of("GBP"), find("20 pounds"));
        assertEquals(Set.of("USD"), find("Бюджет 100 млн дол. США"));
        assertEquals(Set.of("USD"), find("5000 долл"));
        assertEquals(Set.of("USD"), find("зарплата 5к$"));
        assertEquals(Set.of("USD", "EUR", "PLN"), find("800 usd/міс, від 300 eur, 3500pln"));
        assertEquals(Set.of("JPY"), find("1000 ієн"));
    }

    @Test
    public void otherWordsAreNotCurrencies() {
        assertEquals(Set.of(), find("Європа й Євросоюз, лірика, долина, доля, try all of it, вона пішла вон, фунікулер"));
        assertEquals(Set.of(), find("DUSD і USDT, 5 BTC"));
        assertEquals(Set.of(), find("pounding, european, frankly"));
    }

    @Test
    public void onlySumsOfTheChatCount() {
        var known = List.of("USD", "EUR", "GBP");
        var words = "дуже довга розмова про життя без жодного числа, ".repeat(4);
        assertEquals(Set.of("USD"), Currencies.find("скільки це?", List.of(words + "$1 200 на місяць" + words, "долар росте, а євро ні"), known));
        assertEquals(Set.of("EUR"), Currencies.find("а в євро?", List.of("300 грн"), known));
        assertEquals(Set.of("USD", "GBP"), Currencies.find(null, List.of("від 20 тисяч американських доларів" + words + "до £7,5"), known));
        assertEquals(Set.of(), Currencies.find("", List.of("зустріч о 18:30, " + words + "долар"), known));
    }

    @Test
    public void modelGetsOnlyWhatItNeeds() throws Exception {
        var rates = Currencies.parse(JSON);
        var text = Currencies.describe(null, List.of("100 USD, 20 € і 300 грн"), rates, "UAH");
        assertTrue(text, text.startsWith("Exchange rates of the National Bank of Ukraine for 29.12.2026: 1 USD = 44.97 UAH; 1 EUR = 48.03 UAH.\n"));
        assertEquals("", Currencies.describe(null, List.of("300 грн", "без грошей"), rates, "UAH"));
        assertTrue(Currencies.describe(null, List.of("300 грн"), rates, "USD").contains("1 UAH = 0.02224 USD."));
        assertTrue(Currencies.describe(null, List.of("5 VND"), rates, "UAH").contains("1 VND = 0.0017 UAH."));
        // a currency without a rate
        assertEquals("", Currencies.describe(null, List.of("100 USD"), rates, "PLN"));
    }

    @Test
    public void everyChoiceIsNotABaseTwice() {
        assertEquals(Currencies.CHOICE.size(), Set.copyOf(Currencies.CHOICE).size());
        assertEquals("UAH", Currencies.CHOICE.get(0));
    }
}
