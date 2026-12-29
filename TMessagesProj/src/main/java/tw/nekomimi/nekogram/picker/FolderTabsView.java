package tw.nekomimi.nekogram.picker;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Outline;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.NotificationCenter;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/** The folders in one line that scrolls. A view of our own: the tabs of the main window change with every version of Telegram. */
@SuppressLint("ViewConstructor")
public class FolderTabsView extends HorizontalScrollView implements Theme.Colorable {

    public static final int HEIGHT = 40;

    private final Theme.ResourcesProvider resourcesProvider;
    private final int activeKey;
    private final int usualKey;
    private final IntConsumer onSelected;
    private final LinearLayout layout;
    private final Paint.FontMetricsInt font;
    private List<ChatFolders.Folder> folders = new ArrayList<>();
    private int selected = ChatFolders.ALL;

    /**
     * @param activeKey the colour of the chosen folder
     * @param usualKey  the colour of the others
     */
    public FolderTabsView(Context context, Theme.ResourcesProvider resourcesProvider, int activeKey, int usualKey, IntConsumer onSelected) {
        super(context);
        this.resourcesProvider = resourcesProvider;
        this.activeKey = activeKey;
        this.usualKey = usualKey;
        this.onSelected = onSelected;
        font = createTab().getPaint().getFontMetricsInt();
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        // the ends of a long line follow the round ends of what is under it
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), view.getHeight() / 2f);
            }
        });
        setClipToOutline(true);
        layout = new LinearLayout(context);
        layout.setPadding(dp(4), dp(4), dp(4), dp(4));
        addView(layout, new LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        // scrolling the folders does not close the screen
        getParent().requestDisallowInterceptTouchEvent(canScrollHorizontally(-1) || canScrollHorizontally(1));
        return super.onInterceptTouchEvent(event);
    }

    public Paint.FontMetricsInt getFont() {
        return font;
    }

    public int getTabsCount() {
        return folders.size();
    }

    public int getSelected() {
        return selected;
    }

    /** @param folder one that is not among the folders is replaced by all the chats */
    public void setFolders(List<ChatFolders.Folder> now, int folder) {
        selected = folder;
        setFolders(now);
    }

    /** The chosen folder stays chosen if it is still there. */
    public void setFolders(List<ChatFolders.Folder> now) {
        if (isSame(now)) {
            return;
        }
        folders = now;
        layout.removeAllViews();
        for (var folder : folders) {
            var tab = createTab();
            tab.setText(folder.title());
            NotificationCenter.listenEmojiLoading(tab);
            tab.setOnClickListener(v -> select(folder.id()));
            layout.addView(tab, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT));
        }
        if (folders.stream().noneMatch(folder -> folder.id() == selected)) {
            selected = ChatFolders.ALL;
        }
        updateColors();
    }

    private boolean isSame(List<ChatFolders.Folder> now) {
        if (now.size() != folders.size()) {
            return false;
        }
        for (int i = 0; i < now.size(); i++) {
            if (now.get(i).id() != folders.get(i).id() || !now.get(i).title().toString().contentEquals(folders.get(i).title())) {
                return false;
            }
        }
        return true;
    }

    private void select(int folder) {
        if (selected == folder) {
            return;
        }
        selected = folder;
        updateColors();
        showSelected();
        onSelected.accept(folder);
    }

    private void showSelected() {
        for (int i = 0; i < folders.size(); i++) {
            if (folders.get(i).id() == selected) {
                var tab = layout.getChildAt(i);
                smoothScrollTo(tab.getLeft() - (getWidth() - tab.getWidth()) / 2, 0);
            }
        }
    }

    @Override
    public void updateColors() {
        int active = Theme.getColor(activeKey, resourcesProvider);
        int usual = Theme.getColor(usualKey, resourcesProvider);
        for (int i = 0; i < layout.getChildCount(); i++) {
            var tab = (AnimatedEmojiSpan.TextViewEmojis) layout.getChildAt(i);
            boolean chosen = folders.get(i).id() == selected;
            tab.setSelected(chosen);
            tab.setTextColor(chosen ? active : usual);
            tab.setEmojiColor(chosen ? active : usual);
            int radius = dp(HEIGHT / 2f - 4);
            tab.setBackground(chosen ? Theme.createRoundRectDrawable(radius, Theme.multAlpha(active, .12f)) : Theme.createSimpleSelectorRoundRectDrawable(radius, 0, Theme.multAlpha(usual, .12f)));
        }
    }

    private AnimatedEmojiSpan.TextViewEmojis createTab() {
        var tab = new AnimatedEmojiSpan.TextViewEmojis(getContext());
        tab.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        tab.setTypeface(AndroidUtilities.bold());
        tab.setGravity(Gravity.CENTER);
        tab.setSingleLine(true);
        tab.setPadding(dp(14), 0, dp(14), 0);
        return tab;
    }
}
