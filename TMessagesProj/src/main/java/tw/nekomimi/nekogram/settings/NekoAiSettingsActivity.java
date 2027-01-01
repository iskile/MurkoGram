package tw.nekomimi.nekogram.settings;

import android.text.InputType;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.LinkedHashSet;
import java.util.List;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.picker.ChatFolders;
import tw.nekomimi.nekogram.picker.ChatPickerActivity;
import tw.nekomimi.nekogram.summary.DailyDigest;
import tw.nekomimi.nekogram.summary.ExchangeRates;
import tw.nekomimi.nekogram.summary.GroupSearch;
import tw.nekomimi.nekogram.summary.MessageGroups;
import tw.nekomimi.nekogram.summary.SearchGroups;
import tw.nekomimi.nekogram.summary.SummaryPrompt;
import tw.nekomimi.nekogram.summary.Town;
import tw.nekomimi.nekogram.summary.Watcher;

/** What the AI features do. Who answers is chosen in {@link NekoAiModelsActivity}. */
public class NekoAiSettingsActivity extends BaseNekoSettingsActivity {

    private static final int[] VOLUMES = {R.string.AiSummaryVolumeSmall, R.string.AiSummaryVolumeMedium, R.string.AiSummaryVolumeLarge};

    private final int modelsRow = rowId++;
    private final int digestsRow = rowId++;
    private final int watchesRow = rowId++;
    private final int windowTabsRow = rowId++;

    private final int volumeRow = rowId++;
    private final int languageRow = rowId++;
    private final int instructionsRow = rowId++;
    private final int skipMutedRow = rowId++;
    private final int skipPostsRow = rowId++;
    private final int skipAdsRow = rowId++;
    private final int groupsRow = rowId++;
    private final int byTopicsRow = rowId++;
    private final int voicesRow = rowId++;
    private final int showButtonRow = rowId++;
    private final int askChannelsRow = rowId++;
    private final int searchLanguagesRow = rowId++;
    private final int webSearchRow = rowId++;
    private final int currencyRow = rowId++;
    private final int skipOwnRow = rowId++;
    private final int townRow = rowId++;
    private final int searchGroupsRow = rowId++;
    private final int chooseGroupsRow = rowId++;

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            // the first rows and the language are changed on screens of their own
            listView.adapter.update(false);
        }
    }

    private static String getCount(int count) {
        return count == 0 ? LocaleController.getString(R.string.AiListEmpty) : String.valueOf(count);
    }

    /** How many groups the search may read, "12+" while Telegram has not loaded all the chats. */
    private CharSequence getGroupsValue() {
        var allowed = NekoConfig.getAiSearchGroups(getUserConfig().getClientUserId());
        int count = 0;
        for (var dialog : new ArrayList<>(getMessagesController().getAllDialogs())) {
            count += dialog.id < 0 && GroupSearch.canRead(currentAccount, allowed, dialog.id, getMessagesController().getChat(-dialog.id)) ? 1 : 0;
        }
        return ChatFolders.isEverythingLoaded(currentAccount) ? getCount(count) : count == 0 ? "" : count + "+";
    }

    private void chooseGroups() {
        var controller = getMessagesController();
        long user = getUserConfig().getClientUserId();
        var allowed = NekoConfig.getAiSearchGroups(user);
        var town = new Town(NekoConfig.aiTown);
        // a group that is not in the list has not been left out by the user
        var offered = new LinkedHashSet<Long>();
        presentFragment(new ChatPickerActivity(LocaleController.getString(R.string.AiSearchGroupsChoose), Collections.emptyList(), marked -> {
            var open = new LinkedHashSet<Long>();
            for (long id : offered) {
                if (ChatObject.isPublic(controller.getChat(-id))) {
                    open.add(id);
                }
            }
            NekoConfig.setAiSearchGroups(user, SearchGroups.choose(allowed, marked, offered, open));
        }).setOffered(id -> id < 0 && GroupSearch.isGroup(controller.getChat(-id)), id -> {
            var chat = controller.getChat(-id);
            return chat != null && town.isIn(chat.title);
        }).setMarked(id -> {
            offered.add(id);
            return GroupSearch.canRead(currentAccount, allowed, id, controller.getChat(-id));
        }));
    }

    private static CharSequence getTownValue() {
        return TextUtils.isEmpty(NekoConfig.aiTown) ? LocaleController.getString(R.string.AiTownEmpty) : NekoConfig.aiTown;
    }

    private CharSequence getInstructionsValue() {
        var instructions = NekoConfig.aiSummaryInstructions;
        if (TextUtils.isEmpty(instructions)) {
            return LocaleController.getString(R.string.Default);
        }
        return instructions.length() > 24 ? instructions.substring(0, 24) + "…" : instructions;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(TextSettingsCellFactory.of(modelsRow, LocaleController.getString(R.string.AiModels), NekoAiModelsActivity.getProviderName(NekoConfig.aiProvider)).slug("aiModels"));
        items.add(TextSettingsCellFactory.of(digestsRow, LocaleController.getString(R.string.AiDigests), getCount(DailyDigest.getDigests(currentAccount).size())).slug("aiDigests"));
        items.add(TextSettingsCellFactory.of(watchesRow, LocaleController.getString(R.string.AiWatches), getCount(Watcher.getWatches(currentAccount).size())).slug("aiWatches"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiModelsAbout)));
        items.add(UItem.asCheck(windowTabsRow, LocaleController.getString(R.string.AiWindowTabs)).slug("aiWindowTabs").setChecked(NekoConfig.aiWindowTabs));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiWindowTabsAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiSummary)));
        items.add(TextSettingsCellFactory.of(volumeRow, LocaleController.getString(R.string.AiSummaryVolume), LocaleController.getString(VOLUMES[NekoConfig.aiSummaryVolume])).slug("aiSummaryVolume"));
        items.add(UItem.asCheck(groupsRow, LocaleController.getString(R.string.AiSummaryGroups), LocaleController.getString(R.string.AiSummaryGroupsAbout)).slug("aiSummaryGroups").setChecked(NekoConfig.aiSummaryGroups));
        items.add(TextSettingsCellFactory.of(languageRow, LocaleController.getString(R.string.AiSummaryLanguage), NekoLanguagesSelectActivity.getName(NekoConfig.aiSummaryLanguage)).slug("aiSummaryLanguage"));
        items.add(TextSettingsCellFactory.of(instructionsRow, LocaleController.getString(R.string.AiSummaryInstructions), getInstructionsValue()).slug("aiSummaryInstructions"));
        if (DailyDigest.canGoByTopics(DailyDigest.getTargets())) {
            items.add(UItem.asCheck(byTopicsRow, LocaleController.getString(R.string.AiSummaryByTopics), LocaleController.getString(R.string.AiSummaryByTopicsAbout)).slug("aiSummaryByTopics").setChecked(NekoConfig.aiSummaryByTopics));
        }
        items.add(UItem.asCheck(skipAdsRow, LocaleController.getString(R.string.AiSummarySkipAds), LocaleController.getString(R.string.AiSummarySkipAdsAbout)).slug("aiSummarySkipAds").setChecked(NekoConfig.aiSummarySkipAds));
        items.add(UItem.asCheck(skipOwnRow, LocaleController.getString(R.string.AiSummarySkipOwn), LocaleController.getString(R.string.AiSummarySkipOwnAbout)).slug("aiSummarySkipOwn").setChecked(NekoConfig.aiSummarySkipOwn));
        items.add(UItem.asCheck(skipMutedRow, LocaleController.getString(R.string.AiSummarySkipMuted), LocaleController.getString(R.string.AiSummarySkipMutedAbout)).slug("aiSummarySkipMuted").setChecked(NekoConfig.aiSummarySkipMuted));
        items.add(UItem.asCheck(skipPostsRow, LocaleController.getString(R.string.AiSummarySkipPosts), LocaleController.getString(R.string.AiSummarySkipPostsAbout)).slug("aiSummarySkipPosts").setChecked(NekoConfig.aiSummarySkipPosts));
        items.add(UItem.asCheck(voicesRow, LocaleController.getString(R.string.AiSummaryVoices)).slug("aiSummaryVoices").setChecked(NekoConfig.aiSummaryVoices));
        items.add(UItem.asCheck(showButtonRow, LocaleController.getString(R.string.AiSummaryButton)).slug("aiSummaryButton").setChecked(NekoConfig.aiSummaryButton));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiSummaryAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiSearchChannels)));
        items.add(TextSettingsCellFactory.of(searchLanguagesRow, LocaleController.getString(R.string.AiSearchLanguages), NekoLanguagesSelectActivity.getSearchNames(NekoConfig.aiSearchLanguages)).slug("aiSearchLanguages"));
        items.add(UItem.asCheck(askChannelsRow, LocaleController.getString(R.string.AiAskChannels)).slug("aiAskChannels").setChecked(NekoConfig.aiAskChannels));
        int volume = NekoConfig.aiSummaryVolume;
        int groups = NekoConfig.aiSummaryGroups ? MessageGroups.MAX : 1;
        items.add(UItem.asShadow(LocaleController.formatString(R.string.AiAskChannelsAbout, SummaryPrompt.VOLUME_POSTS[volume] * groups, SummaryPrompt.VOLUME_DIGEST_POSTS[volume] * groups, SummaryPrompt.VOLUME_POSTS_ABOUT[volume])));

        items.add(UItem.asCheck(searchGroupsRow, LocaleController.getString(R.string.AiSearchGroups)).slug("aiSearchGroups").setChecked(NekoConfig.aiSearchGroups));
        if (NekoConfig.aiSearchGroups) {
            items.add(TextSettingsCellFactory.of(chooseGroupsRow, LocaleController.getString(R.string.AiSearchGroupsChoose), getGroupsValue()).slug("aiSearchGroupsChoose"));
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiSearchGroupsAbout)));

        items.add(TextSettingsCellFactory.of(townRow, LocaleController.getString(R.string.AiTown), getTownValue()).slug("aiTown"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiTownAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiAskMessage)));
        items.add(UItem.asCheck(webSearchRow, LocaleController.getString(R.string.AiWebSearch)).slug("aiWebSearch").setChecked(NekoConfig.aiWebSearch));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiWebSearchAbout)));
        items.add(TextSettingsCellFactory.of(currencyRow, LocaleController.getString(R.string.AiCurrency), getCurrency(NekoConfig.aiCurrency)).slug("aiCurrency"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiCurrencyAbout)));
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        var id = item.id;
        if (id == modelsRow) {
            presentFragment(new NekoAiModelsActivity());
        } else if (id == digestsRow) {
            presentFragment(new NekoAiListActivity(NekoAiListActivity.TYPE_DIGESTS));
        } else if (id == watchesRow) {
            presentFragment(new NekoAiListActivity(NekoAiListActivity.TYPE_WATCHES));
        } else if (id == volumeRow) {
            var names = new ArrayList<String>();
            for (int i = 0; i < VOLUMES.length; i++) {
                names.add(LocaleController.formatString(R.string.AiSummaryVolumeChars, LocaleController.getString(VOLUMES[i]), SummaryPrompt.VOLUME_CHARS[i] / 1000));
            }
            showPopup(names, NekoConfig.aiSummaryVolume, item, view, i -> {
                NekoConfig.setAiSummaryVolume(i);
                item.textValue = LocaleController.getString(VOLUMES[i]);
                listView.adapter.notifyItemChanged(position, PARTIAL);
                // the numbers of posts are told below
                listView.adapter.update(true);
            });
        } else if (id == languageRow) {
            presentFragment(new NekoLanguagesSelectActivity(NekoLanguagesSelectActivity.TYPE_SUMMARY));
        } else if (id == instructionsRow) {
            showInput(LocaleController.getString(R.string.AiSummaryInstructions), NekoConfig.aiSummaryInstructions, LocaleController.getString(R.string.AiSummaryInstructionsHint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true, null, value -> {
                NekoConfig.setAiSummaryInstructions(value);
                item.textValue = getInstructionsValue();
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        } else if (id == skipMutedRow) {
            NekoConfig.toggleAiSummarySkipMuted();
            // the row is bound from the item again when it scrolls back into view
            item.checked = NekoConfig.aiSummarySkipMuted;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummarySkipMuted);
            }
        } else if (id == windowTabsRow) {
            NekoConfig.toggleAiWindowTabs();
            item.checked = NekoConfig.aiWindowTabs;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiWindowTabs);
            }
        } else if (id == skipAdsRow) {
            NekoConfig.toggleAiSummarySkipAds();
            item.checked = NekoConfig.aiSummarySkipAds;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummarySkipAds);
            }
        } else if (id == skipOwnRow) {
            NekoConfig.toggleAiSummarySkipOwn();
            item.checked = NekoConfig.aiSummarySkipOwn;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummarySkipOwn);
            }
        } else if (id == searchGroupsRow) {
            NekoConfig.toggleAiSearchGroups();
            item.checked = NekoConfig.aiSearchGroups;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSearchGroups);
            }
            listView.adapter.update(true);
        } else if (id == chooseGroupsRow) {
            chooseGroups();
        } else if (id == townRow) {
            showInput(LocaleController.getString(R.string.AiTown), NekoConfig.aiTown, LocaleController.getString(R.string.AiTownHint), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false, null, value -> {
                NekoConfig.setAiTown(value);
                item.textValue = getTownValue();
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        } else if (id == groupsRow) {
            NekoConfig.toggleAiSummaryGroups();
            item.checked = NekoConfig.aiSummaryGroups;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummaryGroups);
            }
            // the numbers of posts are told below
            listView.adapter.update(true);
        } else if (id == byTopicsRow) {
            NekoConfig.toggleAiSummaryByTopics();
            item.checked = NekoConfig.aiSummaryByTopics;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummaryByTopics);
            }
        } else if (id == skipPostsRow) {
            NekoConfig.toggleAiSummarySkipPosts();
            item.checked = NekoConfig.aiSummarySkipPosts;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummarySkipPosts);
            }
        } else if (id == voicesRow) {
            NekoConfig.toggleAiSummaryVoices();
            item.checked = NekoConfig.aiSummaryVoices;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummaryVoices);
            }
        } else if (id == showButtonRow) {
            NekoConfig.toggleAiSummaryButton();
            item.checked = NekoConfig.aiSummaryButton;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummaryButton);
            }
        } else if (id == currencyRow) {
            var codes = new ArrayList<>(List.of(""));
            codes.addAll(ExchangeRates.getChoice());
            var names = new ArrayList<String>();
            for (var code : codes) {
                names.add(getCurrency(code));
            }
            showPopup(names, codes.indexOf(NekoConfig.aiCurrency), item, view, i -> {
                NekoConfig.setAiCurrency(codes.get(i));
                item.textValue = names.get(i);
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        } else if (id == searchLanguagesRow) {
            presentFragment(new NekoLanguagesSelectActivity(NekoLanguagesSelectActivity.TYPE_SEARCH));
        } else if (id == askChannelsRow) {
            NekoConfig.toggleAiAskChannels();
            item.checked = NekoConfig.aiAskChannels;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiAskChannels);
            }
        } else if (id == webSearchRow) {
            NekoConfig.setAiWebSearch(!NekoConfig.aiWebSearch);
            item.checked = NekoConfig.aiWebSearch;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiWebSearch);
            }
        }
    }

    private static String getCurrency(String code) {
        if (code.isEmpty()) {
            return LocaleController.getString(R.string.AiCurrencyOff);
        }
        return Currency.getInstance(code).getDisplayName(LocaleController.getInstance().getCurrentLocale()) + " (" + code + ")";
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiSettings);
    }
}
