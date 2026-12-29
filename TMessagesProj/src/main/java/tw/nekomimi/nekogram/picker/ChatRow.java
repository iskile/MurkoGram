package tw.nekomimi.nekogram.picker;

/**
 * A chat in a list to choose from.
 *
 * @param key      the title for the search, in lower case and in Latin letters
 * @param username without the @, in lower case
 * @param count    the number on the badge, 0 for a chat that is only marked as unread
 */
record ChatRow(long id, String title, String key, String username, boolean archived, boolean unread, int count, boolean muted) {

    /** Every word of the query begins a word of the title, or the query begins the username. */
    boolean matches(String query) {
        var text = query.trim();
        boolean byUsername = text.startsWith("@");
        if (byUsername) {
            text = text.substring(1);
        }
        if (text.isEmpty() || username.startsWith(text)) {
            return true;
        }
        if (byUsername) {
            return false;
        }
        for (var word : text.split("\\s+")) {
            if (!hasWord(word)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasWord(String start) {
        for (int i = key.indexOf(start); i >= 0; i = key.indexOf(start, i + 1)) {
            if (i == 0 || !Character.isLetterOrDigit(key.codePointBefore(i))) {
                return true;
            }
        }
        return false;
    }
}
