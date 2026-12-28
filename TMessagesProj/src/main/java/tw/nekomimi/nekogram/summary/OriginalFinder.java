package tw.nekomimi.nekogram.summary;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.TypefaceSpan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Looks for the post that a message was copied from: in the chats of the user and, if it is not there, in all public
 * channels. The second search belongs to Telegram Premium and has a few free tries a day; stars are never spent.
 */
public final class OriginalFinder {

    private static final int LIMIT = 50;
    private static final int MAX_SHOWN = 10;
    private static final int MAX_SNIPPET = 140;

    /** A post with the same text; the first one of a chat. */
    private record Copy(long dialogId, int id, int date, String text) {
    }

    private final int account;
    private final MessageObject message;
    private final String text;
    private final List<String> queries;
    // by chats
    private final Map<Long, Copy> copies = new HashMap<>();
    private BaseFragment fragment;
    private SummaryBottomSheet sheet;
    private boolean leaves;
    private int shownScroll;
    private int requestToken;
    private boolean searched;
    // at least one of the searches
    private boolean answered;
    // the next query for all the public channels
    private int publicIndex;
    private String note = "";

    private OriginalFinder(int account, MessageObject message) {
        this.account = account;
        this.message = message;
        text = UnreadSummaryHelper.getText(message.messageOwner);
        queries = TextCopies.getQueries(text);
        addSource(message.messageOwner);
    }

    /** There are enough words to tell it from other messages. The words of a secret chat are not searched for. */
    public static boolean canFind(MessageObject message) {
        return message != null && message.messageOwner != null && !(message.messageOwner instanceof TLRPC.TL_messageService) && !message.isSponsored()
                && message.isSent() && !DialogObject.isEncryptedDialog(message.getDialogId())
                && TextCopies.getWords(UnreadSummaryHelper.getText(message.messageOwner)).size() >= TextCopies.MIN_WORDS;
    }

    public static void find(BaseFragment fragment, MessageObject message) {
        if (fragment.getParentActivity() != null) {
            new OriginalFinder(fragment.getCurrentAccount(), message).open(fragment);
        }
    }

    /** @return false if the screen cannot show it yet */
    private boolean open(BaseFragment fragment) {
        var created = new SummaryBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(R.string.FindOriginal), getSnippet(text));
        created.setOnDismissListener((Runnable) () -> close(created));
        this.fragment = fragment;
        sheet = created;
        int scroll = shownScroll;
        if (fragment.showDialog(created) == null) {
            close(created);
            return false;
        }
        if (searched) {
            present();
            if (scroll > 0) {
                created.setTextScroll(scroll);
            }
        } else {
            searchChats(0);
        }
        return true;
    }

    private void close(SummaryBottomSheet closed) {
        if (sheet != closed) {
            return;
        }
        if (requestToken != 0) {
            ConnectionsManager.getInstance(account).cancelRequest(requestToken, true);
            requestToken = 0;
        }
        shownScroll = sheet.getTextScroll();
        if (leaves) {
            var from = fragment;
            UnreadSummaryHelper.watchLeaving(from, new UnreadSummaryHelper.Returning() {
                @Override
                public boolean isOpen() {
                    return OriginalFinder.this.fragment != null;
                }

                @Override
                public boolean reopen() {
                    return open(from);
                }
            });
        }
        leaves = false;
        sheet = null;
        fragment = null;
    }


    private void send(TLObject request, Utilities.Callback2<TLObject, TLRPC.TL_error> callback) {
        var asked = sheet;
        requestToken = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (sheet == asked && sheet != null) {
                requestToken = 0;
                callback.run(response, error);
            }
        }));
    }

    private void searchChats(int index) {
        if (index >= queries.size() || !copies.isEmpty() && index > 1) {
            searched = true;
            if (copies.isEmpty() && UserConfig.getInstance(account).isPremium()) {
                searchPublic();
            } else {
                present();
            }
            return;
        }
        sheet.showLoading(LocaleController.getString(R.string.FindOriginalChats));
        var request = new TLRPC.TL_messages_searchGlobal();
        request.q = queries.get(index);
        request.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        request.offset_peer = new TLRPC.TL_inputPeerEmpty();
        request.limit = LIMIT;
        send(request, (response, error) -> {
            if (response instanceof TLRPC.messages_Messages found) {
                answered = true;
                add(found);
            } else if (error != null) {
                FileLog.e("cannot search for the original: " + error.text);
            }
            searchChats(index + 1);
        });
    }

    /** In all the public channels, as long as it costs nothing. */
    private void searchPublic() {
        if (publicIndex >= queries.size()) {
            present();
            return;
        }
        if (copies.isEmpty()) {
            sheet.showLoading(LocaleController.getString(R.string.FindOriginalPublic));
        } else {
            sheet.showMoreLoading(LocaleController.getString(R.string.FindOriginalPublic));
        }
        String query = queries.get(publicIndex);
        var check = new TLRPC.TL_channels_checkSearchPostsFlood();
        check.flags |= 1;
        check.query = query;
        send(check, (response, error) -> {
            if (!(response instanceof TLRPC.SearchPostsFlood flood)) {
                note = LocaleController.getString(R.string.FindOriginalFailed);
                present();
                return;
            }
            if (!flood.query_is_free && flood.remains <= 0) {
                note = LocaleController.getString(R.string.FindOriginalNoTries);
                publicIndex = queries.size();
                present();
                return;
            }
            var request = new TLRPC.TL_channels_searchPosts();
            request.flags |= 2;
            request.query = query;
            request.offset_peer = new TLRPC.TL_inputPeerEmpty();
            request.limit = LIMIT;
            send(request, (posts, failure) -> {
                if (posts instanceof TLRPC.messages_Messages found) {
                    publicIndex++;
                    answered = true;
                    add(found);
                    int left = found.search_flood != null ? found.search_flood.remains : flood.query_is_free ? flood.remains : flood.remains - 1;
                    note = LocaleController.formatString(R.string.FindOriginalTries, Math.max(0, left));
                } else {
                    note = LocaleController.getString(R.string.FindOriginalFailed);
                }
                present();
            });
        });
    }

    private void add(TLRPC.messages_Messages found) {
        var controller = MessagesController.getInstance(account);
        controller.putUsers(found.users, false);
        controller.putChats(found.chats, false);
        for (var other : found.messages) {
            long dialogId = MessageObject.getDialogId(other);
            // people send each other what they have read, that is not the original
            if (dialogId >= 0 || dialogId == message.getDialogId() && other.id == message.getId()) {
                continue;
            }
            String otherText = UnreadSummaryHelper.getText(other);
            if (TextCopies.isCopy(text, otherText)) {
                add(new Copy(dialogId, other.id, other.date, otherText));
                addSource(other);
            }
        }
    }

    /** A forwarded message names the post itself. */
    private void addSource(TLRPC.Message forwarded) {
        var from = forwarded.fwd_from;
        if (from != null && from.from_id instanceof TLRPC.TL_peerChannel channel && from.channel_post != 0) {
            add(new Copy(-channel.channel_id, from.channel_post, from.date, UnreadSummaryHelper.getText(forwarded)));
        }
    }

    private void add(Copy copy) {
        var other = copies.get(copy.dialogId);
        if (other == null || copy.date < other.date || copy.date == other.date && copy.id < other.id) {
            copies.put(copy.dialogId, copy);
        }
    }

    private static String getSnippet(String text) {
        String line = text.trim().replaceAll("\\s+", " ");
        return line.length() > MAX_SNIPPET ? line.substring(0, MAX_SNIPPET).trim() + "…" : line;
    }

    private void present() {
        var sorted = new ArrayList<>(copies.values());
        sorted.sort((a, b) -> a.date != b.date ? Integer.compare(a.date, b.date) : Long.compare(b.dialogId, a.dialogId));
        var result = new SpannableStringBuilder();
        // the message itself can be the first one
        boolean isFirst = sorted.isEmpty() || sorted.get(0).date > message.messageOwner.date;
        if (sorted.isEmpty()) {
            result.append(LocaleController.getString(answered ? R.string.FindOriginalNothing : R.string.FindOriginalFailed));
        } else if (isFirst) {
            result.append(LocaleController.getString(R.string.FindOriginalFirst));
        }
        for (int i = 0; i < sorted.size() && i < MAX_SHOWN; i++) {
            if (i == 0 && !isFirst || i == (isFirst ? 0 : 1)) {
                result.append(result.length() == 0 ? "" : i == 0 ? "\n\n" : "\n");
                appendBold(result, LocaleController.getString(i == 0 && !isFirst ? R.string.FindOriginalEarliest : R.string.FindOriginalOthers));
            }
            result.append("\n");
            append(result, sorted.get(i));
        }
        if (!sorted.isEmpty()) {
            result.delete(result.length() - 1, result.length());
        }
        boolean isPremium = UserConfig.getInstance(account).isPremium();
        String more = isPremium && publicIndex < queries.size() ? LocaleController.getString(publicIndex == 0 ? R.string.FindOriginalPublicButton : R.string.FindOriginalPublicMore) : null;
        sheet.setCopyable(false);
        String failed = LocaleController.getString(R.string.FindOriginalFailed);
        String about = isPremium ? note : LocaleController.getString(R.string.FindOriginalPremium);
        sheet.showResult(result, !answered && (!isPremium || note.equals(failed)) ? "" : about, more, this::searchPublic, -1);
    }

    private static void appendBold(SpannableStringBuilder result, String heading) {
        int start = result.length();
        result.append(heading);
        result.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void append(SpannableStringBuilder result, Copy copy) {
        // a forwarded message can be from a channel that the user has never opened
        boolean isKnown = UnreadSummaryHelper.hasProfile(fragment, copy.dialogId);
        int start = result.length();
        Runnable open = () -> {
            var from = fragment;
            if (from != null) {
                leaves = true;
                sheet.dismiss();
                UnreadSummaryHelper.openMessage(from, copy.dialogId, 0, copy.id);
            }
        };
        if (isKnown) {
            result.append(UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(account), copy.dialogId));
            result.setSpan(new SummaryBottomSheet.ActionSpan(true, open), start, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            result.append(LocaleController.getString(R.string.FindOriginalUnknown));
        }
        result.append(" · ").append(LocaleController.formatDateTime(copy.date, true)).append("\n");
        // the line break is as small as the text, otherwise the last line is higher than the others
        SummaryBottomSheet.appendGray(result, getSnippet(copy.text) + "\n", 14, fragment.getResourceProvider());
    }
}
