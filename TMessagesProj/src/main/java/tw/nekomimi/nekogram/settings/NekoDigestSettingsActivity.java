package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.UsersSelectActivity;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashSet;

import tw.nekomimi.nekogram.summary.DailyDigest;
import tw.nekomimi.nekogram.summary.Digest;
import tw.nekomimi.nekogram.summary.PeriodPicker;
import tw.nekomimi.nekogram.summary.UnreadSummaryHelper;

/** One of the daily digests: what it is about, when it comes and where to. */
public class NekoDigestSettingsActivity extends BaseNekoSettingsActivity implements NotificationCenter.NotificationCenterDelegate {

    private final Digest digest;

    private final int onRow = rowId++;
    private final int nameRow = rowId++;
    private final int timeRow = rowId++;
    private final int chatsRow = rowId++;
    private final int foldersRow = rowId++;
    private final int queryRow = rowId++;
    private final int periodRow = rowId++;
    private final int topicsRow = rowId++;
    private final int postRow = rowId++;
    private final int tagsRow = rowId++;
    private final int picturesRow = rowId++;
    private final int showRow = rowId++;
    private final int makeRow = rowId++;
    private final int deleteRow = rowId++;

    private AlertDialog creating;
    // the last known one, see save()
    private boolean search;
    // ask as soon as the screen is there
    private boolean confirms;

    public NekoDigestSettingsActivity(Digest digest) {
        this.digest = digest;
        search = digest.isSearch();
    }

    /** The user wants to have it, only the time and the models are to be confirmed. */
    public NekoDigestSettingsActivity turnOnAtOnce() {
        confirms = true;
        return this;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        if (isOpen && confirms) {
            confirms = false;
            confirm();
        }
    }

    @Override
    public boolean onFragmentCreate() {
        getNotificationCenter().addObserver(this, NotificationCenter.chatDidCreated);
        getNotificationCenter().addObserver(this, NotificationCenter.chatDidFailCreate);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.chatDidCreated);
        getNotificationCenter().removeObserver(this, NotificationCenter.chatDidFailCreate);
        super.onFragmentDestroy();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asCheck(onRow, LocaleController.getString(R.string.AiDigestOn)).setChecked(digest.on));
        items.add(TextDetailSettingsCellFactory.of(nameRow, LocaleController.getString(R.string.AiDigestName), DailyDigest.getTitle(digest)));
        items.add(TextSettingsCellFactory.of(timeRow, LocaleController.getString(R.string.AiDigestTime), getTime(digest)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiDigestSources)));
        items.add(TextDetailSettingsCellFactory.of(queryRow, LocaleController.getString(R.string.AiDigestQuery), digest.query.isEmpty() ? LocaleController.getString(R.string.AiDigestQueryNone) : digest.query));
        items.add(TextDetailSettingsCellFactory.of(chatsRow, LocaleController.getString(R.string.AiDigestChats), digest.isSearch() ? LocaleController.getString(R.string.AiDigestSearch) : getChats(currentAccount, digest)));
        if (!getFolders().isEmpty()) {
            items.add(TextDetailSettingsCellFactory.of(foldersRow, LocaleController.getString(R.string.AiDigestFolders), getFolderNames(currentAccount, digest)));
        }
        items.add(TextDetailSettingsCellFactory.of(periodRow, LocaleController.getString(R.string.AiPeriod), digest.getPeriod() == null ? LocaleController.getString(R.string.AiPeriodUnread) : PeriodPicker.describeAlone(digest.getPeriod())));
        if (DailyDigest.canGoByTopics(DailyDigest.getTargets(digest))) {
            items.add(UItem.asCheck(topicsRow, LocaleController.getString(R.string.AiDigestTopics), LocaleController.getString(R.string.AiDigestTopicsAbout)).setChecked(digest.topics));
        }
        items.add(UItem.asShadow(LocaleController.getString(digest.isSearch() ? R.string.AiDigestSearchAbout : digest.query.isEmpty() ? R.string.AiDigestSourcesAbout : R.string.AiDigestQueryAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiDigestPost)));
        items.add(TextDetailSettingsCellFactory.of(postRow, LocaleController.getString(R.string.AiDigestPostTo), getDestination(currentAccount, digest)));
        if (digest.isPosted()) {
            items.add(TextDetailSettingsCellFactory.of(tagsRow, LocaleController.getString(R.string.AiDigestTags), digest.tags.isEmpty() ? LocaleController.getString(R.string.AiDigestNoTags) : digest.getHashtags()));
            items.add(UItem.asCheck(picturesRow, LocaleController.getString(R.string.AiDigestPictures)).setChecked(digest.pictures));
        }
        items.add(UItem.asShadow(LocaleController.getString(digest.isPosted() ? R.string.AiDigestPostAbout : R.string.AiDigestNoPostAbout)));

        items.add(UItem.asButton(showRow, R.drawable.msg_openin, LocaleController.getString(R.string.AiDigestShow)));
        if (digest.isPosted()) {
            items.add(UItem.asButton(makeRow, R.drawable.msg_send, LocaleController.getString(R.string.AiDigestMake)));
        }
        if (isSaved()) {
            items.add(UItem.asButton(deleteRow, R.drawable.msg_delete, LocaleController.getString(R.string.AiDigestDelete)).red());
        }
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        int id = item.id;
        if (id == onRow) {
            if (digest.on) {
                DailyDigest.turnOff(digest);
                update();
            } else {
                confirm();
            }
        } else if (id == nameRow) {
            showInput(LocaleController.getString(R.string.AiDigestName), digest.name, LocaleController.getString(R.string.AiDigest), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false, null, value -> {
                digest.setName(value);
                save();
            });
        } else if (id == timeRow) {
            AlertsCreator.createTimePickerDialog(getParentActivity(), LocaleController.getString(R.string.AiDigestTime), digest.minutes, 0, 24 * 60, time -> {
                digest.minutes = time % (24 * 60);
                DailyDigest.restart(digest);
                update();
            }).show();
        } else if (id == chatsRow) {
            chooseChats();
        } else if (id == foldersRow) {
            chooseFolders();
        } else if (id == queryRow) {
            showInput(LocaleController.getString(R.string.AiDigestQuery), digest.query, LocaleController.getString(R.string.AiDigestQueryHint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false, null, value -> {
                digest.setQuery(value);
                save();
            });
        } else if (id == periodRow) {
            var picker = new PeriodPicker(getParentActivity(), resourcesProvider, period -> {
                digest.period = period;
                save();
            }).setCurrent(digest.getPeriod()).setOnlyLast();
            if (!digest.isSearch()) {
                // nothing is unread for a search
                picker.setUsual(LocaleController.getString(R.string.AiPeriodUnread));
            }
            picker.show();
        } else if (id == topicsRow) {
            digest.topics = !digest.topics;
            DailyDigest.save(digest);
            item.checked = digest.topics;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(digest.topics);
            }
        } else if (id == postRow) {
            chooseDestination(view);
        } else if (id == tagsRow) {
            showInput(LocaleController.getString(R.string.AiDigestTags), digest.getHashtags(), LocaleController.getString(R.string.AiDigestTagsHint), InputType.TYPE_CLASS_TEXT, false, null, value -> {
                digest.tags = Digest.cleanTags(value);
                save();
            });
        } else if (id == picturesRow) {
            digest.pictures = !digest.pictures;
            DailyDigest.save(digest);
            item.checked = digest.pictures;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(digest.pictures);
            }
        } else if (id == showRow) {
            DailyDigest.save(digest);
            DailyDigest.open(this, digest);
        } else if (id == makeRow) {
            confirmMaking();
        } else if (id == deleteRow) {
            showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(DailyDigest.getTitle(digest))
                    .setMessage(LocaleController.getString(R.string.AiDigestDeleteConfirm))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> {
                        DailyDigest.delete(digest);
                        finishFragment();
                    })
                    .makeRed(AlertDialog.BUTTON_POSITIVE)
                    .create());
        }
    }

    private boolean isSaved() {
        return DailyDigest.find(digest.id) == digest;
    }

    private void save() {
        boolean wider = search && !digest.isSearch();
        search = digest.isSearch();
        if (digest.on && wider) {
            // not only posts of channels from now on: the user has not agreed to the models of the other chats
            DailyDigest.turnOff(digest);
            update();
            if (isLastFragment()) {
                confirm();
            } else {
                confirms = true;
            }
            return;
        }
        DailyDigest.save(digest);
        update();
    }

    private void update() {
        if (listView != null) {
            listView.adapter.update(true);
        }
    }

    // --- the texts ---

    /** For the list of the digests. */
    static CharSequence getInfo(int account, Digest digest) {
        var parts = new ArrayList<String>();
        parts.add(digest.on ? getTime(digest) : LocaleController.getString(R.string.AiDigestOff));
        if (!digest.query.isEmpty() && (digest.name.isEmpty() || !digest.query.startsWith(digest.name))) {
            parts.add(digest.query);
        }
        if (digest.period != null) {
            parts.add(PeriodPicker.describe(digest.period));
        }
        if (digest.isSearch()) {
            parts.add(LocaleController.getString(R.string.AiDigestSearch));
        } else if (digest.isAboutAll()) {
            parts.add(LocaleController.getString(R.string.FilterAllChats));
        } else {
            if (!digest.chats.isEmpty()) {
                parts.add(getChats(account, digest));
            }
            if (!digest.folders.isEmpty()) {
                parts.add(getFolderNames(account, digest));
            }
        }
        var text = TextUtils.join(" · ", parts);
        if (digest.isPosted()) {
            text += " → " + getDestination(account, digest) + (digest.tags.isEmpty() ? "" : " · " + digest.getHashtags());
        }
        return text;
    }

    private static String getTime(Digest digest) {
        var calendar = Calendar.getInstance();
        calendar.set(Calendar.HOUR_OF_DAY, digest.minutes / 60);
        calendar.set(Calendar.MINUTE, digest.minutes % 60);
        return UnreadSummaryHelper.formatClock((int) (calendar.getTimeInMillis() / 1000));
    }

    static String getName(int account, long dialogId) {
        if (dialogId == UserConfig.getInstance(account).getClientUserId()) {
            return LocaleController.getString(R.string.SavedMessages);
        }
        return DialogObject.getName(account, dialogId);
    }

    private static String getChats(int account, Digest digest) {
        if (digest.chats.isEmpty()) {
            return LocaleController.getString(digest.folders.isEmpty() ? R.string.FilterAllChats : R.string.AiDigestNoFolders);
        }
        String name = digest.chats.size() == 1 ? getName(account, digest.chats.iterator().next()) : "";
        return TextUtils.isEmpty(name) ? LocaleController.formatPluralString("Chats", digest.chats.size()) : name;
    }

    private static String getFolderNames(int account, Digest digest) {
        var names = new ArrayList<String>();
        for (var folder : MessagesController.getInstance(account).dialogFilters) {
            if (digest.folders.contains(folder.id)) {
                names.add(folder.name);
            }
        }
        // the chosen ones can be deleted
        return names.isEmpty() ? LocaleController.getString(R.string.AiDigestNoFolders) : TextUtils.join(", ", names);
    }

    private static String getDestination(int account, Digest digest) {
        if (!digest.isPosted()) {
            return LocaleController.getString(R.string.AiDigestPostNowhere);
        }
        String name = getName(account, digest.postTo);
        if (TextUtils.isEmpty(name)) {
            // not loaded, or the user has left it
            return LocaleController.getString(R.string.AiDigestPostUnknown);
        }
        var topic = digest.postTopic == 0 ? null : MessagesController.getInstance(account).getTopicsController().findTopic(-digest.postTo, digest.postTopic);
        return topic == null ? name : name + " › " + topic.title;
    }

    // --- the chats ---

    private void chooseChats() {
        var picker = new UsersSelectActivity(true, new ArrayList<>(digest.chats), 0).asChats(LocaleController.getString(R.string.AiDigestChats));
        var controller = getMessagesController();
        picker.setDelegate((ids, flags) -> {
            // the picker does not show the chats that are not loaded
            digest.chats.removeIf(id -> id > 0 ? controller.getUser(id) != null : controller.getChat(-id) != null);
            digest.chats.addAll(ids);
            save();
        });
        presentFragment(picker);
    }

    /** The folders of this account without the list of all the chats. */
    private ArrayList<MessagesController.DialogFilter> getFolders() {
        var folders = new ArrayList<MessagesController.DialogFilter>();
        for (var folder : getMessagesController().dialogFilters) {
            if (!folder.isDefault()) {
                folders.add(folder);
            }
        }
        return folders;
    }

    private void chooseFolders() {
        var context = getParentActivity();
        var folders = getFolders();
        var container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        var cells = new ArrayList<CheckBoxCell>();
        for (var folder : folders) {
            var cell = new CheckBoxCell(context, CheckBoxCell.TYPE_CHECK_BOX_DEFAULT, resourcesProvider);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setText(folder.name, "", digest.folders.contains(folder.id), false);
            cell.setPadding(AndroidUtilities.dp(LocaleController.isRTL ? 16 : 8), 0, AndroidUtilities.dp(LocaleController.isRTL ? 8 : 16), 0);
            cell.setOnClickListener(v -> cell.setChecked(!cell.isChecked(), true));
            cells.add(cell);
            container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 50));
        }
        var scroll = new ScrollView(context);
        scroll.addView(container);
        showDialog(new AlertDialog.Builder(context, resourcesProvider)
                .setTitle(LocaleController.getString(R.string.AiDigestFolders))
                .setView(scroll)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
                    digest.folders.clear();
                    for (int i = 0; i < folders.size(); i++) {
                        if (cells.get(i).isChecked()) {
                            digest.folders.add(folders.get(i).id);
                        }
                    }
                    save();
                })
                .create());
    }

    // --- the place for the posts ---

    private void chooseDestination(View view) {
        ItemOptions.makeOptions(this, view)
                .add(R.drawable.msg_notifications, LocaleController.getString(R.string.AiDigestPostNowhere), () -> setDestination(0, 0))
                .add(R.drawable.msg_saved, LocaleController.getString(R.string.SavedMessages), () -> setDestination(getUserConfig().getClientUserId(), 0))
                .add(R.drawable.msg_openin, LocaleController.getString(R.string.AiDigestPostChoose), this::chooseChat)
                .add(R.drawable.msg_channel_create, LocaleController.getString(R.string.AiDigestPostCreate), this::confirmChannel)
                .show();
    }

    private void setDestination(long dialogId, long topicId) {
        digest.setDestination(dialogId, topicId);
        save();
    }

    private void chooseChat() {
        var args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_FORWARD);
        args.putBoolean("canSelectTopics", true);
        args.putBoolean("allowSwitchAccount", false);
        var chooser = new DialogsActivity(args) {
            @Override
            public View createView(Context context) {
                var view = super.createView(context);
                actionBar.setTitle(LocaleController.getString(R.string.AiDigestPostTo));
                return view;
            }
        };
        chooser.setDelegate((fragment, dids, message, param, notify, scheduleDate, scheduleRepeatPeriod, topicsFragment) -> {
            if (dids.isEmpty()) {
                return false;
            }
            var key = dids.get(0);
            String problem = DialogObject.isEncryptedDialog(key.dialogId) ? LocaleController.getString(R.string.AiDigestPostSecret) : DailyDigest.getPostProblem(currentAccount, key.dialogId);
            if (problem != null) {
                BulletinFactory.of(topicsFragment != null ? topicsFragment : fragment).createErrorBulletin(problem).show();
                return false;
            }
            if (topicsFragment != null) {
                topicsFragment.removeSelfFromStack();
            }
            fragment.finishFragment();
            if (key.dialogId == getUserConfig().getClientUserId() || isAlone(key.dialogId)) {
                setDestination(key.dialogId, key.topicId);
                return true;
            }
            // after the animation of the closed screen
            AndroidUtilities.runOnUIThread(() -> showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(LocaleController.getString(R.string.AiDigestPost))
                    .setMessage(LocaleController.formatString(R.string.AiDigestPostConfirm, getName(currentAccount, key.dialogId)))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setPositiveButton(LocaleController.getString(R.string.AiDigestPostAllow), (dialog, which) -> setDestination(key.dialogId, key.topicId))
                    .create()), 400);
            return true;
        });
        presentFragment(chooser);
    }

    /** Nobody else is in this chat. */
    private boolean isAlone(long dialogId) {
        var chat = getMessagesController().getChat(-dialogId);
        return chat != null && chat.creator && !ChatObject.isPublic(chat) && chat.participants_count == 1;
    }

    private void confirmChannel() {
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(LocaleController.getString(R.string.AiDigestPostCreate))
                .setMessage(LocaleController.formatString(R.string.AiDigestPostCreateConfirm, DailyDigest.getTitle(digest)))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.Create), (dialog, which) -> {
                    creating = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
                    creating.setCanCancel(false);
                    creating.show();
                    getMessagesController().createChat(DailyDigest.getTitle(digest), new ArrayList<>(), "", ChatObject.CHAT_TYPE_CHANNEL, false, null, null, -1, this);
                })
                .create());
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (creating == null) {
            // of another screen
            return;
        }
        creating.dismiss();
        creating = null;
        if (id == NotificationCenter.chatDidCreated) {
            setDestination(-(Long) args[0], 0);
        }
    }

    // --- the confirmations ---

    /** The services that will get the messages; null after a message about the one that is not ready. */
    private String getServices() {
        var services = new LinkedHashSet<String>();
        for (var target : DailyDigest.getTargets(digest)) {
            var real = DailyDigest.getBackgroundTarget(target);
            if (real != null && !real.isReady()) {
                BulletinFactory.of(this).createErrorBulletin(real.getNotReadyText()).show();
                return null;
            }
            if (real != null) {
                services.add(real.getDestination());
            }
        }
        return TextUtils.join(", ", services);
    }

    /** The one that works only with the app on the screen, null if there is none. */
    private String getForegroundService() {
        for (var target : DailyDigest.getTargets(digest)) {
            if (DailyDigest.getBackgroundTarget(target) == null) {
                return target.getDestination();
            }
        }
        return null;
    }

    private void confirm() {
        String services = getServices();
        if (services == null) {
            return;
        }
        var message = new ArrayList<String>();
        if (!services.isEmpty()) {
            message.add(LocaleController.formatString(R.string.AiDigestConfirm, getTime(digest), services));
        }
        String foreground = getForegroundService();
        if (foreground != null) {
            message.add(LocaleController.formatString(R.string.AiDigestForeground, foreground));
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(DailyDigest.getTitle(digest))
                .setMessage(TextUtils.join("\n\n", message))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiDigestTurnOn), (dialog, which) -> {
                    digest.on = true;
                    DailyDigest.restart(digest);
                    update();
                    checkNotifications();
                })
                .create());
    }

    private boolean checkNotifications() {
        if (NotificationManagerCompat.from(getParentActivity()).areNotificationsEnabled()) {
            return true;
        }
        BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.AiDigestNoNotifications)).setDuration(Bulletin.DURATION_LONG).show();
        return false;
    }

    private void confirmMaking() {
        String services = getServices();
        if (services == null) {
            return;
        }
        String foreground = getForegroundService();
        if (foreground != null) {
            services = services.isEmpty() ? foreground : services + ", " + foreground;
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(DailyDigest.getTitle(digest))
                .setMessage(LocaleController.formatString(R.string.AiDigestMakeConfirm, services, getDestination(currentAccount, digest)))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
                    DailyDigest.save(digest);
                    DailyDigest.makeNow(digest);
                    if (checkNotifications()) {
                        DailyDigest.showMaking(this);
                    }
                })
                .create());
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiDigest);
    }
}
