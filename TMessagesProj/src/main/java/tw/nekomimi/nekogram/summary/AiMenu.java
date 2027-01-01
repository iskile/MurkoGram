package tw.nekomimi.nekogram.summary;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;

/** One item for everything about AI in the menu of the list of chats. */
public final class AiMenu {

    private AiMenu() {
    }

    /** @param menu made with a second page: {@code makeOptions(fragment, view, true)} */
    public static void add(ItemOptions menu, BaseFragment fragment, Runnable unread, Runnable period) {
        int color = Theme.getColor(Theme.key_actionBarDefaultTitle, fragment.getResourceProvider());
        var page = menu.makeSwipeback();
        page.add(R.drawable.ic_ab_back, LocaleController.getString(R.string.Back), () -> {
            menu.closeSwipeback();
            // only takes back that the menu stays open, or it would also stay open after the next item
            menu.dismiss();
        });
        page.getLast().setColors(color, color);
        page.addGap();
        add(menu, page, color, R.drawable.ai_summary, R.string.AiSummaryUnread, unread);
        add(menu, page, color, R.drawable.msg_calendar2, R.string.AiSummaryPeriod, period);
        add(menu, page, color, R.drawable.msg_select, R.string.AiSummaryChosen, () -> UnreadSummaryHelper.chooseDialogs(fragment));
        add(menu, page, color, R.drawable.msg_search, UnreadSummaryHelper.getFindTitle(), () -> UnreadSummaryHelper.askChannels(fragment));
        menu.setSwipebackGravity(true, false);
        menu.add(R.drawable.ai_summary, LocaleController.getString(R.string.AiSettings), () -> menu.openSwipeback(page));
        menu.getLast().setRightIcon(R.drawable.msg_arrowright);
    }

    private static void add(ItemOptions menu, ItemOptions page, int color, int icon, int text, Runnable action) {
        page.add(icon, LocaleController.getString(text), () -> {
            menu.dismiss();
            action.run();
        });
        page.getLast().setColors(color, color);
    }
}
