package tw.nekomimi.nekogram.summary;

import android.app.Activity;
import android.content.SharedPreferences;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions;
import com.google.mlkit.nl.languageid.LanguageIdentifier;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Tells in which languages the channels of the user write: from their last posts in the database of the app, with the
 * small model of ML Kit that is a part of it. No text leaves the phone, and only the codes of the languages are kept. UI thread.
 */
public final class ChannelLanguages {

    /** @param whole nothing has failed */
    private record Recognized(List<List<String>> channels, boolean whole) {
    }

    private static final long KEEP_MS = 24 * 60 * 60 * 1000L;
    // when the app knows too few posts yet, or something has failed
    private static final long KEEP_SHORT_MS = 10 * 60 * 1000L;
    // the ones with the latest posts, without the archive
    private static final int MAX_CHANNELS = 100;
    private static final int MAX_DIALOGS = 500;
    private static final int POSTS = 10;
    // only one of the pictures of an album has a text
    private static final int ROWS = 25;
    private static final float CONFIDENCE = 0.7f;
    private static final int MAX_WAIT_SECONDS = 5;

    // by the users, for a day
    private static final Map<Long, SearchLanguages.Known> known = new HashMap<>();
    // who waits for them
    private static final Map<Long, List<Consumer<List<String>>>> waiting = new HashMap<>();

    private ChannelLanguages() {
    }

    static void forgetUser(long user) {
        known.remove(user);
        // it is 0 when another device has ended the session, so whoever is not here any more is removed
        var editor = getPreferences().edit();
        for (var key : getPreferences().getAll().keySet()) {
            if (key.equals(String.valueOf(user)) || !isHere(key)) {
                editor.remove(key);
            }
        }
        editor.apply();
    }

    private static boolean isHere(String user) {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (user.equals(String.valueOf(UserConfig.getInstance(account).getClientUserId()))) {
                return true;
            }
        }
        return false;
    }

    private static SharedPreferences getPreferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("channellanguages", Activity.MODE_PRIVATE);
    }

    /** The languages of the setting by their codes, the main one first. At once if they are known already. */
    public static void get(int account, Consumer<List<String>> next) {
        var chosen = SearchLanguages.parse(NekoConfig.aiSearchLanguages);
        if (!chosen.isEmpty()) {
            next.accept(chosen);
        } else if (NekoConfig.aiSearchLanguages.equals(SearchLanguages.ANSWER)) {
            next.accept(Collections.singletonList(normalize(UnreadSummaryHelper.getLanguageCode())));
        } else {
            find(account, next);
        }
    }

    /** The same for a prompt. */
    static void getNames(int account, Consumer<List<String>> next) {
        get(account, languages -> {
            var names = new ArrayList<String>();
            for (var language : languages) {
                names.add(Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH));
            }
            next.accept(names);
        });
    }

    /** The languages of the channels, whatever the setting is. */
    public static void find(int account, Consumer<List<String>> next) {
        long user = UserConfig.getInstance(account).getClientUserId();
        String answer = normalize(UnreadSummaryHelper.getLanguageCode());
        var last = known.computeIfAbsent(user, key -> SearchLanguages.Known.read(getPreferences().getString(String.valueOf(key), null)));
        if (last != null && last.isValid(System.currentTimeMillis(), KEEP_MS, answer)) {
            next.accept(last.languages());
            return;
        }
        var others = waiting.get(user);
        if (others != null) {
            others.add(next);
            return;
        }
        waiting.put(user, new ArrayList<>(Collections.singletonList(next)));
        loadPosts(account, channels -> new Thread(() -> {
            var recognized = recognize(channels);
            var languages = SearchLanguages.choose(answer, recognized.channels);
            boolean sure = recognized.whole && recognized.channels.size() >= SearchLanguages.MIN_CHANNELS;
            AndroidUtilities.runOnUIThread(() -> {
                var found = new SearchLanguages.Known(System.currentTimeMillis() + (sure ? KEEP_MS : KEEP_SHORT_MS), answer, languages);
                boolean isHere = isHere(String.valueOf(user));
                if (isHere) {
                    known.put(user, found);
                }
                if (sure && isHere) {
                    getPreferences().edit().putString(String.valueOf(user), found.write()).apply();
                }
                for (var one : waiting.remove(user)) {
                    one.accept(languages);
                }
            });
        }, "ChannelLanguages").start());
    }

    /** The codes of ML Kit and of old versions of Java are other ones for some of the languages. */
    private static String normalize(String language) {
        return switch (language) {
            case "iw" -> "he";
            case "in" -> "id";
            case "ji" -> "yi";
            default -> language;
        };
    }

    /** Channel by channel, the chats of the app need the database too. */
    private static void loadPosts(int account, Consumer<List<List<String>>> next) {
        var storage = MessagesStorage.getInstance(account);
        var channels = new ArrayList<List<String>>();
        storage.getStorageQueue().postRunnable(() -> {
            var dialogs = new ArrayList<Long>();
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT did FROM dialogs WHERE did < 0 AND folder_id = 0 ORDER BY date DESC LIMIT " + MAX_DIALOGS);
                while (cursor.next()) {
                    dialogs.add(cursor.longValue(0));
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            readNext(storage, dialogs, 0, channels, () -> AndroidUtilities.runOnUIThread(() -> next.accept(channels)));
        });
    }

    /** What the app has asked the database for meanwhile goes first. */
    private static void readNext(MessagesStorage storage, List<Long> dialogs, int index, List<List<String>> channels, Runnable next) {
        if (index == dialogs.size() || channels.size() == MAX_CHANNELS) {
            next.run();
            return;
        }
        var posts = readPosts(storage, dialogs.get(index));
        if (!posts.isEmpty()) {
            channels.add(posts);
        }
        storage.getStorageQueue().postRunnable(() -> readNext(storage, dialogs, index + 1, channels, next));
    }

    /** The beginnings of the last posts, empty for a group. */
    private static List<String> readPosts(MessagesStorage storage, long dialogId) {
        var posts = new ArrayList<String>();
        SQLiteCursor cursor = null;
        try {
            cursor = storage.getDatabase().queryFinalized("SELECT data FROM messages_v2 WHERE uid = ? ORDER BY mid DESC LIMIT " + ROWS, dialogId);
            while (cursor.next()) {
                var data = cursor.byteBufferValue(0);
                if (data == null) {
                    continue;
                }
                var message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                data.reuse();
                if (message == null || message instanceof TLRPC.TL_messageService || message.message == null) {
                    continue;
                }
                if (!message.post) {
                    break;
                }
                if (!message.message.isEmpty()) {
                    posts.add(message.message.substring(0, Math.min(message.message.length(), SearchLanguages.MAX_POST_CHARS)));
                }
            }
        } catch (Throwable e) {
            // of the next channel, not of the app
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        return posts;
    }

    /** Not on the UI thread. */
    private static Recognized recognize(List<List<String>> channels) {
        var recognized = new ArrayList<List<String>>();
        boolean whole = true;
        try (var client = LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder().setConfidenceThreshold(CONFIDENCE).build())) {
            for (var posts : channels) {
                var languages = new ArrayList<String>();
                int read = 0;
                for (var post : posts) {
                    String sample = SearchLanguages.getSample(post);
                    if (sample.isEmpty() || read++ >= POSTS) {
                        continue;
                    }
                    try {
                        String language = Tasks.await(client.identifyLanguage(sample), MAX_WAIT_SECONDS, TimeUnit.SECONDS);
                        // words in the letters of another language are taken for almost anything
                        if (!language.equals(LanguageIdentifier.UNDETERMINED_LANGUAGE_TAG) && !language.endsWith("-Latn")) {
                            languages.add(normalize(language));
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                        if (!whole) {
                            // not by chance
                            return new Recognized(recognized, false);
                        }
                        whole = false;
                    }
                }
                if (!languages.isEmpty()) {
                    recognized.add(SearchLanguages.getMain(languages));
                }
            }
        } catch (Throwable e) {
            // the language of the answers is there in any case
            FileLog.e(e);
            whole = false;
        }
        return new Recognized(recognized, whole);
    }
}
