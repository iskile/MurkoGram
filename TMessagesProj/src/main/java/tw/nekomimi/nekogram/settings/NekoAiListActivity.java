package tw.nekomimi.nekogram.settings;

import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;

import tw.nekomimi.nekogram.summary.DailyDigest;
import tw.nekomimi.nekogram.summary.Watcher;

/** The daily digests or the post alerts of this account, each with a screen of its own. */
public class NekoAiListActivity extends BaseNekoSettingsActivity {

    public static final int TYPE_DIGESTS = 0;
    public static final int TYPE_WATCHES = 1;

    private final int type;

    private final int addRow = rowId++;
    // by the id of the digest or the alert, the last ones
    private final int rows = rowId;

    public NekoAiListActivity(int type) {
        this.type = type;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (type == TYPE_DIGESTS) {
            for (var digest : DailyDigest.getDigests(currentAccount)) {
                items.add(TextDetailSettingsCellFactory.of(rows + digest.id, DailyDigest.getTitle(digest), NekoDigestSettingsActivity.getInfo(currentAccount, digest)));
            }
        } else {
            for (var watch : Watcher.getWatches(currentAccount)) {
                items.add(TextDetailSettingsCellFactory.of(rows + watch.id, Watcher.getTitle(watch), NekoWatchSettingsActivity.getInfo(currentAccount, watch)));
            }
        }
        items.add(UItem.asButton(addRow, R.drawable.msg_add, LocaleController.getString(type == TYPE_DIGESTS ? R.string.AiDigestAdd : R.string.AiWatchAdd)).accent());
        items.add(UItem.asShadow(LocaleController.getString(type == TYPE_DIGESTS ? R.string.AiDigestAbout : R.string.AiWatchAbout)));
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        if (type == TYPE_DIGESTS) {
            var digest = item.id == addRow ? DailyDigest.create(currentAccount) : DailyDigest.find(item.id - rows);
            if (digest != null) {
                presentFragment(new NekoDigestSettingsActivity(digest));
            }
        } else {
            var watch = item.id == addRow ? Watcher.create(currentAccount) : Watcher.find(item.id - rows);
            if (watch != null) {
                presentFragment(new NekoWatchSettingsActivity(watch));
            }
        }
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(type == TYPE_DIGESTS ? R.string.AiDigests : R.string.AiWatches);
    }
}
