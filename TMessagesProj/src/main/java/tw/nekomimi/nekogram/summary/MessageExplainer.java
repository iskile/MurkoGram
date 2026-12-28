package tw.nekomimi.nekogram.summary;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.TypefaceSpan;
import org.telegram.ui.ProfileActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TimeZone;
import java.util.Map;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * Explains one message, or a part of it, or retells it if it is long, together with its pictures and the article that it
 * links to. The model is the one chosen for this type of chats. The user can ask more about it.
 */
public final class MessageExplainer {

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

    // an explanation that was closed is shown again
    private static final Map<String, MessageExplainer> kept = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Entry<String, MessageExplainer> eldest) {
            return size() > 20;
        }
    };

    private static class Question {
        final String text;
        String answer;
        String error;
        // the limit of the ChatGPT plan is used up
        boolean planLimit;

        Question(String text) {
            this.text = text;
        }
    }

    // of the selected text above the answer
    private static final int MAX_SHOWN_PART = 150;

    private final int account;
    private final String title;
    private final String language;
    private final String selfName;
    private final AiPrompts.Message message = new AiPrompts.Message();
    // when the message was written, 0 for an article
    private final int date;
    // the message says something itself, besides the marks of attachments
    private final boolean textual;
    private final ArrayList<String> before = new ArrayList<>();
    private final boolean noforwards;
    private final ArrayList<Question> questions = new ArrayList<>();
    // the explanation itself, the first question
    private final Question explanation = new Question("");
    private AiClient.Target target;
    // the user has a question of their own: the message is not explained first
    private final boolean askOnly;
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

    // null while the explanation is kept without a window
    private BaseFragment fragment;
    private SummaryBottomSheet sheet;
    // a tap in the window opens another screen
    private boolean leaves;
    private int shownScroll;
    private Question asking;
    private int generation;
    private int requestToken;
    private AiClient.Task aiTask;
    private VoiceReader voiceReader;
    private PictureLoader pictureLoader;

    static void forgetUser(long user) {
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

    /** @param messages the loaded messages of the chat */
    public static void explain(BaseFragment fragment, MessageObject message, List<MessageObject> messages) {
        explain(fragment, message, messages, "", false);
    }

    /**
     * @param selected the part of the message that the user has selected, empty for all of it
     * @param ask      the user writes a question instead of getting the explanation
     */
    public static void explain(BaseFragment fragment, MessageObject message, List<MessageObject> messages, String selected, boolean ask) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        var target = UnreadSummaryHelper.getTarget(fragment.getMessagesController(), message.getDialogId());
        if (!UnreadSummaryHelper.checkReady(fragment, target)) {
            return;
        }
        var key = UnreadSummaryHelper.getKey(fragment.getCurrentAccount(), message.getDialogId() + "|" + message.getId() + "|" + message.messageOwner.edit_date + "|" + selected + "|" + ask + "|" + target.key);
        var explainer = kept.get(key);
        if (explainer == null || explainer.explanation.answer == null && explainer.questions.isEmpty()) {
            explainer = new MessageExplainer(fragment.getCurrentAccount(), target, message, messages, selected, ask);
            kept.put(key, explainer);
        }
        explainer.open(fragment);
    }

    private MessageExplainer(int account, AiClient.Target target, MessageObject source, List<MessageObject> messages, String selected, boolean ask) {
        this.account = account;
        this.target = target;
        askOnly = ask;
        message.selected = selected.trim();
        var controller = MessagesController.getInstance(account);
        long dialogId = source.getDialogId();
        var owner = source.messageOwner;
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
        var key = UnreadSummaryHelper.getKey(fragment.getCurrentAccount(), "article|" + page.url + "|" + page.hash + "|" + target.key);
        var explainer = kept.get(key);
        if (explainer == null || explainer.explanation.answer == null) {
            explainer = new MessageExplainer(fragment.getCurrentAccount(), target, page);
            kept.put(key, explainer);
        }
        explainer.open(fragment);
    }

    private MessageExplainer(int account, AiClient.Target target, TLRPC.WebPage page) {
        this.account = account;
        this.target = target;
        date = 0;
        askOnly = false;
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
            addLine("", previous.get(i));
        }
        if (reply != null) {
            addLine("The message it replies to, from ", reply);
        }
        var header = source.messageOwner.reply_to;
        if (header != null && !TextUtils.isEmpty(header.quote_text)) {
            before.add("The words that it replies to: " + header.quote_text);
        }
    }

    private void addLine(String prefix, MessageObject line) {
        if (line.messageOwner == null) {
            return;
        }
        String text = getText(line);
        if (line.messageOwner.voiceTranscriptionFinal && !TextUtils.isEmpty(line.messageOwner.voiceTranscription)) {
            text += " " + line.messageOwner.voiceTranscription;
        }
        if (!text.isEmpty()) {
            before.add(prefix + (line.isOut() ? "the user" : getNumbered(line)) + ": " + text);
        }
    }

    /** @return false if the screen cannot show it yet */
    private boolean open(BaseFragment fragment) {
        var created = new SummaryBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(message.isArticle() ? R.string.AiArticle : askOnly ? R.string.AiExplainAsk : R.string.AiExplain), title);
        created.setOnDismissListener((Runnable) () -> close(created));
        created.setNoforwards(noforwards);
        created.setOnAgain(askOnly ? null : this::again, () -> !questions.isEmpty());
        created.setOnStop(() -> {
            cancel();
            if (asking != null) {
                showError(LocaleController.getString(R.string.AiAskStopped));
            }
        });
        created.setOnAsk(LocaleController.getString(message.isArticle() ? R.string.AiArticleAskHint : message.selected.isEmpty() ? R.string.AiExplainAskHint : R.string.AiExplainAskPart), this::ask);
        created.setKnownLinks(this::isKnownLink);
        this.fragment = fragment;
        sheet = created;
        int scroll = shownScroll;
        if (fragment.showDialog(created) == null) {
            close(created);
            return false;
        } else if (explanation.answer != null || askOnly) {
            present(null);
            if (questions.isEmpty() && askOnly) {
                created.focusAsk();
            } else if (scroll > 0) {
                created.setTextScroll(scroll);
            }
        } else {
            start();
        }
        return true;
    }

    /** Any other link is a mistake of the model, or a trick of a message. */
    private boolean isKnownLink(String url) {
        for (var line : before) {
            if (AiLinks.isKnown(url, line)) {
                return true;
            }
        }
        return AiLinks.isKnown(url, message.text) || AiLinks.isKnown(url, message.article);
    }

    private void close(SummaryBottomSheet closed) {
        if (sheet != closed) {
            return;
        }
        cancel();
        if (asking != null) {
            asking.error = LocaleController.getString(R.string.AiAskStopped);
            asking = null;
        }
        shownScroll = sheet.getTextScroll();
        if (leaves || sheet.isLinkOpened()) {
            var from = fragment;
            UnreadSummaryHelper.watchLeaving(from, new UnreadSummaryHelper.Returning() {
                @Override
                public boolean isOpen() {
                    return MessageExplainer.this.fragment != null;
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
        files = null;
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
    }

    private void again() {
        questions.clear();
        asking = null;
        explanation.answer = null;
        blind = false;
        forgetLost();
        sheet.setAsking(false);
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
        } else {
            showProgress(getStatus(message.isArticle() ? R.string.AiArticleReading : R.string.AiExplaining));
            request(asking == null ? explanation : asking, 0);
        }
    }

    /** A question is answered below what is already in the window. */
    private void showProgress(String status) {
        if (asking == null) {
            sheet.showLoading(status);
        }
    }

    private void showError(String error) {
        if (asking == null) {
            sheet.showError(error, this::start);
            return;
        }
        var question = asking;
        question.error = error;
        asking = null;
        sheet.setAsking(false);
        present(question);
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
        voiceReader = new VoiceReader(account, Collections.singletonList(one), (done, total) -> {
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
        if (asking != null || sheet == null || explanation.answer == null && !askOnly) {
            return;
        }
        var question = new Question(text);
        questions.add(question);
        ask(question);
    }

    private void ask(Question question) {
        if (asking != null || sheet == null) {
            return;
        }
        asking = question;
        question.error = null;
        sheet.setAsking(true);
        present(question);
        // the voice message or the pictures can still be unknown
        start();
    }

    private ArrayList<AiPrompts.Asked> getAsked(Question last) {
        var asked = new ArrayList<AiPrompts.Asked>();
        if (explanation.answer != null) {
            asked.add(new AiPrompts.Asked(message.isArticle() ? "What does it say?" : "Explain it.", explanation.answer));
        }
        for (var question : questions) {
            if (question == last) {
                break;
            }
            if (question.answer != null) {
                asked.add(new AiPrompts.Asked(question.text, question.answer));
            }
        }
        return asked;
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
        String system = message.isArticle() ? AiPrompts.article(language) : AiPrompts.explain(language, selfName);
        String more = question == explanation ? "" : AiPrompts.explainMore(getAsked(question), question.text, target.isDevice ? AiPrompts.MAX_EARLIER_CHARS / 4 : AiPrompts.MAX_EARLIER_CHARS);
        var timeZone = TimeZone.getDefault();
        message.time = AiPrompts.today(ConnectionsManager.getInstance(account).getCurrentTime(), timeZone) + (date == 0 ? "" : AiPrompts.written(date, timeZone));
        int maxTokens = target.getMaxPromptTokens();
        int chars = MAX_CHARS;
        String prompt;
        while (true) {
            prompt = AiPrompts.explained(message, before, chars) + more;
            if (target.isDevice) {
                prompt = SummaryPrompt.basicPlane(prompt);
            }
            if (maxTokens == 0 || chars <= MIN_CHARS || SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt) + PROMPT_TEMPLATE_TOKENS + attached.size() * PICTURE_TOKENS <= maxTokens) {
                break;
            }
            chars = Math.max(MIN_CHARS, Math.min(chars, message.text.length() + message.article.length()) * 4 / 5);
        }
        boolean isPart = AiPrompts.isTooLong(message, chars);
        int tokens = SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt);
        var asked = target;
        int current = generation;
        aiTask = AiClient.complete(asked, system, prompt, attached, (answer, error) -> {
            if (current != generation) {
                return;
            }
            aiTask = null;
            if (error instanceof AiProtocol.TooLongException tooLong && !asked.isDevice && shortened < MAX_SHORTENED) {
                if (!attached.isEmpty() && hasText()) {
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
                var other = AiClient.getUnfilteredDeviceTarget();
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
                question.answer = AiPrompts.withoutMarkdown(answer.getText()).trim();
                // about the last answer
                note = "";
                addNote(isPart ? LocaleController.getString(R.string.AiExplainPart) : null);
                addNote(answer.getCut() ? LocaleController.getString(R.string.AiSummaryCut) : null);
                if (seen == 0 && pictureCount > 0) {
                    addNote(LocaleController.formatString(isBlind() ? R.string.AiExplainBlind : R.string.AiExplainPicturesLeft, asked.getTitle()));
                } else if (seen < pictureCount) {
                    addNote(LocaleController.formatString(R.string.AiExplainSomePictures, seen, pictureCount));
                }
                addNote(asked.isDevice ? LocaleController.formatString(R.string.AiExplainByDevice, asked.getDestination()) : null);
            }
            if (question == explanation) {
                if (question.error == null) {
                    present(null);
                } else {
                    var text = new SpannableStringBuilder(question.error);
                    appendPlanUsage(text, question);
                    sheet.showError(text, this::start);
                }
                return;
            }
            asking = null;
            sheet.setAsking(false);
            present(question);
        });
    }

    private void addNote(String text) {
        if (text != null) {
            note = note.isEmpty() ? text : note + "\n" + text;
        }
    }

    /** @param scrollTo the question to show, null to stay */
    private void present(Question scrollTo) {
        var text = new SpannableStringBuilder();
        if (!message.selected.isEmpty()) {
            SummaryBottomSheet.appendGray(text, "«" + (message.selected.length() > MAX_SHOWN_PART ? message.selected.substring(0, MAX_SHOWN_PART).trim() + "…" : message.selected).replace('\n', ' ') + "»", 14, fragment.getResourceProvider());
        }
        if (explanation.answer != null) {
            text.append(text.length() == 0 ? "" : "\n\n");
            appendAnswer(text, explanation.answer);
        }
        int offset = -1;
        for (var question : questions) {
            text.append(text.length() == 0 ? "" : "\n\n");
            if (question == scrollTo) {
                offset = text.length();
            }
            int start = text.length();
            text.append(question.text);
            text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.append("\n");
            if (question == asking) {
                SummaryBottomSheet.appendGray(text, getStatus(R.string.AiExplainAnswering), 13, fragment.getResourceProvider());
            } else if (question.error != null) {
                text.append(question.error).append("  ");
                SummaryBottomSheet.appendAction(text, R.string.Retry, () -> ask(question));
                appendPlanUsage(text, question);
            } else {
                appendAnswer(text, question.answer);
            }
        }
        sheet.setCopyable(explanation.answer != null || !questions.isEmpty());
        sheet.showResult(text, note, null, null, offset);
    }

    private void appendAnswer(SpannableStringBuilder text, String answer) {
        SummaryBottomSheet.appendNamed(text, answer, people, People.isMarked(answer), fragment, id -> {
            var from = fragment;
            if (from != null && UnreadSummaryHelper.hasProfile(from, id)) {
                leaves = true;
                sheet.dismiss();
                from.presentFragment(ProfileActivity.of(id));
            }
        });
    }

    private void appendPlanUsage(SpannableStringBuilder text, Question question) {
        if (question.planLimit) {
            SummaryBottomSheet.appendPlanUsage(text, fragment);
        }
    }
}
