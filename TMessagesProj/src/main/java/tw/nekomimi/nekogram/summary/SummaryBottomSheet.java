package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ClickableSpan;
import android.text.style.URLSpan;
import android.text.util.Linkify;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LinkSpanDrawable;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.TextHelper;
import org.telegram.ui.Components.TypefaceSpan;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

public class SummaryBottomSheet extends BottomSheet {

    private static final int FOLD_MS = 280;

    private final AiWindowLayout layout;
    private final View headerLayout;
    private final TextView subtitleView;
    private final ImageView foldButton;
    // copying and everything else that is not needed all the time
    private final ImageView menuButton;
    private boolean copyable = true;
    // about the messages that came after the summary
    private final TextView newerView;
    private CharSequence newer;
    private final LinearLayout progressLayout;
    private final TextView statusView;
    private final NestedScrollView scrollView;
    private final FrameLayout bulletinLayout;
    private final TextView textView;
    private final TextView noteView;
    // for the messages that are older than the summarized ones
    private final ButtonWithCounterView moreButton;
    private final ButtonWithCounterView button;
    private final LinearLayout buttonsLayout;
    // for questions about the text
    private final LinearLayout askLayout;
    private final EditTextBoldCursor askField;
    private final ImageView askButton;

    private Consumer<String> askAction;
    private Predicate<String> knownLinks = url -> false;
    private Runnable buttonAction;
    private Runnable moreAction;
    private Runnable againAction;
    private Runnable periodAction;
    private Runnable chatAction;
    private Runnable clearAction;
    private BooleanSupplier canClear = () -> false;
    private Runnable continueAction;
    private Runnable stopAction;
    private Runnable closeAction = this::dismiss;
    // null if there is no bar for the window
    private Runnable foldAction;
    // null for the usual way off the screen
    private RectF foldPlace;
    // on the way there
    private boolean folding;
    // closes what is shown over this window
    private Runnable child;
    private boolean noforwards;
    // there is a text, and not only a message about it
    private boolean result;
    private boolean headerTouched;
    private boolean linkOpened;
    private boolean hasMore;
    private boolean asking;
    // the keyboard leaves no room for the note and the buttons
    private boolean typing;
    private boolean low;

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

    /** The name of a person, in the colour that it has in the chat. */
    public static class PersonSpan extends ActionSpan {
        private final int color;

        PersonSpan(int color, Runnable action) {
            super(false, action);
            this.color = color;
        }

        @Override
        public void updateDrawState(TextPaint paint) {
            paint.setTypeface(AndroidUtilities.bold());
            if (color != 0) {
                paint.setColor(color);
            }
        }
    }

    /** The names and the times are small, and a miss would do what the line around them does. */
    private static class SummaryTextView extends LinkSpanDrawable.LinksTextView {

        SummaryTextView(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context, resourcesProvider);
        }

        @Override
        public ClickableSpan hit(int x, int y) {
            var span = super.hit(x, y);
            if (span != null && !isLine(span)) {
                return span;
            }
            for (int i = 0; i < 4; i++) {
                var near = super.hit(x + (i == 0 ? -dp(8) : i == 1 ? dp(8) : 0), y + (i == 2 ? -dp(4) : i == 3 ? dp(4) : 0));
                if (near != null && !isLine(near)) {
                    return near;
                }
            }
            return span;
        }

        private static boolean isLine(ClickableSpan span) {
            return span instanceof ActionSpan action && !action.link && !(span instanceof PersonSpan);
        }
    }

    /** The user can choose the size of messages, and this is read like them. */
    static float getTextSize(int size) {
        return Math.max(size, size * SharedConfig.fontSize / 16f);
    }

    /** Appends a link that does something here. */
    static void appendAction(SpannableStringBuilder text, int name, Runnable action) {
        appendAction(text, LocaleController.getString(name), action);
    }

    static void appendAction(SpannableStringBuilder text, String name, Runnable action) {
        int start = text.length();
        text.append(name);
        text.setSpan(new ActionSpan(true, action), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /**
     * A text scrolls inside of its window instead of growing over the whole screen.
     *
     * @param heightMeasureSpec the room that the rest of the window has left: the end of a taller view cannot be reached
     * @param part              of the screen
     */
    static int limitHeight(int heightMeasureSpec, float part) {
        int height = (int) (AndroidUtilities.displaySize.y * part);
        if (View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
            height = Math.min(height, View.MeasureSpec.getSize(heightMeasureSpec));
        }
        return View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST);
    }

    /** A phone lies or its screen is split: the text needs the room of everything that can be left out. */
    static boolean isLow() {
        return AndroidUtilities.displaySize.y < dp(480);
    }

    /** What a window can take of the height that is there: a full one ends below the status bar, which would cover the buttons at the top. */
    static int getRoom(int height) {
        // the text of a phone that lies needs this room too
        return isLow() && !AndroidUtilities.isInMultiwindow ? height : Math.max(0, height - AndroidUtilities.statusBarHeight);
    }

    /** What a window consists of that is as high as it has to be. */
    static class ContentLayout extends LinearLayout {

        ContentLayout(Context context) {
            super(context);
            setOrientation(VERTICAL);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            if (mode != MeasureSpec.UNSPECIFIED) {
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(getRoom(MeasureSpec.getSize(heightMeasureSpec)), mode);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    /** On a line that {@link #appendAbout} has added. */
    private static class AboutSpan {
    }

    /** From here to the end it is about the window and not about the answer: it is left out when the text is copied. */
    static void setNotCopied(SpannableStringBuilder text, int start) {
        text.setSpan(new AboutSpan(), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** As with {@link #appendGray}, from here to the end. */
    static void setSize(SpannableStringBuilder text, int start, int size) {
        text.setSpan(new AbsoluteSizeSpan(dp(getTextSize(size))), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** Appends what is good to know about the text above. It scrolls with the text and is not copied with all of it. */
    static void appendAbout(SpannableStringBuilder text, CharSequence about, Theme.ResourcesProvider resourcesProvider) {
        if (TextUtils.isEmpty(about)) {
            return;
        }
        int start = text.length();
        text.append(start == 0 ? "" : "\n\n");
        appendGray(text, about, 13, resourcesProvider);
        setNotCopied(text, start);
    }

    /** Appends a line about the answer and not of it. */
    static void appendGray(SpannableStringBuilder text, CharSequence line, int size, Theme.ResourcesProvider resourcesProvider) {
        int start = text.length();
        text.append(line);
        text.setSpan(new TypefaceSpan(null, dp(getTextSize(size)), Theme.key_dialogTextGray2, resourcesProvider), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** The limit of the ChatGPT plan is used up: where to look when it is renewed. */
    static void appendPlanUsage(SpannableStringBuilder text) {
        text.append("\n");
        int start = text.length();
        text.append(LocaleController.getString(R.string.ChatGptUsage));
        // the text can be older than the screen that shows it
        text.setSpan(new ActionSpan(true, null) {
            @Override
            public void onClick(View widget) {
                Browser.openUrlInSystemBrowser(widget.getContext(), ChatGptProtocol.USAGE_URL);
            }
        }, start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /**
     * Appends a line with the names of people in it.
     *
     * @param marked see {@link People#read}
     */
    static void appendNamed(SpannableStringBuilder text, String line, Collection<People.Person> people, boolean marked, BaseFragment fragment, Consumer<Long> onPerson) {
        int offset = text.length();
        var read = People.read(line, people, marked);
        text.append(read.text());
        for (var name : read.names()) {
            long id = name.id();
            var span = id == 0 ? new TypefaceSpan(AndroidUtilities.bold()) : new PersonSpan(getNameColor(fragment, id), () -> onPerson.accept(id));
            text.setSpan(span, offset + name.start(), offset + name.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    /** The one that the name has in the chat, 0 if it is unknown. */
    static int getNameColor(BaseFragment fragment, long id) {
        var controller = fragment.getMessagesController();
        int color = id > 0 ? UserObject.getColorId(controller.getUser(id)) : ChatObject.getColorId(controller.getChat(-id));
        if (color < 7) {
            return Theme.getColor(Theme.keys_avatar_nameInMessage[color], fragment.getResourceProvider());
        }
        var peerColor = controller.peerColors == null ? null : controller.peerColors.getColor(color);
        return peerColor == null ? 0 : peerColor.getColor(0, fragment.getResourceProvider());
    }

    /** @param title what the text is about */
    public SummaryBottomSheet(Context context, Theme.ResourcesProvider resourcesProvider, CharSequence heading, CharSequence title) {
        // with the focus, for the question field
        super(context, true, resourcesProvider);
        fixNavigationBar();

        layout = new AiWindowLayout(context, () -> keyboardVisible) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                if (typing != keyboardVisible || low != isLow()) {
                    typing = keyboardVisible;
                    low = isLow();
                    // not in the middle of a layout
                    post(SummaryBottomSheet.this::updateBottom);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        // takes the focus instead of the question field: the keyboard opens after a tap on it
        layout.setFocusableInTouchMode(true);

        var header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(56));
        var closeButton = createButton(R.drawable.ic_close_white, LocaleController.getString(R.string.Close), Theme.key_dialogTextBlack);
        closeButton.setOnClickListener(v -> closeByUser());
        header.addView(closeButton, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));
        var titlesLayout = new LinearLayout(context);
        titlesLayout.setOrientation(LinearLayout.VERTICAL);
        var titleView = TextHelper.makeTextView(context, 18, Theme.key_dialogTextBlack, true, resourcesProvider);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setText(heading);
        titlesLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        subtitleView = TextHelper.makeTextView(context, 13, Theme.key_dialogTextGray2, false, resourcesProvider);
        // a long title of the chat must not hide the number of messages after it
        subtitleView.setMaxLines(2);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setText(title);
        titlesLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        header.addView(titlesLayout, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 8, 6, 8, 6));
        foldButton = createButton(R.drawable.arrow_more, LocaleController.getString(R.string.AiWindowFold), Theme.key_dialogTextBlack);
        foldButton.setVisibility(View.GONE);
        foldButton.setOnClickListener(v -> run(foldAction));
        header.addView(foldButton, LayoutHelper.createLinear(44, 48, Gravity.CENTER_VERTICAL));
        menuButton = createButton(R.drawable.ic_ab_other, LocaleController.getString(R.string.AccDescrMoreOptions), Theme.key_dialogTextBlack);
        menuButton.setVisibility(View.GONE);
        menuButton.setOnClickListener(v -> showMenu());
        header.addView(menuButton, LayoutHelper.createLinear(44, 48, Gravity.CENTER_VERTICAL));
        header.addView(new View(context), LayoutHelper.createLinear(6, 48));
        headerLayout = header;
        layout.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        newerView = new SummaryTextView(context, resourcesProvider);
        newerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, getTextSize(15));
        ThemeBind.textColor(newerView, Theme.key_dialogTextBlack, resourcesProvider);
        newerView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        newerView.setLineSpacing(dp(5), 1.0f);
        newerView.setPadding(dp(14), dp(9), dp(14), dp(10));
        newerView.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider), 0.1f)));
        newerView.setVisibility(View.GONE);
        layout.addView(newerView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 4, 14, 0));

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

        scrollView = new NestedScrollView(context);
        scrollView.setVisibility(View.GONE);
        // a selectable TextView opens the link under the cursor instead of the one under the finger; this one hit-tests
        var linksTextView = new SummaryTextView(context, resourcesProvider);
        linksTextView.setDisablePaddingsOffsetY(true);
        // the text under a link cannot be selected
        linksTextView.setOnLinkLongPressListener(this::copyLine);
        textView = linksTextView;
        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, getTextSize(16));
        ThemeBind.textColor(textView, Theme.key_dialogTextBlack, resourcesProvider);
        textView.setLineSpacing(dp(3), 1.0f);
        textView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        textView.setTextIsSelectable(true);
        textView.setPadding(dp(22), dp(4), dp(22), dp(8));
        scrollView.addView(textView, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        contentLayout.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        layout.setScrollView(scrollView);

        // above the window there is no room for it when the window is high
        bulletinLayout = new FrameLayout(context);
        contentLayout.addView(bulletinLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        // everything between the header and what is at the bottom
        layout.addView(contentLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 4, 0, 0));

        var linksNoteView = new SummaryTextView(context, resourcesProvider);
        noteView = linksNoteView;
        noteView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, getTextSize(13));
        ThemeBind.textColor(noteView, Theme.key_dialogTextGray2, resourcesProvider);
        noteView.setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        noteView.setVisibility(View.GONE);
        layout.addView(noteView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 22, 6, 22, 0));

        askLayout = new LinearLayout(context);
        askLayout.setOrientation(LinearLayout.HORIZONTAL);
        askLayout.setGravity(Gravity.BOTTOM);
        askLayout.setBackground(Theme.createRoundRectDrawable(dp(22), Theme.getColor(Theme.key_dialogSearchBackground, resourcesProvider)));
        askLayout.setVisibility(View.GONE);
        askField = new EditTextBoldCursor(context);
        askField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        askField.setTextColor(Theme.getColor(Theme.key_dialogSearchText, resourcesProvider));
        askField.setHintColor(Theme.getColor(Theme.key_dialogSearchHint, resourcesProvider));
        askField.setCursorColor(Theme.getColor(Theme.key_dialogTextLink, resourcesProvider));
        askField.setCursorSize(dp(20));
        askField.setCursorWidth(1.5f);
        askField.setBackground(null);
        // the hint is drawn without the padding
        askField.setPadding(0, dp(11), dp(4), dp(11));
        // without the flag of several lines, which would make the send key a new line, but with the lines
        askField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        askField.setHorizontallyScrolling(false);
        askField.setMaxLines(4);
        askField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(AiPrompts.MAX_QUESTION_CHARS)});
        askField.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        askField.setOnEditorActionListener((view, action, event) -> {
            if (action == EditorInfo.IME_ACTION_SEND) {
                ask();
                return true;
            }
            return false;
        });
        askField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable text) {
                updateAskButton();
            }
        });
        askLayout.addView(askField, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 16, 0, 0, 0));
        askButton = createButton(R.drawable.msg_send, LocaleController.getString(R.string.Send), Theme.key_dialogTextGray2);
        askButton.setOnClickListener(v -> ask());
        askLayout.addView(askButton, LayoutHelper.createLinear(44, 44, Gravity.BOTTOM));
        layout.addView(askLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 14, 10, 14, 0));
        updateAskButton();

        moreButton = new ButtonWithCounterView(context, true, resourcesProvider).setRound();
        moreButton.setVisibility(View.GONE);
        moreButton.setOnClickListener(v -> {
            if (!moreButton.isLoading() && !asking) {
                run(moreAction);
            }
        });
        buttonsLayout = new LinearLayout(context);
        buttonsLayout.addView(moreButton, new LinearLayout.LayoutParams(0, 0));

        button = new ButtonWithCounterView(context, true, resourcesProvider).setRound();
        button.setVisibility(View.GONE);
        button.setOnClickListener(v -> run(buttonAction));
        buttonsLayout.addView(button, new LinearLayout.LayoutParams(0, 0));
        layout.addView(buttonsLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        placeButtons();

        setCustomView(layout);
    }

    private ImageView createButton(int icon, CharSequence description, int color) {
        var view = new ImageView(getContext());
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setImageResource(icon);
        view.setColorFilter(new PorterDuffColorFilter(Theme.getColor(color, resourcesProvider), PorterDuff.Mode.SRC_IN));
        view.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourcesProvider)));
        view.setContentDescription(description);
        return view;
    }

    private void showMenu() {
        var options = ItemOptions.makeOptions(container, resourcesProvider, menuButton)
                .addIf(canCopy(), R.drawable.msg_copy, LocaleController.getString(R.string.Copy), this::copy)
                .addIf(result && againAction != null, R.drawable.msg_retry, LocaleController.getString(R.string.AiSummaryAgain), this::again)
                .addIf(periodAction != null, R.drawable.msg_calendar2, LocaleController.getString(R.string.AiPeriod), () -> run(periodAction))
                .addIf(chatAction != null, R.drawable.msg_discussion, LocaleController.getString(R.string.AiWindowOpenChat), () -> run(chatAction))
                .addIf(canClear(), R.drawable.msg_clear, LocaleController.getString(R.string.AiAskClear), () -> run(clearAction));
        // it goes together with the window
        setChild(options::dismiss);
        options.show();
    }

    private boolean canCopy() {
        return result && copyable && !noforwards;
    }

    private boolean canClear() {
        return result && clearAction != null && canClear.getAsBoolean();
    }

    private void updateMenuButton() {
        menuButton.setVisibility(canCopy() || result && againAction != null || periodAction != null || chatAction != null || canClear() ? View.VISIBLE : View.GONE);
    }

    /** What can be done with a part of the text. Over the window: the text has no place for a menu that belongs to a line. */
    void showMenu(CharSequence title, List<Integer> names, List<Integer> icons, List<Runnable> actions) {
        var items = new CharSequence[names.size()];
        var pictures = new int[names.size()];
        for (int i = 0; i < items.length; i++) {
            items[i] = LocaleController.getString(names.get(i));
            pictures[i] = icons.get(i);
        }
        int[] chosen = {-1};
        var menu = new BottomSheet.Builder(getContext(), false, resourcesProvider)
                .setTitle(title)
                .setItems(items, pictures, (dialog, which) -> chosen[0] = which)
                .create();
        // not before: the keyboard opens only for the window on top
        menu.setOnDismissListener(dialog -> {
            if (chosen[0] >= 0) {
                actions.get(chosen[0]).run();
            }
        });
        showChild(menu);
    }

    /** Something is gone from the text, a tap brings it back. */
    void showUndo(int text, Runnable undo) {
        boolean[] done = {false};
        // it stays also when a menu over this window is closed
        getBulletinFactory().createUndoBulletin(LocaleController.getString(text), () -> {
            // the button is still there while the bulletin leaves
            if (!done[0]) {
                done[0] = true;
                undo.run();
            }
        }, () -> {
        }).hideAfterBottomSheet(false).show();
    }

    /** Something else is being loaded or answered. */
    void showWait() {
        getBulletinFactory().createSimpleBulletin(R.raw.info, LocaleController.getString(R.string.AiAskWait)).show();
    }

    @Override
    public BulletinFactory getBulletinFactory() {
        return BulletinFactory.of(bulletinLayout, resourcesProvider);
    }

    private void ask() {
        var question = askField.getText() == null ? "" : askField.getText().toString().trim();
        if (question.isEmpty() || asking || moreButton.isLoading() || askAction == null) {
            return;
        }
        askField.setText("");
        AndroidUtilities.hideKeyboard(askField);
        askField.clearFocus();
        askAction.accept(question);
    }

    private void updateAskButton() {
        boolean enabled = !asking && !moreButtonLoading() && !TextUtils.isEmpty(askField.getText());
        askButton.setEnabled(enabled);
        askButton.setColorFilter(new PorterDuffColorFilter(Theme.getColor(enabled ? Theme.key_dialogTextLink : Theme.key_dialogTextGray2, resourcesProvider), PorterDuff.Mode.SRC_IN));
        askButton.setAlpha(enabled ? 1f : 0.5f);
    }

    /** Called while the sheet is being built too. */
    private boolean moreButtonLoading() {
        return moreButton != null && moreButton.isLoading();
    }

    /** One under the other, or in a row if the screen lies: the text needs the room. */
    private void placeButtons() {
        boolean row = isLow();
        buttonsLayout.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        boolean both = row && hasMore && buttonAction != null;
        moreButton.setLayoutParams(row ? LayoutHelper.createLinear(0, 48, 1f, 14, 12, both ? 0 : 14, 0) : LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 14, 12, 14, 0));
        button.setLayoutParams(row ? LayoutHelper.createLinear(0, 48, 1f, 14, 12, 14, 0) : LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 14, 12, 14, 0));
    }

    private void updateBottom() {
        placeButtons();
        noteView.setVisibility(TextUtils.isEmpty(noteView.getText()) || typing ? View.GONE : View.VISIBLE);
        moreButton.setVisibility(hasMore && !typing ? View.VISIBLE : View.GONE);
        button.setVisibility(typing || buttonAction == null ? View.GONE : View.VISIBLE);
        subtitleView.setVisibility(isLow() ? View.GONE : View.VISIBLE);
        if (typing || isLow()) {
            newerView.setVisibility(View.GONE);
        } else if (askLayout.getVisibility() == View.VISIBLE) {
            newerView.setVisibility(newer != null ? View.VISIBLE : View.GONE);
        }
        layout.setPadding(0, 0, 0, dp(typing ? 10 : 12));
    }

    /** @param action answers a question about the text, null if nothing can be asked */
    public void setOnAsk(CharSequence hint, Consumer<String> action) {
        askField.setHintText(hint);
        askAction = action;
    }

    /** As with the button in the header. */
    void again() {
        run(againAction);
    }

    /** The answer is on its way: the next question waits for it. */
    public void setAsking(boolean asking) {
        this.asking = asking;
        moreButton.setEnabled(!asking);
        updateAskButton();
        updateButton();
    }

    /** @param action stops what is loading below the text, the window stays */
    public void setOnStop(Runnable action) {
        stopAction = action;
    }

    /** The main button under a result. */
    private void updateButton() {
        if (asking || moreButton.isLoading()) {
            setButton(false, R.string.AiAskStop, () -> run(stopAction));
        } else if (continueAction != null) {
            setButton(!hasMore, R.string.AiSummaryContinue, continueAction);
        } else if (foldAction != null) {
            // the arrow does it
            buttonAction = null;
            updateBottom();
        } else {
            setButton(!hasMore, R.string.AiSummaryHide, this::closeByUser);
        }
    }

    private static void run(Runnable action) {
        if (action != null) {
            action.run();
        }
    }

    /** @param action is behind "Cancel" and "Close" */
    void setOnClose(Runnable action) {
        closeAction = action;
    }

    /** @param action puts the window into the bar with the mini apps, null if it cannot be there */
    void setOnFold(Runnable action) {
        foldAction = action;
        foldButton.setVisibility(action != null ? View.VISIBLE : View.GONE);
    }

    /** Shows it over this window. It goes together with it: the action of a question needs the window. */
    void showChild(Dialog dialog) {
        setChild(() -> {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        });
        dialog.show();
    }

    void setChild(Runnable dismiss) {
        child = dismiss;
    }

    void dismissChild() {
        var dismiss = child;
        child = null;
        run(dismiss);
    }

    /** What is under the finger while the window leaves does nothing: nobody is there to do it. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            // the sheet has not seen the end of a drag that the window has taken
            container.requestDisallowInterceptTouchEvent(false);
            var place = new int[2];
            headerLayout.getLocationOnScreen(place);
            headerTouched = event.getRawY() < place[1] + headerLayout.getHeight();
        }
        return isDismissed() || super.dispatchTouchEvent(event);
    }

    private void copy() {
        copy(textView.getText());
    }

    /** What is under the finger, up to the end of the line. */
    private void copyLine(ClickableSpan pressed) {
        if (noforwards || !(textView.getText() instanceof Spanned text)) {
            return;
        }
        int start = text.getSpanStart(pressed);
        int end = text.getSpanEnd(pressed);
        if (start < 0) {
            return;
        }
        if (!(pressed instanceof URLSpan)) {
            start = TextUtils.lastIndexOf(text, '\n', start - 1) + 1;
            end = TextUtils.indexOf(text, '\n', end);
        }
        textView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        copy(text.subSequence(start, end < 0 ? text.length() : end));
    }

    private void copy(CharSequence part) {
        var text = new SpannableStringBuilder(part);
        for (var about : text.getSpans(0, text.length(), AboutSpan.class)) {
            text.delete(text.getSpanStart(about), text.getSpanEnd(about));
        }
        if (text.toString().trim().isEmpty()) {
            return;
        }
        if (AndroidUtilities.addToClipboard(text.toString().trim())) {
            getBulletinFactory().createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
        }
    }

    private void closeByUser() {
        linkOpened = false;
        closeAction.run();
    }

    /** The user has tapped a link in the text: a screen that opens closes the sheet. */
    public boolean isLinkOpened() {
        return linkOpened;
    }

    private void setButton(boolean filled, int text, Runnable action) {
        button.setFilled(filled);
        button.setText(LocaleController.getString(text), false);
        buttonAction = action;
        updateBottom();
    }

    /**
     * @param action  makes everything from the beginning
     * @param isAsked whether there are answers that would be lost
     */
    public void setOnAgain(Runnable action, BooleanSupplier isAsked) {
        againAction = action == null ? null : () -> {
            if (!isAsked.getAsBoolean()) {
                action.run();
                return;
            }
            showChild(new AlertDialog.Builder(getContext(), resourcesProvider)
                    .setTitle(LocaleController.getString(R.string.AiSummaryAgain))
                    .setMessage(LocaleController.getString(R.string.AiSummaryAgainConfirm))
                    .setPositiveButton(LocaleController.getString(R.string.AiSummaryAgain), (dialog, which) -> action.run())
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        };
    }

    /** @param action lets the user choose the time that it is about */
    public void setOnPeriod(Runnable action) {
        periodAction = action;
        updateMenuButton();
    }

    /** @param action opens the chat that the window is about, null if it is the one on the screen or there are several */
    public void setOnOpenChat(Runnable action) {
        chatAction = action;
        updateMenuButton();
    }

    /**
     * @param action  forgets the questions and their answers
     * @param isAsked whether there are any
     */
    void setOnClear(Runnable action, BooleanSupplier isAsked) {
        clearAction = action;
        canClear = isAsked;
        updateMenuButton();
    }

    /** @param text about the messages that came after this summary and what can be done with them, null if there are none */
    public void setNewer(CharSequence text) {
        newer = text;
        newerView.setText(text);
    }

    /** @param action goes on reading the chat where the summary ends, null if it is about several chats */
    public void setOnContinue(Runnable action) {
        continueAction = action;
    }

    /** The question that is not sent yet. */
    String getTyped() {
        return askField.getText() == null ? "" : askField.getText().toString();
    }

    void setTyped(String text) {
        askField.setText(text);
        askField.setSelection(askField.length());
    }

    /** The offset in the text of the line at the top: another screen can break the lines in other places. */
    public int getTextScroll() {
        var layout = textView.getLayout();
        int top = scrollView.getScrollY() - textView.getPaddingTop();
        return scrollView.getVisibility() != View.VISIBLE || layout == null || top <= 0 ? 0 : layout.getLineStart(layout.getLineForVertical(top));
    }

    /**
     * For a sheet that is not shown yet: the text has no height before the first layout.
     *
     * @param offset see {@link #getTextScroll}
     */
    public void setTextScroll(int offset) {
        scrollView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View view, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
                var layout = textView.getLayout();
                if (textView.getHeight() > 0 && layout != null) {
                    view.removeOnLayoutChangeListener(this);
                    int line = layout.getLineForOffset(Math.min(offset, layout.getText().length()));
                    int scroll = line == 0 ? 0 : textView.getPaddingTop() + layout.getLineTop(line);
                    view.post(() -> view.scrollTo(0, scroll));
                }
            }
        });
    }

    public void setSubtitle(CharSequence subtitle) {
        subtitleView.setText(subtitle);
    }

    public void showLoading(CharSequence status) {
        statusView.setText(status);
        progressLayout.setVisibility(View.VISIBLE);
        scrollView.setVisibility(View.GONE);
        noteView.setText(null);
        showActions(false);
        // closing the sheet stops the request too, the button says so
        setButton(false, R.string.Cancel, this::closeByUser);
    }

    /** @param copyable false for a text that is only a hint, the next result is shown so */
    public void setCopyable(boolean copyable) {
        this.copyable = copyable;
    }

    private void showActions(boolean result) {
        this.result = result;
        updateMenuButton();
        newerView.setVisibility(result && newer != null && !typing && !isLow() ? View.VISIBLE : View.GONE);
        askLayout.setVisibility(result && askAction != null ? View.VISIBLE : View.GONE);
        hasMore &= result;
        updateBottom();
    }

    /** The next older messages are being summarized: the text stays, the button shows it. */
    public void showMoreLoading(CharSequence status) {
        moreButton.setLoading(true);
        updateButton();
        noteView.setText(status);
        updateBottom();
        updateAskButton();
    }

    /** The summarized chats do not allow saving their content: no copying and no screenshots, as in the chat itself. */
    public void setNoforwards(boolean noforwards) {
        if (this.noforwards == noforwards) {
            return;
        }
        this.noforwards = noforwards;
        updateMenuButton();
        textView.setTextIsSelectable(!noforwards);
        if (noforwards) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        AndroidUtilities.logFlagSecure();
    }

    /**
     * @param note     what has just gone wrong or has to be decided: it stays in sight, anything else is told by
     *                 {@link #appendAbout}
     * @param more     the text of the button for the older messages, null if there are none
     * @param scrollTo the offset in the text to show, -1 to stay
     */
    public void showResult(CharSequence text, CharSequence note, CharSequence more, Runnable onMore, int scrollTo) {
        showText(text, note, true, scrollTo);
        moreButton.setLoading(false);
        moreAction = onMore;
        hasMore = more != null;
        if (more != null) {
            moreButton.setText(more, false);
        }
        showActions(true);
        updateAskButton();
        updateButton();
    }

    /** Plain message without an action, e.g. "nothing to summarize". */
    public void showMessage(CharSequence text) {
        showText(text, null, false, 0);
        showActions(false);
        setButton(true, R.string.Close, this::closeByUser);
    }

    public void showError(CharSequence message, Runnable retry) {
        showText(message, null, false, 0);
        showActions(false);
        setButton(true, R.string.Retry, retry);
    }

    @Override
    protected boolean canDismissWithSwipe() {
        // called from the super constructor too
        if (scrollView == null) {
            return true;
        }
        // a drag down makes a full window low, or scrolls the text back first
        return !layout.isExpanded() && (headerTouched || scrollView.getVisibility() != View.VISIBLE || !scrollView.canScrollVertically(-1));
    }

    /** @param place of the tab on the screen, null for the usual way down */
    void setFoldPlace(RectF place) {
        foldPlace = place;
    }

    /** Called for every way of closing, a swipe too, when it is known already whether the window is folded. */
    @Override
    public void onDismissAnimationStart() {
        super.onDismissAnimationStart();
        if (startFolding()) {
            folding = true;
            // of the sheet, it would close at once: this waits for the own one
            skipDismissAnimation();
        }
    }

    @Override
    public void dismissInternal() {
        if (!folding) {
            super.dismissInternal();
        }
    }

    /**
     * The window shrinks into its tab in the bar: the header is about as high, and both have the cross and the name.
     *
     * @return false for the usual way down
     */
    private boolean startFolding() {
        var place = foldPlace;
        // the window moves by itself when the keyboard goes
        if (place == null || keyboardVisible || containerView.getHeight() == 0) {
            return false;
        }
        try {
            var corner = new int[2];
            containerView.getLocationOnScreen(corner);
            int width = containerView.getWidth();
            int height = containerView.getHeight();
            float left = Math.max(0, place.left - corner[0]);
            float right = Math.min(width, place.right - corner[0]);
            float down = place.top - corner[1];
            float start = containerView.getTranslationY();
            if (right <= left || down <= 0) {
                return false;
            }
            var shape = new Rect(0, 0, width, height);
            var radius = new float[]{0};
            containerView.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(shape, radius[0]);
                }
            });
            containerView.setClipToOutline(true);
            int dim = backDrawable.getAlpha();
            var animator = ValueAnimator.ofFloat(0, 1);
            animator.addUpdateListener(animation -> {
                float part = (float) animation.getAnimatedValue();
                shape.set(Math.round(left * part), 0, Math.round(AndroidUtilities.lerp(width, right, part)), Math.round(AndroidUtilities.lerp(height, place.height(), part)));
                radius[0] = dp(18) * part;
                containerView.setTranslationY(start + down * part);
                containerView.setAlpha(Math.min(1f, (1f - part) * 3f));
                containerView.invalidateOutline();
                backDrawable.setAlpha(Math.round(dim * (1f - part)));
                container.invalidate();
            });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    // not in the middle of a frame
                    AndroidUtilities.runOnUIThread(() -> {
                        folding = false;
                        try {
                            dismissInternal();
                        } catch (Exception e) {
                            FileLog.e(e);
                        }
                    });
                }
            });
            animator.setDuration(FOLD_MS);
            animator.setInterpolator(CubicBezierInterpolator.DEFAULT);
            animator.start();
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            containerView.setClipToOutline(false);
            return false;
        }
    }

    /** What is in sight of the text, for the card in the stack of folded windows. Null if there is nothing. */
    Bitmap takePicture() {
        int width = scrollView.getWidth() / 2;
        int height = scrollView.getHeight() / 2;
        if (width <= 0 || height <= 0 || scrollView.getVisibility() != View.VISIBLE) {
            return null;
        }
        try {
            var picture = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
            var canvas = new Canvas(picture);
            canvas.drawColor(Theme.getColor(Theme.key_dialogBackground, resourcesProvider) | 0xFF000000);
            canvas.scale(0.5f, 0.5f);
            canvas.translate(0, -scrollView.getScrollY());
            textView.draw(canvas);
            return picture;
        } catch (Exception | OutOfMemoryError e) {
            // only the card is empty
            FileLog.e(e);
            return null;
        }
    }

    boolean isFull() {
        return layout.isFull();
    }

    void setFull() {
        layout.setFull();
    }

    /** @param known tells whether a link of the text comes from the messages: another one can be a trick of one of them */
    public void setKnownLinks(Predicate<String> known) {
        knownLinks = known;
    }

    /** The beginning of a question, the user goes on with it. */
    public void suggest(String words) {
        askField.setText(words);
        askField.setSelection(words.length());
        askField.requestFocus();
        AndroidUtilities.showKeyboard(askField);
        if (!askField.hasWindowFocus()) {
            // from a menu that has just been closed
            focusAsk();
        }
    }

    /** The keyboard opens at once. */
    public void focusAsk() {
        askField.postDelayed(() -> {
            if (askLayout.getVisibility() == View.VISIBLE) {
                askField.requestFocus();
                AndroidUtilities.showKeyboard(askField);
            }
        }, 250);
    }

    private static boolean isInAction(Spanned text, int start, int end) {
        for (var action : text.getSpans(start, end, ActionSpan.class)) {
            if (action.link && text.getSpanStart(action) <= start && text.getSpanEnd(action) >= end) {
                return true;
            }
        }
        return false;
    }

    /**
     * A link that is not written in the text: its address is shown in full before it opens, as for the written ones.
     * A link into Telegram opens at once, so its name has to be its address.
     */
    public void openLink(String url) {
        linkOpened = true;
        AlertsCreator.showOpenUrlAlert(getContext(), url, true, false, true, false, 0, null, resourcesProvider);
    }

    /** The text stays as it is, only this part of it changes: the last one if there are several. False if it is not there. */
    public boolean replaceText(String old, String text) {
        var changed = new SpannableStringBuilder(textView.getText());
        int start = changed.toString().lastIndexOf(old);
        if (start < 0) {
            return false;
        }
        changed.replace(start, start + old.length(), text);
        textView.setText(changed);
        return true;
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
                // the name of an action is no address, also when a part of it looks like one
                if (isInAction(spannable, start, end) || !knownLinks.test(spannable.subSequence(start, end).toString())) {
                    continue;
                }
                spannable.setSpan(new URLSpan(span.getURL()) {
                    @Override
                    public void onClick(View widget) {
                        linkOpened = true;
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
        updateBottom();
    }
}
