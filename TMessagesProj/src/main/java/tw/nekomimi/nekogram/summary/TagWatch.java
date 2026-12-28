package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;

import java.util.List;

import tw.nekomimi.nekogram.settings.NekoWatchSettingsActivity;

/** The menu of a hashtag in a message: a subscription to the new posts with it, see {@link Watch}, in one tap. */
public final class TagWatch {

    private TagWatch() {
    }

    /** @param link what the menu is about, nothing is added if it is no hashtag */
    public static void addItem(ItemOptions options, BaseFragment fragment, MessageObject message, String link) {
        int account = fragment.getCurrentAccount();
        String tag = Watch.getTag(link);
        long dialogId = tag == null || message == null || message.isSponsored() ? 0 : getSource(account, message);
        if (dialogId == 0) {
            return;
        }
        Watch wide = null;
        for (var watch : Watcher.getWatches(account)) {
            if (!watch.on || !watch.isAboutTag(tag) || !Watcher.isRead(account, watch, dialogId)) {
                continue;
            }
            if (watch.isAboutOnlyTag(tag) && watch.isAboutOnly(dialogId, 0)) {
                options.add(R.drawable.msg_mute, LocaleController.getString(R.string.AiTagUnfollow), () -> unfollow(fragment, watch, tag));
                return;
            }
            wide = watch;
        }
        if (wide != null) {
            // it is about something else too, so it is not turned off from here
            var watch = wide;
            options.add(R.drawable.msg_notifications, LocaleController.getString(R.string.AiTagSettings), () -> fragment.presentFragment(new NekoWatchSettingsActivity(watch)));
        } else {
            options.add(R.drawable.msg_notifications, LocaleController.getString(R.string.AiTagFollow), () -> follow(fragment, dialogId, tag));
        }
    }

    /**
     * The chat that new posts with the hashtags of this message come to: the channel, or the one that the message has been
     * forwarded from, for example to a group or to the saved messages. 0 if there is none that can be read.
     */
    private static long getSource(int account, MessageObject message) {
        long dialogId = message.getDialogId();
        if (!ChatObject.isChannelAndNotMegaGroup(MessagesController.getInstance(account).getChat(-dialogId))) {
            var from = message.messageOwner.fwd_from;
            if (from != null && from.from_id instanceof TLRPC.TL_peerChannel channel && Watcher.canRead(account, -channel.channel_id)) {
                return -channel.channel_id;
            }
            if (dialogId == UserConfig.getInstance(account).getClientUserId()) {
                return 0;
            }
        }
        return Watcher.canRead(account, dialogId) ? dialogId : 0;
    }

    private static void follow(BaseFragment fragment, long dialogId, String tag) {
        int account = fragment.getCurrentAccount();
        var controller = MessagesController.getInstance(account);
        var chat = dialogId < 0 ? controller.getChat(-dialogId) : null;
        if (chat != null && chat.min && ChatObject.isNotInChat(chat)) {
            // its posts cannot be asked for yet
            controller.getUserNameResolver().resolve(ChatObject.getPublicUsername(chat), peerId -> AndroidUtilities.runOnUIThread(() -> {
                if (peerId != null && peerId == dialogId) {
                    turnOn(fragment, dialogId, tag);
                } else {
                    BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.AiWatchNoChannel)).show();
                }
            }));
        } else {
            turnOn(fragment, dialogId, tag);
        }
    }

    private static void turnOn(BaseFragment fragment, long dialogId, String tag) {
        int account = fragment.getCurrentAccount();
        Watch watch = null;
        for (var saved : Watcher.getWatches(account)) {
            if (saved.isAboutOnlyTag(tag) && saved.isAboutOnly(dialogId, 0)) {
                // it has been turned off, its settings are kept
                watch = saved;
            }
        }
        if (watch == null) {
            watch = Watcher.create(account);
            watch.words.add(List.of(tag));
            Watcher.setChat(account, watch, dialogId, 0);
        }
        Watcher.turnOn(account, watch);
        if (fragment.getParentActivity() == null || !Watcher.checkNotifications(fragment)) {
            return;
        }
        var turnedOn = watch;
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_unmute, LocaleController.formatString(R.string.AiTagFollowed, tag),
                DialogObject.getName(account, dialogId) + " · " + NekoWatchSettingsActivity.getWhen(watch.minutes),
                LocaleController.getString(R.string.Settings), () -> fragment.presentFragment(new NekoWatchSettingsActivity(turnedOn))).show();
    }

    private static void unfollow(BaseFragment fragment, Watch watch, String tag) {
        Watcher.turnOff(watch);
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_mute, LocaleController.formatString(R.string.AiTagUnfollowed, tag),
                LocaleController.getString(R.string.Undo), () -> Watcher.turnOn(fragment.getCurrentAccount(), watch)).show();
    }
}
