package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.SpannableString;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ClickableSpan;
import android.text.style.URLSpan;
import android.text.util.Linkify;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LinkSpanDrawable;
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
    // for the messages that are older than the summarized ones
    private final ButtonWithCounterView moreButton;
    private final ButtonWithCounterView button;

    private Runnable buttonAction;
    private Runnable moreAction;
    private boolean noforwards;

    /** A part of the text that does something. */
    public static class ActionSpan extends ClickableSpan {
        private final boolean link;
        private final Runnable action;

        /** @param link looks like a link and not like the text around */
        public ActionSpan(boolean link, Runnable action) {
            this.link = link;
            this.action = action;
        }

        @Override
        public void onClick(View widget) {
            action.run();
        }

        @Override
        public void updateDrawState(TextPaint paint) {
            if (link) {
                paint.setColor(paint.linkColor);
            }
        }
    }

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
        // a selectable TextView opens the link under the cursor instead of the one under the finger; this one hit-tests
        var linksTextView = new LinkSpanDrawable.LinksTextView(context, resourcesProvider);
        linksTextView.setDisablePaddingsOffsetY(true);
        textView = linksTextView;
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(textView, Theme.key_dialogTextBlack, resourcesProvider);
        textView.setLineSpacing(dp(3), 1.0f);
        textView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        textView.setTextIsSelectable(true);
        textView.setPadding(dp(22), dp(4), dp(22), dp(8));
        scrollView.addView(textView, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        contentLayout.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        linearLayout.addView(contentLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

        var linksNoteView = new LinkSpanDrawable.LinksTextView(context, resourcesProvider);
        noteView = linksNoteView;
        noteView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        ThemeBind.textColor(noteView, Theme.key_dialogTextGray2, resourcesProvider);
        noteView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        noteView.setVisibility(View.GONE);
        linearLayout.addView(noteView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 22, 6, 22, 0));

        moreButton = new ButtonWithCounterView(context, true, resourcesProvider).setRound();
        moreButton.setVisibility(View.GONE);
        moreButton.setOnClickListener(v -> {
            if (moreAction != null && !moreButton.isLoading()) {
                moreAction.run();
            }
        });
        linearLayout.addView(moreButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.BOTTOM, 14, 12, 14, 0));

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
        moreButton.setVisibility(View.GONE);
        button.setVisibility(View.GONE);
    }

    /** The next older messages are being summarized: the text stays, the button shows it. */
    public void showMoreLoading(CharSequence status) {
        moreButton.setLoading(true);
        noteView.setText(status);
        noteView.setVisibility(View.VISIBLE);
    }

    /** The summarized chats do not allow saving their content: no copying and no screenshots, as in the chat itself. */
    public void setNoforwards(boolean noforwards) {
        if (this.noforwards == noforwards) {
            return;
        }
        this.noforwards = noforwards;
        textView.setTextIsSelectable(!noforwards);
        if (noforwards) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        AndroidUtilities.logFlagSecure();
    }

    /**
     * @param more     the text of the button for the older messages, null if there are none
     * @param scrollTo the offset in the text to show, -1 to stay
     */
    public void showResult(CharSequence text, CharSequence note, CharSequence more, Runnable onMore, int scrollTo) {
        showText(text, note, true, scrollTo);
        moreButton.setLoading(false);
        moreAction = onMore;
        moreButton.setVisibility(more == null ? View.GONE : View.VISIBLE);
        if (more != null) {
            moreButton.setText(more, false);
        }
        if (noforwards) {
            button.setVisibility(View.GONE);
            buttonAction = null;
            return;
        }
        // one main button at a time
        button.setFilled(more == null);
        button.setText(LocaleController.getString(R.string.Copy), false);
        button.setVisibility(View.VISIBLE);
        buttonAction = () -> {
            if (AndroidUtilities.addToClipboard(text.toString())) {
                // the bulletin container still has the position of the smaller sheet with the progress
                containerView.setTranslationY(containerView.getTranslationY());
                getBulletinFactory().createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
            }
        };
    }

    /** Plain message without an action, e.g. "nothing to summarize". */
    public void showMessage(CharSequence text) {
        showText(text, null, false, 0);
        moreButton.setVisibility(View.GONE);
        button.setVisibility(View.GONE);
        buttonAction = null;
    }

    public void showError(CharSequence message, Runnable retry) {
        showText(message, null, false, 0);
        moreButton.setVisibility(View.GONE);
        button.setFilled(true);
        button.setText(LocaleController.getString(R.string.Retry), false);
        button.setVisibility(View.VISIBLE);
        buttonAction = retry;
    }

    @Override
    protected boolean canDismissWithSwipe() {
        // a drag down scrolls the text back first; called from the super constructor too
        return scrollView == null || scrollView.getVisibility() != View.VISIBLE || !scrollView.canScrollVertically(-1);
    }

    private void showText(CharSequence text, CharSequence note, boolean links, int scrollTo) {
        progressLayout.setVisibility(View.GONE);
        // the text of an error comes from the server as is and gets no links
        if (links && text != null) {
            var spannable = new SpannableString(text);
            Linkify.addLinks(spannable, Linkify.WEB_URLS);
            // the model writes what the messages tell it to, so a link is shown in full before it opens
            for (var span : spannable.getSpans(0, spannable.length(), URLSpan.class)) {
                int start = spannable.getSpanStart(span);
                int end = spannable.getSpanEnd(span);
                int flags = spannable.getSpanFlags(span);
                spannable.removeSpan(span);
                spannable.setSpan(new URLSpan(span.getURL()) {
                    @Override
                    public void onClick(View widget) {
                        AlertsCreator.showOpenUrlAlert(getContext(), getURL(), true, false, true, false, 0, null, resourcesProvider);
                    }
                }, start, end, flags);
            }
            // the first span under the finger gets the tap: a link inside of a line goes before the line
            for (var span : spannable.getSpans(0, spannable.length(), ActionSpan.class)) {
                int start = spannable.getSpanStart(span);
                int end = spannable.getSpanEnd(span);
                int flags = spannable.getSpanFlags(span);
                spannable.removeSpan(span);
                spannable.setSpan(span, start, end, flags);
            }
            text = spannable;
        }
        textView.setText(text);
        if (scrollTo == 0) {
            scrollView.scrollTo(0, 0);
        } else if (scrollTo > 0) {
            textView.post(() -> {
                var layout = textView.getLayout();
                if (layout != null && scrollTo <= layout.getText().length()) {
                    scrollView.smoothScrollTo(0, textView.getPaddingTop() + layout.getLineTop(layout.getLineForOffset(scrollTo)) - dp(4));
                }
            });
        }
        scrollView.setVisibility(View.VISIBLE);
        noteView.setText(note);
        noteView.setVisibility(TextUtils.isEmpty(note) ? View.GONE : View.VISIBLE);
    }
}
