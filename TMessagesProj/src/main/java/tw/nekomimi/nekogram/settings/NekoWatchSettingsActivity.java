package tw.nekomimi.nekogram.settings;

import android.text.InputType;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import tw.nekomimi.nekogram.picker.ChatPickerActivity;
import tw.nekomimi.nekogram.summary.AiClient;
import tw.nekomimi.nekogram.summary.DailyDigest;
import tw.nekomimi.nekogram.summary.Decisions;
import tw.nekomimi.nekogram.summary.Watch;
import tw.nekomimi.nekogram.summary.WatchComposer;
import tw.nekomimi.nekogram.summary.Watcher;

/** One subscription to posts: what to look for, where, and how to tell about it. */
public class NekoWatchSettingsActivity extends BaseNekoSettingsActivity {

    private static final int[] MINUTES = {Watch.INSTANT, 15, 30, 60, 180};
    private static final int[] MINUTES_TEXTS = {R.string.AiWatchInstant, R.string.AiWatchEvery15, R.string.AiWatchEvery30, R.string.AiWatchEvery60, R.string.AiWatchEvery180};
    private static final int[] SURE = {30, Watch.DEFAULT_SURE, 70, 90};
    private static final Pattern USERNAME = Pattern.compile("(?i)(?:^|/|@|domain=)([a-z][a-z0-9_]{3,31})(?:$|[/?#&].*$)");

    private final Watch watch;

    private final int onRow = rowId++;
    private final int nameRow = rowId++;
    private final int interestRow = rowId++;
    private final int wordsRow = rowId++;
    private final int withoutRow = rowId++;
    private final int placesRow = rowId++;
    private final int otherPlacesRow = rowId++;
    private final int filesRow = rowId++;
    private final int ownRow = rowId++;
    private final int localRow = rowId++;
    private final int addChannelRow = rowId++;
    private final int whenRow = rowId++;
    private final int aiRow = rowId++;
    private final int sureRow = rowId++;
    private final int soundRow = rowId++;
    private final int batteryRow = rowId++;
    private final int testRow = rowId++;
    private final int foundRow = rowId++;
    private final int deleteRow = rowId++;
    // by the position of the channel, the last ones
    private final int channelRows = rowId;

    private Watcher.Test test;
    private AiClient.Task composing;
    private AlertDialog progress;
    // in this screen
    private boolean changed;

    public NekoWatchSettingsActivity(Watch watch) {
        this.watch = watch;
    }

    /** The one that is about this chat only, or a new one. */
    public static NekoWatchSettingsActivity forChat(int account, long dialogId, long topicId) {
        for (var saved : Watcher.getWatches(account)) {
            if (saved.isAboutOnly(dialogId, topicId)) {
                return new NekoWatchSettingsActivity(saved);
            }
        }
        var watch = Watcher.create(account);
        Watcher.setChat(account, watch, dialogId, topicId);
        return new NekoWatchSettingsActivity(watch);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asCheck(onRow, LocaleController.getString(R.string.AiWatchOn)).setChecked(watch.on));
        items.add(TextDetailSettingsCellFactory.of(nameRow, LocaleController.getString(R.string.AiDigestName), Watcher.getTitle(watch)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiWatchWhat)));
        items.add(TextDetailSettingsCellFactory.of(interestRow, LocaleController.getString(R.string.AiWatchInterest), watch.interest.isEmpty() ? LocaleController.getString(R.string.AiWatchInterestAbout) : watch.interest));
        items.add(TextDetailSettingsCellFactory.of(wordsRow, LocaleController.getString(R.string.AiWatchWords), getWords()));
        items.add(TextDetailSettingsCellFactory.of(withoutRow, LocaleController.getString(R.string.AiWatchWithout), join(watch.without)));
        items.add(TextDetailSettingsCellFactory.of(placesRow, LocaleController.getString(R.string.AiWatchPlaces), join(watch.places)));
        if (!watch.places.isEmpty()) {
            items.add(TextDetailSettingsCellFactory.of(otherPlacesRow, LocaleController.getString(R.string.AiWatchOtherPlaces), join(watch.otherPlaces)));
        }
        items.add(TextDetailSettingsCellFactory.of(filesRow, LocaleController.getString(R.string.AiWatchFiles), join(watch.files)));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiWatchWhatAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiWatchWhere)));
        items.add(TextDetailSettingsCellFactory.of(ownRow, LocaleController.getString(R.string.AiWatchOwn), getOwn(currentAccount, watch)));
        if (!watch.places.isEmpty()) {
            items.add(TextSettingsCellFactory.of(localRow, LocaleController.getString(R.string.AiWatchLocal), getCount(watch.local)));
        }
        for (int i = 0; i < watch.channels.size(); i++) {
            var channel = watch.channels.get(i);
            items.add(TextDetailSettingsCellFactory.of(channelRows + i, channel.title(), "@" + channel.username()));
        }
        items.add(UItem.asButton(addChannelRow, R.drawable.msg_add, LocaleController.getString(R.string.AiWatchAddChannel)).accent());
        String about = LocaleController.getString(R.string.AiWatchWhereAbout);
        items.add(UItem.asShadow(watch.places.isEmpty() ? about : LocaleController.getString(R.string.AiWatchLocalAbout) + "\n\n" + about));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiWatchHow)));
        items.add(TextSettingsCellFactory.of(whenRow, LocaleController.getString(R.string.AiWatchWhen), getWhen(watch.minutes)));
        items.add(UItem.asCheck(aiRow, LocaleController.getString(R.string.AiWatchCheck), LocaleController.getString(R.string.AiWatchCheckAbout)).setChecked(watch.ai));
        if (watch.ai && isDecided()) {
            items.add(TextSettingsCellFactory.of(sureRow, LocaleController.getString(R.string.AiWatchSure), getSure(watch.sure)));
        }
        items.add(TextSettingsCellFactory.of(soundRow, LocaleController.getString(R.string.AiWatchSound), ""));
        if (watch.isInstant() && !Watcher.isUnrestricted()) {
            items.add(TextDetailSettingsCellFactory.of(batteryRow, LocaleController.getString(R.string.AiWatchBattery), LocaleController.getString(R.string.AiWatchBatteryAbout)));
        }
        items.add(UItem.asShadow(LocaleController.getString(watch.isInstant() ? R.string.AiWatchInstantAbout : R.string.AiWatchPeriodicAbout)));

        items.add(UItem.asButton(testRow, R.drawable.msg_search, LocaleController.getString(R.string.AiWatchTest)));
        int found = Watcher.getFoundCount(watch);
        if (found > 0) {
            items.add(UItem.asButton(foundRow, R.drawable.msg_list, LocaleController.getString(R.string.AiWatchFound), String.valueOf(found)));
        }
        if (isSaved()) {
            items.add(UItem.asButton(deleteRow, R.drawable.msg_delete, LocaleController.getString(R.string.AiWatchDelete)).red());
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiWatchTestAbout)));
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        int id = item.id;
        if (id == onRow) {
            if (watch.on) {
                Watcher.turnOff(watch);
                update();
            } else {
                confirm();
            }
        } else if (id == nameRow) {
            showInput(LocaleController.getString(R.string.AiDigestName), watch.name, LocaleController.getString(R.string.AiWatch), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false, null, value -> {
                watch.setName(value);
                save();
            });
        } else if (id == interestRow) {
            showInput(LocaleController.getString(R.string.AiWatchInterest), watch.interest, LocaleController.getString(R.string.AiWatchInterestHint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true, null, this::setInterest);
        } else if (id == wordsRow) {
            editList(R.string.AiWatchWords, R.string.AiWatchWordsHint, Watch.joinGroups(watch.words), value -> {
                watch.words.clear();
                watch.words.addAll(Watch.parseGroups(value));
            });
        } else if (id == withoutRow) {
            editList(R.string.AiWatchWithout, R.string.AiWatchListHint, String.join(", ", watch.without), value -> Watch.set(watch.without, Watch.parseList(value)));
        } else if (id == placesRow) {
            editList(R.string.AiWatchPlaces, R.string.AiWatchListHint, String.join(", ", watch.places), value -> Watch.set(watch.places, Watch.parseList(value)));
        } else if (id == otherPlacesRow) {
            editList(R.string.AiWatchOtherPlaces, R.string.AiWatchListHint, String.join(", ", watch.otherPlaces), value -> Watch.set(watch.otherPlaces, Watch.parseList(value)));
        } else if (id == filesRow) {
            editList(R.string.AiWatchFiles, R.string.AiWatchFilesHint, String.join(", ", watch.files), value -> Watch.set(watch.files, Watch.parseList(value)));
        } else if (id == ownRow) {
            chooseOwn(view);
        } else if (id == localRow) {
            chooseChats(LocaleController.getString(R.string.AiWatchLocal), watch.local, null);
        } else if (id == addChannelRow) {
            showInput(LocaleController.getString(R.string.AiWatchAddChannel), "", LocaleController.getString(R.string.AiWatchAddChannelHint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false, null, this::addChannel);
        } else if (id == whenRow) {
            var options = ItemOptions.makeOptions(this, view);
            for (int minutes : MINUTES) {
                options.addChecked(watch.minutes == minutes, getWhen(minutes), () -> {
                    watch.minutes = minutes;
                    save();
                });
            }
            options.show();
        } else if (id == aiRow) {
            if (watch.ai) {
                watch.ai = false;
                save();
            } else {
                confirmCheck();
            }
        } else if (id == sureRow) {
            var options = ItemOptions.makeOptions(this, view);
            for (int percent : SURE) {
                options.addChecked(watch.sure == percent, getSure(percent), () -> {
                    watch.sure = percent;
                    save();
                });
            }
            options.show();
        } else if (id == soundRow) {
            Watcher.openSoundSettings(this, watch);
        } else if (id == batteryRow) {
            Watcher.askUnrestricted(this);
        } else if (id == testRow) {
            startTest();
        } else if (id == foundRow) {
            Watcher.showFound(this, watch);
        } else if (id == deleteRow) {
            showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(Watcher.getTitle(watch))
                    .setMessage(LocaleController.getString(R.string.AiWatchDeleteConfirm))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> {
                        Watcher.delete(watch);
                        finishFragment();
                    })
                    .makeRed(AlertDialog.BUTTON_POSITIVE)
                    .create());
        } else if (id >= channelRows && id - channelRows < watch.channels.size()) {
            var channel = watch.channels.get(id - channelRows);
            ItemOptions.makeOptions(this, view)
                    .add(R.drawable.msg_openin, LocaleController.getString(R.string.AiWatchOpenChannel), () -> getMessagesController().openByUserName(channel.username(), this, 1))
                    .add(R.drawable.msg_delete, LocaleController.getString(R.string.AiWatchRemoveChannel), true, () -> {
                        watch.channels.remove(channel);
                        watch.local.remove(channel.getDialogId());
                        save();
                    })
                    .show();
        }
    }

    private void editList(int title, int hint, String value, java.util.function.Consumer<String> onSave) {
        showInput(LocaleController.getString(title), value, LocaleController.getString(hint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, true, null, text -> {
            onSave.accept(text);
            save();
        });
    }

    private boolean isSaved() {
        return Watcher.find(watch.id) == watch;
    }

    private void save() {
        changed = true;
        Watcher.save(watch);
        update();
    }

    private void saveChats() {
        changed = true;
        Watcher.saveChats(currentAccount, watch);
        update();
    }

    /** What is set up but not turned on would never tell about anything. */
    @Override
    protected boolean canLeave() {
        if (!changed || watch.on || watch.since != 0 || !watch.hasRules()) {
            return true;
        }
        if (getVisibleDialog() == null) {
            showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(Watcher.getTitle(watch))
                    .setMessage(LocaleController.getString(R.string.AiWatchNotOn))
                    .setNegativeButton(LocaleController.getString(R.string.AiWatchLeaveOff), (dialog, which) -> finishFragment())
                    .setPositiveButton(LocaleController.getString(R.string.AiDigestTurnOn), (dialog, which) -> confirm())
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

    private void update() {
        if (listView != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // the settings of the system could be changed meanwhile
        update();
    }

    @Override
    public void onFragmentDestroy() {
        // nobody is there to see the result
        if (test != null) {
            test.stop();
        }
        if (composing != null) {
            composing.cancel();
        }
        hideProgress();
        super.onFragmentDestroy();
    }

    // --- the texts ---

    /** For the list of the subscriptions. */
    static CharSequence getInfo(int account, Watch watch) {
        var parts = new ArrayList<String>();
        parts.add(watch.on ? getWhen(watch.minutes) : LocaleController.getString(R.string.AiDigestOff));
        if (watch.own != Watch.OWN_NONE || watch.channels.isEmpty()) {
            parts.add(getOwn(account, watch));
        }
        if (!watch.channels.isEmpty()) {
            parts.add(watch.channels.size() == 1 ? watch.channels.get(0).title() : LocaleController.formatPluralString("Channels", watch.channels.size()));
        }
        return TextUtils.join(" · ", parts);
    }

    private String getWords() {
        return watch.words.isEmpty() ? LocaleController.getString(R.string.AiWatchNone) : Watch.joinGroups(watch.words).replace("\n", "\n" + LocaleController.getString(R.string.AiWatchAnd) + " ");
    }

    private static String join(List<String> words) {
        return words.isEmpty() ? LocaleController.getString(R.string.AiWatchNone) : String.join(", ", words);
    }

    private static String getCount(Collection<Long> chats) {
        return chats.isEmpty() ? LocaleController.getString(R.string.AiDigestNoFolders) : LocaleController.formatPluralString("Chats", chats.size());
    }

    private static String getOwn(int account, Watch watch) {
        return switch (watch.own) {
            case Watch.OWN_ALL -> LocaleController.getString(R.string.FilterAllChats);
            case Watch.OWN_CHANNELS -> LocaleController.getString(R.string.AiWatchOwnChannels);
            case Watch.OWN_CHOSEN -> {
                String name = watch.chats.size() == 1 ? NekoDigestSettingsActivity.getName(account, watch.chats.iterator().next()) : "";
                String chats = TextUtils.isEmpty(name) ? getCount(watch.chats) : name;
                yield watch.topics.isEmpty() ? chats : chats + " › " + LocaleController.getString(R.string.AiWatchTopic);
            }
            default -> LocaleController.getString(R.string.AiWatchOwnNone);
        };
    }

    public static String getWhen(int minutes) {
        int text = 0;
        while (text < MINUTES.length - 1 && MINUTES[text] < minutes) {
            text++;
        }
        return LocaleController.getString(MINUTES_TEXTS[text]);
    }

    // --- what to look for ---

    private void setInterest(String interest) {
        if (!watch.hasRules() || interest.isEmpty()) {
            compose(interest);
            return;
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(LocaleController.getString(R.string.AiWatchInterest))
                .setMessage(LocaleController.getString(R.string.AiWatchReplace))
                .setNegativeButton(LocaleController.getString(R.string.AiWatchReplaceNo), (dialog, which) -> {
                    watch.interest = interest;
                    save();
                })
                .setPositiveButton(LocaleController.getString(R.string.AiWatchReplaceYes), (dialog, which) -> compose(interest))
                .create());
    }

    private void compose(String interest) {
        watch.interest = interest;
        save();
        if (interest.isEmpty()) {
            return;
        }
        composing = WatchComposer.compose(this, watch, error -> {
            composing = null;
            hideProgress();
            if (error == null) {
                save();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, LocaleController.getString(R.string.AiWatchComposed)).show();
            } else {
                BulletinFactory.of(this).createErrorBulletin(error).show();
            }
        });
        if (composing != null) {
            showProgress(LocaleController.getString(R.string.AiWatchComposing), composing::cancel);
        }
    }

    private void showProgress(String text, Runnable onCancel) {
        hideProgress();
        progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_MESSAGE, resourcesProvider);
        progress.setMessage(text);
        progress.setNegativeButton(LocaleController.getString(R.string.Cancel), (dialog, which) -> onCancel.run());
        progress.setOnCancelListener(dialog -> onCancel.run());
        progress.show();
    }

    private void hideProgress() {
        if (progress != null) {
            progress.setOnCancelListener(null);
            progress.dismiss();
            progress = null;
        }
    }

    // --- where ---

    private void chooseOwn(View view) {
        ItemOptions.makeOptions(this, view)
                .addChecked(watch.own == Watch.OWN_ALL, LocaleController.getString(R.string.FilterAllChats), () -> setOwn(Watch.OWN_ALL))
                .addChecked(watch.own == Watch.OWN_CHANNELS, LocaleController.getString(R.string.AiWatchOwnChannels), () -> setOwn(Watch.OWN_CHANNELS))
                .addChecked(watch.own == Watch.OWN_CHOSEN, LocaleController.getString(R.string.AiWatchOwnChosen), () -> chooseChats(LocaleController.getString(R.string.AiWatchOwn), watch.chats, () -> {
                    watch.topics.keySet().retainAll(watch.chats);
                    if (!watch.chats.isEmpty()) {
                        watch.own = Watch.OWN_CHOSEN;
                    } else if (watch.own == Watch.OWN_CHOSEN) {
                        watch.own = Watch.OWN_NONE;
                    }
                }))
                .addChecked(watch.own == Watch.OWN_NONE, LocaleController.getString(R.string.AiWatchOwnNone), () -> setOwn(Watch.OWN_NONE))
                .show();
    }

    private void setOwn(int own) {
        watch.own = own;
        watch.topics.clear();
        saveChats();
    }

    private void chooseChats(String title, LinkedHashSet<Long> chats, Runnable onChosen) {
        presentFragment(new ChatPickerActivity(title, chats, chosen -> {
            boolean same = chosen.equals(chats);
            int own = watch.own;
            chats.clear();
            chats.addAll(chosen);
            if (onChosen != null) {
                onChosen.run();
            }
            // it begins to look from now on, and nothing must be missed because of a look at the list
            if (onChosen != null && !same || own != watch.own) {
                saveChats();
            } else if (!same) {
                save();
            }
        }));
    }

    private void addChannel(String link) {
        var matcher = USERNAME.matcher(link.trim().replaceFirst("(?i)^(https?://)?(www\\.)?(t\\.me|telegram\\.me)/(s/)?", "@"));
        if (!matcher.find()) {
            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.AiWatchNoChannel)).show();
            return;
        }
        String username = matcher.group(1);
        getMessagesController().getUserNameResolver().resolve(username, peerId -> AndroidUtilities.runOnUIThread(() -> {
            var chat = peerId == null || peerId >= 0 ? null : getMessagesController().getChat(-peerId);
            if (!ChatObject.isChannel(chat)) {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.AiWatchNoChannel)).show();
                return;
            }
            if (!ChatObject.isNotInChat(chat)) {
                // it is among the own chats
                if (watch.own == Watch.OWN_NONE || watch.own == Watch.OWN_CHOSEN) {
                    watch.own = Watch.OWN_CHOSEN;
                    watch.chats.add(-chat.id);
                    saveChats();
                }
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, LocaleController.formatString(R.string.AiWatchJoined, chat.title)).show();
                return;
            }
            if (watch.findChannel(-chat.id) == null) {
                watch.channels.add(new Watch.Channel(chat.id, chat.access_hash, username, chat.title));
                saveChats();
            }
        }));
    }

    // --- how ---

    /** The service that reads the posts; null after a message that it is not ready. */
    private String getService() {
        var services = new LinkedHashSet<String>();
        for (var target : DailyDigest.getTargets()) {
            if (!target.isReady()) {
                BulletinFactory.of(this).createErrorBulletin(target.getNotReadyText()).show();
                return null;
            }
            services.add(target.getDestination());
            if (Decisions.isAllowed(target, 0)) {
                services.add(Decisions.getTitle(target));
            }
        }
        return TextUtils.join(", ", services);
    }

    private static String getSure(int percent) {
        return LocaleController.formatString(percent < 50 ? R.string.AiWatchSureLow : percent < 80 ? R.string.AiWatchSureMiddle : R.string.AiWatchSureHigh, percent);
    }

    /** Whether the fast decisions check the posts of some chats: not if a service would get what only a model on the phone reads. */
    private static boolean isDecided() {
        for (var target : DailyDigest.getTargets()) {
            if (Decisions.isAllowed(target, 0)) {
                return true;
            }
        }
        return false;
    }

    /** The posts leave the phone from now on, also those of a test. */
    private void confirmCheck() {
        String service = getService();
        if (service == null) {
            return;
        }
        // two types of chats can have the same model
        var message = new LinkedHashSet<String>();
        message.add(LocaleController.formatString(R.string.AiWatchConfirmCheck, service));
        for (var target : DailyDigest.getTargets()) {
            if (DailyDigest.getBackgroundTarget(target) == null) {
                message.add(LocaleController.formatString(R.string.AiWatchForeground, target.getDestination()));
            }
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(LocaleController.getString(R.string.AiWatchCheck))
                .setMessage(TextUtils.join("\n\n", message))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiDigestTurnOn), (dialog, which) -> {
                    watch.ai = true;
                    save();
                })
                .create());
    }

    /** @return false after a message about what is missing */
    private boolean isComplete() {
        int missing = !watch.hasRules() ? R.string.AiWatchEmpty : watch.own == Watch.OWN_NONE && watch.channels.isEmpty() ? R.string.AiWatchNowhere : 0;
        if (missing != 0) {
            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(missing)).show();
        }
        return missing == 0;
    }

    private void confirm() {
        if (!isComplete() || watch.ai && getService() == null) {
            return;
        }
        if (!watch.isInstant()) {
            turnOn();
            return;
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(Watcher.getTitle(watch))
                .setMessage(LocaleController.getString(R.string.AiWatchInstantAbout))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiDigestTurnOn), (dialog, which) -> turnOn())
                .create());
    }

    private void turnOn() {
        Watcher.turnOn(currentAccount, watch);
        update();
        if (Watcher.checkNotifications(this) && watch.isInstant() && !Watcher.isUnrestricted()) {
            Watcher.askUnrestricted(this);
        }
    }

    // --- the test ---

    private void startTest() {
        if (!isComplete()) {
            return;
        }
        test = new Watcher.Test(this, watch, new Watcher.TestCallback() {
            @Override
            public void onProgress(int chats, int total) {
                if (progress != null) {
                    progress.setMessage(chats < total ? LocaleController.formatString(R.string.AiWatchTesting, chats + 1, total) : LocaleController.getString(R.string.AiWatchTestingModel));
                }
            }

            @Override
            public void onDone() {
                hideProgress();
            }

            @Override
            public void onFailed() {
                hideProgress();
                BulletinFactory.of(NekoWatchSettingsActivity.this).createErrorBulletin(LocaleController.getString(R.string.AiWatchTestFailed)).show();
            }
        });
        showProgress(LocaleController.getString(R.string.Loading), test::stop);
        test.start();
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiWatch);
    }
}
