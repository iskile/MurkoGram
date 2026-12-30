package tw.nekomimi.nekogram.summary;

import java.util.function.IntPredicate;

/** What String.codePoints() and chars() are for: Android has them only since version 7, and nothing replaces them on 6. */
final class Letters {

    private Letters() {
    }

    static int count(String text, IntPredicate wanted) {
        int count = 0;
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            count += wanted.test(text.codePointAt(i)) ? 1 : 0;
        }
        return count;
    }

    static boolean any(String text, IntPredicate wanted) {
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            if (wanted.test(text.codePointAt(i))) {
                return true;
            }
        }
        return false;
    }

    static boolean all(String text, IntPredicate wanted) {
        return !any(text, letter -> !wanted.test(letter));
    }

    static String filter(String text, IntPredicate wanted) {
        var filtered = new StringBuilder();
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            if (wanted.test(text.codePointAt(i))) {
                filtered.appendCodePoint(text.codePointAt(i));
            }
        }
        return filtered.toString();
    }
}
