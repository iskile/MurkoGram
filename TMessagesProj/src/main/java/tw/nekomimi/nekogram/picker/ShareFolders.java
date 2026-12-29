package tw.nekomimi.nekogram.picker;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.collection.LongSparseArray;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * The folders in the share window, and the chats that Telegram has not loaded when the window opens: without this the window
 * shows only the loaded ones. It changes the list of the window and follows its header, so the window itself knows almost
 * nothing about it. If something goes wrong here, the window is as it was made by Telegram.
 */
@SuppressLint("ViewConstructor")
public final class ShareFolders extends LinearLayout implements NotificationCenter.NotificationCenterDelegate, ViewTreeObserver.OnPreDrawListener {

    // the window puts it before the chats when a story can be made
    private static final long STORY = Long.MAX_VALUE;
    private static final int GAP = 4;
    // the grid of the window, see ShareAlert.onMeasure()
    private static final int COLUMNS = 4;
    private static final int LINE = 103;
    private static final int MIN_LINES = 2;
    // more than a screen
    private static final int MANY = 100;
    // three lines
    private static final int NEAR_END = 12;
    // the distance between the header and the first item of the list, see ShareAlert.updateLayout()
    private static final int HEADER_OFFSET = 8;
    private static final int UPDATE_MS = 150;
    private static final int BUSY_MS = 500;
    // the list answers to a tap a moment after the finger has left it
    private static final int TAP_MS = 300;
    // if the end of a touch is ever missed
    private static final int MAX_TOUCH_MS = 5000;

    private final int account;
    private final Theme.ResourcesProvider resourcesProvider;
    private final View header;
    private final View headerShadow;
    private final RecyclerListView grid;
    private final List<TLRPC.Dialog> dialogs;
    private final LongSparseArray<TLRPC.Dialog> dialogsMap;
    private final Runnable fetch;
    private final LongSparseArray<TLRPC.Dialog> chosen;
    private final BooleanSupplier isBusy;

    private final FolderTabsView tabsView;
    private final TextView emptyView;
    private final View lineView;
    private final ShareChats<TLRPC.Dialog> chats = new ShareChats<>(dialog -> dialog.id);
    // also those that cannot be sent to
    private final Set<Long> seen = new HashSet<>();
    private boolean hasTabs;
    private int headerHeight = dp(56);
    // there was more to load: the window does not change its height when all is there
    private boolean isTall;
    private boolean scheduled;
    private boolean isTouched;
    private long touchedAt;
    private boolean failed;

    private final Runnable update = this::update;
    private final Runnable loadMore = this::loadMore;

    /**
     * @param header       the folders are under it, and move with it
     * @param headerShadow the line under the header
     * @param dialogs      the list of the window
     * @param fetch        makes the window fill its list again
     * @param isBusy       whether the list must not be changed now
     * @return null if the window has to do without it
     */
    public static ShareFolders add(ViewGroup container, View header, View headerShadow, RecyclerListView grid, List<TLRPC.Dialog> dialogs,
                                   LongSparseArray<TLRPC.Dialog> dialogsMap, Runnable fetch, LongSparseArray<TLRPC.Dialog> chosen,
                                   BooleanSupplier isBusy, int account, Theme.ResourcesProvider resourcesProvider) {
        ShareFolders folders = null;
        try {
            folders = new ShareFolders(header, headerShadow, grid, dialogs, dialogsMap, fetch, chosen, isBusy, account, resourcesProvider);
            container.addView(folders, container.indexOfChild(header), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
            ((ViewGroup.MarginLayoutParams) folders.getLayoutParams()).topMargin = header.getLayoutParams().height;
            folders.start();
            return folders;
        } catch (Exception e) {
            FileLog.e(e);
            if (folders != null) {
                folders.fail();
            }
            return null;
        }
    }

    /**
     * What the window has to add to its height: the folders, and the chats that are not shown. It keeps its height when a
     * folder has fewer chats, and does not grow under the finger while the rest is loading.
     *
     * @param shown the number of the chats that the window counts itself
     */
    public static int getExtraHeight(ShareFolders folders, int shown) {
        if (folders == null || folders.failed) {
            return 0;
        }
        folders.isTall |= ChatFolders.hasMore(folders.account);
        int all = Math.max(shown, folders.isTall ? MANY : folders.chats.size());
        return folders.getTabsHeight() + (Math.max(MIN_LINES, getLines(all)) - Math.max(MIN_LINES, getLines(shown))) * dp(LINE);
    }

    private static int getLines(int count) {
        return (count + COLUMNS - 1) / COLUMNS;
    }

    private int getTabsHeight() {
        return hasTabs ? dp(FolderTabsView.HEIGHT + GAP) : 0;
    }

    private ShareFolders(View header, View headerShadow, RecyclerListView grid, List<TLRPC.Dialog> dialogs, LongSparseArray<TLRPC.Dialog> dialogsMap,
                         Runnable fetch, LongSparseArray<TLRPC.Dialog> chosen, BooleanSupplier isBusy, int account, Theme.ResourcesProvider resourcesProvider) {
        super(grid.getContext());
        this.header = header;
        this.headerShadow = headerShadow;
        this.grid = grid;
        this.dialogs = dialogs;
        this.dialogsMap = dialogsMap;
        this.fetch = fetch;
        this.chosen = chosen;
        this.isBusy = isBusy;
        this.account = account;
        this.resourcesProvider = resourcesProvider;

        setOrientation(VERTICAL);
        var tabsLayout = new FrameLayout(getContext());
        ThemeBind.backgroundColor(tabsLayout, Theme.key_dialogBackground, resourcesProvider);
        // the chats go under it
        tabsLayout.setClickable(true);
        tabsView = new FolderTabsView(getContext(), resourcesProvider, Theme.key_dialogTextBlue2, Theme.key_dialogTextGray2, folder -> open());
        tabsLayout.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, FolderTabsView.HEIGHT, Gravity.TOP, 11, 0, 11, GAP));
        // the line of the header is behind the folders
        lineView = new View(getContext());
        ThemeBind.backgroundColor(lineView, Theme.key_dialogShadowLine, resourcesProvider);
        tabsLayout.addView(lineView, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, AndroidUtilities.getShadowHeight(), Gravity.BOTTOM));
        addView(tabsLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, FolderTabsView.HEIGHT + GAP));

        emptyView = new TextView(getContext());
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        ThemeBind.textColor(emptyView, Theme.key_dialogTextGray2, resourcesProvider);
        emptyView.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyView.setPadding(dp(24), dp(32), dp(24), dp(16));
        emptyView.setVisibility(GONE);
        addView(emptyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        setVisibility(GONE);

        grid.addItemDecoration(new RecyclerView.ItemDecoration() {
            @Override
            public void getItemOffsets(@NonNull Rect outRect, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
                int position = parent.getChildAdapterPosition(view);
                if (failed || !hasTabs || position < 0) {
                    return;
                }
                if (position == 0) {
                    // the place of the header
                    headerHeight = view.getLayoutParams().height;
                    outRect.bottom = getTabsHeight();
                }
                if (getLines(position) == getLines(state.getItemCount() - 1)) {
                    outRect.bottom += getMissing(getLines(position));
                }
            }
        });
        grid.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            @Override
            public boolean onInterceptTouchEvent(@NonNull RecyclerView view, @NonNull MotionEvent event) {
                int action = event.getActionMasked();
                isTouched = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL;
                // a touch that scrolls is not a tap any more
                touchedAt = grid.getScrollState() == RecyclerView.SCROLL_STATE_IDLE ? SystemClock.elapsedRealtime() : 0;
                return false;
            }
        });
        // the room under the last line depends on the height
        grid.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (bottom - top != oldBottom - oldTop) {
                grid.post(grid::invalidateItemDecorations);
            }
        });
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                checkEnd();
            }

            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) {
                    touchedAt = 0;
                }
            }
        });
    }

    /** A folder with a few chats scrolls as far as a long one: otherwise the header would fall down when it is opened. */
    private int getMissing(int lines) {
        if (grid.getPaddingTop() == 0) {
            // all the chats of the window fit in, nothing scrolls
            return 0;
        }
        return Math.max(0, grid.getHeight() - grid.getPaddingBottom() - dp(HEADER_OFFSET) - headerHeight - getTabsHeight() - lines * dp(LINE));
    }

    private void start() {
        if (sort()) {
            fetch.run();
        }
        remember();
        updateFolders();
        set(chats.open(dialogs, this::isInFolder, this::isChosen));
    }

    /** Leaves the window as it is without this. */
    private void fail() {
        failed = true;
        setTabs(false);
        try {
            fetch.run();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // --- the chats ---

    private boolean isInFolder(TLRPC.Dialog dialog) {
        if (!hasTabs) {
            return true;
        }
        int folder = tabsView.getSelected();
        // a chat that has been found is only a number
        var loaded = MessagesController.getInstance(account).dialogs_dict.get(dialog.id);
        if (dialog.id == STORY || dialog.id == UserConfig.getInstance(account).getClientUserId() && folder == ChatFolders.ALL) {
            return folder == ChatFolders.ALL;
        }
        return ChatFolders.contains(account, folder, loaded == null ? dialog : loaded);
    }

    private boolean isChosen(TLRPC.Dialog dialog) {
        return chosen.indexOfKey(dialog.id) >= 0;
    }

    /** Another folder: the place of the header stays, as far as the number of the chats lets it. */
    private void open() {
        try {
            // a tap on a chat waits for a moment, and there would be another chat in its place
            grid.cancelClickRunnables(true);
            grid.stopScroll();
            int top = Math.max(0, (int) header.getTranslationY()) + dp(HEADER_OFFSET);
            set(chats.open(dialogs, this::isInFolder, this::isChosen));
            ((GridLayoutManager) grid.getLayoutManager()).scrollToPositionWithOffset(0, top - grid.getPaddingTop());
            updateEmpty();
            grid.post(this::checkEnd);
        } catch (Exception e) {
            FileLog.e(e);
            fail();
        }
    }

    private void update() {
        scheduled = false;
        if (failed || !isAttachedToWindow()) {
            return;
        }
        if (isBusy.getAsBoolean()) {
            schedule(BUSY_MS);
            return;
        }
        if (SystemClock.elapsedRealtime() - touchedAt < (isTouched ? MAX_TOUCH_MS : TAP_MS)) {
            // the window marks the view that has been tapped, and after a change another chat can be in it
            schedule(UPDATE_MS);
            return;
        }
        try {
            int folder = tabsView.getSelected();
            boolean had = hasTabs;
            updateFolders();
            if (had != hasTabs || folder != tabsView.getSelected()) {
                open();
            }
            if (hasNew()) {
                var shown = new ArrayList<>(dialogs);
                sort();
                // the window decides itself which chats can be sent to
                fetch.run();
                var loaded = new ArrayList<>(dialogs);
                remember();
                set(chats.size() == 0 ? chats.open(loaded, this::isInFolder, this::isChosen) : chats.add(shown, loaded, this::isInFolder));
            }
            updateEmpty();
            grid.post(this::checkEnd);
        } catch (Exception e) {
            FileLog.e(e);
            fail();
        }
    }

    private void set(List<TLRPC.Dialog> now) {
        dialogs.clear();
        dialogs.addAll(now);
        dialogsMap.clear();
        for (var dialog : now) {
            dialogsMap.put(dialog.id, dialog);
        }
        grid.getAdapter().notifyDataSetChanged();
    }

    /** Over another app Telegram leaves the chats unsorted if it gets no list of them, and it only looks something up there. */
    private boolean sort() {
        if (!ApplicationLoader.mainInterfacePaused) {
            return false;
        }
        MessagesController.getInstance(account).sortDialogs(new LongSparseArray<>());
        return true;
    }

    private void remember() {
        for (var dialog : MessagesController.getInstance(account).getAllDialogs()) {
            seen.add(dialog.id);
        }
    }

    private boolean hasNew() {
        for (var dialog : MessagesController.getInstance(account).getAllDialogs()) {
            if (!seen.contains(dialog.id)) {
                return true;
            }
        }
        return false;
    }

    // --- loading ---

    private void checkEnd() {
        if (failed || !isAttachedToWindow() || !hasMore()) {
            return;
        }
        int last = ((GridLayoutManager) grid.getLayoutManager()).findLastVisibleItemPosition();
        if (last >= grid.getAdapter().getItemCount() - NEAR_END) {
            // not from here: the list cannot be changed while it scrolls
            AndroidUtilities.cancelRunOnUIThread(loadMore);
            AndroidUtilities.runOnUIThread(loadMore);
        }
    }

    private boolean hasMore() {
        return hasTabs ? ChatFolders.hasMore(account, tabsView.getSelected()) : ChatFolders.hasMore(account);
    }

    private void loadMore() {
        if (hasTabs) {
            ChatFolders.loadMore(account, tabsView.getSelected());
        } else {
            ChatFolders.loadAll(account, ChatFolders.ALL);
        }
    }

    private void schedule(int delay) {
        if (!scheduled) {
            scheduled = true;
            AndroidUtilities.runOnUIThread(update, delay);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        // they come in bursts, also from the call that loads the next chats
        schedule(UPDATE_MS);
    }

    // --- the view ---

    private void updateFolders() {
        tabsView.setFolders(ChatFolders.get(account, tabsView.getFont()));
        setTabs(NekoConfig.shareFolders && tabsView.getTabsCount() > 1);
    }

    private void setTabs(boolean now) {
        if (hasTabs != now) {
            hasTabs = now;
            ((GridLayoutManager) grid.getLayoutManager()).setNeedFixEndGap(true);
            setVisibility(now ? VISIBLE : GONE);
            grid.invalidateItemDecorations();
        }
    }

    private void updateEmpty() {
        boolean empty = hasTabs && dialogs.isEmpty();
        emptyView.setVisibility(empty ? VISIBLE : GONE);
        if (empty) {
            emptyView.setText(LocaleController.getString(hasMore() ? R.string.Loading : R.string.ShareFolderEmpty));
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.dialogFiltersUpdated);
        getViewTreeObserver().addOnPreDrawListener(this);
        schedule(UPDATE_MS);
    }

    @Override
    protected void onDetachedFromWindow() {
        NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.dialogFiltersUpdated);
        getViewTreeObserver().removeOnPreDrawListener(this);
        AndroidUtilities.cancelRunOnUIThread(update);
        AndroidUtilities.cancelRunOnUIThread(loadMore);
        scheduled = false;
        super.onDetachedFromWindow();
    }

    /** The window moves its header from a lot of places, and hides the list for the search and for the topics of a chat. */
    @Override
    public boolean onPreDraw() {
        if (hasTabs) {
            setTranslationY(header.getTranslationY());
            // when the keyboard closes, the room under a short folder is not counted yet, and the header would fall down from the top
            var layout = (GridLayoutManager) grid.getLayoutManager();
            layout.setNeedFixEndGap(header.getTranslationY() > 0 || layout.findFirstVisibleItemPosition() != 0);
            setAlpha(grid.getAlpha());
            setVisibility(grid.getVisibility() == VISIBLE ? VISIBLE : INVISIBLE);
            if (emptyView.getVisibility() == VISIBLE != dialogs.isEmpty()) {
                // the window itself has added a chat that has been found
                updateEmpty();
            }
            lineView.setAlpha(headerShadow.getVisibility() == VISIBLE ? headerShadow.getAlpha() : 0);
        }
        return true;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        // the topics of a chat are opening over the list
        return isBusy.getAsBoolean() || super.onInterceptTouchEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return isBusy.getAsBoolean() || super.onTouchEvent(event);
    }
}
