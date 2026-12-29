package tw.nekomimi.nekogram.summary;

import org.json.JSONArray;
import org.json.JSONException;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Which currencies a text names, and what a model is told about their rates. Without Android, so that it can be tested. */
final class Currencies {

    /** The rates of the bank are in it. */
    static final String BASE = "UAH";
    /** The user can choose one of them for the sums in the answers. */
    static final List<String> CHOICE = List.of(BASE, "USD", "EUR", "PLN", "GBP", "CZK", "CHF", "CAD");

    // a text can name every currency of the world
    private static final int MAX_NAMED = 6;
    // "$1,5 млн", "20 тисяч американських доларів"
    private static final int NEAR_NUMBER = 24;
    // the search takes time, and it is done while the window waits
    private static final int MAX_CHARS = 30000;

    private static final Map<Pattern, List<String>> NAMES = new LinkedHashMap<>();

    static {
        // words are matched by their beginnings: the languages of the chats have cases
        name("US\\$|(?<![\\p{L}$])\\$|(?<=\\d[кkмm])\\$|(?<=\\d [кkмm])\\$|(?i:долар|доллар|dollar|(?<!\\p{L})(?:долл?|usd)(?!\\p{L})|(?<!\\p{L})бакс(?!\\p{L}{4})|(?<!\\p{L})bucks)", "USD");
        name("€|(?i:(?<!\\p{L})(?:євро|евро|euros?|eur)(?!\\p{L}))", "EUR");
        name("₴|(?i:(?<!\\p{L})(?:гривн|гривен|грн|hryvn|uah(?!\\p{L})))", BASE);
        name("£|(?i:(?<!\\p{L})фунт|(?<!\\p{L})(?:pounds?|gbp)(?!\\p{L}))", "GBP");
        name("(?i:(?<!\\p{L})(?:zł|злот|zlot|pln(?!\\p{L})))", "PLN");
        name("CA?\\$|(?i:(?:канадськ|канадск)\\p{L}* дол|canadian dollar)", "CAD");
        name("AU?\\$|(?i:(?:австралійськ|австралийск)\\p{L}* дол|australian dollar)", "AUD");
        name("Kč|(?i:(?:чеськ|чешск)\\p{L}* крон|czech (?:crown|korun)|(?<!\\p{L})czk(?!\\p{L}))", "CZK");
        name("(?i:(?<!\\p{L})(?:франк(?:а|и|ів|ов|у)?|francs?|chf)(?!\\p{L}))", "CHF");
        name("₺|(?i:(?<!\\p{L})(?:турецьк|турецк)\\p{L}* л[іи]р|turkish lira)", "TRY");
        name("CN¥|(?i:(?<!\\p{L})(?:юан|yuan))", "CNY");
        name("(?<!CN)¥", "JPY", "CNY");
        name("(?i:(?<!\\p{L})(?:ієн[аиу]?|єн[аиу]?|иен[аыу]?|yens?)(?!\\p{L}))", "JPY");
        name("₪|(?i:(?<!\\p{L})(?:шекел|shekel))", "ILS");
        name("₸|(?i:(?<!\\p{L})(?:тенге|tenge))", "KZT");
        name("₾|(?i:(?<!\\p{L})(?:ларі|лари|lari)(?!\\p{L}))", "GEL");
        name("(?i:(?<!\\p{L})(?:леї|леїв|леев|леями|lei)(?!\\p{L}))", "MDL", "RON");
        name("(?i:(?<!\\p{L})(?:форинт|forint))", "HUF");
        name("(?i:(?<!\\p{L})(?:дирхам|dirham))", "AED");
        name("₹|(?i:(?<!\\p{L})(?:рупі|рупи[йяюе]|rupee))", "INR");
        name("₩", "KRW");
    }

    // small letters are words of a language more often: "try", "all". The usual ones that are not stand above
    private static final Pattern CODE = Pattern.compile("(?<![A-Za-z])[A-Z]{3}(?![A-Za-z])");

    private Currencies() {
    }

    private static void name(String pattern, String... codes) {
        NAMES.put(Pattern.compile(pattern, Pattern.UNICODE_CASE), List.of(codes));
    }

    /** @param rates in {@link #BASE} for one unit */
    record Rates(Map<String, Double> rates, String date) {

        boolean isEmpty() {
            return rates.isEmpty();
        }
    }

    /** What the bank answers with. */
    static Rates parse(String json) throws JSONException {
        var rates = new LinkedHashMap<String, Double>();
        String date = "";
        var array = new JSONArray(json);
        for (int i = 0; i < array.length(); i++) {
            var item = array.getJSONObject(i);
            String code = item.optString("cc");
            double rate = item.optDouble("rate");
            // metals and the money of the IMF are in the list too
            if (code.matches("[A-Z]{3}") && !code.startsWith("X") && rate > 0 && !Double.isInfinite(rate)) {
                rates.put(code, rate);
                String day = item.optString("exchangedate");
                if (day.matches("\\d{2}\\.\\d{2}\\.\\d{4}")) {
                    date = day;
                }
            }
        }
        if (!rates.isEmpty()) {
            rates.put(BASE, 1.0);
        }
        return new Rates(rates, date);
    }

    /** The currencies of the sums in the texts and those that the question names, of the ones that have a rate. */
    static Set<String> find(String question, Iterable<String> texts, Collection<String> known) {
        var near = new StringBuilder(question == null ? "" : question).append('\n');
        for (var text : texts) {
            if (near.length() > MAX_CHARS) {
                break;
            }
            appendNumbers(near, text);
        }
        var found = new LinkedHashSet<String>();
        var code = CODE.matcher(near);
        while (code.find()) {
            if (known.contains(code.group())) {
                found.add(code.group());
            }
        }
        for (var name : NAMES.entrySet()) {
            if (!found.containsAll(name.getValue()) && name.getKey().matcher(near).find()) {
                for (var named : name.getValue()) {
                    if (known.contains(named)) {
                        found.add(named);
                    }
                }
            }
        }
        return found;
    }

    /** Only what stands around the numbers: a chat is long, and there is nothing to count without a number. */
    private static void appendNumbers(StringBuilder near, String text) {
        int end = 0;
        for (int i = 0; text != null && i < text.length() && near.length() <= MAX_CHARS; i++) {
            if (!Character.isDigit(text.charAt(i)) || i + 1 < text.length() && Character.isDigit(text.charAt(i + 1))) {
                continue;
            }
            // the last digit of a number
            int start = Math.max(end, i - NEAR_NUMBER);
            while (start > end && Character.isLetterOrDigit(text.charAt(start - 1))) {
                start--;
            }
            int to = Math.min(text.length(), i + 1 + NEAR_NUMBER);
            while (to < text.length() && Character.isLetterOrDigit(text.charAt(to))) {
                to++;
            }
            if (start > end || end == 0) {
                near.append('\n');
            }
            near.append(text, Math.min(start, to), to);
            end = to;
        }
    }

    /**
     * What a model needs to add the sums in the currency of the user; empty if the texts have no sums in another one.
     *
     * @param question of the user, it can name a currency without a number
     * @param target   the currency of the user
     */
    static String describe(String question, Iterable<String> texts, Rates rates, String target) {
        Double own = rates.rates.get(target);
        if (own == null) {
            return "";
        }
        var lines = new ArrayList<String>();
        for (var code : find(question, texts, rates.rates.keySet())) {
            if (!code.equals(target) && lines.size() < MAX_NAMED) {
                lines.add("1 " + code + " = " + round(rates.rates.get(code) / own) + " " + target);
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "Exchange rates of the National Bank of Ukraine" + (rates.date.isEmpty() ? "" : " for " + rates.date) + ": " + String.join("; ", lines) + ".\n"
                + "When you write a sum in one of these currencies, add in brackets what it is in " + target + ", rounded, with \"≈\": count it only from these rates, and name " + target
                + " as it is usual in the language of the answer. Sums in other currencies stay as they are.\n";
    }

    private static String round(double rate) {
        return new BigDecimal(rate).round(new MathContext(4)).stripTrailingZeros().toPlainString();
    }
}
