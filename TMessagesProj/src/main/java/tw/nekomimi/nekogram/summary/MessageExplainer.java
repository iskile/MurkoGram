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
import org.telegram.messenger.UserObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.TypefaceSpan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Explains one message, or retells it if it is long, together with the article that it links to. The model is the one
 * chosen for this type of chats. The user can ask more about it.
 */
public final class MessageExplainer {

    // of the message and its article: a long read, and not a book
    private static final int MAX_CHARS = 100000;
    private static final int MIN_CHARS = 500;
    // messages of the conversation before it
    private static final int BEFORE = 8;
    private static final int PROMPT_TEMPLATE_TOKENS = 100;
    private static final int MAX_SHORTENED = 3;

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

    private final int account;
    private final String title;
    private final String language;
    private final String selfName;
    private final AiPrompts.Message message = new AiPrompts.Message();
    private final ArrayList<String> before = new ArrayList<>();
    private final boolean noforwards;
    private final ArrayList<Question> questions = new ArrayList<>();
    // the explanation itself, the first question
    private final Question explanation = new Question("");
    private AiClient.Target target;
    // what has to be loaded first, null when it is
    private MessageObject voice;
    private String articleUrl;
    private String note = "";

    // null while the explanation is kept without a window
    private BaseFragment fragment;
    private SummaryBottomSheet sheet;
    private Question asking;
    private int generation;
    private int requestToken;
    private AiClient.Task aiTask;
    private VoiceReader voiceReader;

    static void forgetUser(long user) {
        kept.keySet().removeIf(key -> key.startsWith(user + "|"));
    }

    /** Whether there is anything to explain. Messages of secret chats go nowhere. */
    public static boolean canExplain(MessageObject message) {
        if (message == null || message.messageOwner == null || message.messageOwner instanceof TLRPC.TL_messageService || message.isSponsored()
                || !message.isSent() || DialogObject.isEncryptedDialog(message.getDialogId())) {
            return false;
        }
        if (VoiceReader.Voice.canRead(message) || message.isPoll() || message.messageOwner.rich_message != null) {
            return true;
        }
        var text = UnreadSummaryHelper.getText(message.messageOwner);
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            if (Character.isLetterOrDigit(text.codePointAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** @param messages the loaded messages of the chat */
    public static void explain(BaseFragment fragment, MessageObject message, List<MessageObject> messages) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        var target = UnreadSummaryHelper.getTarget(fragment.getMessagesController(), message.getDialogId());
        if (!UnreadSummaryHelper.checkReady(fragment, target)) {
            return;
        }
        var key = UnreadSummaryHelper.getKey(fragment.getCurrentAccount(), message.getDialogId() + "|" + message.getId() + "|" + message.messageOwner.edit_date + "|" + target.key);
        var explainer = kept.get(key);
        if (explainer == null || explainer.explanation.answer == null) {
            explainer = new MessageExplainer(fragment.getCurrentAccount(), target, message, messages);
            kept.put(key, explainer);
        }
        explainer.open(fragment);
    }

    private MessageExplainer(int account, AiClient.Target target, MessageObject source, List<MessageObject> messages) {
        this.account = account;
        this.target = target;
        var controller = MessagesController.getInstance(account);
        long dialogId = source.getDialogId();
        var owner = source.messageOwner;
        noforwards = owner.noforwards || controller.isPeerNoForwards(dialogId);
        language = UnreadSummaryHelper.getLanguage();
        var self = UserConfig.getInstance(account).getCurrentUser();
        selfName = self == null ? "" : UserObject.getUserName(self);

        message.chat = UnreadSummaryHelper.getDialogTitle(controller, dialogId);
        message.type = UnreadSummaryHelper.getDialogType(controller, dialogId);
        String sender = getSender(source);
        title = sender.equals(message.chat) || source.isOut() ? message.chat : sender + " · " + message.chat;
        message.sender = source.isOut() ? "the user" : sender;
        String author = getForwardedFrom(source);
        if (!author.isEmpty()) {
            message.sender += ", forwarded from " + author;
        }
        message.text = getText(source);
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
        readConversation(source, messages);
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
            before.add(prefix + (line.isOut() ? "the user" : getSender(line)) + ": " + text);
        }
    }

    private void open(BaseFragment fragment) {
        var created = new SummaryBottomSheet(fragment.getParentActivity(), fragment.getResourceProvider(), LocaleController.getString(R.string.AiExplain), title);
        created.setOnDismissListener((Runnable) () -> close(created));
        created.setNoforwards(noforwards);
        created.setOnAgain(this::again);
        created.setOnAsk(LocaleController.getString(R.string.AiExplainAskHint), this::ask);
        this.fragment = fragment;
        sheet = created;
        if (fragment.showDialog(created) == null) {
            close(created);
        } else if (explanation.answer != null) {
            present(null);
        } else {
            start();
        }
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
        sheet = null;
        fragment = null;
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
    }

    private void again() {
        questions.clear();
        asking = null;
        explanation.answer = null;
        sheet.setAsking(false);
        start();
    }

    /** What the message consists of, and then the explanation. */
    private void start() {
        cancel();
        if (voice != null) {
            readVoice();
        } else if (articleUrl != null) {
            loadArticle();
        } else {
            sheet.showLoading(getStatus(R.string.AiExplaining));
            request(explanation, 0);
        }
    }

    private String getStatus(int text) {
        String status = LocaleController.getString(text);
        return target.isDevice ? status + "\n" + LocaleController.formatString(R.string.AiSummaryDeviceWait, target.getDestination()) : status;
    }

    private void readVoice() {
        sheet.showLoading(LocaleController.formatString(R.string.AiVoicesProgress, 0, 1));
        var one = new VoiceReader.Voice(voice, target.isDevice);
        voiceReader = new VoiceReader(account, Collections.singletonList(one), (done, total) -> {
        }, lost -> {
            voiceReader = null;
            if (TextUtils.isEmpty(one.text)) {
                sheet.showError(LocaleController.getString(one.text == null ? R.string.AiExplainNoText : R.string.AiExplainNoSpeech), this::start);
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
        sheet.showLoading(LocaleController.getString(R.string.AiExplainLoadingArticle));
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
        if (asking != null || sheet == null || explanation.answer == null) {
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
        sheet.setAsking(true);
        request(question, 0);
        present(question);
    }

    private ArrayList<AiPrompts.Asked> getAsked(Question last) {
        var asked = new ArrayList<AiPrompts.Asked>();
        asked.add(new AiPrompts.Asked("Explain the message.", explanation.answer));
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
        String system = AiPrompts.explain(language, selfName);
        String more = question == explanation ? "" : AiPrompts.explainMore(getAsked(question), question.text, target.isDevice ? AiPrompts.MAX_EARLIER_CHARS / 4 : AiPrompts.MAX_EARLIER_CHARS);
        int maxTokens = target.getMaxPromptTokens();
        int chars = MAX_CHARS;
        String prompt;
        while (true) {
            prompt = AiPrompts.explained(message, before, chars) + more;
            if (target.isDevice) {
                prompt = SummaryPrompt.basicPlane(prompt);
            }
            if (maxTokens == 0 || chars <= MIN_CHARS || SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt) + PROMPT_TEMPLATE_TOKENS <= maxTokens) {
                break;
            }
            chars = Math.max(MIN_CHARS, Math.min(chars, message.text.length() + message.article.length()) * 4 / 5);
        }
        boolean isPart = AiPrompts.isTooLong(message, chars);
        int tokens = SummaryPrompt.estimateTokens(system) + SummaryPrompt.estimateTokens(prompt);
        var asked = target;
        int current = generation;
        aiTask = AiClient.complete(asked, system, prompt, (answer, error) -> {
            if (current != generation) {
                return;
            }
            aiTask = null;
            if (error instanceof AiProtocol.TooLongException tooLong && !asked.isDevice && shortened < MAX_SHORTENED) {
                asked.learn(tooLong, tokens);
                request(question, shortened + 1);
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
            } else {
                question.answer = AiPrompts.withoutMarkdown(answer.getText()).trim();
                if (question == explanation) {
                    note = "";
                    addNote(isPart ? LocaleController.getString(R.string.AiExplainPart) : null);
                    addNote(answer.getCut() ? LocaleController.getString(R.string.AiSummaryCut) : null);
                    addNote(asked.isDevice ? LocaleController.formatString(R.string.AiExplainByDevice, asked.getDestination()) : null);
                }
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
        var text = new SpannableStringBuilder(explanation.answer);
        int offset = -1;
        for (var question : questions) {
            text.append("\n\n");
            if (question == scrollTo) {
                offset = text.length();
            }
            int start = text.length();
            text.append(question.text);
            text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.append("\n");
            if (question == asking) {
                start = text.length();
                text.append(getStatus(R.string.AiExplainAnswering));
                text.setSpan(new TypefaceSpan(null, AndroidUtilities.dp(13), Theme.key_dialogTextGray2, fragment.getResourceProvider()), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (question.error != null) {
                text.append(question.error).append("  ");
                appendAction(text, R.string.Retry, () -> ask(question));
                appendPlanUsage(text, question);
            } else {
                text.append(question.answer);
            }
        }
        sheet.showResult(text, note, null, null, offset);
    }

    private void appendPlanUsage(SpannableStringBuilder text, Question question) {
        if (question.planLimit) {
            text.append("\n");
            appendAction(text, R.string.ChatGptUsage, () -> Browser.openUrlInSystemBrowser(fragment.getParentActivity(), ChatGptProtocol.USAGE_URL));
        }
    }

    private static void appendAction(SpannableStringBuilder text, int name, Runnable action) {
        int start = text.length();
        text.append(LocaleController.getString(name));
        text.setSpan(new SummaryBottomSheet.ActionSpan(true, action), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
