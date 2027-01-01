package tw.nekomimi.nekogram.summary;

import android.net.Uri;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.util.TypedValue;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * A question that the channels have not answered, for the search of the web that a provider has. Nothing of the chats goes
 * with it: the user sees the text before it is sent, and can change it.
 */
final class WebQuestion {

    private static final int MAX_SOURCES = 6;
    private static final int MAX_SOURCE_TITLE = 48;
    private static final int MAX_REFUSAL_CHARS = 200;

    private WebQuestion() {
    }

    /**
     * Shows what is sent and to whom.
     *
     * @param withTown the town of the user is offered as marked
     * @param onAsk    gets the text, and the town if it may be sent, empty otherwise
     */
    static void edit(SummaryBottomSheet view, AiClient.Target target, String text, boolean withTown, BiConsumer<String, String> onAsk) {
        var context = view.getContext();
        var resourcesProvider = view.getResourcesProvider();
        var editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider));
        editText.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, resourcesProvider),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, resourcesProvider),
                Theme.getColor(Theme.key_text_RedRegular, resourcesProvider));
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        editText.setMaxLines(6);
        editText.setBackground(null);
        editText.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        editText.setText(text);
        editText.setSelection(editText.length());
        var container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 0, 24, 0));
        var townCell = new CheckBoxCell(context, CheckBoxCell.TYPE_CHECK_BOX_DEFAULT, resourcesProvider);
        if (AiPrompts.needsTown(text, NekoConfig.aiTown)) {
            townCell.setText(LocaleController.formatString(R.string.AiAskWebTown, NekoConfig.aiTown), "", withTown, false);
            townCell.setPadding(AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6), 0);
            townCell.setOnClickListener(v -> townCell.setChecked(!townCell.isChecked(), true));
            container.addView(townCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }
        view.showChild(new AlertDialog.Builder(context, resourcesProvider)
                .setTitle(LocaleController.getString(R.string.AiAskWeb))
                .setMessage(AndroidUtilities.replaceTags(LocaleController.formatString(R.string.AiAskWebAbout, target.getTitle())))
                .setView(container)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiAskWebSend), (dialog, which) -> {
                    AndroidUtilities.hideKeyboard(editText);
                    var asked = SummaryPrompt.singleLine(editText.getText() == null ? "" : editText.getText().toString(), AiPrompts.MAX_QUESTION_CHARS).trim();
                    if (!asked.isEmpty()) {
                        onAsk.accept(asked, townCell.getParent() != null && townCell.isChecked() ? NekoConfig.aiTown : "");
                    }
                })
                .create());
    }

    static List<AiProtocol.Source> limit(List<AiProtocol.Source> sources) {
        return sources.size() > MAX_SOURCES ? new ArrayList<>(sources.subList(0, MAX_SOURCES)) : sources;
    }

    /** The pages of the web that the provider names for the answer: each opens after its address is shown in full. */
    static void appendSources(SpannableStringBuilder text, List<AiProtocol.Source> sources, SummaryBottomSheet view) {
        if (sources.isEmpty()) {
            return;
        }
        var resourcesProvider = view.getResourcesProvider();
        text.append("\n");
        SummaryBottomSheet.appendGray(text, LocaleController.getString(R.string.AiWebSources), 13, resourcesProvider);
        boolean first = true;
        for (var source : sources) {
            String host = Uri.parse(source.url).getHost();
            // a link into Telegram opens without a question: the page does not choose how it is called
            boolean named = !source.title.isEmpty() && !Browser.isInternalUrl(source.url, null);
            String title = named ? source.title : host == null || Browser.isInternalUrl(source.url, null) ? source.url.replaceFirst("^https?://", "") : host;
            SummaryBottomSheet.appendGray(text, first ? " " : " · ", 13, resourcesProvider);
            first = false;
            appendSmallAction(text, title.length() > MAX_SOURCE_TITLE ? title.substring(0, MAX_SOURCE_TITLE).trim() + "…" : title, () -> view.openLink(source.url));
        }
    }

    static void appendSmallAction(SpannableStringBuilder text, String name, Runnable action) {
        int start = text.length();
        SummaryBottomSheet.appendAction(text, name, action);
        text.setSpan(new AbsoluteSizeSpan(AndroidUtilities.dp(SummaryBottomSheet.getTextSize(13))), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** What the model has written to the search, as it is; null if the provider has not told it. */
    static String describeQueries(AiProtocol.Answer answer) {
        return answer.queries.isEmpty() ? null : LocaleController.formatString(R.string.AiWebSearched, "«" + String.join("», «", answer.queries) + "»");
    }

    /** The provider has answered without the search that was asked for; null if it has not. */
    static String describeRefusal(AiProtocol.Answer answer, AiClient.Target target) {
        return answer.noSearch == null ? null : (LocaleController.formatString(R.string.AiWebRefused, target.getDestination()) + " " + SummaryPrompt.singleLine(answer.noSearch, MAX_REFUSAL_CHARS)).trim();
    }
}
