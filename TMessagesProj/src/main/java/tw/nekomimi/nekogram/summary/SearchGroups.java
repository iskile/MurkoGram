package tw.nekomimi.nekogram.summary;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The groups that "Find in channels and groups" may read: a public one until the user leaves it out, for everybody can read
 * it, and a closed one only if the user has chosen it.
 */
public final class SearchGroups {

    private static final Pattern SEPARATOR = Pattern.compile(",");
    private static final Pattern PARTS = Pattern.compile(";");

    private final Set<Long> chosen;
    private final Set<Long> left;

    private SearchGroups(Set<Long> chosen, Set<Long> left) {
        this.chosen = chosen;
        this.left = left;
    }

    /** @param text see {@link #write} */
    public static SearchGroups read(String text) {
        var parts = PARTS.split(text == null ? "" : text, 2);
        return new SearchGroups(readIds(parts[0]), readIds(parts.length > 1 ? parts[1] : ""));
    }

    private static Set<Long> readIds(String text) {
        var ids = new LinkedHashSet<Long>();
        for (var id : SEPARATOR.split(text)) {
            try {
                ids.add(Long.parseLong(id.trim()));
            } catch (NumberFormatException ignore) {
                // nothing is chosen, or it is broken: then it is not read
            }
        }
        return ids;
    }

    public String write() {
        return join(chosen) + ";" + join(left);
    }

    private static String join(Set<Long> ids) {
        var text = new StringBuilder();
        for (long id : ids) {
            text.append(text.length() == 0 ? "" : ",").append(id);
        }
        return text.toString();
    }

    public boolean isOn(long dialogId, boolean isPublic) {
        return isPublic ? !left.contains(dialogId) : chosen.contains(dialogId);
    }

    /**
     * @param marked  the ones that the user has marked
     * @param offered all that the user has seen: nothing is known about the others
     * @param open    the public ones of them
     */
    public static SearchGroups choose(SearchGroups last, Collection<Long> marked, Collection<Long> offered, Collection<Long> open) {
        var chosen = new LinkedHashSet<>(last.chosen);
        var left = new LinkedHashSet<>(last.left);
        chosen.removeAll(offered);
        left.removeAll(offered);
        for (long id : offered) {
            if (marked.contains(id)) {
                if (!open.contains(id)) {
                    chosen.add(id);
                }
            } else {
                // also a closed one: it can become public, and the user has not wanted it
                left.add(id);
            }
        }
        return new SearchGroups(Collections.unmodifiableSet(chosen), Collections.unmodifiableSet(left));
    }

    /** @param stem see {@link #getStem} */
    public static boolean isOfTown(String title, String stem) {
        return !stem.isEmpty() && title != null && title.toLowerCase(Locale.ROOT).contains(stem);
    }

    /** "Вінниця" is in "Підслухано у Вінниці" too: the ending is left out. */
    public static String getStem(String town) {
        town = town == null ? "" : town.trim().toLowerCase(Locale.ROOT);
        return town.length() > 5 ? town.substring(0, town.length() - 2) : town;
    }
}
