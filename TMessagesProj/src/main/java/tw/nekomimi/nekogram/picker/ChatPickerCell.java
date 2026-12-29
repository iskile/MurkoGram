package tw.nekomimi.nekogram.picker;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

/** A chat with its unread badge, the mark of a muted one and a check box. */
@SuppressLint("ViewConstructor")
class ChatPickerCell extends FrameLayout implements Theme.Colorable {

    private static final int HEIGHT = 60;

    private final int account;
    private final Theme.ResourcesProvider resourcesProvider;
    private final BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final SimpleTextView titleView;
    private final SimpleTextView statusView;
    private final TextView badgeView;
    private final CheckBox2 checkBox;
    private final Drawable mutedIcon;
    private ChatRow row;
    private boolean divider;

    ChatPickerCell(Context context, int account, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.account = account;
        this.resourcesProvider = resourcesProvider;
        boolean rtl = LocaleController.isRTL;
        int start = rtl ? Gravity.RIGHT : Gravity.LEFT;
        int end = rtl ? Gravity.LEFT : Gravity.RIGHT;

        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(23));
        addView(avatarView, LayoutHelper.createFrame(46, 46, start | Gravity.CENTER_VERTICAL, rtl ? 0 : 14, 0, rtl ? 14 : 0, 0));

        titleView = new SimpleTextView(context);
        titleView.setTextSize(16);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setGravity(start | Gravity.CENTER_VERTICAL);
        titleView.setDrawablePadding(dp(4));
        ThemeBind.textColor(titleView, Theme.key_windowBackgroundWhiteBlackText, resourcesProvider);
        NotificationCenter.listenEmojiLoading(titleView);
        addView(titleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 22, start | Gravity.TOP, rtl ? 72 : 74, 9, rtl ? 74 : 72, 0));

        statusView = new SimpleTextView(context);
        statusView.setTextSize(14);
        statusView.setGravity(start | Gravity.CENTER_VERTICAL);
        ThemeBind.textColor(statusView, Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);
        addView(statusView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 20, start | Gravity.TOP, rtl ? 72 : 74, 32, rtl ? 74 : 72, 0));

        badgeView = new TextView(context);
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        badgeView.setTypeface(AndroidUtilities.bold());
        badgeView.setGravity(Gravity.CENTER);
        badgeView.setMinWidth(dp(22));
        badgeView.setPadding(dp(6), 0, dp(6), 0);
        addView(badgeView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 22, end | Gravity.CENTER_VERTICAL, rtl ? 16 : 0, 0, rtl ? 0 : 16, 0));

        checkBox = new CheckBox2(context, 21, resourcesProvider);
        checkBox.setColor(-1, Theme.key_windowBackgroundWhite, Theme.key_checkboxCheck);
        checkBox.setDrawUnchecked(false);
        checkBox.setDrawBackgroundAsArc(3);
        addView(checkBox, LayoutHelper.createFrame(24, 24, start | Gravity.TOP, rtl ? 0 : 41, 33, rtl ? 41 : 0, 0));

        mutedIcon = context.getDrawable(R.drawable.list_mute).mutate();
        setWillNotDraw(false);
    }

    void set(ChatRow row, boolean checked, boolean divider) {
        this.row = row;
        this.divider = divider;
        var chat = MessagesController.getInstance(account).getUserOrChat(row.id());
        if (chat != null) {
            DialogObject.setDialogPhotoTitle(avatarView.getImageReceiver(), avatarDrawable, chat);
            statusView.setText(getStatus(chat));
        } else {
            avatarDrawable.setInfo(row.id(), row.title(), null);
            avatarView.setImageDrawable(avatarDrawable);
            statusView.setText(null);
        }
        titleView.setText(Emoji.replaceEmoji(row.title(), titleView.getPaint().getFontMetricsInt(), false));
        titleView.setRightDrawable(row.muted() ? mutedIcon : null);
        badgeView.setVisibility(row.unread() ? VISIBLE : GONE);
        // an empty badge for a chat that is only marked as unread
        badgeView.setText(row.count() > 0 ? LocaleController.formatShortNumber(row.count(), null) : "");
        updateColors();
        setChecked(checked, false);

        var description = new StringBuilder(row.title());
        if (row.count() > 0) {
            description.append(", ").append(LocaleController.formatPluralString("NewMessages", row.count()));
        } else if (row.unread()) {
            description.append(", ").append(LocaleController.getString(R.string.ChatPickerMarkedUnread));
        }
        if (row.muted()) {
            description.append(", ").append(LocaleController.getString(R.string.AccDescrNotificationsMuted));
        }
        setContentDescription(description);
    }

    /** A bot has no time when it was online. */
    private CharSequence getStatus(TLObject chat) {
        if (MessagesController.getInstance(account).dialogs_dict.get(row.id()) == null) {
            return LocaleController.getString(R.string.ChatPickerGone);
        }
        if (chat instanceof TLRPC.User user) {
            if (UserObject.isUserSelf(user) || UserObject.isReplyUser(user)) {
                return null;
            } else if (UserObject.isService(user.id)) {
                return LocaleController.getString(R.string.ServiceNotifications);
            } else if (user.bot) {
                return LocaleController.getString(R.string.Bot);
            }
        }
        return DialogObject.getStatus(account, chat);
    }

    @Override
    public void updateColors() {
        if (row == null) {
            return;
        }
        mutedIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_chats_muteIcon, resourcesProvider), PorterDuff.Mode.SRC_IN));
        badgeView.setTextColor(Theme.getColor(Theme.key_chats_unreadCounterText, resourcesProvider));
        badgeView.setBackground(Theme.createRoundRectDrawable(dp(11), Theme.getColor(row.muted() ? Theme.key_chats_unreadCounterMuted : Theme.key_chats_unreadCounter, resourcesProvider)));
    }

    void setChecked(boolean checked, boolean animated) {
        checkBox.setChecked(checked, animated);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(HEIGHT) + (divider ? 1 : 0), MeasureSpec.EXACTLY));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (divider) {
            boolean rtl = LocaleController.isRTL;
            canvas.drawLine(rtl ? 0 : dp(74), getMeasuredHeight() - 1, getMeasuredWidth() - (rtl ? dp(74) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
        }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(CheckBox.class.getName());
        info.setCheckable(true);
        info.setChecked(checkBox.isChecked());
    }

    static class Factory extends UItem.UItemFactory<ChatPickerCell> {
        static {
            setup(new Factory());
        }

        @Override
        public ChatPickerCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
            return new ChatPickerCell(context, currentAccount, resourcesProvider);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            ((ChatPickerCell) view).set((ChatRow) item.object, item.checked, divider);
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.dialogId == b.dialogId;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return a.checked == b.checked && a.object.equals(b.object);
        }

        static UItem of(ChatRow row, boolean checked) {
            var item = UItem.ofFactory(Factory.class);
            item.object = row;
            item.dialogId = row.id();
            item.checked = checked;
            return item;
        }
    }
}
