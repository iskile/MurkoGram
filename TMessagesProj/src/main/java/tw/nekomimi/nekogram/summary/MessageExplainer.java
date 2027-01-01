package tw.nekomimi.nekogram.summary;

import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.EmptyBaseFragment;
import org.telegram.ui.ProfileActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;
import java.util.Map;
import java.util.Set;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Answers questions about one message, or about a part of it: what it means, at a tap, or anything that the user asks.
 * The model, the one chosen for this type of chats, gets the message with its pictures and the article that it links to,
 * the conversation around it, and what a search finds about it in the rest of the chat, see {@link ChatSearch}.
 * Also tells what an article of the instant view says.
 */
public final class MessageExplainer implements AiWindow.Owner {

    // of the message and its article: a long read, and not a book
    private static final int MAX_CHARS = 100000;
    private static final int MIN_CHARS = 500;
    // messages of the conversation before it
    private static final int BEFORE = 8;
    private static final int PROMPT_TEMPLATE_TOKENS = 100;
    // of one picture for a model on the phone, at most
    private static final int PICTURE_TOKENS = 300;
    private static final int MAX_SHORTENED = 3;
    private static final int MAX_PICTURES = 4;
    // of the message, for the model that says what to look for in the chat
    private static final int MAX_PLAN_CHARS = 1500;
    // the lines around the found messages
    private static final int FOUND_TEMPLATE_TOKENS = 60;
    // the time zones and the rates that the found messages can add
    private static final int MAX_ADDED_TOKENS = 350;
    // with less room the messages of the chat are left out
    private static final int MIN_FOUND_TOKENS = 300;
    // of the found messages: a question about one message is asked often, and what stands next to it matters most
    private static final int MAX_FOUND_CHARS = 40000;
    // the same for each of the posts of the other channels, and the most that is taken of one
    private static final int POST_CHARS = 650;
    private static final int MAX_POST_CHARS = 1200;
    // the title and the day that a post of another channel stands under
    private static final int POST_HEADING_CHARS = 90;
    private static final int POST_HEADING_TOKENS = 45;
    // models whose provider has refused the search since the app started: they are not asked for it again and again
    private static final Set<String> webRefused = Collections.synchronizedSet(new HashSet<>());
    private static final int MAX_REFUSAL_CHARS = 200;
    // pages of the web below an answer, and the letters of the name of each
    private static final int MAX_SOURCES = 6;
    private static final int MAX_SOURCE_TITLE = 48;
    // what the button asks: for the model that says what to look for, and among the earlier questions
    private static final String EXPLAIN = "Explain this message: what is meant in it, and what do its words and names stand for here?";

    // an explanation that was closed is shown again
    private static final Map<String, MessageExplainer> kept = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, MessageExplainer> eldest) {
            return size() > 20;
        }
    };

    private static class Question {
        final String text;
        // the one of the button: what the message means
        final boolean explain;
        String answer;
        // the key of the model
        String answeredBy;
        String error;
        // what is being done for it, null when nothing is
        String status;
        // the limit of the ChatGPT plan is used up
        boolean planLimit;
        // messages of the chat that the search has found for it, null while it has not looked
        List<SummaryPrompt.Entry> found;
        // of the found messages by their ids, see SummaryPrompt.keepBest
        Map<Integer, Integer> ranks = Collections.emptyMap();
        // the other channels are searched for it too, see PostsAbout
        boolean channels;
        // what they write, null while it has not been looked for
        List<SummaryPrompt.Entry> posts;
        // where it was looked for, null if it was not
        PostsAbout.Found looked;
        // how many of them there were, whether there was room for them or not
        int foundPosts;
        // the window cannot be copied since one of them has got to the model
        boolean locks;
        // the ones that may not be copied
        final HashSet<Integer> secured = new HashSet<>();
        // what the search in the chat has made of the question
        SearchPlan plan;
        // what was looked for
        String searched = "";
        // whether that has worked, and in which time it was, null for all of it
        boolean isSearched;
        SearchPlan.Time time;
        // what the question itself tells about it
        SearchPlan.Time told;
        // the time that the user has chosen for it, null for all of it: what the question says about the time does not count then
        boolean timed;
        Period period;
        int from;
        // it is asked once more: the answer that was there stays until this one comes
        Question previous;
        // why it could not be asked once more
        String failure = "";
        // the found messages that the model got, by their numbers in the prompt
        Map<Integer, SummaryPrompt.Entry> read = Collections.emptyMap();
        // pages of the web that the provider names for the answer
        List<AiProtocol.Source> sources = Collections.emptyList();

        Question(String text) {
            this(text, false);
        }

        Question(String text, boolean explain) {
            this.text = text;
            this.explain = explain;
        }

        /** The same one again. */
        Question copy() {
            var copy = new Question(text, explain);
            copy.timed = timed;
            copy.period = period;
            copy.channels = channels;
            copy.previous = error == null && answer != null ? this : null;
            return copy;
        }

        /** An answer without the chat would be worse than the one that is there, and not about the time that is chosen. */
        boolean needsChat() {
            return timed || previous != null && previous.isSearched;
        }
    }

    // of the message, or of the selected text, above the answers
    private static final int MAX_SHOWN_PART = 150;

    private final int account;
    private final String key;
    private final String title;
    private final String language;
    private final String selfName;
    // 0 for an article
    private final long dialogId;
    private final long topicId;
    // the message itself, null for an article
    private final TLRPC.Message about;
    private final AiPrompts.Message message = new AiPrompts.Message();
    // when the message was written, 0 for an article
    private final int date;
    // the message says something itself, besides the marks of attachments
    private final boolean textual;
    private final ArrayList<String> before = new ArrayList<>();
    // of the messages that its first lines are; the lines of the reply come after them
    private final ArrayList<Integer> beforeIds = new ArrayList<>();
    // the part of them that the found messages of the chat do not replace: what it replies to
    private final ArrayList<String> replied = new ArrayList<>();
    // also when a found message is protected by itself
    private boolean noforwards;
    private final ArrayList<Question> questions = new ArrayList<>();
    // what an article says, the first question about it; a message has only the questions of the user
    private final Question explanation = new Question("");
    private AiClient.Target target;
    // the one that the settings named
    private AiClient.Target chosen;
    // what has to be loaded first, null when it is
    private MessageObject voice;
    private String articleUrl;
    private final ArrayList<PictureLoader.Picture> pictures = new ArrayList<>();
    // together with the ones that no model gets
    private int pictureCount;
    // what they are, for the model
    private final ArrayList<String> descriptions = new ArrayList<>();
    // the files of the pictures, null while they are not loaded; not kept without a window
    private List<byte[]> files;
    // the model sees no pictures
    private boolean blind;
    // people with one name have a number, as in SummaryPrompt
    private final HashMap<String, ArrayList<Long>> names;
    private final LinkedHashSet<People.Person> people = new LinkedHashSet<>();
    private String note = "";
    // the answer that the note is about: the last one
    private Question noted;
    // what has not worked, under the text all the time
    private String warning = "";

    // null while there is no view: the explanation is kept without a window, or the window is folded
    private BaseFragment fragment;
    // null if there is no window, open or folded
    private AiWindow window;
    // has been answered while the window was folded
    private Question unseen;
    // a tap in the window opens another screen
    private boolean leaves;
    // the dialog about the search of the web was closed without an answer: this window goes without it
    private boolean webSkipped;
    // the dialog about it is open
    private boolean webAsking;
    private int shownScroll;
    private Question asking;
    private int generation;
    private int requestToken;
    private AiClient.Task aiTask;
    private VoiceReader voiceReader;
    private PictureLoader pictureLoader;
    private ChatSearch search;
    private PostsAbout postsSearch;

    static void forgetUser(long user) {
        // the windows are closed by UnreadSummaryHelper.forgetUser
        kept.keySet().removeIf(key -> key.startsWith(user + "|"));
    }

    /** Whether there is anything to explain. Messages of secret chats go nowhere. */
    public static boolean canExplain(MessageObject message) {
        if (message == null || message.messageOwner == null || message.messageOwner instanceof TLRPC.TL_messageService || message.isSponsored()
                || !message.isSent() || DialogObject.isEncryptedDialog(message.getDialogId())) {
            return false;
        }
        return VoiceReader.Voice.canRead(message) || message.isPoll() || message.messageOwner.rich_message != null
                || PictureLoader.find(message) != null || hasWords(UnreadSummaryHelper.getText(message.messageOwner));
    }

    private static boolean hasWords(String text) {
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            if (Character.isLetterOrDigit(text.codePointAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Opens the window where the user asks about the message. What was asked about it before is there again.
     *
     * @param messages the loaded messages of the chat
     * @param topicId  the topic of a forum that is open, 0 for a whole chat: the answers are looked for in it
     * @param selected the part of the message that the user has selected, empty for all of it
     */
    public static void ask(BaseFragment fragment, MessageObject message, List<MessageObject> messages, long topicId, String selected) {
        if (fragment.getParentActivity() == null || !canExplain(message)) {
            return;
        }
        var target = UnreadSummaryHelper.getTarget(fragment.getMessagesController(), message.getDialogId());
        if (!UnreadSummaryHelper.checkReady(fragment, target)) {
            return;
        }
        var key = UnreadSummaryHelper.getKey(fragment.getCurrentAccount(), message.getDialogId() + "|" + message.getId() + "|" + message.messageOwner.edit_date + "|" + selected);
        if (openFolded(fragment, key)) {
            return;
        }
        // a folded window goes on with another model, and what was closed is asked again
        var keptKey = key + "|" + target.key;
        var explainer = kept.get(keptKey);
        if (explainer == null || explainer.questions.isEmpty()) {
            explainer = new MessageExplainer(fragment.getCurrentAccount(), key, target, message, messages, topicId, selected);
            kept.put(keptKey, explainer);
        }
        explainer.open(fragment);
    }

    private static boolean openFolded(BaseFragment fragment, String key) {
        var folded = AiTabs.find(key);
        if (folded != null) {
            folded.open(fragment);
        }
        return folded != null;
    }

    private MessageExplainer(int account, String key, AiClient.Target target, MessageObject source, List<MessageObject> messages, long topicId, String selected) {
        this.account = account;
        this.key = key;
        this.target = target;
        chosen = target;
        this.topicId = topicId;
        message.selected = selected.trim();
        var controller = MessagesController.getInstance(account);
        dialogId = source.getDialogId();
        var owner = source.messageOwner;
        about = owner;
        // "tomorrow" in a forwarded post is the day after the post itself
        date = owner.fwd_from != null && owner.fwd_from.date != 0 ? owner.fwd_from.date : owner.date;
        noforwards = owner.noforwards || controller.isPeerNoForwards(dialogId);
        language = UnreadSummaryHelper.getLanguage();
        var self = UserConfig.getInstance(account).getCurrentUser();
        selfName = self == null ? "" : UnreadSummaryHelper.getPersonName(self);
        names = SummaryPrompt.createNames(selfName);

        message.chat = UnreadSummaryHelper.getDialogTitle(controller, dialogId);
        message.type = UnreadSummaryHelper.getDialogType(controller, dialogId);
        String sender = getSender(source);
        title = sender.equals(message.chat) || source.isOut() ? message.chat : sender + " · " + message.chat;
        message.sender = source.isOut() ? "the user" : getNumbered(source);
        String author = getForwardedFrom(source);
        if (!author.isEmpty()) {
            message.sender += ", forwarded from " + author;
        }
        message.text = getText(source);
        textual = source.isPoll() || owner.rich_message != null || hasWords(UnreadSummaryHelper.getText(owner));
        if (VoiceReader.Voice.canRead(source)) {
            message.voice = true;
            voice = source;
        }
        if (MessageObject.getMedia(owner) instanceof TLRPC.TL_messageMediaWebPage media && media.webpage instanceof TLRPC.TL_webPage page) {
            setArticle(page);
            if (page.cached_page != null && page.cached_page.part) {
                articleUrl = page.url;
            }
        }
        findPictures(source, messages);
        readConversation(source, messages);
    }

    /** Tells what an article of the instant view says. */
    public static void summarize(BaseFragment fragment, TLRPC.WebPage page) {
        if (fragment == null || fragment.getParentActivity() == null || page == null || page.cached_page == null) {
            return;
        }
        // it is public, like the posts of a channel
        var target = AiClient.getTarget(NekoConfig.AI_CHATS_CHANNELS);
        if (!UnreadSummaryHelper.checkReady(fragment, target)) {
            return;
        }
        // the screen of the articles is made once and keeps the account of that time
        int account = fragment instanceof EmptyBaseFragment ? UserConfig.selectedAccount : fragment.getCurrentAccount();
        var key = UnreadSummaryHelper.getKey(account, "article|" + page.url + "|" + page.hash);
        if (openFolded(fragment, key)) {
            return;
        }
        var keptKey = key + "|" + target.key;
        var explainer = kept.get(keptKey);
        if (explainer == null || explainer.explanation.answer == null) {
            explainer = new MessageExplainer(account, key, target, page);
            kept.put(keptKey, explainer);
        }
        explainer.open(fragment);
    }

    private MessageExplainer(int account, String key, AiClient.Target target, TLRPC.WebPage page) {
        this.account = account;
        this.key = key;
        this.target = target;
        chosen = target;
        date = 0;
        dialogId = 0;
        topicId = 0;
        about = null;
        noforwards = false;
        textual = false;
        language = UnreadSummaryHelper.getLanguage();
        selfName = "";
        names = SummaryPrompt.createNames(selfName);
        message.type = AiPrompts.ARTICLE;
        setArticle(page);
        title = !message.articleTitle.isEmpty() ? message.articleTitle : page.site_name != null ? page.site_name : page.url;
        if (page.cached_page.part) {
            articleUrl = page.url;
        }
    }

    /** Of the message or its album, then of the one that it replies to. */
    private void findPictures(MessageObject source, List<MessageObject> messages) {
        addPicture(source, "of the message");
        if (source.getGroupId() != 0) {
            var album = new ArrayList<MessageObject>();
            for (var other : messages) {
                if (other != null && other.getGroupId() == source.getGroupId() && other.getId() != source.getId() && other.getDialogId() == source.getDialogId()) {
                    album.add(other);
                }
            }
            Collections.sort(album, (a, b) -> Integer.compare(a.getId(), b.getId()));
            for (var other : album) {
                addPicture(other, "of the message");
            }
        }
        addPicture(source.replyMessageObject, "of the message that it replies to");
    }

    private void addPicture(MessageObject owner, String of) {
        var picture = PictureLoader.find(owner);
        if (picture != null && ++pictureCount <= MAX_PICTURES) {
            pictures.add(picture);
            descriptions.add(switch (picture.kind()) {
                case PHOTO -> "a photo ";
                case STICKER -> "the sticker ";
                case VIDEO -> "a frame from the beginning of the video ";
                case PREVIEW -> "the preview of the link or the file ";
            } + of);
        }
    }

    /** The name for the model: another person with the same one gets a number. */
    private String getNumbered(MessageObject message) {
        long id = message.getFromChatId();
        String name = SummaryPrompt.getName(SummaryPrompt.cleanName(getSender(message)), id, names);
        people.add(new People.Person(id, name));
        return name;
    }

    private static String getText(MessageObject message) {
        // a post with blocks has a paragraph on each line here
        return UnreadSummaryHelper.getBody(message).replace(RichMessageText.SEPARATOR, "\n");
    }

    private static String getSender(MessageObject message) {
        return UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(message.currentAccount), message.getFromChatId());
    }

    private static String getForwardedFrom(MessageObject message) {
        var from = message.messageOwner.fwd_from;
        if (from == null) {
            return "";
        }
        if (from.from_id != null) {
            var name = UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(message.currentAccount), DialogObject.getPeerDialogId(from.from_id));
            if (!name.isEmpty()) {
                return name;
            }
        }
        return from.from_name == null ? "" : from.from_name;
    }

    private void setArticle(TLRPC.WebPage page) {
        message.articleTitle = page.title == null ? "" : page.title;
        if (page.cached_page != null) {
            message.article = RichMessageText.of(page.cached_page).replace(RichMessageText.SEPARATOR, "\n");
        }
        if (message.article.isEmpty() && page.description != null) {
            message.article = page.description;
        }
    }

    /** The message it replies to and, if people talk there, the ones before it. */
    private void readConversation(MessageObject source, List<MessageObject> messages) {
        var previous = new ArrayList<MessageObject>();
        if (!"channel".equals(message.type)) {
            for (var other : messages) {
                if (other == null || other.messageOwner == null || other.isDateObject || other.messageOwner instanceof TLRPC.TL_messageService || other.getDialogId() != source.getDialogId()
                        || other.getId() <= 0 || other.getId() >= source.getId() || other.getGroupId() != 0 && other.getGroupId() == source.getGroupId() || other.shouldBlockMessage()) {
                    continue;
                }
                previous.add(other);
            }
            Collections.sort(previous, (a, b) -> Integer.compare(b.getId(), a.getId()));
            while (previous.size() > BEFORE) {
                previous.remove(previous.size() - 1);
            }
        }
        var reply = source.replyMessageObject;
        if (reply != null && reply.messageOwner != null && !(reply.messageOwner instanceof TLRPC.TL_messageEmpty)) {
            for (int i = previous.size() - 1; i >= 0; i--) {
                if (previous.get(i).getId() == reply.getId()) {
                    previous.remove(i);
                }
            }
        }
        for (int i = previous.size() - 1; i >= 0; i--) {
            int size = before.size();
            addLine(before, "", previous.get(i));
            if (before.size() > size) {
                beforeIds.add(previous.get(i).getId());
            }
        }
        if (reply != null) {
            addLine(replied, "The message it replies to, from ", reply);
        }
        var header = source.messageOwner.reply_to;
        if (header != null && !TextUtils.isEmpty(header.quote_text)) {
            replied.add("The words that it replies to: " + header.quote_text);
        }
        before.addAll(replied);
    }

    private void addLine(List<String> lines, String prefix, MessageObject line) {
        if (line.messageOwner == null) {
            return;
        }
        String text = getText(line);
        if (line.messageOwner.voiceTranscriptionFinal && !TextUtils.isEmpty(line.messageOwner.voiceTranscription)) {
            text += " " + line.messageOwner.voiceTranscription;
        }
        if (!text.isEmpty()) {
            lines.add(prefix + (line.isOut() ? "the user" : getNumbered(line)) + ": " + text);
        }
    }

    private int getHeading() {
        return message.isArticle() ? R.string.AiArticle : message.selected.isEmpty() ? R.string.AiAskMessage : R.string.AiExplainAsk;
    }

    /** @return false if the screen cannot show it yet */
    private boolean open(BaseFragment fragment) {
        if (window != null) {
            // it would stop the new one when it goes
            window.close();
        }
        ExchangeRates.refresh();
        unseen = null;
        int scroll = shownScroll;
        // a short word leaves room for the name in the bar
        window = new AiWindow(this, account, key, LocaleController.getString(message.isArticle() ? getHeading() : R.string.AiWindowQuestion), title, noforwards);
        if (!window.show(fragment)) {
            window = null;
            return false;
        }
        if (explanation.answer != null || !message.isArticle()) {
            // a message waits for a question, or for the button
            present(null);
            if (scroll > 0) {
                window.getView().setTextScroll(scroll);
            }
        } else {
            start();
        }
        return true;
    }

    @Override
    public SummaryBottomSheet create(BaseFragment fragment) {
        this.fragment = fragment;
        boolean article = message.isArticle();
        var created = new SummaryBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(getHeading()), title);
        created.setNoforwards(noforwards);
        created.setOnAgain(article ? this::again : null, () -> !questions.isEmpty());
        created.setOnOpenChat(article || UnreadSummaryHelper.isOnScreen(fragment, dialogId, topicId) ? null : () -> UnreadSummaryHelper.openMessage(fragment, dialogId, topicId, 0));
        created.setOnStop(() -> {
            cancel();
            if (asking != null) {
                showError(LocaleController.getString(R.string.AiAskStopped));
            }
        });
        created.setOnClear(this::clearQuestions, () -> !questions.isEmpty());
        created.setOnAsk(LocaleController.getString(article ? R.string.AiArticleAskHint : message.selected.isEmpty() ? R.string.AiAskChatHint : R.string.AiExplainAskPart), this::ask);
        created.setKnownLinks(this::isKnownLink);
        return created;
    }

    @Override
    public boolean isEmpty() {
        // the question that waits for the dialog about the web is asked when that is closed
        return questions.isEmpty() && explanation.answer == null && !webAsking;
    }

    @Override
    public void onFolded() {
        fragment = null;
        leaves = false;
    }

    @Override
    public void onClosed() {
        var closed = window;
        cancel();
        stopAsking();
        shownScroll = closed.getTextScroll();
        if (leaves || closed.isLinkOpened()) {
            var from = fragment;
            UnreadSummaryHelper.watchLeaving(from, new UnreadSummaryHelper.Returning() {
                @Override
                public boolean isOpen() {
                    return window != null;
                }

                @Override
                public boolean reopen() {
                    return open(from);
                }
            });
        }
        leaves = false;
        window = null;
        fragment = null;
        files = null;
    }

    /** Any other link is a mistake of the model, or a trick of a message. */
    private boolean isKnownLink(String url) {
        for (var line : before) {
            if (AiLinks.isKnown(url, line)) {
                return true;
            }
        }
        var shown = new ArrayList<>(questions);
        for (var question : questions) {
            if (question.previous != null) {
                shown.add(question.previous);
            }
        }
        for (var question : shown) {
            for (var entry : question.read.values()) {
                if (AiLinks.isKnown(url, entry.body)) {
                    return true;
                }
            }
            for (var source : question.sources) {
                // the provider names the page: the model alone cannot make a link
                if (AiLinks.isKnown(url, source.url)) {
                    return true;
                }
            }
        }
        return AiLinks.isKnown(url, message.text) || AiLinks.isKnown(url, message.article);
    }

    private void cancel() {
        // callbacks of the previous run compare it and drop out
        generation++;
        if (requestToken != 0) {
            ConnectionsManager.getInstance(account).cancelRequest(requestToken, true);
            requestToken = 0;
        }
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        if (voiceReader != null) {
            voiceReader.cancel();
            voiceReader = null;
        }
        if (pictureLoader != null) {
            pictureLoader.cancel();
            pictureLoader = null;
        }
        if (search != null) {
            search.release();
            search = null;
        }
        if (postsSearch != null) {
            postsSearch.cancel();
            postsSearch = null;
        }
    }

    private void again() {
        questions.clear();
        asking = null;
        explanation.answer = null;
        blind = false;
        forgetLost();
        window.setAsking(false);
        retry();
    }

    private void retry() {
        renewTarget();
        start();
    }

    /** What the message consists of, and then the answer. */
    private void start() {
        cancel();
        if (voice != null) {
            readVoice();
        } else if (articleUrl != null) {
            loadArticle();
        } else if (files == null && !pictures.isEmpty() && !isBlind()) {
            loadPictures();
        } else if (asking != null && asking.found == null && about != null && canSearch()) {
            prepareSearch(asking);
        } else if (asking != null && asking.found != null && asking.posts == null && asking.channels && canSearchChannels() && canSearch()) {
            findPosts(asking);
        } else if (asking != null && asking.found == null && about != null && asking.needsChat() && isOffline()) {
            showError(LocaleController.getString(R.string.AiDigestNoConnection));
        } else {
            showProgress(getStatus(asking == null ? R.string.AiArticleReading : R.string.AiExplainAnswering));
            request(asking == null ? explanation : asking, 0);
        }
    }

    /** A question is answered below what is already in the window: only its line changes. */
    private void showProgress(String status) {
        if (asking == null) {
            window.showLoading(status);
            return;
        }
        String last = asking.status;
        asking.status = status;
        if (last == null || !window.replaceText(last, status)) {
            present(null);
        }
    }

    private void showError(String error) {
        if (asking == null) {
            window.showError(error, this::retry);
            return;
        }
        var question = asking;
        question.error = error;
        asking = null;
        window.setFailed();
        window.setAsking(false);
        present(restore(question));
    }

    /** The next try loads the pictures again. */
    private void forgetLost() {
        if (files != null && files.contains(null)) {
            files = null;
        }
    }

    private boolean isBlind() {
        return blind || target.maxPictures == 0;
    }

    /**
     * Without the network the requests to Telegram wait for it and the question with them: then it is answered from the
     * message alone, as far as the model can be reached. And nothing is looked for when there is nothing to answer about.
     */
    private boolean canSearch() {
        if (isOffline()) {
            return false;
        }
        if (hasText()) {
            return true;
        }
        for (int i = 0; files != null && !isBlind() && i < files.size(); i++) {
            if (files.get(i) != null) {
                return true;
            }
        }
        return false;
    }

    private boolean isOffline() {
        return ConnectionsManager.getInstance(account).getConnectionState() == ConnectionsManager.ConnectionStateWaitingForNetwork;
    }

    private void loadPictures() {
        showProgress(LocaleController.getString(R.string.AiExplainLoadingPictures));
        pictureLoader = new PictureLoader(account, pictures.subList(0, Math.min(pictures.size(), target.maxPictures)), target.pictureSize, loaded -> {
            pictureLoader = null;
            files = loaded;
            start();
        });
    }

    /** There is something to explain besides the pictures. */
    private boolean hasText() {
        return message.voice || !message.article.isEmpty() || !message.selected.isEmpty() || textual;
    }

    private String getStatus(int text) {
        String status = LocaleController.getString(text);
        return target.isDevice ? status + "\n" + LocaleController.formatString(R.string.AiSummaryDeviceWait, target.getDestination()) : status;
    }

    private void readVoice() {
        showProgress(LocaleController.formatString(R.string.AiVoicesProgress, 0, 1));
        var one = new VoiceReader.Voice(voice, target.isDevice);
        voiceReader = new VoiceReader(account, Collections.singletonList(one), 1, (done, total) -> {
        }, lost -> {
            voiceReader = null;
            if (TextUtils.isEmpty(one.text)) {
                showError(LocaleController.getString(one.text == null ? R.string.AiExplainNoText : R.string.AiExplainNoSpeech));
                return;
            }
            message.text = voice.messageOwner.message == null ? one.text : (one.text + "\n" + voice.messageOwner.message).trim();
            voice = null;
            start();
        });
        voiceReader.start();
    }

    /** The message has only the beginning of a long article. */
    private void loadArticle() {
        showProgress(LocaleController.getString(R.string.AiExplainLoadingArticle));
        var request = new TLRPC.TL_messages_getWebPage();
        request.url = articleUrl;
        int current = generation;
        requestToken = ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (current != generation) {
                return;
            }
            requestToken = 0;
            // the beginning is better than nothing
            articleUrl = null;
            if (response instanceof TLRPC.TL_messages_webPage result && result.webpage != null && result.webpage.cached_page != null) {
                setArticle(result.webpage);
            }
            start();
        }));
    }

    private void ask(String text) {
        if (asking != null || window == null || explanation.answer == null && message.isArticle()) {
            return;
        }
        renewTarget();
        if (chooseWeb(() -> ask(text))) {
            return;
        }
        var question = new Question(text);
        question.channels = isPost() && NekoConfig.aiAskChannels;
        questions.add(question);
        ask(question);
    }

    /** The button of the window: what the message means. */
    private void explain() {
        if (asking != null || window == null || isExplained()) {
            return;
        }
        renewTarget();
        if (chooseWeb(this::explain)) {
            return;
        }
        var question = new Question(LocaleController.getString(R.string.AiExplain), true);
        question.channels = isPost() && NekoConfig.aiAskChannels;
        questions.add(question);
        ask(question);
    }

    /** News, which other channels write about too: in a channel, or forwarded from one. */
    private boolean isPost() {
        return about != null && (dialogId < 0 && ChatObject.isChannelAndNotMegaGroup(MessagesController.getInstance(account).getChat(-dialogId)) || about.fwd_from != null && about.fwd_from.channel_post != 0);
    }

    /** Every model gets only the chats that the settings give to it, or it is on the phone. */
    private boolean canSearchChannels() {
        return about != null && (target.isDevice || target.key.equals(AiClient.getTarget(NekoConfig.AI_CHATS_CHANNELS).key));
    }

    /** A message is asked about, and the model has a search of the web that the user has allowed. */
    private boolean canUseWeb() {
        return about != null && target.canSearch && NekoConfig.aiWebSearch && !webRefused.contains(target.key);
    }

    /**
     * Before the first question to a model that can search the web the user says whether it may: it would write to the
     * search of its provider what it reads here. Closing the dialog is "not now".
     *
     * @return true if the question waits for the answer, then {@code then} asks it again
     */
    private boolean chooseWeb(Runnable then) {
        if (webAsking) {
            return true;
        }
        if (about == null || !target.canSearch || NekoConfig.aiWebSearchAsked || webSkipped) {
            return false;
        }
        webAsking = true;
        var view = window.getView();
        var dialog = new AlertDialog.Builder(view.getContext(), view.getResourcesProvider())
                .setTitle(LocaleController.getString(R.string.AiWebSearch))
                .setMessage(AndroidUtilities.replaceTags(LocaleController.formatString(R.string.AiWebSearchAsk, target.getTitle())))
                .setPositiveButton(LocaleController.getString(R.string.AiWebSearchAllow), (d, which) -> NekoConfig.setAiWebSearch(true))
                .setNegativeButton(LocaleController.getString(R.string.AiWebSearchDeny), (d, which) -> NekoConfig.setAiWebSearch(false))
                .create();
        dialog.setOnDismissListener(d -> {
            webAsking = false;
            webSkipped = !NekoConfig.aiWebSearchAsked;
            then.run();
        });
        view.showChild(dialog);
        return true;
    }

    /** The next answer comes from the model that the settings name now, also in a window that was folded for a long time. */
    private void renewTarget() {
        var now = message.isArticle() ? AiClient.getTarget(NekoConfig.AI_CHATS_CHANNELS) : UnreadSummaryHelper.getTarget(MessagesController.getInstance(account), dialogId);
        if (!now.isSame(chosen)) {
            target = chosen = now;
            blind = false;
            // as many of them, and as large, as the model takes
            files = null;
        }
    }

    private boolean isExplained() {
        for (var question : questions) {
            if (question.explain) {
                return true;
            }
        }
        return false;
    }

    private void ask(Question question) {
        if (asking != null || window == null) {
            return;
        }
        renewTarget();
        asking = question;
        question.error = null;
        if (question.found != null && question.found.isEmpty()) {
            // a search that has failed or found nothing is tried again
            question.found = null;
            question.isSearched = false;
            question.plan = null;
        }
        if (question.posts != null && (question.posts.isEmpty() || !canSearchChannels())) {
            // the same, and another model may not get them
            question.posts = null;
            question.looked = null;
            question.foundPosts = 0;
        }
        question.status = getStatus(R.string.AiExplainAnswering);
        // if it has not worked before
        ExchangeRates.refresh();
        window.setAsking(true);
        present(question);
        // the voice message or the pictures can still be unknown
        start();
    }

    /** The question stays, with a link to ask it again. */
    private void stopAsking() {
        if (asking != null) {
            var question = asking;
            question.error = LocaleController.getString(R.string.AiAskStopped);
            asking = null;
            restore(question);
        }
    }

    /** The new answer has not come: the one that was there is shown again. */
    private Question restore(Question question) {
        var previous = question.previous;
        if (previous == null || question.error == null) {
            question.previous = null;
            return question;
        }
        questions.set(questions.indexOf(question), previous);
        // the user knows about the own stop
        previous.failure = question.error.equals(LocaleController.getString(R.string.AiAskStopped)) ? "" : question.error;
        previous.planLimit = question.planLimit;
        return previous;
    }

    private boolean canAsk() {
        return asking == null && window != null && fragment != null;
    }

    /** Once more: there can be new messages, or the first answer was not good. */
    private void replace(Question question, Question again) {
        int index = questions.indexOf(question);
        if (index >= 0 && canAsk()) {
            questions.set(index, again);
            ask(again);
        }
    }

    /** @param chosen null for all the time */
    private void repeat(Question question, Period chosen) {
        var again = question.copy();
        again.timed = true;
        again.period = chosen;
        replace(question, again);
    }

    private QuestionActions getActions(Question question) {
        // the button asks nothing that a time belongs to
        return new QuestionActions(this::canAsk, () -> replace(question, question.copy()), question.explain || about == null ? null : () -> {
            if (canAsk()) {
                QuestionActions.pickTime(fragment, window.getView(), question.period, chosen -> repeat(question, chosen));
            }
        }, question.channels || !canSearchChannels() ? null : () -> {
            var again = question.copy();
            again.channels = true;
            replace(question, again);
        }, question.explain ? null : () -> {
            if (window != null && window.getView() != null) {
                window.getView().suggest(question.text);
            }
        }, () -> remove(question));
    }

    /** The next questions do not get it either. */
    private void remove(Question question) {
        int index = questions.indexOf(question);
        if (index >= 0 && canAsk()) {
            questions.remove(index);
            showRest(R.string.AiAskRemoved, () -> questions.add(Math.min(index, questions.size()), question));
        }
    }

    /** What an article says stays. */
    private void clearQuestions() {
        if (window == null || fragment == null) {
            return;
        }
        if (asking != null) {
            cancel();
            stopAsking();
            window.setAsking(false);
        }
        var cleared = new ArrayList<>(questions);
        questions.clear();
        showRest(R.string.AiAskCleared, () -> questions.addAll(0, cleared));
    }

    /** After some of the questions are gone. @param undo puts them back */
    private void showRest(int text, Runnable undo) {
        present(null);
        window.getView().showUndo(text, () -> {
            undo.run();
            // an article can be read once more by now: the questions come back together with it
            if (window != null && (explanation.answer != null || !message.isArticle())) {
                present(null);
            }
        });
    }

    /**
     * The answers have the numbers of messages that the next question does not get. The answer of another model can be
     * about channels that this one must not get.
     */
    private ArrayList<AiPrompts.Asked> getAsked(Question last) {
        var asked = new ArrayList<AiPrompts.Asked>();
        if (explanation.answer != null) {
            asked.add(new AiPrompts.Asked("What does it say?", explanation.answer));
        }
        for (var question : questions) {
            if (question == last) {
                break;
            }
            if (question.answer != null && (target.isDevice || target.key.equals(question.answeredBy))) {
                asked.add(new AiPrompts.Asked(question.explain ? EXPLAIN : question.text, MessageMarks.plain(question.answer), AiPrompts.getAskedTime(question.told, TimeZone.getDefault())));
            }
        }
        return asked;
    }

    /** One request names what to look for in the chat and in the other channels. A model on the phone does better with two. */
    private void prepareSearch(Question question) {
        if (!question.channels || !canSearchChannels() || target.isDevice) {
            search(question, Collections.emptyList());
            return;
        }
        showProgress(LocaleController.getString(R.string.AiAskPlanning));
        int current = generation;
        ChannelLanguages.getNames(account, languages -> {
            if (current == generation && asking == question) {
                search(question, languages);
            }
        });
    }

    /** The message and the earlier questions, for the model that says what to look for. */
    private String getEarlier(Question question) {
        return AiPrompts.aboutMessage(message, MAX_PLAN_CHARS) + (question.explain ? "" : AiPrompts.earlier(getAsked(question), AiPrompts.MAX_EARLIER_CHARS / 5));
    }

    /**
     * What the rest of the chat says about it. Without it the question is answered from the message alone.
     *
     * @param languages see SearchPlan.system
     */
    private void search(Question question, List<String> languages) {
        String earlier = getEarlier(question);
        question.from = question.period == null ? 0 : question.period.getStart(ConnectionsManager.getInstance(account).getCurrentTime());
        int to = question.period == null ? 0 : question.period.to();
        var created = new ChatSearch(account, target, dialogId, topicId, message.chat, message.type, selfName, question.explain ? EXPLAIN : question.text, earlier, question.from, to, new MessageSearch.Listener() {
            @Override
            public void onProgress(String status) {
                showProgress(status);
            }

            @Override
            public void onFound(TLRPC.messages_Messages found, Map<Integer, Integer> ranks) {
                read(question, found, ranks);
            }

            @Override
            public void onFailed(Throwable error, String text) {
                if (question.needsChat()) {
                    question.planLimit = error instanceof ChatGptClient.LimitException;
                    showError(TextUtils.isEmpty(text) ? LocaleController.getString(R.string.ErrorOccurred) : text);
                    return;
                }
                // what is wrong with the model is told by the answer itself
                question.found = new ArrayList<>();
                if (error != null) {
                    question.posts = new ArrayList<>();
                }
                start();
            }
        });
        // the button asks nothing that could be looked for
        search = created.about(about, message.text, message.selected, !question.explain ? null : message.selected.isEmpty() ? message.text : message.selected, MAX_FOUND_CHARS);
        if (question.timed) {
            created.ignoreTime();
        }
        created.setChannelLanguages(languages);
        created.find();
    }

    /** What the other channels write about it. */
    private void findPosts(Question question) {
        var from = about.fwd_from;
        long source = from == null || from.channel_post == 0 || from.from_id == null ? 0 : MessageObject.getPeerId(from.from_id);
        var post = new PostsAbout.About(dialogId, date, message.text, message.selected, source, from == null ? 0 : from.channel_post);
        showProgress(LocaleController.getString(R.string.AiAskPlanning));
        postsSearch = new PostsAbout(account, target, post, question.explain ? EXPLAIN : question.text, getEarlier(question), question.plan,
                question.from, question.period == null ? 0 : question.period.to(), question.timed, this::showProgress, found -> readPosts(question, found));
        postsSearch.find();
    }

    private void readPosts(Question question, PostsAbout.Found found) {
        var controller = MessagesController.getInstance(account);
        int current = generation;
        Utilities.globalQueue.postRunnable(() -> {
            var entries = new ArrayList<SummaryPrompt.Entry>();
            var secured = new HashSet<Integer>();
            try {
                var users = new HashMap<Long, TLRPC.User>();
                for (var user : found.users) {
                    users.put(user.id, user);
                }
                var chats = new HashMap<Long, TLRPC.Chat>();
                for (var chat : found.chats) {
                    chats.put(chat.id, chat);
                }
                for (var one : found.messages) {
                    long channel = MessageObject.getDialogId(one);
                    var object = new MessageObject(account, one, users, chats, false, false);
                    var entry = object.shouldBlockMessage() ? null : UnreadSummaryHelper.createEntry(account, channel, 0, object, users, chats);
                    if (entry != null) {
                        entry.context = false;
                        entry.body = SummaryPrompt.shorten(entry.body, MAX_POST_CHARS);
                        entries.add(entry);
                        if (one.noforwards || controller.isPeerNoForwards(channel)) {
                            secured.add(getPostKey(entry));
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (current != generation || asking != question) {
                    return;
                }
                question.secured.clear();
                question.secured.addAll(secured);
                question.foundPosts = entries.size();
                // only where it was looked for is needed later
                found.messages.clear();
                found.users.clear();
                found.chats.clear();
                question.posts = entries;
                question.looked = found;
                start();
            });
        });
    }

    private static int getPostKey(SummaryPrompt.Entry entry) {
        return Objects.hash(entry.dialogId, entry.id);
    }

    /** The answer tells what a protected message says. @return whether that is new */
    private boolean protect() {
        if (noforwards) {
            return false;
        }
        noforwards = true;
        if (window != null) {
            window.setNoforwards();
        }
        return true;
    }

    private void read(Question question, TLRPC.messages_Messages found, Map<Integer, Integer> ranks) {
        String searched = search == null ? "" : search.describe();
        var time = search == null ? null : search.getTime();
        var told = search == null ? null : search.getToldTime();
        var plan = search == null ? null : search.getPlan();
        // every message of a forum has a topic of its own
        boolean forum = topicId == 0 && dialogId < 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-dialogId));
        int current = generation;
        Utilities.globalQueue.postRunnable(() -> {
            var entries = new ArrayList<SummaryPrompt.Entry>();
            boolean secured = false;
            try {
                var users = new HashMap<Long, TLRPC.User>();
                for (var user : found.users) {
                    users.put(user.id, user);
                }
                var chats = new HashMap<Long, TLRPC.Chat>();
                for (var chat : found.chats) {
                    chats.put(chat.id, chat);
                }
                for (var one : found.messages) {
                    var object = new MessageObject(account, one, users, chats, false, false);
                    if (object.shouldBlockMessage()) {
                        // hidden in the chat by "ignore blocked users"
                        continue;
                    }
                    var entry = UnreadSummaryHelper.createEntry(account, dialogId, forum ? MessageObject.getTopicId(account, one, true) : topicId, object, users, chats);
                    if (entry != null) {
                        // a post of the channel in its group can answer the question as well as a comment
                        entry.context = false;
                        entries.add(entry);
                        secured |= one.noforwards;
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            var merged = SummaryPrompt.mergeAlbums(entries);
            boolean protect = secured;
            AndroidUtilities.runOnUIThread(() -> {
                if (current != generation || asking != question) {
                    return;
                }
                if (protect) {
                    protect();
                }
                question.plan = plan;
                question.found = merged;
                question.ranks = ranks;
                question.searched = searched;
                question.isSearched = true;
                question.time = time;
                question.told = told;
                start();
            });
        });
    }

    /** The message itself among the found ones: the model is told which of them it is. */
    private boolean isAbout(SummaryPrompt.Entry entry) {
        return entry.dialogId == dialogId && (entry.id == about.id || about.grouped_id != 0 && entry.albumId == about.grouped_id);
    }

    /** What day it is and when the message was written. @param texts all that the answer can be made of */
    private String getTime(TimeZone timeZone, String question, List<TimeZones.Text> texts) {
        long now = ConnectionsManager.getInstance(account).getCurrentTime();
        var all = new ArrayList<>(texts);
        all.add(0, new TimeZones.Text(question, now));
        return AiPrompts.today(now, timeZone) + (date == 0 ? "" : AiPrompts.written(date, timeZone))
                + TimeZones.describe(all, now, timeZone, target.isDevice, false) + ExchangeRates.describe(question, TimeZones.Text.plain(texts));
    }

    private void request(Question question, int shortened) {
        cancel();
        question.error = null;
        question.planLimit = false;
        var attached = new ArrayList<byte[]>();
        message.pictures.clear();
        for (int i = 0; files != null && !isBlind() && i < files.size() && attached.size() < target.maxPictures; i++) {
            if (files.get(i) != null) {
                attached.add(files.get(i));
                message.pictures.add(descriptions.get(i));
            }
        }
        if (attached.isEmpty() && !pictures.isEmpty() && !hasText()) {
            // the model would only guess
            forgetLost();
            showError(isBlind() ? LocaleController.formatString(R.string.AiExplainNoPictures, target.getTitle()) : LocaleController.getString(R.string.AiExplainPicturesLost));
            return;
        }
        int seen = attached.size();
        boolean hasPosts = question.posts != null && !question.posts.isEmpty();
        boolean searched = hasPosts || question.found != null && !question.found.isEmpty();
        boolean web = canUseWeb();
        String system = message.isArticle() ? AiPrompts.article(language) : AiPrompts.explain(language, selfName, searched, hasPosts, web);
        String more = question == explanation || question.explain ? "" : AiPrompts.explainMore(getAsked(question), question.text, target.isDevice ? AiPrompts.MAX_EARLIER_CHARS / 4 : AiPrompts.MAX_EARLIER_CHARS);
        var timeZone = TimeZone.getDefault();
        var texts = new ArrayList<TimeZones.Text>();
        long written = date == 0 ? ConnectionsManager.getInstance(account).getCurrentTime() : date;
        for (var text : List.of(message.text, message.article, message.selected)) {
            texts.add(new TimeZones.Text(text, written));
        }
        for (var line : before) {
            texts.add(new TimeZones.Text(line, written));
        }
        message.time = getTime(timeZone, question.text, texts);
        // a service reads the same beginning again for less: the next question is about the same article
        boolean again = message.isArticle() && !searched && !target.isDevice;
        if (again) {
            more = "\n\n" + message.time + more;
            message.time = "";
        }
        int maxTokens = target.getMaxPromptTokens();
        int chars = MAX_CHARS;
        int stable;
        String prompt;
        while (true) {
            prompt = AiPrompts.explained(message, before, chars);
            // to keep it costs more once, and most articles are only summarized
            stable = again && question != explanation ? prompt.length() : 0;
            prompt += more;
            if (target.isDevice) {
                prompt = SummaryPrompt.basicPlane(prompt);
            }
            if (maxTokens == 0 || chars <= MIN_CHARS || SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt) + PROMPT_TEMPLATE_TOKENS + attached.size() * PICTURE_TOKENS <= maxTokens) {
                break;
            }
            chars = Math.max(MIN_CHARS, Math.min(chars, message.text.length() + message.article.length()) * 4 / 5);
        }
        question.read = Collections.emptyMap();
        boolean locked = false;
        if (searched) {
            // the messages of the chat get the room that the message itself leaves
            int room = maxTokens == 0 ? 0 : maxTokens - SummaryPrompt.estimateTokens(system) - SummaryPrompt.estimateTokens(prompt) - PROMPT_TEMPLATE_TOKENS - attached.size() * PICTURE_TOKENS - FOUND_TEMPLATE_TOKENS - MAX_ADDED_TOKENS;
            var lines = maxTokens != 0 && room < MIN_FOUND_TOKENS ? null : buildFound(question, room, timeZone);
            int own = 0;
            var read = new HashMap<Integer, SummaryPrompt.Entry>();
            var given = new HashSet<Integer>();
            boolean posts = false;
            for (var entry : lines == null ? Collections.<SummaryPrompt.Entry>emptyList() : lines.included) {
                if (entry.dialogId == dialogId) {
                    given.add(entry.id);
                } else {
                    posts = true;
                }
                if (entry.number > 0 && isAbout(entry)) {
                    own = entry.number;
                } else if (entry.number > 0) {
                    read.put(entry.number, entry);
                }
            }
            if (read.isEmpty()) {
                // also when the message itself is all that there was room for
                system = AiPrompts.explain(language, selfName, false, web);
            } else {
                question.read = read;
                for (var entry : read.values()) {
                    // one that there was no room for changes nothing
                    if (entry.dialogId != dialogId && question.secured.contains(getPostKey(entry))) {
                        locked |= protect();
                    }
                }
                if (hasPosts && !posts) {
                    system = AiPrompts.explain(language, selfName, true, false, web);
                }
                // the lines before the message that are among the found ones are not told twice
                var context = new ArrayList<String>();
                for (int i = 0; i < beforeIds.size(); i++) {
                    if (!given.contains(beforeIds.get(i))) {
                        context.add(before.get(i));
                    }
                }
                context.addAll(replied);
                for (var entry : lines.included) {
                    texts.add(new TimeZones.Text(entry.body, entry.date));
                }
                message.time = getTime(timeZone, question.text, texts);
                prompt = AiPrompts.explained(message, context, chars, true) + AiPrompts.found(lines.text, own, posts) + (question.isSearched ? AiPrompts.limitedAround(question.time, question.timed, timeZone) : "")
                        + (posts ? AiPrompts.postsFrom(SearchPlan.join(question.looked.times), !question.looked.past.isEmpty(), timeZone) : "") + more;
                if (target.isDevice) {
                    prompt = SummaryPrompt.basicPlane(prompt);
                }
            }
        }
        boolean isPart = AiPrompts.isTooLong(message, chars);
        int tokens = SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt);
        String asks = system;
        var asked = target;
        question.locks |= locked;
        int current = generation;
        aiTask = AiClient.complete(asked, asks, prompt, attached, web, stable, (answer, error) -> {
            if (current != generation) {
                return;
            }
            aiTask = null;
            if (error instanceof AiProtocol.TooLongException tooLong && !asked.isDevice && shortened < MAX_SHORTENED) {
                // with messages of the chat in it, they are the first thing to take less of
                if (!attached.isEmpty() && hasText() && (question.read.isEmpty() || shortened > 0)) {
                    // how much of it the pictures take is not known
                    blind = true;
                    request(question, shortened);
                    return;
                }
                asked.learn(tooLong, tokens);
                request(question, shortened + 1);
                return;
            }
            if (error instanceof AiProtocol.PicturesException && !attached.isEmpty() && hasText()) {
                blind = true;
                request(question, 0);
                return;
            }
            if (error instanceof AiCoreClient.BlockedException) {
                // the downloaded model has no content filter, and the message stays on the phone with it too
                var other = AiClient.getUnfilteredDeviceTarget(target.chats);
                if (other != null) {
                    target = other;
                    request(question, 0);
                    return;
                }
            }
            if (answer == null) {
                question.planLimit = error instanceof ChatGptClient.LimitException;
                String text = error == null ? null : error.getLocalizedMessage();
                question.error = TextUtils.isEmpty(text) ? LocaleController.getString(R.string.ErrorOccurred) : text;
                if (error instanceof AiProtocol.PicturesException && !attached.isEmpty()) {
                    // there is nothing but the pictures
                    question.error = LocaleController.formatString(R.string.AiExplainNoPictures, asked.getTitle()) + "\n" + question.error;
                }
            } else {
                String text = AiPrompts.withoutMarkdown(answer.getText()).trim();
                if (!question.read.isEmpty()) {
                    text = SummaryPrompt.nameUser(asked.isDevice ? SummaryPrompt.nameSigns(text, new ArrayList<>(question.read.values())) : text, selfName);
                }
                question.answer = text;
                question.answeredBy = asked.key;
                // about the last answer
                note = "";
                warning = "";
                noted = question;
                addNote(isPart ? LocaleController.getString(R.string.AiExplainPart) : null);
                addNote(answer.getCut() ? LocaleController.getString(R.string.AiSummaryCut) : null);
                if (seen == 0 && pictureCount > 0) {
                    addNote(LocaleController.formatString(isBlind() ? R.string.AiExplainBlind : R.string.AiExplainPicturesLeft, asked.getTitle()));
                } else if (seen < pictureCount) {
                    addNote(LocaleController.formatString(R.string.AiExplainSomePictures, seen, pictureCount));
                }
                addNote(asked.isDevice ? LocaleController.formatString(R.string.AiExplainByDevice, asked.getDestination()) : null);
                addNote(question.searched.isEmpty() ? null : LocaleController.formatString(R.string.AiAskSearched, question.searched));
                addNote(question.looked == null || question.looked.words.isEmpty() ? null : LocaleController.formatString(R.string.AiAskChannelsSearched, TextUtils.join(", ", question.looked.words)));
                addNote(question.locks ? LocaleController.getString(R.string.AiAskChannelsLocked) : null);
                question.sources = answer.sources.size() > MAX_SOURCES ? new ArrayList<>(answer.sources.subList(0, MAX_SOURCES)) : answer.sources;
                // what the model has written to the search, as it is
                addNote(answer.queries.isEmpty() ? null : LocaleController.formatString(R.string.AiWebSearched, "«" + TextUtils.join("», «", answer.queries) + "»"));
                if (answer.noSearch != null) {
                    webRefused.add(asked.key);
                    String reason = answer.noSearch.length() > MAX_REFUSAL_CHARS ? answer.noSearch.substring(0, MAX_REFUSAL_CHARS).trim() + "…" : answer.noSearch;
                    warning = (LocaleController.formatString(R.string.AiWebRefused, asked.getDestination()) + " " + reason).trim();
                }
                // the ones that the answer can name are kept
                question.found = question.posts = Collections.emptyList();
                question.ranks = Collections.emptyMap();
                question.plan = null;
            }
            if (question == explanation) {
                if (question.error == null) {
                    present(null);
                } else {
                    var text = new SpannableStringBuilder(question.error);
                    appendPlanUsage(text, question);
                    window.showError(text, this::retry);
                }
                return;
            }
            asking = null;
            if (question.error != null) {
                window.setFailed();
            }
            window.setAsking(false);
            present(restore(question));
        });
    }

    /**
     * The best of the found messages as lines of a prompt, null if there are none.
     *
     * @param room in tokens, 0 if the model tells no limit
     */
    private SummaryPrompt.Result buildFound(Question question, int room, TimeZone timeZone) {
        int volume = SummaryPrompt.VOLUME_CHARS[NekoConfig.aiSummaryVolume];
        var chats = new ArrayList<SummaryPrompt.Chat>();
        if (question.posts == null || question.posts.isEmpty()) {
            var limits = new SummaryPrompt.Limits(Math.min(MAX_FOUND_CHARS, volume), room, 1, 1, target.isDevice);
            chats.add(new SummaryPrompt.Chat(message.chat, message.type, SummaryPrompt.keepBest(question.found, question.ranks, limits), selfName));
            return buildFound(chats, limits, timeZone);
        }
        // a search in the chat that has failed is not tried again without a network
        var found = question.found == null ? Collections.<SummaryPrompt.Entry>emptyList() : question.found;
        // what one of them does not need is for the other, a third is for the posts in any case, and half of the little room on the phone
        double most = target.isDevice ? 0.5 : 2.0 / 3;
        int maxChars = Math.min(MAX_FOUND_CHARS + POST_CHARS * SummaryPrompt.VOLUME_POSTS_ABOUT[NekoConfig.aiSummaryVolume], volume);
        var posts = SummaryPrompt.fit(question.posts, maxChars - (int) Math.min(SummaryPrompt.getSize(found, false), maxChars * most),
                room == 0 ? 0 : room - (int) Math.min(SummaryPrompt.getSize(found, true), room * most), POST_HEADING_CHARS, POST_HEADING_TOKENS);
        var chatLimits = new SummaryPrompt.Limits(maxChars - SummaryPrompt.getSize(posts, false) - posts.size() * POST_HEADING_CHARS,
                // 0 would be no limit
                room == 0 ? 0 : Math.max(1, room - SummaryPrompt.getSize(posts, true) - posts.size() * POST_HEADING_TOKENS), 1, 1, target.isDevice);
        chats.add(new SummaryPrompt.Chat(message.chat, message.type, SummaryPrompt.keepBest(found, question.ranks, chatLimits), selfName));
        var channels = new LinkedHashMap<Long, List<SummaryPrompt.Entry>>();
        for (var post : posts) {
            channels.computeIfAbsent(post.dialogId, id -> new ArrayList<>()).add(post);
        }
        var controller = MessagesController.getInstance(account);
        for (var channel : channels.entrySet()) {
            chats.add(new SummaryPrompt.Chat(UnreadSummaryHelper.getDialogTitle(controller, channel.getKey()), UnreadSummaryHelper.getDialogType(controller, channel.getKey()), channel.getValue(), selfName));
        }
        return buildFound(chats, new SummaryPrompt.Limits(maxChars, room, chats.size(), 1, target.isDevice), timeZone);
    }

    private static SummaryPrompt.Result buildFound(List<SummaryPrompt.Chat> chats, SummaryPrompt.Limits limits, TimeZone timeZone) {
        var prompts = SummaryPrompt.buildAll(chats, timeZone, limits);
        return prompts.isEmpty() || prompts.get(0).messages == 0 ? null : prompts.get(0);
    }

    private void addNote(String text) {
        if (text != null) {
            note = note.isEmpty() ? text : note + "\n" + text;
        }
    }

    /** @param scrollTo the question to show, null to stay */
    private void present(Question scrollTo) {
        window.setResult();
        if (fragment == null) {
            unseen = scrollTo != null ? scrollTo : unseen;
            return;
        }
        render(scrollTo);
    }

    @Override
    public boolean render() {
        var scrollTo = unseen;
        unseen = null;
        render(scrollTo);
        return scrollTo != null;
    }

    private void render(Question scrollTo) {
        var view = window.getView();
        var text = new SpannableStringBuilder();
        boolean article = message.isArticle();
        // what is asked about; a voice message has no words before the first question
        String shown = message.selected.isEmpty() && !article && textual && !message.voice ? message.text.trim() : message.selected;
        if (!shown.isEmpty()) {
            SummaryBottomSheet.appendGray(text, "«" + (shown.length() > MAX_SHOWN_PART ? shown.substring(0, MAX_SHOWN_PART).trim() + "…" : shown).replace('\n', ' ') + "»", 14, fragment.getResourceProvider());
        }
        if (!article && questions.isEmpty()) {
            text.append(text.length() == 0 ? "" : "\n\n");
            SummaryBottomSheet.appendGray(text, LocaleController.getString(isPost() && NekoConfig.aiAskChannels && canSearchChannels() ? R.string.AiAskPostInfo : R.string.AiAskMessageInfo), 14, fragment.getResourceProvider());
        }
        if (explanation.answer != null) {
            text.append(text.length() == 0 ? "" : "\n\n");
            appendAnswer(text, explanation);
            appendNote(text, explanation);
        }
        int offset = -1;
        boolean answered = explanation.answer != null;
        for (var question : questions) {
            text.append(text.length() == 0 ? "" : "\n\n");
            if (question == scrollTo) {
                offset = text.length();
            }
            var actions = getActions(question);
            actions.appendQuestion(text, question.text, view);
            text.append("\n");
            if (question == asking) {
                SummaryBottomSheet.appendGray(text, question.status == null ? getStatus(R.string.AiExplainAnswering) : question.status, 13, fragment.getResourceProvider());
                if (question.previous != null) {
                    text.append("\n");
                    appendAnswer(text, question.previous);
                    appendTime(text, question.previous);
                    appendChannels(text, question.previous);
                }
            } else if (question.error != null) {
                text.append(question.error).append("  ");
                SummaryBottomSheet.appendAction(text, R.string.Retry, () -> ask(question));
                appendPlanUsage(text, question);
            } else {
                answered = true;
                if (!question.failure.isEmpty()) {
                    QuestionActions.appendFailure(text, question.failure, question.planLimit, fragment.getResourceProvider());
                }
                appendAnswer(text, question);
                appendTime(text, question);
                appendChannels(text, question);
                appendNote(text, question);
                if (asking == null && question == questions.get(questions.size() - 1)) {
                    actions.appendLast(text, this::clearQuestions, view);
                }
            }
        }
        view.setCopyable(answered);
        boolean explains = !article && !isExplained();
        view.showResult(text, warning, explains ? LocaleController.getString(R.string.AiExplain) : null, explains ? this::explain : null, offset);
    }

    /** The time that the chat was searched in, with a way to all of it if there was nothing. */
    private void appendTime(SpannableStringBuilder text, Question question) {
        String time = !question.isSearched ? "" : QuestionActions.describeTime(question.time, question.period, question.from, !question.timed);
        if (time.isEmpty()) {
            return;
        }
        int start = text.length();
        text.append("\n");
        SummaryBottomSheet.appendGray(text, time, 13, fragment.getResourceProvider());
        SummaryBottomSheet.setNotCopied(text, start);
        if (question.time != null && question.read.values().stream().noneMatch(entry -> question.time.ranges().stream().anyMatch(range -> range.contains(entry.date)))) {
            getActions(question).appendAllTime(text, window.getView(), () -> repeat(question, null));
        }
    }

    /** Where the other channels were searched, or why they were not: without it nothing tells why a post is not in the answer. */
    private void appendChannels(SpannableStringBuilder text, Question question) {
        if (!question.channels) {
            return;
        }
        String told;
        var read = new ArrayList<SummaryPrompt.Entry>();
        String after = "";
        var looked = question.looked;
        if (looked == null) {
            told = LocaleController.getString(canSearchChannels() ? R.string.AiAskChannelsFailed : R.string.AiAskChannelsOther);
        } else if (looked.error != null) {
            told = looked.error;
        } else if (looked.words.isEmpty() && looked.past.isEmpty()) {
            told = LocaleController.getString(R.string.AiAskChannelsNoWords);
        } else {
            told = PeriodPicker.describe(SearchPlan.join(looked.times));
            if (!looked.past.isEmpty()) {
                told += "; " + LocaleController.formatString(R.string.AiAskChannelsPast, "«" + TextUtils.join("», «", looked.past) + "»");
            }
            for (var entry : question.read.values()) {
                if (entry.dialogId != dialogId) {
                    read.add(entry);
                }
            }
            told = !read.isEmpty() ? LocaleController.formatString(R.string.AiAskChannelsFound, told) + "; "
                    : question.foundPosts > 0 ? LocaleController.formatString(R.string.AiAskChannelsNoRoom, told, question.foundPosts) : LocaleController.formatString(R.string.AiAskChannelsNothing, told);
            if (looked.refused) {
                after = ". " + LocaleController.getString(R.string.AiAskChannelsWait);
            }
        }
        int start = text.length();
        text.append("\n");
        SummaryBottomSheet.appendGray(text, told, 13, fragment.getResourceProvider());
        if (!read.isEmpty()) {
            appendSmallAction(text, LocaleController.formatString(R.string.AiAskChannelsRead, read.size()), () -> showRead(read, looked.words));
        }
        if (!after.isEmpty()) {
            SummaryBottomSheet.appendGray(text, after, 13, fragment.getResourceProvider());
        }
        SummaryBottomSheet.setNotCopied(text, start);
    }

    /** Which channels are in the answer, and which of them have been left out: the newest posts first. */
    private void showRead(List<SummaryPrompt.Entry> posts, List<String> words) {
        var context = fragment == null ? null : fragment.getParentActivity();
        if (context == null) {
            return;
        }
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        var rows = new ArrayList<SourcesBottomSheet.Source>();
        Collections.sort(posts, (a, b) -> Integer.compare(b.date, a.date));
        for (var post : posts) {
            rows.add(new SourcesBottomSheet.Source(UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(account), post.dialogId), 0, UnreadSummaryHelper.formatTime(post.date, now), post.body == null ? "" : post.body.trim(), () -> openMessage(post)));
        }
        window.getView().showChild(new SourcesBottomSheet(context, fragment.getResourceProvider(), LocaleController.getString(R.string.AiAskChannelsReadTitle), TextUtils.join(", ", words), rows, noforwards));
    }

    private static void appendSmallAction(SpannableStringBuilder text, String name, Runnable action) {
        int start = text.length();
        SummaryBottomSheet.appendAction(text, name, action);
        text.setSpan(new AbsoluteSizeSpan(AndroidUtilities.dp(SummaryBottomSheet.getTextSize(13))), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void appendNote(SpannableStringBuilder text, Question question) {
        if (question == noted) {
            SummaryBottomSheet.appendAbout(text, note, fragment.getResourceProvider());
        }
    }

    /** With links to the messages of the chat that the lines come from. */
    private void appendAnswer(SpannableStringBuilder text, Question question) {
        boolean marked = People.isMarked(question.answer);
        if (question.read.isEmpty()) {
            SummaryBottomSheet.appendNamed(text, question.answer, people, marked, fragment, this::openPerson);
            appendSources(text, question);
            return;
        }
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        boolean first = true;
        for (var line : MessageMarks.parseAnswer(question.answer, question.read.keySet())) {
            text.append(first ? "" : "\n");
            first = false;
            int start = text.length();
            var messages = new ArrayList<SummaryPrompt.Entry>();
            for (int source : line.sources) {
                messages.add(question.read.get(source));
            }
            SummaryBottomSheet.appendNamed(text, line.text, getPeople(question, messages), marked, fragment, this::openPerson);
            if (!messages.isEmpty()) {
                UnreadSummaryHelper.appendTimes(text, messages, now, this::getLabel, true, this::openMessage);
                text.setSpan(new SummaryBottomSheet.ActionSpan(false, () -> {
                    if (fragment != null) {
                        UnreadSummaryHelper.showSources(fragment, window.getView(), line.text, messages, noforwards, now, this::getSenderName, this::openMessage);
                    }
                }), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        appendSources(text, question);
    }

    /** The pages of the web that the provider names for the answer: each opens after its address is shown in full. */
    private void appendSources(SpannableStringBuilder text, Question question) {
        if (question.sources.isEmpty()) {
            return;
        }
        var view = window.getView();
        text.append("\n");
        SummaryBottomSheet.appendGray(text, LocaleController.getString(R.string.AiWebSources), 13, fragment.getResourceProvider());
        boolean first = true;
        for (var source : question.sources) {
            String host = Uri.parse(source.url).getHost();
            // a link into Telegram opens without a question: the page does not choose how it is called
            boolean named = !source.title.isEmpty() && !Browser.isInternalUrl(source.url, null);
            String title = named ? source.title : host == null || Browser.isInternalUrl(source.url, null) ? source.url.replaceFirst("^https?://", "") : host;
            SummaryBottomSheet.appendGray(text, first ? " " : " · ", 13, fragment.getResourceProvider());
            first = false;
            appendSmallAction(text, title.length() > MAX_SOURCE_TITLE ? title.substring(0, MAX_SOURCE_TITLE).trim() + "…" : title, () -> view.openLink(source.url));
        }
    }

    /** The people of the message and of the found ones, as the model knows them. */
    private LinkedHashSet<People.Person> getPeople(Question question, List<SummaryPrompt.Entry> sources) {
        var authors = new HashSet<Long>();
        for (var entry : sources) {
            authors.add(entry.senderId);
        }
        var all = new LinkedHashSet<People.Person>();
        var known = new HashSet<Long>();
        for (var entry : question.read.values()) {
            if (!entry.own && entry.name != null && known.add(entry.senderId)) {
                all.add(new People.Person(entry.senderId, entry.name, authors.contains(entry.senderId)));
            }
        }
        for (var person : people) {
            if (known.add(person.id())) {
                all.add(person);
            }
        }
        return all;
    }

    /** The channel of a post, null for a message of the chat that the window is about. */
    private String getLabel(SummaryPrompt.Entry entry) {
        return entry.dialogId == dialogId ? null : UnreadSummaryHelper.getShortName(UnreadSummaryHelper.getDialogTitle(MessagesController.getInstance(account), entry.dialogId));
    }

    private String getSenderName(SummaryPrompt.Entry entry) {
        return entry.own ? LocaleController.getString(R.string.FromYou) : entry.sender;
    }

    private void openPerson(long id) {
        var from = fragment;
        if (from != null && UnreadSummaryHelper.hasProfile(from, id)) {
            leaves = true;
            window.hide();
            from.presentFragment(ProfileActivity.of(id));
        }
    }

    /**
     * Shows a message that the answer comes from. In the chat that is open the button that goes down leads back to the
     * message that was asked about. The window goes into the bar; without one the answers are there again when it is asked
     * about once more.
     */
    private void openMessage(SummaryPrompt.Entry entry) {
        var from = fragment;
        if (from == null) {
            return;
        }
        if (entry.dialogId == dialogId && UnreadSummaryHelper.isChat(from, dialogId, entry.topicId)) {
            window.hide();
            ((ChatActivity) from).scrollToMessageId(entry.id, about.id, true, 0, true, 0);
            return;
        }
        leaves = true;
        window.hide();
        UnreadSummaryHelper.openMessage(from, entry.dialogId, entry.topicId, entry.id);
    }

    private void appendPlanUsage(SpannableStringBuilder text, Question question) {
        if (question.planLimit) {
            SummaryBottomSheet.appendPlanUsage(text);
        }
    }
}
