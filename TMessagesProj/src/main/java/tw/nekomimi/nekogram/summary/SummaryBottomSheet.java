package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.text.util.Linkify;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.TextHelper;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

public class SummaryBottomSheet extends BottomSheet {

    private final TextView subtitleView;
    private final LinearLayout progressLayout;
    private final TextView statusView;
    private final NestedScrollView scrollView;
    private final TextView textView;
    private final TextView noteView;
    private final ButtonWithCounterView button;

    private Runnable buttonAction;

    public SummaryBottomSheet(Context context, Theme.ResourcesProvider resourcesProvider, CharSequence title) {
        super(context, false, resourcesProvider);
        fixNavigationBar();

        var linearLayout = new LinearLayout(context);
        linearLayout.setOrientation(LinearLayout.VERTICAL);

        var titleView = TextHelper.makeTextView(context, 20, Theme.key_dialogTextBlack, true, resourcesProvider);
        titleView.setText(LocaleController.getString(R.string.AiSummary));
        linearLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 22, 8, 22, 0));

        subtitleView = TextHelper.makeTextView(context, 14, Theme.key_dialogTextGray2, false, resourcesProvider);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setText(title);
        linearLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 22, 4, 22, 0));

        var contentLayout = new FrameLayout(context);

        progressLayout = new LinearLayout(context);
        progressLayout.setOrientation(LinearLayout.VERTICAL);
        progressLayout.setGravity(Gravity.CENTER_HORIZONTAL);
        var progressView = new RadialProgressView(context, resourcesProvider);
        progressView.setSize(dp(36));
        progressLayout.addView(progressView, LayoutHelper.createLinear(48, 48, Gravity.CENTER_HORIZONTAL));
        statusView = TextHelper.makeTextView(context, 14, Theme.key_dialogTextGray2, false, resourcesProvider);
        statusView.setGravity(Gravity.CENTER);
        progressLayout.addView(statusView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 22, 10, 22, 0));
        contentLayout.addView(progressLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 36, 0, 36));

        scrollView = new NestedScrollView(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                // the text scrolls inside the sheet instead of growing over the whole screen
                int maxHeight = (int) (AndroidUtilities.displaySize.y * 0.55f);
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
            }
        };
        scrollView.setVisibility(View.GONE);
        textView = TextHelper.makeTextView(context, 16, Theme.key_dialogTextBlack, false, resourcesProvider);
        textView.setLineSpacing(dp(3), 1.0f);
        textView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        textView.setAutoLinkMask(Linkify.WEB_URLS);
        textView.setTextIsSelectable(true);
        textView.setPadding(dp(22), dp(4), dp(22), dp(8));
        scrollView.addView(textView, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        contentLayout.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        linearLayout.addView(contentLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

        noteView = TextHelper.makeTextView(context, 13, Theme.key_dialogTextGray2, false, resourcesProvider);
        noteView.setVisibility(View.GONE);
        linearLayout.addView(noteView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 22, 6, 22, 0));

        button = new ButtonWithCounterView(context, true, resourcesProvider).setRound();
        button.setVisibility(View.GONE);
        button.setOnClickListener(v -> {
            if (buttonAction != null) {
                buttonAction.run();
            }
        });
        linearLayout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.BOTTOM, 14, 12, 14, 12));

        setCustomView(linearLayout);
    }

    public void setSubtitle(CharSequence subtitle) {
        subtitleView.setText(subtitle);
    }

    public void showLoading(CharSequence status) {
        statusView.setText(status);
        progressLayout.setVisibility(View.VISIBLE);
        scrollView.setVisibility(View.GONE);
        noteView.setVisibility(View.GONE);
        button.setVisibility(View.GONE);
    }

    public void showResult(CharSequence text, CharSequence note) {
        showText(text, note);
        button.setText(LocaleController.getString(R.string.Copy), false);
        button.setVisibility(View.VISIBLE);
        buttonAction = () -> {
            if (AndroidUtilities.addToClipboard(text)) {
                getBulletinFactory().createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        };
    }

    /** Plain message without an action, e.g. "nothing to summarize". */
    public void showMessage(CharSequence text) {
        showText(text, null);
        button.setVisibility(View.GONE);
        buttonAction = null;
    }

    public void showError(CharSequence message, Runnable retry) {
        showText(message, null);
        button.setText(LocaleController.getString(R.string.Retry), false);
        button.setVisibility(View.VISIBLE);
        buttonAction = retry;
    }

    private void showText(CharSequence text, CharSequence note) {
        progressLayout.setVisibility(View.GONE);
        textView.setText(text);
        scrollView.scrollTo(0, 0);
        scrollView.setVisibility(View.VISIBLE);
        noteView.setText(note);
        noteView.setVisibility(TextUtils.isEmpty(note) ? View.GONE : View.VISIBLE);
    }
}
