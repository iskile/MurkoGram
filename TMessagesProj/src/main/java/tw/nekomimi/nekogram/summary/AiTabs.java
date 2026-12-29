package tw.nekomimi.nekogram.summary;

import android.app.Activity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.function.Predicate;

import tw.nekomimi.nekogram.NekoConfig;

/**
 * The windows of the AI in the bar where Telegram keeps the folded mini apps. Only this class knows about the bar;
 * {@link BottomSheetTabs#openTab} and {@link LaunchActivity#dismissAllWeb} call it.
 */
public final class AiTabs {

    /** The mini apps do not count. */
    private static final int MAX_FOLDED = 5;
    // the screen can be still opening
    private static final int OPEN_TRIES = 10;
    private static final int OPEN_DELAY_MS = 150;

    /** A new one for each folding: the bar animates the one that leaves. */
    private static final class AiTab extends BottomSheetTabs.WebTabData {
        final AiWindow window;

        AiTab(AiWindow window) {
            this.window = window;
            isWeb = true;
            actionBarColor = backgroundColor = Theme.getColor(Theme.key_dialogBackground) | 0xFF000000;
        }

        @Override
        public String getTitle() {
            return window.getTitle();
        }

        /** The user has closed it in the bar. The lists of the bar are being changed, so they are left alone here. */
        @Override
        public void destroy() {
            try {
                window.finish();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    static {
        // the windows of the account that is left go to its bar, which is still the one on the screen
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> minimiseShown(), NotificationCenter.activeAccountChanged);
    }

    private AiTabs() {
    }

    private static BottomSheetTabs getBar() {
        return LaunchActivity.instance == null ? null : LaunchActivity.instance.getBottomSheetTabs();
    }

    /** A bubble and the other activities have no bar, and the bar has only the windows of the account that is open. */
    static boolean isAvailable(AiWindow window, Activity activity) {
        var bar = getBar();
        return NekoConfig.aiWindowTabs && bar != null && activity == LaunchActivity.instance && bar.currentAccount == window.account
                && window.user == UserConfig.getInstance(window.account).getClientUserId();
    }

    /** @return false if it cannot be there */
    static boolean add(AiWindow window, Activity activity) {
        if (!isAvailable(window, activity)) {
            return false;
        }
        try {
            var drawable = getBar().pushTab(new AiTab(window));
            if (!LaunchActivity.isResumed) {
                // a bar that is not on the screen may never be drawn again, and the next one does not go on with its animation
                drawable.animatedPosition.set(0, true);
                drawable.animatedAlpha.set(1, true);
            }
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
        // one that is being opened now is still in the bar
        var surplus = WindowState.getSurplus(getWindows(other -> other.account == window.account && !other.isOpen()), MAX_FOLDED, AiWindow::isWorking);
        if (surplus != null) {
            surplus.close();
        }
        return true;
    }

    /** The bar shows the title that the window had when it was folded: this one goes in with the new title. */
    static void renew(AiWindow window) {
        var bar = getBar();
        // the bar takes only the windows of the account that is open
        if (bar == null || bar.currentAccount != window.account || window.isOpen()) {
            return;
        }
        for (var tab : new ArrayList<>(bar.getTabs())) {
            if (tab instanceof AiTab ai && ai.window == window) {
                // in this order the bar does not go away in between
                bar.pushTab(new AiTab(window));
                bar.removeTab(window.account, tab, false);
                return;
            }
        }
    }

    /** The newest is the first. */
    private static ArrayList<AiWindow> getWindows(Predicate<AiWindow> which) {
        var windows = new ArrayList<AiWindow>();
        for (var tabs : BottomSheetTabs.tabs.values()) {
            for (var tab : tabs) {
                if (tab instanceof AiTab ai && which.test(ai.window)) {
                    windows.add(ai.window);
                }
            }
        }
        return windows;
    }

    /** The folded window about the same thing, null if there is none. */
    static AiWindow find(String key) {
        var windows = getWindows(window -> window.key.equals(key));
        return windows.isEmpty() ? null : windows.get(0);
    }

    /** Takes it out of the bar, the window itself goes on. */
    static void remove(AiWindow window) {
        var bar = getBar();
        for (int account : new ArrayList<>(BottomSheetTabs.tabs.keySet())) {
            for (var tab : new ArrayList<>(BottomSheetTabs.tabs.get(account))) {
                if (!(tab instanceof AiTab ai) || ai.window != window) {
                    continue;
                }
                if (bar != null) {
                    bar.removeTab(account, tab, false);
                    continue;
                }
                BottomSheetTabs.tabs.get(account).remove(tab);
                var drawables = BottomSheetTabs.tabDrawables.get(account);
                if (drawables != null) {
                    drawables.removeIf(drawable -> drawable.tab == tab);
                }
            }
        }
    }

    static void close(Predicate<AiWindow> which) {
        for (var window : getWindows(which)) {
            window.close();
        }
    }

    /**
     * The user has tapped a tab in the bar.
     *
     * @return false if it is not a window of the AI
     */
    public static boolean open(BottomSheetTabs.WebTabData tab) {
        if (!(tab instanceof AiTab ai)) {
            return false;
        }
        open(ai.window, OPEN_TRIES);
        return true;
    }

    private static void open(AiWindow window, int tries) {
        if (window.isOpen() || !LaunchActivity.isResumed || SharedConfig.appLocked) {
            return;
        }
        if (window.user != UserConfig.getInstance(window.account).getClientUserId()) {
            // of somebody who has logged out
            window.close();
            return;
        }
        var fragment = LaunchActivity.getLastFragmentIncludeMainTabs();
        if ((fragment == null || !window.open(fragment)) && tries > 1) {
            AndroidUtilities.runOnUIThread(() -> open(window, tries - 1), OPEN_DELAY_MS);
        }
    }

    /** Another screen opens: the windows go to the bar together with the mini apps, or close if the user does not want them there. */
    public static void minimiseShown() {
        AiWindow.hideAll();
    }
}
