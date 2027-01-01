package tw.nekomimi.nekogram.picker;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.inset.WindowAnimatedInsetsProvider;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

import tw.nekomimi.nekogram.settings.BaseNekoSettingsActivity;

/** Chooses chats, with the folders of the user. Secret chats are not offered: they never get to a model. */
public class ChatPickerActivity extends BaseNekoSettingsActivity implements NotificationCenter.NotificationCenterDelegate, WindowAnimatedInsetsProvider.Listener {

    private static final int[] EVENTS = {
            NotificationCenter.dialogsNeedReload,
            NotificationCenter.dialogFiltersUpdated,
            NotificationCenter.notificationsSettingsUpdated,
            NotificationCenter.topicsDidLoaded,
            NotificationCenter.updateInterfaces
    };
    private static final int TABS_PADDING = 6;
    private static final int BUTTON_HEIGHT = 48;
    private static final int BUTTON_MARGIN = 12;

    private final String title;
    // chosen when the screen was opened
    private final LinkedHashSet<Long> before;
    private final LinkedHashSet<Long> chosen;
    private final Consumer<LinkedHashSet<Long>> onDone;
    private boolean onlyUnread;
    private boolean required;
    private Predicate<Long> offered = id -> true;
    private Predicate<Long> first = id -> false;
    private Predicate<Long> marked = id -> false;
    private final HashSet<Long> listed = new HashSet<>();

    private final int unreadRow = rowId++;
    private final int allRow = rowId++;

    private FolderTabsView tabsView;
    private FrameLayout tabsLayout;
    private FrameLayout buttonLayout;
    private ButtonWithCounterView button;

    private final Map<Long, ChatRow> known = new HashMap<>();
    private final Map<Long, TLRPC.Dialog> dialogs = new HashMap<>();
    private ArrayList<ChatRow> rows = new ArrayList<>();
    private List<ChatRow> shown = new ArrayList<>();
    private int folder = ChatFolders.ALL;
    // the rows must not move from now on
    private boolean touched;
    private boolean searching;
    private String query = "";
    private int insetTop;
    private int insetBottom;
    private int insetKeyboard;

    private final Runnable reload = this::reload;

    /** @param onDone gets the chats after "Done", in the order that they were chosen in; also those that are not in the list */
    public ChatPickerActivity(String title, Collection<Long> chosen, Consumer<LinkedHashSet<Long>> onDone) {
        this.title = title;
        this.chosen = new LinkedHashSet<>(chosen);
        this.before = new LinkedHashSet<>(chosen);
        this.onDone = onDone;
    }

    /** Opens with only the chats that have something new. */
    public ChatPickerActivity setOnlyUnread() {
        onlyUnread = true;
        return this;
    }

    /**
     * @param offered only these are listed
     * @param first   these stand before the others
     */
    public ChatPickerActivity setOffered(Predicate<Long> offered, Predicate<Long> first) {
        this.offered = offered;
        this.first = first;
        return this;
    }

    /** @param marked whether a chat is chosen already, asked once for every chat when it gets into the list: most of them are loaded later */
    public ChatPickerActivity setMarked(Predicate<Long> marked) {
        this.marked = marked;
        return this;
    }

    /** There is nothing to do without a chat. */
    public ChatPickerActivity setRequired() {
        required = true;
        return this;
    }

    @Override
    public boolean onFragmentCreate() {
        for (int event : EVENTS) {
            getNotificationCenter().addObserver(this, event);
        }
        readChats();
        ChatFolders.loadAll(currentAccount, folder);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        for (int event : EVENTS) {
            getNotificationCenter().removeObserver(this, event);
        }
        AndroidUtilities.cancelRunOnUIThread(reload);
        super.onFragmentDestroy();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.updateInterfaces) {
            int mask = (Integer) args[0];
            if ((mask & (MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE | MessagesController.UPDATE_MASK_NAME | MessagesController.UPDATE_MASK_CHAT_NAME)) == 0) {
                return;
            }
        }
        // they come in bursts, also from the call that loads the next chats
        AndroidUtilities.cancelRunOnUIThread(reload);
        AndroidUtilities.runOnUIThread(reload, 150);
    }

    private void reload() {
        readChats();
        if (listView != null) {
            tabsView.setFolders(ChatFolders.get(currentAccount, tabsView.getFont()), folder);
            boolean same = folder == tabsView.getSelected();
            folder = tabsView.getSelected();
            updateInsets();
            updateList(same);
        }
        ChatFolders.loadAll(currentAccount, folder);
    }

    // --- the chats ---

    private void readChats() {
        var controller = getMessagesController();
        var now = new ArrayList<ChatRow>();
        dialogs.clear();
        for (var dialog : new ArrayList<>(controller.getAllDialogs())) {
            if (!(dialog instanceof TLRPC.TL_dialog) || !isOffered(controller, dialog.id)) {
                continue;
            }
            if (listed.add(dialog.id) && marked.test(dialog.id)) {
                before.add(dialog.id);
                chosen.add(dialog.id);
            }
            dialogs.put(dialog.id, dialog);
            now.add(createRow(controller, dialog));
        }
        addGone(controller, now);
        rows = ChatRows.merge(rows, now);
    }

    /** The chosen chats that the user has left are listed too: nothing else could unmark them. A group that has become a big one is another chat now. */
    private void addGone(MessagesController controller, List<ChatRow> now) {
        boolean everything = ChatFolders.isEverythingLoaded(currentAccount);
        for (long id : new ArrayList<>(before)) {
            if (dialogs.containsKey(id)) {
                continue;
            }
            var chat = id < 0 ? controller.getChat(-id) : null;
            if (chat != null && chat.migrated_to != null) {
                before.remove(id);
                before.add(-chat.migrated_to.channel_id);
                if (chosen.remove(id)) {
                    chosen.add(-chat.migrated_to.channel_id);
                }
            } else if (everything || chat != null && ChatObject.isNotInChat(chat)) {
                if (required) {
                    // only the last choice, there is nothing to take from it
                    before.remove(id);
                    chosen.remove(id);
                } else {
                    String name = DialogObject.getDialogTitle(controller.getUserOrChat(id));
                    if (TextUtils.isEmpty(name)) {
                        name = LocaleController.getString(R.string.ChatPickerGone);
                    }
                    now.add(new ChatRow(id, name, AndroidUtilities.translitSafe(name), "", false, false, 0, false));
                }
            }
        }
    }

    private boolean isOffered(MessagesController controller, long id) {
        if (id == 0 || !offered.test(id) || DialogObject.isEncryptedDialog(id) || DialogObject.isFolderDialogId(id) || controller.isPromoDialog(id, true)) {
            return false;
        }
        return id > 0 ? controller.getUser(id) != null : !ChatObject.isNotInChat(controller.getChat(-id));
    }

    private ChatRow createRow(MessagesController controller, TLRPC.Dialog dialog) {
        long id = dialog.id;
        var chat = controller.getUserOrChat(id);
        String name = DialogObject.getDialogTitle(chat);
        if (name == null) {
            name = "";
        }
        var old = known.get(id);
        // the letters are changed only once for a title
        String key = old != null && old.title().equals(name) ? old.key() : AndroidUtilities.translitSafe(name);
        String username = chat instanceof TLRPC.User user ? UserObject.getPublicUsername(user) : ChatObject.getPublicUsername((TLRPC.Chat) chat);
        var row = new ChatRow(id, name, key, username == null ? "" : username.toLowerCase(Locale.ROOT), dialog.folder_id != 0,
                controller.isDialogUnreadForList(dialog), controller.getDialogUnreadCount(dialog), controller.isDialogMuted(id, 0));
        known.put(id, row);
        return row;
    }

    /** @param same nothing else is asked for, only the chats have changed */
    private void updateShown(boolean same) {
        var selected = ChatRows.select(rows, before, row -> !dialogs.containsKey(row.id()) || ChatFolders.contains(currentAccount, folder, dialogs.get(row.id())), onlyUnread, query);
        Collections.sort(selected, (a, b) -> Boolean.compare(first.test(b.id()), first.test(a.id())));
        shown = same && touched ? ChatRows.keep(shown, rows, selected) : selected;
        touched &= same;
    }

    // --- the screen ---

    @Override
    public View createView(Context context) {
        tabsView = new FolderTabsView(context, resourcesProvider, Theme.key_windowBackgroundWhiteBlueText4, Theme.key_windowBackgroundWhiteGrayText2, selected -> {
            folder = selected;
            updateList(false);
            scrollToTop();
        });
        tabsView.setFolders(ChatFolders.get(currentAccount, tabsView.getFont()), folder);
        folder = tabsView.getSelected();
        // the screen can be made again with a search open
        searching = false;
        query = "";
        updateShown(false);

        super.createView(context);
        createSearchItem(simpleActionBar.createMenu(), new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                searching = true;
                updateInsets();
                updateList(false);
            }

            @Override
            public void onSearchCollapse() {
                searching = false;
                query = "";
                updateInsets();
                updateList(false);
                scrollToTop();
            }

            @Override
            public void onTextChanged(EditText editText) {
                query = AndroidUtilities.translitSafe(editText.getText().toString());
                updateList(false);
                scrollToTop();
            }
        });

        listView.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override
            public boolean onInterceptTouchEvent(@NonNull RecyclerView view, @NonNull MotionEvent event) {
                touched = true;
                return false;
            }
        });
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView view, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) {
                    // the end of the list is behind it
                    AndroidUtilities.hideKeyboard(getParentActivity().getCurrentFocus());
                }
            }
        });

        tabsLayout = new FrameLayout(context);
        // the shadow of the glass is in the padding
        tabsLayout.setPadding(dp(TABS_PADDING), dp(TABS_PADDING), dp(TABS_PADDING), dp(TABS_PADDING));
        tabsLayout.setBackground(getBaseSimpleGlass().factory.create(tabsLayout)
                .setColorProvider(BlurredBackgroundProviderImpl.topPanelTabs(resourcesProvider))
                .setRadius(dp(FolderTabsView.HEIGHT / 2f))
                .setPadding(dp(TABS_PADDING)));
        AndroidUtilities.removeFromParent(tabsView);
        tabsLayout.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, FolderTabsView.HEIGHT));
        contentView.addView(tabsLayout, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 6, 0, 6, 0));

        button = new ButtonWithCounterView(context, resourcesProvider).setRound();
        button.setText(LocaleController.getString(R.string.Done), false);
        button.setOnClickListener(v -> finish());
        buttonLayout = new FrameLayout(context);
        buttonLayout.addView(button, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, BUTTON_HEIGHT));
        contentView.addView(buttonLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, BUTTON_HEIGHT, Gravity.BOTTOM, 16, 0, 16, 0));
        updateButton(false);
        if (LaunchActivity.instance != null) {
            LaunchActivity.instance.getRootAnimatedInsetsListener().subscribeToWindowInsetsAnimation(this);
        }
        return fragmentView;
    }

    private void scrollToTop() {
        ((LinearLayoutManager) listView.getLayoutManager()).scrollToPositionWithOffset(0, 0);
    }

    @Override
    protected String getActionBarTitle() {
        return title;
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        super.onInsets(left, top, right, bottom);
        insetTop = top;
        insetBottom = bottom;
        updateInsets();
    }

    /** The folders are under the title, the button is over the end of the list. */
    private void updateInsets() {
        if (listView == null || buttonLayout == null) {
            return;
        }
        boolean tabs = !searching && tabsView.getTabsCount() > 1;
        tabsLayout.setVisibility(tabs ? View.VISIBLE : View.GONE);
        tabsLayout.setTranslationY(BaseFragmentSimpleGlass.getPillGlassTop(insetTop) - dp(TABS_PADDING));
        updateButtonPlace();
        int header = ActionBar.getCurrentActionBarHeight() + (tabs ? dp(FolderTabsView.HEIGHT + BaseFragmentSimpleGlass.PILLS_GAP_DP) : 0);
        int before = listView.getPaddingTop();
        BaseFragmentSimpleGlass.setListViewParams(listView, insetTop, insetBottom, header, dp(BUTTON_HEIGHT + BUTTON_MARGIN * 2));
        if (listView.getPaddingTop() > before && ((LinearLayoutManager) listView.getLayoutManager()).findFirstVisibleItemPosition() == 0) {
            // the first row would be left under the folders
            scrollToTop();
        }
    }

    private void updateButtonPlace() {
        if (buttonLayout != null) {
            buttonLayout.setTranslationY(-Math.max(insetBottom, insetKeyboard) - dp(BUTTON_MARGIN));
        }
    }

    @Override
    public View getAnimatedInsetsTargetView() {
        return fragmentView;
    }

    /** A chat that has been found is chosen without closing the keyboard first. */
    @Override
    public void onAnimatedInsetsChanged(View view, WindowInsetsCompat insets) {
        insetKeyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
        updateButtonPlace();
    }

    private void updateList(boolean same) {
        updateShown(same);
        listView.adapter.update(false);
        updateButton(true);
    }

    private void updateButton(boolean animated) {
        button.setCount(chosen.size(), animated);
        String done = LocaleController.getString(R.string.Done);
        button.setContentDescription(chosen.isEmpty() ? done : done + ", " + LocaleController.formatPluralString("Chats", chosen.size()));
        button.setEnabled(!required || !chosen.isEmpty());
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (!searching) {
            items.add(UItem.asCheck(unreadRow, LocaleController.getString(R.string.ChatPickerUnread)).setChecked(onlyUnread));
            if (!shown.isEmpty()) {
                items.add(UItem.asButton(allRow, LocaleController.getString(ChatRows.areAllChosen(shown, chosen) ? R.string.ChatPickerNone : R.string.ChatPickerAll), String.valueOf(shown.size())).accent());
            }
            items.add(UItem.asShadow(null));
        }
        for (var row : shown) {
            items.add(ChatPickerCell.Factory.of(row, chosen.contains(row.id())));
        }
        if (ChatFolders.hasMore(currentAccount)) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.Loading)));
        } else if (shown.isEmpty()) {
            items.add(UItem.asShadow(LocaleController.getString(onlyUnread && !searching ? R.string.ChatPickerNoUnread : R.string.ChatPickerNothing)));
        } else {
            items.add(UItem.asShadow(null));
        }
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        if (item.id == unreadRow) {
            onlyUnread = !onlyUnread;
            if (view instanceof TextCheckCell cell) {
                cell.setChecked(onlyUnread);
            }
            updateList(false);
        } else if (item.id == allRow) {
            ChatRows.toggleAll(shown, chosen);
            updateList(true);
        } else if (item.object instanceof ChatRow row) {
            boolean all = ChatRows.areAllChosen(shown, chosen);
            boolean checked = !chosen.remove(row.id());
            if (checked) {
                chosen.add(row.id());
            }
            item.checked = checked;
            if (view instanceof ChatPickerCell cell) {
                cell.setChecked(checked, true);
            }
            updateButton(true);
            if (!searching && all != ChatRows.areAllChosen(shown, chosen)) {
                // the row above the chats chooses all of them or none
                listView.adapter.update(true);
            }
        }
    }

    // --- leaving ---

    private void finish() {
        if (required && chosen.isEmpty()) {
            return;
        }
        finishFragment();
        onDone.accept(chosen);
    }

    @Override
    protected boolean canLeave() {
        if (required || chosen.equals(before)) {
            return true;
        }
        if (getVisibleDialog() == null) {
            showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(LocaleController.getString(R.string.UserRestrictionsApplyChanges))
                    .setMessage(LocaleController.getString(R.string.ChatPickerLeave))
                    .setNegativeButton(LocaleController.getString(R.string.PassportDiscard), (dialog, which) -> finishFragment())
                    .setPositiveButton(LocaleController.getString(R.string.Save), (dialog, which) -> finish())
                    .create());
        }
        return false;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        return super.onBackPressed(invoked) && (!invoked || canLeave());
    }

    @Override
    public boolean canBeginSlide() {
        return super.canBeginSlide() && canLeave();
    }
}
