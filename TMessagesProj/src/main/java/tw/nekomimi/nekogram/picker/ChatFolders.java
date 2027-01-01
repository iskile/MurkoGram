package tw.nekomimi.nekogram.picker;

import android.graphics.Paint;
import android.text.SpannableStringBuilder;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * The folders of an account and the chats in them, for lists of our own. The lists that Telegram keeps are filled only
 * for the folders that are open in the main window, and only with the chats that it has loaded.
 * Everything here is for the UI thread.
 */
public final class ChatFolders {

    /** The chats that are not in the archive. */
    public static final int ALL = 0;
    public static final int ARCHIVE = -1;

    private static final int PAGE = 100;
    // the server does not return so many at once, the storage does
    private static final int STORED_PAGE = 500;

    private ChatFolders() {
    }

    public record Folder(int id, CharSequence title) {
    }

    /** In the order of the user, with all the chats and with the archive if there is something in it. Only one if there are no folders. */
    public static ArrayList<Folder> get(int account, Paint.FontMetricsInt font) {
        var controller = MessagesController.getInstance(account);
        var folders = new ArrayList<Folder>();
        for (var filter : controller.getDialogFilters()) {
            if (filter.isDefault()) {
                folders.add(new Folder(ALL, LocaleController.getString(R.string.FilterAllChats)));
            } else if (!filter.locked && filter.name != null) {
                CharSequence title = Emoji.replaceEmoji(new SpannableStringBuilder(filter.name), font, false);
                folders.add(new Folder(filter.id, MessageObject.replaceAnimatedEmoji(title, filter.entities, font)));
            }
        }
        if (folders.stream().noneMatch(folder -> folder.id == ALL)) {
            folders.add(0, new Folder(ALL, LocaleController.getString(R.string.FilterAllChats)));
        }
        if (hasArchive(controller)) {
            folders.add(new Folder(ARCHIVE, LocaleController.getString(R.string.ArchivedChats)));
        }
        return folders;
    }

    private static boolean hasArchive(MessagesController controller) {
        return controller.dialogs_dict.get(DialogObject.makeFolderDialogId(1)) != null;
    }

    /** Like the tab of the folder in the main window, but all the chats have also the channels that are only in the news there. */
    public static boolean contains(int account, int folder, TLRPC.Dialog dialog) {
        if (folder == ALL || folder == ARCHIVE) {
            return (dialog.folder_id == 0) == (folder == ALL);
        }
        var controller = MessagesController.getInstance(account);
        var filter = controller.dialogFiltersById.get(folder);
        if (filter == null) {
            return false;
        }
        long id = dialog.id;
        if (DialogObject.isEncryptedDialog(id)) {
            // a secret chat is in the folders of its user
            var chat = controller.getEncryptedChat(DialogObject.getEncryptedChatId(id));
            if (chat != null) {
                id = chat.user_id;
            }
        }
        if (filter.includesDialog(AccountInstance.getInstance(account), id, dialog)) {
            return true;
        }
        return id < 0 && ChatObject.isCollapsedInCommunity(account, id) && containsCommunityOf(account, filter, dialog);
    }

    /** The window shows one row for a community, the lists here show its chats: those that have what the folder asks for. */
    private static boolean containsCommunityOf(int account, MessagesController.DialogFilter filter, TLRPC.Dialog dialog) {
        var controller = MessagesController.getInstance(account);
        if (filter.neverShow.contains(dialog.id) || controller.isNewsOnlyDialog(dialog.id)
                || (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0 && dialog.folder_id != 0
                || (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED) != 0 && controller.isDialogMuted(dialog.id, 0) && dialog.unread_mentions_count == 0
                || (filter.flags & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ) != 0 && !controller.isDialogUnreadForList(dialog)) {
            return false;
        }
        long community = -controller.getChat(-dialog.id).linked_community_id;
        return !filter.neverShow.contains(community) && (filter.alwaysShow.contains(community)
                || (filter.flags & MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS) == MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS);
    }

    /** Whether there are chats that Telegram has not loaded, in the main list or in the archive. */
    public static boolean hasMore(int account) {
        return hasMore(account, ALL) || hasMore(account, ARCHIVE);
    }

    /** Whether a chat that is not known is not among the chats of the user at all. */
    public static boolean isEverythingLoaded(int account) {
        var config = UserConfig.getInstance(account);
        return !hasMore(account) && config.isPinnedDialogsLoaded(0) && (!hasArchive(MessagesController.getInstance(account)) || config.isPinnedDialogsLoaded(1));
    }

    /** Whether there can be more chats of this folder. */
    static boolean hasMore(int account, int folder) {
        var controller = MessagesController.getInstance(account);
        // nobody loads an archive that does not exist, so its end is not known either
        return folder != ARCHIVE && hasMore(controller, 0) || folder != ALL && hasArchive(controller) && hasMore(controller, 1);
    }

    private static boolean hasMore(MessagesController controller, int list) {
        return !controller.isDialogsEndReached(list) || !controller.isServerDialogsEndReached(list);
    }

    /**
     * Loads the next chats of a folder. {@code dialogsNeedReload} comes when they are there, and also right now,
     * so this must not be called straight from its observer.
     */
    static void loadMore(int account, int folder) {
        var controller = MessagesController.getInstance(account);
        // one list after the other: old chats of the archive would open a gap in the main list
        if (folder != ARCHIVE && hasMore(controller, 0)) {
            loadMore(account, controller, 0);
        } else if (folder != ALL && hasArchive(controller)) {
            // they do not come with the others; nothing happens if they are loaded
            controller.loadPinnedDialogs(1, 0, null);
            loadMore(account, controller, 1);
        }
    }

    /** Loads the next chats, those of the opened folder first. */
    static void loadAll(int account, int folder) {
        loadMore(account, hasMore(account, folder) ? folder : folder == ARCHIVE ? ALL : ARCHIVE);
    }

    private static void loadMore(int account, MessagesController controller, int list) {
        if (controller.isLoadingDialogs(list) || !hasMore(controller, list)) {
            return;
        }
        boolean stored = !controller.isDialogsEndReached(list);
        // a page that the storage does not have is asked from the server with the same size, and a smaller answer would mean the end
        boolean everythingStored = UserConfig.getInstance(account).getDialogLoadOffsets(list)[UserConfig.i_dialogsLoadOffsetId] == Integer.MAX_VALUE;
        controller.loadDialogs(list, -1, stored && everythingStored ? STORED_PAGE : PAGE, stored);
    }
}
