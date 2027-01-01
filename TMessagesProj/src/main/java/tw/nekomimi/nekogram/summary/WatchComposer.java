package tw.nekomimi.nekogram.summary;

import android.text.TextUtils;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;

/** Turns what the user wants to know about into the words of a subscription. */
public final class WatchComposer {

    private WatchComposer() {
    }

    /**
     * @param callback gets null when the words are in the subscription, or why they are not
     * @return null if there is no model for it; the user has been told
     */
    public static AiClient.Task compose(BaseFragment fragment, Watch watch, Utilities.Callback<String> callback) {
        // only the words of the user go there, no messages
        var target = UnreadSummaryHelper.getTarget(fragment.getMessagesController(), UnreadSummaryHelper.ALL_CHANNELS);
        if (!UnreadSummaryHelper.checkReady(fragment, target)) {
            return null;
        }
        return AiClient.complete(target.forHelp(), WatchPlan.system(), WatchPlan.user(watch.interest), (answer, error) -> {
            var plan = answer == null ? null : WatchPlan.parse(answer.getText());
            if (plan != null) {
                plan.apply(watch);
                callback.run(null);
                return;
            }
            String text = error == null ? null : error.getLocalizedMessage();
            callback.run(TextUtils.isEmpty(text) ? LocaleController.getString(R.string.AiWatchNotComposed) : text);
        });
    }
}
