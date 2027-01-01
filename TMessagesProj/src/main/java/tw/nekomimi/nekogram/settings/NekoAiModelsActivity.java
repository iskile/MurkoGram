package tw.nekomimi.nekogram.settings;

import android.text.InputType;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.summary.AiClient;
import tw.nekomimi.nekogram.summary.AiCoreClient;
import tw.nekomimi.nekogram.summary.AiCoreModel;
import tw.nekomimi.nekogram.summary.AiDeviceModel;
import tw.nekomimi.nekogram.summary.AiEffort;
import tw.nekomimi.nekogram.summary.AiModelStore;
import tw.nekomimi.nekogram.summary.AiProtocol;
import tw.nekomimi.nekogram.summary.ChatGptClient;
import tw.nekomimi.nekogram.summary.ChatGptProtocol;
import tw.nekomimi.nekogram.summary.DecisionProtocol;
import tw.nekomimi.nekogram.summary.Decisions;

/** Who answers: the providers, their models and keys, and the files of the models on the phone. */
public class NekoAiModelsActivity extends BaseNekoSettingsActivity {

    private static final int MIN_CONTEXT = 2048;
    private static final int MAX_CONTEXT = 10000000;

    private static final int[] PROVIDERS = {NekoConfig.AI_PROVIDER_OPENAI, NekoConfig.AI_PROVIDER_ANTHROPIC, NekoConfig.AI_PROVIDER_GEMINI, NekoConfig.AI_PROVIDER_CHATGPT, NekoConfig.AI_PROVIDER_OPENROUTER, NekoConfig.AI_PROVIDER_DEVICE, NekoConfig.AI_PROVIDER_AICORE};
    private static final int[] DECISIONS = {NekoConfig.AI_DECISIONS_OFF, NekoConfig.AI_DECISIONS_DEVICE, NekoConfig.AI_DECISIONS_JEV, NekoConfig.AI_DECISIONS_GEMINI, NekoConfig.AI_DECISIONS_OPENAI, NekoConfig.AI_DECISIONS_OPENROUTER};
    private static final int[] CHATS = {NekoConfig.AI_CHATS_PRIVATE, NekoConfig.AI_CHATS_GROUPS, NekoConfig.AI_CHATS_CHANNELS, NekoConfig.AI_CHATS_TRANSLATION};

    private final int providerRow = rowId++;
    private final int helpEffortRow = rowId++;
    private final int jevKeyRow = rowId++;
    private final int routerDecisionsRow = rowId++;
    private final int routerPrivateRow = rowId++;
    private final int decisionsTestRow = rowId++;
    private final int baseUrlRow = rowId++;
    private final int contextRow = rowId++;
    private final int gpuRow = rowId++;
    private final int accountRow = rowId++;
    private final int usageRow = rowId++;
    // by provider
    private final int apiKeyRows = nextRows(PROVIDERS.length);
    private final int modelRows = nextRows(PROVIDERS.length);
    // by type of chats
    private final int chatsProviderRows = nextRows(CHATS.length);
    private final int chatsModelRows = nextRows(CHATS.length);
    private final int chatsEffortRows = nextRows(CHATS.length);
    private final int chatsDecisionsRows = nextRows(CHATS.length);
    // by on-device model
    private final int fileRows = nextRows(AiDeviceModel.values().length);
    // by variant of the AICore model
    private final int coreRows = nextRows(AiCoreModel.values().length);

    private final int voiceModelRow = rowId++;

    private final Runnable downloadListener = () -> {
        if (listView != null) {
            listView.adapter.update(true);
        }
    };

    private final Runnable accountListener = () -> {
        downloadListener.run();
        showSignInResult();
    };

    private int nextRows(int count) {
        int first = rowId;
        rowId += count;
        return first;
    }

    private static boolean isRow(int id, int first, int count) {
        return id >= first && id < first + count;
    }

    @Override
    public boolean onFragmentCreate() {
        AiModelStore.addListener(downloadListener);
        AiCoreClient.addListener(downloadListener);
        ChatGptClient.addListener(accountListener);
        return super.onFragmentCreate();
    }

    @Override
    public void onResume() {
        super.onResume();
        // the model could be downloaded or removed in the meantime, also by another app
        refreshCoreModels();
        ChatGptClient.refreshModels();
        if (listView != null) {
            listView.adapter.update(false);
        }
        showSignInResult();
    }

    /** The user can still be in the browser, or on another screen. */
    private void showSignInResult() {
        if (isPaused || getParentActivity() == null) {
            return;
        }
        var result = ChatGptClient.takeResult();
        if (result == null) {
            return;
        }
        if (result.error != null) {
            BulletinFactory.of(this).createErrorBulletin(result.error).show();
        } else if (!result.isFirst) {
            BulletinFactory.of(this).createSuccessBulletin(LocaleController.getString(R.string.ChatGptWelcome)).show();
        } else {
            showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(LocaleController.getString(R.string.ChatGptWelcome))
                    .setMessage(LocaleController.getString(R.string.ChatGptWelcomeInfo))
                    .setNegativeButton(LocaleController.getString(R.string.ChatGptUsage), (dialog, which) -> openUsage())
                    .setPositiveButton(LocaleController.getString(R.string.OK), null)
                    .create());
        }
    }

    private void openUsage() {
        Browser.openUrlInSystemBrowser(getParentActivity(), ChatGptProtocol.USAGE_URL);
    }

    private static void refreshCoreModels() {
        if (getUsedCoreModels().isEmpty()) {
            return;
        }
        // all of them: the list of models shows which ones the phone has
        for (var model : AiCoreModel.values()) {
            AiCoreClient.refresh(model);
        }
    }

    @Override
    public void onFragmentDestroy() {
        AiModelStore.removeListener(downloadListener);
        AiCoreClient.removeListener(downloadListener);
        ChatGptClient.removeListener(accountListener);
        super.onFragmentDestroy();
    }

    private static CharSequence getChatsName(int chats) {
        return LocaleController.getString(switch (chats) {
            case NekoConfig.AI_CHATS_PRIVATE -> R.string.AiChatsPrivate;
            case NekoConfig.AI_CHATS_GROUPS -> R.string.AiChatsGroups;
            case NekoConfig.AI_CHATS_TRANSLATION -> R.string.AiChatsTranslation;
            default -> R.string.AiChatsChannels;
        });
    }

    private static CharSequence getModelName(int provider, String model) {
        return switch (provider) {
            case NekoConfig.AI_PROVIDER_DEVICE -> AiDeviceModel.byId(model).title;
            case NekoConfig.AI_PROVIDER_AICORE -> AiCoreClient.resolve(AiCoreModel.byId(model)).title;
            case NekoConfig.AI_PROVIDER_CHATGPT -> ChatGptClient.getModelTitle(ChatGptClient.resolveModel(model));
            default -> model;
        };
    }

    private static String getChatsModel(int chats) {
        var model = NekoConfig.aiChatsModel[chats];
        return model.isEmpty() ? NekoConfig.getAiModel(NekoConfig.aiChatsProvider[chats]) : model;
    }

    /** The main provider and the ones chosen for a type of chats: only these need a key. */
    private static LinkedHashSet<Integer> getUsedProviders() {
        var used = new LinkedHashSet<Integer>();
        used.add(NekoConfig.aiProvider);
        for (int provider : NekoConfig.aiChatsProvider) {
            if (provider != NekoConfig.AI_PROVIDER_SAME) {
                used.add(provider);
            }
        }
        // the services that write down voice messages, see NekoChatSettingsActivity
        if (NekoConfig.transcribeProvider == NekoConfig.TRANSCRIBE_OPENAI) {
            used.add(NekoConfig.AI_PROVIDER_OPENAI);
        } else if (NekoConfig.transcribeProvider == NekoConfig.TRANSCRIBE_GEMINI) {
            used.add(NekoConfig.AI_PROVIDER_GEMINI);
        }
        for (int decisions : getUsedDecisions()) {
            switch (decisions) {
                case NekoConfig.AI_DECISIONS_DEVICE -> used.add(NekoConfig.AI_PROVIDER_DEVICE);
                case NekoConfig.AI_DECISIONS_GEMINI -> used.add(NekoConfig.AI_PROVIDER_GEMINI);
                case NekoConfig.AI_DECISIONS_OPENAI -> used.add(NekoConfig.AI_PROVIDER_OPENAI);
                case NekoConfig.AI_DECISIONS_OPENROUTER -> used.add(NekoConfig.AI_PROVIDER_OPENROUTER);
            }
        }
        return used;
    }

    /** The ones chosen for a type of chats, without "off". */
    private static LinkedHashSet<Integer> getUsedDecisions() {
        var used = new LinkedHashSet<Integer>();
        for (int decisions : NekoConfig.aiChatsDecisions) {
            if (decisions != NekoConfig.AI_DECISIONS_OFF) {
                used.add(decisions);
            }
        }
        return used;
    }

    private static LinkedHashSet<AiDeviceModel> getUsedDeviceModels() {
        var used = new LinkedHashSet<AiDeviceModel>();
        for (int chats : CHATS) {
            var target = AiClient.getTarget(chats);
            if (target.provider == NekoConfig.AI_PROVIDER_DEVICE) {
                used.add(AiDeviceModel.byId(target.model));
            }
        }
        if (NekoConfig.aiProvider == NekoConfig.AI_PROVIDER_DEVICE || getUsedDecisions().contains(NekoConfig.AI_DECISIONS_DEVICE)) {
            used.add(AiDeviceModel.byId(NekoConfig.aiDeviceModel));
        }
        return used;
    }

    private static LinkedHashSet<AiCoreModel> getUsedCoreModels() {
        var used = new LinkedHashSet<AiCoreModel>();
        for (int chats : CHATS) {
            var target = AiClient.getTarget(chats);
            if (target.provider == NekoConfig.AI_PROVIDER_AICORE) {
                used.add(AiCoreClient.resolve(AiCoreModel.byId(target.model)));
            }
        }
        if (NekoConfig.aiProvider == NekoConfig.AI_PROVIDER_AICORE) {
            used.add(AiCoreClient.resolve(AiCoreModel.byId(NekoConfig.aiCoreModel)));
        }
        return used;
    }

    private static CharSequence getCoreValue(AiCoreModel model, boolean withName) {
        var state = AiCoreClient.getState(model);
        return switch (state.status) {
            case CHECKING -> LocaleController.getString(R.string.AiCoreChecking);
            case UNAVAILABLE -> LocaleController.getString(R.string.AiCoreNotOnPhone);
            case DOWNLOADABLE -> LocaleController.getString(R.string.AiCoreDownload);
            case DOWNLOADING -> state.percent < 0 ? LocaleController.getString(R.string.AiCoreDownloading) : LocaleController.formatString(R.string.AiDeviceDownloading, state.percent);
            case READY -> state.name.isEmpty() || !withName ? LocaleController.getString(R.string.AiCoreReady) : LocaleController.formatString(R.string.AiDeviceReady, state.name);
        };
    }

    private CharSequence getFileValue(AiDeviceModel model) {
        var download = AiModelStore.getDownload();
        if (download != null && download.model == model) {
            return download.verifying ? LocaleController.getString(R.string.AiDeviceVerifying) : LocaleController.formatString(R.string.AiDeviceDownloading, download.getPercent());
        }
        if (AiModelStore.isReady(model)) {
            return LocaleController.formatString(R.string.AiDeviceReady, AndroidUtilities.formatFileSize(AiModelStore.usedSpace(model)));
        }
        long used = AiModelStore.usedSpace(model);
        if (used > 0) {
            return LocaleController.formatString(R.string.AiDevicePaused, (int) (Math.min(used, model.size) * 100 / model.size));
        }
        return LocaleController.formatString(R.string.AiDeviceDownload, AndroidUtilities.formatFileSize(model.size));
    }

    static CharSequence getProviderName(int provider) {
        return switch (provider) {
            case NekoConfig.AI_PROVIDER_SAME -> LocaleController.getString(R.string.AiChatsSame);
            case NekoConfig.AI_PROVIDER_DEVICE -> LocaleController.getString(R.string.AiProviderDevice);
            case NekoConfig.AI_PROVIDER_AICORE -> "Gemini Nano (AICore)";
            case NekoConfig.AI_PROVIDER_CHATGPT -> LocaleController.getString(R.string.ChatGptProvider);
            case NekoConfig.AI_PROVIDER_ANTHROPIC -> "Claude (Anthropic)";
            case NekoConfig.AI_PROVIDER_GEMINI -> "Gemini (Google)";
            case NekoConfig.AI_PROVIDER_OPENROUTER -> "OpenRouter";
            default -> LocaleController.getString(R.string.AiProviderOpenAiCompatible);
        };
    }

    private static CharSequence getDecisionsName(int decisions) {
        return switch (decisions) {
            case NekoConfig.AI_DECISIONS_DEVICE -> LocaleController.getString(R.string.AiProviderDevice);
            case NekoConfig.AI_DECISIONS_JEV -> DecisionProtocol.Service.JEV.title;
            case NekoConfig.AI_DECISIONS_GEMINI -> DecisionProtocol.Service.GEMINI.title;
            case NekoConfig.AI_DECISIONS_OPENAI -> DecisionProtocol.Service.OPENAI.title;
            case NekoConfig.AI_DECISIONS_OPENROUTER -> DecisionProtocol.Service.OPENROUTER.title;
            default -> LocaleController.getString(R.string.AiDecisionsOff);
        };
    }

    private static String getEffortName(int effort) {
        return LocaleController.getString(switch (AiEffort.byId(effort)) {
            case MINIMAL -> R.string.AiEffortMinimal;
            case LOW -> R.string.AiEffortLow;
            case MEDIUM -> R.string.AiEffortMedium;
            case HIGH -> R.string.AiEffortHigh;
            default -> R.string.AiEffortDefault;
        });
    }

    private void fillChatsItems(ArrayList<UItem> items, int chats) {
        boolean isTranslation = chats == NekoConfig.AI_CHATS_TRANSLATION;
        int provider = NekoConfig.aiChatsProvider[chats];
        var target = AiClient.getTarget(chats);
        items.add(UItem.asHeader(getChatsName(chats)));
        items.add(TextSettingsCellFactory.of(chatsProviderRows + chats, LocaleController.getString(R.string.AiChatsMainModel), getProviderName(provider)).slug("aiChatsProvider" + chats));
        if (provider != NekoConfig.AI_PROVIDER_SAME) {
            items.add(TextSettingsCellFactory.of(chatsModelRows + chats, LocaleController.getString(R.string.AiModel), getModelName(provider, getChatsModel(chats))).slug("aiChatsModel" + chats));
        }
        // a model on the phone does not think
        if (!target.isDevice) {
            items.add(TextSettingsCellFactory.of(chatsEffortRows + chats, LocaleController.getString(R.string.AiEffort), getEffortName(NekoConfig.aiChatsEffort[chats])).slug("aiChatsEffort" + chats));
        }
        if (isTranslation) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.AiChatsTranslationAbout)));
            return;
        }
        int decisions = NekoConfig.aiChatsDecisions[chats];
        items.add(TextSettingsCellFactory.of(chatsDecisionsRows + chats, LocaleController.getString(R.string.AiDecisions), getDecisionsName(decisions)).slug("aiChatsDecisions" + chats));
        var missing = Decisions.getNotReadyText(decisions);
        boolean leaves = decisions != NekoConfig.AI_DECISIONS_OFF && decisions != NekoConfig.AI_DECISIONS_DEVICE && target.getStaysHome();
        items.add(UItem.asShadow(missing != null ? missing : leaves ? LocaleController.formatString(R.string.AiDecisionsLeave, Decisions.getTitle(decisions)) : null));
    }

    private void fillDecisionItems(ArrayList<UItem> items) {
        var used = getUsedDecisions();
        items.add(UItem.asHeader(LocaleController.getString(R.string.AiDecisions)));
        if (used.contains(NekoConfig.AI_DECISIONS_JEV)) {
            items.add(TextSettingsCellFactory.of(jevKeyRow, LocaleController.formatString(R.string.AiApiKeyOf, DecisionProtocol.Service.JEV.title), getApiKeyValue(NekoConfig.aiJevKey)).slug("aiJevKey"));
        }
        if (!used.isEmpty()) {
            items.add(TextSettingsCellFactory.of(decisionsTestRow, LocaleController.getString(R.string.AiDecisionsTest), "").slug("aiDecisionsTest"));
        }
        var about = LocaleController.getString(R.string.AiDecisionsAbout);
        items.add(UItem.asShadow(used.contains(NekoConfig.AI_DECISIONS_GEMINI) ? about + "\n\n" + LocaleController.getString(R.string.AiDecisionsGeminiFree) : about));
    }

    private static CharSequence getApiKeyValue(int provider) {
        return getApiKeyValue(NekoConfig.getAiApiKey(provider));
    }

    private static CharSequence getApiKeyValue(String key) {
        if (TextUtils.isEmpty(key)) {
            return LocaleController.getString(R.string.AiApiKeyNotSet);
        }
        // never show the whole key on screen
        return "••••" + (key.length() > 8 ? key.substring(key.length() - 4) : "");
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader(LocaleController.getString(R.string.AiChatsAll)));
        items.add(TextSettingsCellFactory.of(providerRow, LocaleController.getString(R.string.AiProvider), getProviderName(NekoConfig.aiProvider)).slug("aiProvider"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiChatsAbout)));
        for (int chats : CHATS) {
            fillChatsItems(items, chats);
        }
        items.add(UItem.asHeader(LocaleController.getString(R.string.AiEffortHelp)));
        items.add(TextSettingsCellFactory.of(helpEffortRow, LocaleController.getString(R.string.AiEffort), getEffortName(NekoConfig.aiHelpEffort)).slug("aiEffortHelp"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiEffortHelpAbout)));

        for (int provider : getUsedProviders()) {
            items.add(UItem.asHeader(getProviderName(provider)));
            if (provider == NekoConfig.AI_PROVIDER_DEVICE) {
                fillDeviceItems(items);
                continue;
            }
            if (provider == NekoConfig.AI_PROVIDER_AICORE) {
                fillCoreItems(items);
                continue;
            }
            if (provider == NekoConfig.AI_PROVIDER_CHATGPT) {
                fillChatGptItems(items);
                continue;
            }
            if (provider == NekoConfig.AI_PROVIDER_OPENAI) {
                items.add(TextSettingsCellFactory.of(baseUrlRow, LocaleController.getString(R.string.AiBaseUrl), NekoConfig.aiOpenAiBaseUrl).slug("aiBaseUrl"));
            }
            items.add(TextSettingsCellFactory.of(apiKeyRows + provider, LocaleController.getString(R.string.AiApiKey), getApiKeyValue(provider)).slug("aiApiKey" + provider));
            items.add(TextSettingsCellFactory.of(modelRows + provider, LocaleController.getString(R.string.AiModel), NekoConfig.getAiModel(provider)).slug("aiModel" + provider));
            if (provider == NekoConfig.AI_PROVIDER_OPENAI) {
                items.add(TextSettingsCellFactory.of(contextRow, LocaleController.getString(R.string.AiContext), getContextValue()).slug("aiContext"));
                if (NekoConfig.transcribeProvider == NekoConfig.TRANSCRIBE_OPENAI) {
                    items.add(TextSettingsCellFactory.of(voiceModelRow, LocaleController.getString(R.string.AiVoiceModel), NekoConfig.aiOpenAiVoiceModel).slug("aiVoiceModel"));
                }
            }
            if (provider == NekoConfig.AI_PROVIDER_OPENROUTER) {
                if (getUsedDecisions().contains(NekoConfig.AI_DECISIONS_OPENROUTER)) {
                    items.add(TextSettingsCellFactory.of(routerDecisionsRow, LocaleController.getString(R.string.AiRouterDecisionModel), NekoConfig.aiRouterDecisionModel).slug("aiRouterDecisionModel"));
                }
                items.add(UItem.asCheck(routerPrivateRow, LocaleController.getString(R.string.AiRouterPrivate)).slug("aiRouterPrivate").setChecked(NekoConfig.aiRouterPrivate));
            }
            items.add(UItem.asShadow(LocaleController.getString(switch (provider) {
                case NekoConfig.AI_PROVIDER_OPENAI -> R.string.AiProviderAboutOpenAi;
                case NekoConfig.AI_PROVIDER_OPENROUTER -> R.string.AiProviderAboutOpenRouter;
                default -> R.string.AiProviderAbout;
            })));
        }

        fillDecisionItems(items);
    }

    private void fillDeviceItems(ArrayList<UItem> items) {
        if (!AiModelStore.isSupported()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.AiDeviceUnsupported)));
            return;
        }
        items.add(TextSettingsCellFactory.of(modelRows + NekoConfig.AI_PROVIDER_DEVICE, LocaleController.getString(R.string.AiModel), getModelName(NekoConfig.AI_PROVIDER_DEVICE, NekoConfig.aiDeviceModel)).slug("aiModel" + NekoConfig.AI_PROVIDER_DEVICE));
        var used = getUsedDeviceModels();
        for (var model : AiDeviceModel.values()) {
            // a model that is not chosen any more is shown while it takes space
            if (used.contains(model) || AiModelStore.usedSpace(model) > 0) {
                items.add(TextSettingsCellFactory.of(fileRows + model.ordinal(), model.title, getFileValue(model)).slug("aiFile" + model.ordinal()));
            }
        }
        items.add(UItem.asCheck(gpuRow, LocaleController.getString(R.string.AiDeviceGpu)).slug("aiDeviceGpu").setChecked(NekoConfig.aiDeviceGpu));
        var about = LocaleController.getString(R.string.AiDeviceAbout);
        var error = AiModelStore.getError();
        items.add(UItem.asShadow(error == null ? about : LocaleController.formatString(R.string.AiDeviceDownloadFailed, error) + "\n\n" + about));
    }

    private void fillCoreItems(ArrayList<UItem> items) {
        if (!AiCoreClient.isInstalled()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.AiCoreMissing)));
            return;
        }
        items.add(TextSettingsCellFactory.of(modelRows + NekoConfig.AI_PROVIDER_AICORE, LocaleController.getString(R.string.AiModel), getModelName(NekoConfig.AI_PROVIDER_AICORE, NekoConfig.aiCoreModel)).slug("aiModel" + NekoConfig.AI_PROVIDER_AICORE));
        var about = new StringBuilder();
        for (var model : AiCoreModel.values()) {
            var real = AiCoreClient.resolve(model);
            if (real != model) {
                about.append(LocaleController.formatString(R.string.AiCoreOnlyFast, model.title, real.title)).append("\n\n");
            }
        }
        var used = getUsedCoreModels();
        // the only one is named in the row above
        boolean single = used.size() == 1 && used.contains(AiCoreClient.resolve(AiCoreModel.byId(NekoConfig.aiCoreModel)));
        for (var model : used) {
            items.add(TextSettingsCellFactory.of(coreRows + model.ordinal(), single ? LocaleController.getString(R.string.AiCoreState) : model.title, getCoreValue(model, single)).slug("aiCore" + model.ordinal()));
            var error = AiCoreClient.getState(model).error;
            if (error != null) {
                about.append(error).append("\n\n");
            }
        }
        items.add(UItem.asShadow(about.append(LocaleController.getString(R.string.AiCoreAbout))));
    }

    private void fillChatGptItems(ArrayList<UItem> items) {
        var status = ChatGptClient.getStatus();
        String name = LocaleController.getString(status == ChatGptClient.Status.SIGNED_OUT ? R.string.ChatGptContinue : R.string.ChatGptAccount);
        String value = switch (status) {
            case SIGNED_OUT -> "";
            case SIGNED_IN -> ChatGptClient.getEmail();
            case BROWSER -> LocaleController.getString(R.string.ChatGptInBrowser);
            case CHECKING -> LocaleController.getString(R.string.AiCoreChecking);
        };
        items.add(TextSettingsCellFactory.of(accountRow, name, value).slug("aiChatGptAccount"));
        if (status == ChatGptClient.Status.SIGNED_IN) {
            items.add(TextSettingsCellFactory.of(modelRows + NekoConfig.AI_PROVIDER_CHATGPT, LocaleController.getString(R.string.AiModel), getModelName(NekoConfig.AI_PROVIDER_CHATGPT, NekoConfig.aiChatGptModel)).slug("aiModel" + NekoConfig.AI_PROVIDER_CHATGPT));
            items.add(TextSettingsCellFactory.of(usageRow, LocaleController.getString(R.string.ChatGptUsage), "").slug("aiChatGptUsage"));
        }
        items.add(UItem.asShadow(LocaleController.getString(R.string.ChatGptAbout)));
    }

    private void onAccountClick(View view) {
        var status = ChatGptClient.getStatus();
        if (status == ChatGptClient.Status.CHECKING) {
            return;
        }
        var known = ChatGptClient.getKnownAccounts();
        if (status == ChatGptClient.Status.SIGNED_OUT && known.isEmpty()) {
            ChatGptClient.signIn(getParentActivity(), null);
            return;
        }
        var options = ItemOptions.makeOptions(this, view);
        switch (status) {
            case SIGNED_OUT -> {
                for (var account : known) {
                    options.add(R.drawable.msg_openin, LocaleController.formatString(R.string.ChatGptSignInAs, account.email.isEmpty() ? "ChatGPT" : account.email), () -> ChatGptClient.signIn(getParentActivity(), account));
                }
                options.add(R.drawable.msg_contact_add, LocaleController.getString(R.string.ChatGptOther), () -> ChatGptClient.signIn(getParentActivity(), null));
            }
            case BROWSER -> {
                options.add(R.drawable.msg_openin, LocaleController.getString(R.string.ChatGptAgain), () -> ChatGptClient.repeatSignIn(getParentActivity()));
                options.add(R.drawable.msg_cancel, LocaleController.getString(R.string.Cancel), ChatGptClient::cancelSignIn);
            }
            default -> {
                if (ChatGptClient.getNeedsConsent()) {
                    options.add(R.drawable.msg_openin, LocaleController.getString(R.string.ChatGptAllowPlan), () -> ChatGptClient.signIn(getParentActivity(), known.get(0)));
                }
                options.add(R.drawable.msg_leave, LocaleController.getString(R.string.ChatGptSignOut), true, ChatGptClient::signOut);
            }
        }
        options.show();
    }

    private void onCoreClick(AiCoreModel model) {
        var status = AiCoreClient.getState(model).status;
        if (status != AiCoreClient.Status.DOWNLOADABLE) {
            AiCoreClient.refresh(model);
            return;
        }
        var message = new StringBuilder(LocaleController.getString(R.string.AiCoreDownloadConfirm));
        if (!ApplicationLoader.isConnectedToWiFi()) {
            message.append("\n\n").append(LocaleController.getString(R.string.AiDeviceNoWifi));
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(model.title)
                .setMessage(message)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiDeviceDownloadStart), (dialog, which) -> AiCoreClient.download(model))
                .create());
    }

    private void showProviders(UItem item, View view, int current, boolean same, IntConsumer listener) {
        var names = new ArrayList<CharSequence>();
        var types = new ArrayList<Integer>();
        if (same) {
            names.add(getProviderName(NekoConfig.AI_PROVIDER_SAME));
            types.add(NekoConfig.AI_PROVIDER_SAME);
        }
        for (int provider : PROVIDERS) {
            names.add(getProviderName(provider));
            types.add(provider);
        }
        showPopup(names, types.indexOf(current), item, view, i -> {
            listener.accept(types.get(i));
            refreshCoreModels();
            // the sections of the providers depend on the choice
            listView.adapter.update(true);
        });
    }

    private void showEfforts(UItem item, View view, int current, IntConsumer listener) {
        var names = new ArrayList<CharSequence>();
        for (var effort : AiEffort.values()) {
            names.add(getEffortName(effort.id));
        }
        showPopup(names, AiEffort.byId(current).ordinal(), item, view, i -> {
            listener.accept(AiEffort.values()[i].id);
            listView.adapter.update(true);
        });
    }

    private void showDecisions(UItem item, View view, int chats) {
        var names = new ArrayList<CharSequence>();
        int current = 0;
        for (int i = 0; i < DECISIONS.length; i++) {
            names.add(getDecisionsName(DECISIONS[i]));
            current = DECISIONS[i] == NekoConfig.aiChatsDecisions[chats] ? i : current;
        }
        showPopup(names, current, item, view, i -> {
            NekoConfig.setAiChatsDecisions(chats, DECISIONS[i]);
            // the sections of the providers depend on the choice
            listView.adapter.update(true);
        });
    }

    private void testDecisions(View view) {
        var used = new ArrayList<>(getUsedDecisions());
        if (used.size() == 1) {
            presentFragment(new NekoDecisionsTestActivity(used.get(0)));
            return;
        }
        var options = ItemOptions.makeOptions(this, view);
        for (int decisions : used) {
            options.add(R.drawable.msg_bot, getDecisionsName(decisions), () -> presentFragment(new NekoDecisionsTestActivity(decisions)));
        }
        options.show();
    }

    private void showModels(UItem item, View view, int provider, String current, Consumer<String> listener) {
        Consumer<String> save = value -> {
            listener.accept(value);
            refreshCoreModels();
            listView.adapter.update(true);
        };
        if (provider == NekoConfig.AI_PROVIDER_AICORE) {
            var models = new ArrayList<AiCoreModel>();
            var names = new ArrayList<CharSequence>();
            for (var model : AiCoreModel.values()) {
                if (AiCoreClient.resolve(model) == model) {
                    models.add(model);
                    boolean missing = AiCoreClient.getState(model).status == AiCoreClient.Status.UNAVAILABLE;
                    names.add(missing ? model.title + " · " + LocaleController.getString(R.string.AiCoreNotOnPhone) : model.title);
                }
            }
            showPopup(names, models.indexOf(AiCoreClient.resolve(AiCoreModel.byId(current))), item, view, i -> save.accept(models.get(i).id));
            return;
        }
        if (provider == NekoConfig.AI_PROVIDER_CHATGPT) {
            var models = ChatGptClient.getModels();
            if (models.isEmpty()) {
                // for a type of chats the account can also be missing yet
                ChatGptClient.refreshModels();
                BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(ChatGptClient.isSignedIn() ? R.string.ChatGptLoadingModels : R.string.ChatGptSignedOut)).show();
                return;
            }
            var names = new ArrayList<CharSequence>();
            var ids = new ArrayList<String>();
            for (var model : models) {
                names.add(model.title);
                ids.add(model.id);
            }
            showPopup(names, ids.indexOf(ChatGptClient.resolveModel(current)), item, view, i -> save.accept(ids.get(i)));
            return;
        }
        if (provider == NekoConfig.AI_PROVIDER_OPENROUTER) {
            presentFragment(new NekoOpenRouterModelsActivity(false, current, listener));
            return;
        }
        if (provider != NekoConfig.AI_PROVIDER_DEVICE) {
            showInput(LocaleController.getString(R.string.AiModel), current, NekoConfig.getAiDefaultModel(provider), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false, null, save);
            return;
        }
        var models = AiDeviceModel.values();
        var names = new ArrayList<CharSequence>();
        for (var model : models) {
            names.add(model.title);
        }
        showPopup(names, AiDeviceModel.byId(current).ordinal(), item, view, i -> save.accept(models[i].id));
    }

    private void onFileClick(AiDeviceModel model, View view) {
        var download = AiModelStore.getDownload();
        if (download != null) {
            if (download.model == model) {
                AiModelStore.pause();
            } else {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.formatString(R.string.AiDeviceBusy, download.model.title)).show();
            }
            return;
        }
        boolean ready = AiModelStore.isReady(model);
        var options = ItemOptions.makeOptions(this, view);
        if (!ready) {
            options.add(R.drawable.msg_download, LocaleController.getString(AiModelStore.usedSpace(model) > 0 ? R.string.AiDeviceContinue : R.string.AiDeviceDownloadStart), () -> confirmDownload(model));
        }
        if (AiModelStore.usedSpace(model) > 0) {
            options.add(R.drawable.msg_delete, LocaleController.getString(R.string.Delete), true, () -> showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                    .setTitle(model.title)
                    .setMessage(LocaleController.getString(R.string.AiDeviceDelete))
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> AiModelStore.delete(model))
                    .create()));
        }
        options.show();
    }

    private void confirmDownload(AiDeviceModel model) {
        long missing = AiModelStore.missingSpace(model);
        if (missing > 0) {
            BulletinFactory.of(this).createErrorBulletin(LocaleController.formatString(R.string.AiDeviceNoSpace, AndroidUtilities.formatFileSize(missing))).show();
            return;
        }
        var message = new StringBuilder(LocaleController.formatString(R.string.AiDeviceDownloadConfirm, AndroidUtilities.formatFileSize(model.size)));
        if (!ApplicationLoader.isConnectedToWiFi()) {
            message.append("\n\n").append(LocaleController.getString(R.string.AiDeviceNoWifi));
        }
        if (AiModelStore.getMemoryGb() < model.memoryGb) {
            message.append("\n\n").append(LocaleController.formatString(R.string.AiDeviceLowMemory, model.memoryGb, AiModelStore.getMemoryGb()));
        }
        showDialog(new AlertDialog.Builder(getParentActivity(), resourcesProvider)
                .setTitle(model.title)
                .setMessage(message)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.AiDeviceDownloadStart), (dialog, which) -> AiModelStore.start(model))
                .create());
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        var id = item.id;
        if (id == providerRow) {
            showProviders(item, view, NekoConfig.aiProvider, false, NekoConfig::setAiProvider);
        } else if (isRow(id, chatsProviderRows, CHATS.length)) {
            int chats = id - chatsProviderRows;
            showProviders(item, view, NekoConfig.aiChatsProvider[chats], true, provider -> NekoConfig.setAiChatsProvider(chats, provider));
        } else if (isRow(id, chatsModelRows, CHATS.length)) {
            int chats = id - chatsModelRows;
            int provider = NekoConfig.aiChatsProvider[chats];
            // empty: the model of the provider
            showModels(item, view, provider, getChatsModel(chats), value -> NekoConfig.setAiChatsModel(chats, value));
        } else if (isRow(id, modelRows, PROVIDERS.length)) {
            int provider = id - modelRows;
            showModels(item, view, provider, NekoConfig.getAiModel(provider), value -> NekoConfig.setAiModel(provider, value));
        } else if (isRow(id, fileRows, AiDeviceModel.values().length)) {
            onFileClick(AiDeviceModel.values()[id - fileRows], view);
        } else if (isRow(id, coreRows, AiCoreModel.values().length)) {
            onCoreClick(AiCoreModel.values()[id - coreRows]);
        } else if (id == gpuRow) {
            NekoConfig.setAiDeviceGpu(!NekoConfig.aiDeviceGpu);
            item.checked = NekoConfig.aiDeviceGpu;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiDeviceGpu);
            }
        } else if (id == accountRow) {
            onAccountClick(view);
        } else if (id == usageRow) {
            openUsage();
        } else if (id == baseUrlRow) {
            showInput(LocaleController.getString(R.string.AiBaseUrl), NekoConfig.aiOpenAiBaseUrl, NekoConfig.AI_OPENAI_DEFAULT_BASE_URL, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false, null, value -> {
                String oldHost = null, newHost;
                try {
                    oldHost = hostOf(NekoConfig.aiOpenAiBaseUrl);
                } catch (IOException ignore) {
                }
                try {
                    newHost = hostOf(value.isEmpty() ? NekoConfig.AI_OPENAI_DEFAULT_BASE_URL : value);
                } catch (IOException e) {
                    // an address that cannot be used is not saved
                    BulletinFactory.of(this).createErrorBulletin(e.getMessage()).show();
                    return;
                }
                NekoConfig.setAiOpenAiBaseUrl(value);
                if (!newHost.equals(oldHost) && !TextUtils.isEmpty(NekoConfig.aiOpenAiKey)) {
                    // the key was issued by another server and is not sent to this one
                    NekoConfig.setAiApiKey(NekoConfig.AI_PROVIDER_OPENAI, "");
                }
                listView.adapter.update(true);
            });
        } else if (isRow(id, apiKeyRows, PROVIDERS.length)) {
            int provider = id - apiKeyRows;
            showKeyInput(NekoConfig.getAiApiKey(provider), key -> NekoConfig.setAiApiKey(provider, key));
        } else if (id == jevKeyRow) {
            showKeyInput(NekoConfig.aiJevKey, NekoConfig::setAiJevKey);
        } else if (id == decisionsTestRow) {
            testDecisions(view);
        } else if (id == routerDecisionsRow) {
            presentFragment(new NekoOpenRouterModelsActivity(true, NekoConfig.aiRouterDecisionModel, NekoConfig::setAiRouterDecisionModel));
        } else if (id == routerPrivateRow) {
            NekoConfig.setAiRouterPrivate(!NekoConfig.aiRouterPrivate);
            item.checked = NekoConfig.aiRouterPrivate;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiRouterPrivate);
            }
        } else if (id == helpEffortRow) {
            showEfforts(item, view, NekoConfig.aiHelpEffort, NekoConfig::setAiHelpEffort);
        } else if (isRow(id, chatsEffortRows, CHATS.length)) {
            int chats = id - chatsEffortRows;
            showEfforts(item, view, NekoConfig.aiChatsEffort[chats], effort -> NekoConfig.setAiChatsEffort(chats, effort));
        } else if (isRow(id, chatsDecisionsRows, CHATS.length)) {
            showDecisions(item, view, id - chatsDecisionsRows);
        } else if (id == contextRow) {
            showInput(LocaleController.getString(R.string.AiContext), NekoConfig.aiOpenAiContext == 0 ? "" : String.valueOf(NekoConfig.aiOpenAiContext), LocaleController.getString(R.string.AiContextHint), InputType.TYPE_CLASS_NUMBER, false, null, value -> {
                int context;
                try {
                    context = value.isEmpty() ? 0 : Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    context = MAX_CONTEXT;
                }
                NekoConfig.setAiOpenAiContext(context == 0 ? 0 : Math.max(MIN_CONTEXT, Math.min(MAX_CONTEXT, context)));
                item.textValue = getContextValue();
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        } else if (id == voiceModelRow) {
            showInput(LocaleController.getString(R.string.AiVoiceModel), NekoConfig.aiOpenAiVoiceModel, NekoConfig.AI_OPENAI_DEFAULT_VOICE_MODEL, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false, null, value -> {
                NekoConfig.setAiOpenAiVoiceModel(value);
                item.textValue = NekoConfig.aiOpenAiVoiceModel;
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        }
    }

    /** The saved key is not put back into the field: it is replaced, kept or deleted. */
    private void showKeyInput(String saved, Consumer<String> onSave) {
        Consumer<String> save = key -> {
            onSave.accept(key);
            // also what is missing for the fast decisions
            listView.adapter.update(true);
        };
        boolean hasKey = !TextUtils.isEmpty(saved);
        showInput(LocaleController.getString(R.string.AiApiKey), "", hasKey ? getApiKeyValue(saved).toString() : null, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, false, !hasKey ? null : () -> save.accept(""), value -> {
            value = AiProtocol.cleanKey(value);
            if (!value.isEmpty()) {
                save.accept(value);
            }
        });
    }

    private static String getContextValue() {
        return NekoConfig.aiOpenAiContext == 0 ? LocaleController.getString(R.string.AiContextAuto) : String.valueOf(NekoConfig.aiOpenAiContext);
    }

    private static String hostOf(String baseUrl) throws IOException {
        return AiProtocol.openAiUrl(baseUrl).host();
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiModels);
    }
}
