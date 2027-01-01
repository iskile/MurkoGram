package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.text.SpannableStringBuilder;
import android.text.Spanned;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.TypefaceSpan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * What the user can do with a question in a window of the AI: a tap on it opens the menu, and the last answer has the
 * most needed things below it.
 *
 * @param isFree    nothing else is being loaded or answered: only the text can be taken then
 * @param repeat    asks it once more, the answer that is there stays until the new one comes
 * @param otherTime the same for a time that the user chooses, null if nothing is searched for it
 * @param channels  the same with a search in the other channels, null if they have been searched or may not be
 * @param web       asks the web instead, null if nobody can
 * @param edit      gives the text back, null if the user has not written it
 */
record QuestionActions(BooleanSupplier isFree, Runnable repeat, Runnable otherTime, Runnable channels, Runnable web, Runnable edit, Runnable remove) {

    /** The question itself, with a mark that there is a menu behind it. */
    void appendQuestion(SpannableStringBuilder text, String question, SummaryBottomSheet view) {
        int start = text.length();
        text.append(question);
        text.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int end = text.length();
        // stays with the last word
        text.append("\u2060 ");
        var mark = new ColoredImageSpan(R.drawable.ic_ab_other).setColorKey(Theme.key_dialogTextGray2);
        mark.setSize(dp(17));
        text.setSpan(mark, text.length() - 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        SummaryBottomSheet.setNotCopied(text, end);
        text.setSpan(new SummaryBottomSheet.ActionSpan(false, () -> showMenu(question, view)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void showMenu(String question, SummaryBottomSheet view) {
        var names = new ArrayList<Integer>();
        var icons = new ArrayList<Integer>();
        var actions = new ArrayList<Runnable>();
        for (var item : new Object[][]{
                {R.string.AiAskAgain, R.drawable.msg_retry, repeat},
                {R.string.AiAskOtherTime, R.drawable.msg_calendar2, otherTime},
                {R.string.AiAskInChannels, R.drawable.msg_channel, channels},
                {R.string.AiAskWeb, R.drawable.msg_language, web},
                {R.string.AiAskEdit, R.drawable.msg_edit, edit},
                {R.string.AiAskRemove, R.drawable.msg_delete, remove}}) {
            if (item[2] != null && (item[2] == edit || isFree.getAsBoolean())) {
                names.add((Integer) item[0]);
                icons.add((Integer) item[1]);
                actions.add((Runnable) item[2]);
            }
        }
        if (names.isEmpty()) {
            view.showWait();
        } else {
            view.showMenu(question, names, icons, actions);
        }
    }

    /** A link in the text: it stays there while the window is busy. */
    private void append(SpannableStringBuilder text, int name, SummaryBottomSheet view, Runnable action) {
        SummaryBottomSheet.appendAction(text, name, () -> {
            if (isFree.getAsBoolean()) {
                action.run();
            } else {
                view.showWait();
            }
        });
    }

    /**
     * Below the last answer.
     *
     * @param clear forgets the conversation: until then the next question goes together with it
     */
    void appendLast(SpannableStringBuilder text, Runnable clear, SummaryBottomSheet view) {
        int start = text.length();
        text.append("\n");
        append(text, R.string.AiAskAgain, view, repeat);
        if (otherTime != null) {
            text.append("  ·  ");
            append(text, R.string.AiAskOtherTime, view, otherTime);
        }
        if (channels != null) {
            text.append("  ·  ");
            append(text, R.string.AiAskInChannels, view, channels);
        }
        if (web != null) {
            text.append("  ·  ");
            append(text, R.string.AiAskWeb, view, web);
        }
        text.append("\n");
        SummaryBottomSheet.appendGray(text, LocaleController.getString(R.string.AiAskContext) + "  ·  ", 13, view.getResourcesProvider());
        int link = text.length();
        append(text, R.string.AiAskClearShort, view, clear);
        SummaryBottomSheet.setSize(text, link, 13);
        SummaryBottomSheet.setNotCopied(text, start);
    }

    /** Nothing is found in the time of the question. @param allTime asks it for all of the time */
    void appendAllTime(SpannableStringBuilder text, SummaryBottomSheet view, Runnable allTime) {
        int start = text.length();
        text.append("  ");
        append(text, R.string.AiAskAllTime, view, allTime);
        SummaryBottomSheet.setNotCopied(text, start);
    }

    /** It could not be asked once more. Above the old answer, which would look like a new one. */
    static void appendFailure(SpannableStringBuilder text, String failure, boolean planLimit, Theme.ResourcesProvider resourcesProvider) {
        int start = text.length();
        SummaryBottomSheet.appendGray(text, LocaleController.formatString(R.string.AiAskAgainFailed, failure), 13, resourcesProvider);
        if (planLimit) {
            SummaryBottomSheet.appendPlanUsage(text);
        }
        text.append("\n");
        SummaryBottomSheet.setNotCopied(text, start);
    }

    /**
     * The time that the answer is about, on a line of its own.
     *
     * @param searched what has been searched, null for all the time
     * @param chosen   by the user, null for all the time
     * @param from     where the chosen one began then
     * @param told     the window shows the chosen one already
     */
    static String describeTime(SearchPlan.Time searched, Period chosen, int from, boolean told) {
        if (searched == null) {
            return told ? "" : LocaleController.getString(R.string.AiPeriodAll);
        }
        if (chosen != null && !searched.now() && searched.ranges().equals(Collections.singletonList(new SearchPlan.Range(from, chosen.to())))) {
            return told ? "" : PeriodPicker.describeAlone(chosen);
        }
        return PeriodPicker.describe(searched.ranges());
    }

    /** @param onChosen gets null for all the time */
    static void pickTime(BaseFragment fragment, SummaryBottomSheet view, Period current, Consumer<Period> onChosen) {
        var context = fragment == null || view == null ? null : fragment.getParentActivity();
        if (context == null) {
            return;
        }
        var picker = new PeriodPicker(context, fragment.getResourceProvider(), onChosen).setUsual(LocaleController.getString(R.string.AiPeriodAll)).setCurrent(current);
        view.setChild(picker::close);
        picker.show();
    }
}
