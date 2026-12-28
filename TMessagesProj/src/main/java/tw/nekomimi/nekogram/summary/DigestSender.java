package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * Sends a digest to a chat and waits until the server has it: the app can be stopped right after that. UI thread.
 */
final class DigestSender implements NotificationCenter.NotificationCenterDelegate {

    interface Callback {
        /**
         * @param messageId the first message of the post, 0 if it is not known yet
         * @param error     for the user, null if there is none
         */
        void onDone(int messageId, String error);
    }

    // then the messages wait in the chat for the network, as usual ones do
    private static final int TIMEOUT_MS = 90 * 1000;

    private final int account;
    private final long dialogId;
    private final long topicId;
    private final DigestPost post;
    private final Callback callback;
    private final Runnable timeout = () -> finish(null);
    // by the temporary ids
    private final ArrayList<Integer> sending = new ArrayList<>();
    private boolean rich;
    private int firstId;
    private boolean finished;

    DigestSender(int account, long dialogId, long topicId, DigestPost post, Callback callback) {
        this.account = account;
        this.dialogId = dialogId;
        this.topicId = topicId;
        this.post = post;
        this.callback = callback;
    }

    /** Why the user cannot write to this chat, null if they can. */
    static String getProblem(int account, long dialogId) {
        if (dialogId > 0) {
            return MessagesController.getInstance(account).getUser(dialogId) == null ? LocaleController.getString(R.string.AiDigestPostGone) : null;
        }
        var chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null || ChatObject.isNotInChat(chat)) {
            return LocaleController.getString(R.string.AiDigestPostGone);
        }
        boolean allowed = ChatObject.isChannelAndNotMegaGroup(chat) ? ChatObject.canWriteToChat(chat) : ChatObject.canSendMessages(chat) && ChatObject.canSendPlain(chat);
        return allowed ? null : LocaleController.formatString(R.string.AiDigestPostForbidden, chat.title);
    }

    void start() {
        // the chat can be too old for the list that is loaded in the background
        var storage = MessagesStorage.getInstance(account);
        Utilities.globalQueue.postRunnable(() -> {
            var user = dialogId > 0 ? storage.getUserSync(dialogId) : null;
            var chat = dialogId < 0 ? storage.getChatSync(-dialogId) : null;
            AndroidUtilities.runOnUIThread(() -> {
                if (finished) {
                    return;
                }
                var controller = MessagesController.getInstance(account);
                controller.putUser(user, true);
                controller.putChat(chat, true);
                String problem = getProblem(account, dialogId);
                if (problem != null) {
                    finish(problem);
                    return;
                }
                var center = NotificationCenter.getInstance(account);
                center.addObserver(this, NotificationCenter.messageReceivedByServer);
                center.addObserver(this, NotificationCenter.messageSendError);
                AndroidUtilities.runOnUIThread(timeout, TIMEOUT_MS);
                rich = controller.richEditorAllowed();
                send(rich ? this::sendRich : this::sendUsual);
            });
        });
    }

    /** What is on its way already arrives. */
    void cancel() {
        if (!finished) {
            finished = true;
            AndroidUtilities.cancelRunOnUIThread(timeout);
            var center = NotificationCenter.getInstance(account);
            center.removeObserver(this, NotificationCenter.messageReceivedByServer);
            center.removeObserver(this, NotificationCenter.messageSendError);
        }
    }

    private void finish(String error) {
        if (!finished) {
            cancel();
            callback.onDone(firstId, error);
        }
    }

    /** The messages get their temporary ids one after another, downwards. */
    private void send(Runnable action) {
        var config = UserConfig.getInstance(account);
        int from = config.lastSendMessageId;
        action.run();
        for (int id = from; id > config.lastSendMessageId; id--) {
            sending.add(id);
        }
        if (sending.isEmpty()) {
            finish(LocaleController.getString(R.string.AiDigestPostFailed));
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (finished || !sending.remove((Integer) args[0])) {
            return;
        }
        if (id == NotificationCenter.messageReceivedByServer) {
            int newId = (Integer) args[1];
            firstId = firstId == 0 ? newId : Math.min(firstId, newId);
            if (sending.isEmpty()) {
                finish(null);
            }
        } else if (rich) {
            // the server does not take such a post here
            rich = false;
            var failed = new ArrayList<Integer>();
            failed.add((Integer) args[0]);
            MessagesController.getInstance(account).deleteMessages(failed, null, null, dialogId, (int) topicId, false, 0);
            send(this::sendUsual);
        } else {
            // the message stays in the chat with a mark, the user can send it again
            finish(LocaleController.getString(R.string.AiDigestPostFailed));
        }
    }

    private MessageObject getTopic() {
        if (topicId == 0) {
            return null;
        }
        var controller = MessagesController.getInstance(account);
        var topic = controller.getTopicsController().findTopic(-dialogId, topicId);
        TLRPC.Message start = topic == null ? null : topic.topicStartMessage;
        if (start == null) {
            start = new TLRPC.TL_message();
            start.message = "";
            start.id = (int) topicId;
            start.peer_id = controller.getPeer(dialogId);
            start.action = new TLRPC.TL_messageActionTopicCreate();
            start.action.title = "";
        }
        var message = new MessageObject(account, start, false, false);
        message.isTopicMainMessage = true;
        return message;
    }

    private void sendRich() {
        var message = new TL_iv.RichMessage();
        message.rtl = LocaleController.isRTL;
        message.blocks.addAll(post.getBlocks());
        message.photos.addAll(post.getPictures());
        var topic = getTopic();
        SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.ofRichMessage(message, dialogId, topic, topic, null, null, true, 0, 0));
    }

    private void sendUsual() {
        var accountInstance = AccountInstance.getInstance(account);
        var controller = accountInstance.getMessagesController();
        var album = canSendPhotos(controller) ? post.getAlbum() : new ArrayList<TLRPC.Photo>();
        var topic = getTopic();
        if (!album.isEmpty()) {
            var caption = post.getTexts(controller.getCaptionMaxLengthLimit(), true);
            boolean fits = caption.size() == 1;
            var text = fits ? caption.get(0) : post.getCaption();
            String groupId = String.valueOf(Utilities.random.nextLong());
            for (int i = 0; i < album.size(); i++) {
                var params = new HashMap<String, String>();
                if (album.size() > 1) {
                    params.put("groupId", groupId);
                    if (i == album.size() - 1) {
                        params.put("final", "1");
                    }
                }
                accountInstance.getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of((TLRPC.TL_photo) album.get(i), null, dialogId, topic, topic, i == 0 ? text.text() : null, i == 0 ? text.entities() : null, null, params, true, 0, 0, 0, null, false));
            }
            if (fits) {
                return;
            }
        }
        for (var text : post.getTexts(controller.getMaxMessageLength(), album.isEmpty())) {
            // without a preview of the first link
            accountInstance.getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of(text.text(), dialogId, topic, topic, null, false, text.entities(), null, null, album.isEmpty(), 0, 0, null, false));
        }
    }

    private boolean canSendPhotos(MessagesController controller) {
        return dialogId > 0 || DialogObject.isChatDialog(dialogId) && ChatObject.canSendPhoto(controller.getChat(-dialogId));
    }
}
