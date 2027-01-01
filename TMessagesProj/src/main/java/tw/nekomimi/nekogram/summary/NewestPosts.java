package tw.nekomimi.nekogram.summary;

import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The newest posts of the channels as they are, without a search: for a question that names nothing to look for, and for
 * what goes on at this moment and is called in another way than the model thinks. UI thread.
 */
final class NewestPosts {

    interface Listener {

        /** @param channel how many of them have been read already, with this one */
        void onPosts(TLRPC.messages_Messages posts, int channel, int channels);

        /**
         * @param more    there are posts that have not been read, or channels
         * @param refused Telegram has stopped it
         */
        void onEnd(boolean more, boolean refused);
    }

    /** The ones that have written last. */
    private static final int MAX_CHANNELS = 40;
    // for a question about several days
    private static final int MAX_REQUESTS = 60;
    private static final int AT_ONCE = 4;
    private static final int MAX_DIALOGS = 500;
    private static final int POSTS = 50;
    private static final int POSTS_OF_DAYS = 100;

    private record Request(long dialogId, SearchPlan.Range time) {
    }

    private final int account;
    private final List<SearchPlan.Range> times;
    private final Listener listener;
    private final ArrayDeque<Request> queue = new ArrayDeque<>();
    private final Set<Integer> tokens = new HashSet<>();
    private final int limit;
    private int count;
    private int answered;
    private boolean more;
    private boolean refused;
    private boolean cancelled;

    /** @param times see {@link SearchPlan#getTimes} */
    NewestPosts(int account, List<SearchPlan.Range> times, Listener listener) {
        this.account = account;
        this.times = times;
        this.listener = listener;
        // the newest ones of a busy channel are of the last hour anyway
        limit = times.size() == 1 && times.get(0).before() == 0 ? POSTS : POSTS_OF_DAYS;
    }

    void load() {
        int after = Integer.MAX_VALUE;
        for (var time : times) {
            after = Math.min(after, time.after());
        }
        findChannels(after, channels -> {
            if (cancelled) {
                return;
            }
            int max = Math.min(MAX_CHANNELS, MAX_REQUESTS / times.size());
            more = channels.size() > max;
            for (var time : times) {
                for (long channel : channels.subList(0, Math.min(max, channels.size()))) {
                    queue.add(new Request(channel, time));
                }
            }
            count = queue.size();
            if (count == 0) {
                listener.onEnd(false, false);
                return;
            }
            for (int i = 0; i < AT_ONCE; i++) {
                requestNext();
            }
        });
    }

    void cancel() {
        cancelled = true;
        queue.clear();
        for (int token : tokens) {
            ConnectionsManager.getInstance(account).cancelRequest(token, true);
        }
        tokens.clear();
    }

    private void requestNext() {
        var next = queue.poll();
        if (next == null) {
            return;
        }
        var controller = MessagesController.getInstance(account);
        var request = new TLRPC.TL_messages_getHistory();
        request.peer = controller.getInputPeer(next.dialogId);
        request.offset_date = next.time.before();
        request.limit = limit;
        int[] token = new int[1];
        token[0] = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (cancelled) {
                return;
            }
            tokens.remove(token[0]);
            answered++;
            if (response instanceof TLRPC.messages_Messages posts) {
                int oldest = Integer.MAX_VALUE;
                for (var message : posts.messages) {
                    oldest = Math.min(oldest, message.date);
                }
                more |= posts.messages.size() >= limit && oldest > next.time.after();
                // those of a quiet channel can be of last month
                posts.messages.removeIf(message -> !next.time.contains(message.date));
                listener.onPosts(posts, answered, count);
            } else if (error != null) {
                FileLog.e("cannot read the newest posts of a channel: " + error.text);
                more = true;
                if (PostSearch.isRefused(error)) {
                    // the others would fail too
                    refused = true;
                    queue.clear();
                }
            }
            if (cancelled) {
                return;
            }
            if (queue.isEmpty() && tokens.isEmpty()) {
                listener.onEnd(more, refused);
            } else {
                requestNext();
            }
        }), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        tokens.add(token[0]);
    }

    /**
     * The channels that have written since this time, the last one first: not from the archive, not the ones that get the
     * digests of the app, and not those that may not be copied, which would lock the whole window.
     */
    private void findChannels(int after, Consumer<List<Long>> next) {
        var storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            var dialogs = new ArrayList<Long>();
            var chats = new ArrayList<TLRPC.Chat>();
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT did FROM dialogs WHERE did < 0 AND folder_id = 0 AND date >= ? ORDER BY date DESC LIMIT " + MAX_DIALOGS, after);
                while (cursor.next()) {
                    dialogs.add(cursor.longValue(0));
                }
                cursor.dispose();
                cursor = null;
                var ids = new ArrayList<Long>();
                for (long dialogId : dialogs) {
                    ids.add(-dialogId);
                }
                storage.getChatsInternal(TextUtils.join(",", ids), chats);
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                var controller = MessagesController.getInstance(account);
                controller.putChats(chats, true);
                var known = new HashMap<Long, TLRPC.Chat>();
                for (var chat : chats) {
                    known.put(chat.id, chat);
                }
                var channels = new ArrayList<Long>();
                for (long dialogId : dialogs) {
                    // what the app has in memory is newer
                    var chat = controller.getChat(-dialogId);
                    chat = chat == null ? known.get(-dialogId) : chat;
                    if (ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isNotInChat(chat) && !chat.noforwards && !controller.isPeerNoForwards(dialogId) && !DailyDigest.hasPosts(account, dialogId)) {
                        channels.add(dialogId);
                    }
                }
                next.accept(channels);
            });
        });
    }
}
