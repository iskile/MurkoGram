package tw.nekomimi.nekogram.settings;

import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.function.Consumer;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.summary.AiProtocol;

public class NekoAiSettingsActivity extends BaseNekoSettingsActivity {

    private static final int[] MAX_MESSAGES = {100, 300, 500, 1000};

    private final int providerRow = rowId++;
    private final int baseUrlRow = rowId++;
    private final int apiKeyRow = rowId++;
    private final int modelRow = rowId++;

    private final int maxMessagesRow = rowId++;
    private final int instructionsRow = rowId++;
    private final int skipMutedRow = rowId++;
    private final int showButtonRow = rowId++;

    private CharSequence getProviderName(int provider) {
        return switch (provider) {
            case NekoConfig.AI_PROVIDER_ANTHROPIC -> "Claude (Anthropic)";
            case NekoConfig.AI_PROVIDER_GEMINI -> "Gemini (Google)";
            default -> LocaleController.getString(R.string.AiProviderOpenAiCompatible);
        };
    }

    private CharSequence getApiKeyValue() {
        var key = NekoConfig.getAiApiKey();
        if (TextUtils.isEmpty(key)) {
            return LocaleController.getString(R.string.AiApiKeyNotSet);
        }
        // never show the whole key on screen
        return "••••" + (key.length() > 8 ? key.substring(key.length() - 4) : "");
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
        items.add(UItem.asHeader(LocaleController.getString(R.string.AiProvider)));
        items.add(TextSettingsCellFactory.of(providerRow, LocaleController.getString(R.string.AiProvider), getProviderName(NekoConfig.aiProvider)).slug("aiProvider"));
        if (NekoConfig.aiProvider == NekoConfig.AI_PROVIDER_OPENAI) {
            items.add(TextSettingsCellFactory.of(baseUrlRow, LocaleController.getString(R.string.AiBaseUrl), NekoConfig.aiOpenAiBaseUrl).slug("aiBaseUrl"));
        }
        items.add(TextSettingsCellFactory.of(apiKeyRow, LocaleController.getString(R.string.AiApiKey), getApiKeyValue()).slug("aiApiKey"));
        items.add(TextSettingsCellFactory.of(modelRow, LocaleController.getString(R.string.AiModel), NekoConfig.getAiModel()).slug("aiModel"));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiProviderAbout)));

        items.add(UItem.asHeader(LocaleController.getString(R.string.AiSummary)));
        items.add(TextSettingsCellFactory.of(maxMessagesRow, LocaleController.getString(R.string.AiSummaryMaxMessages), String.valueOf(NekoConfig.aiSummaryMaxMessages)).slug("aiSummaryMaxMessages"));
        items.add(TextSettingsCellFactory.of(instructionsRow, LocaleController.getString(R.string.AiSummaryInstructions), getInstructionsValue()).slug("aiSummaryInstructions"));
        items.add(UItem.asCheck(skipMutedRow, LocaleController.getString(R.string.AiSummarySkipMuted)).slug("aiSummarySkipMuted").setChecked(NekoConfig.aiSummarySkipMuted));
        items.add(UItem.asCheck(showButtonRow, LocaleController.getString(R.string.AiSummaryButton)).slug("aiSummaryButton").setChecked(NekoConfig.aiSummaryButton));
        items.add(UItem.asShadow(LocaleController.getString(R.string.AiSummaryAbout)));
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        var id = item.id;
        if (id == providerRow) {
            var names = new ArrayList<CharSequence>();
            var types = new ArrayList<Integer>();
            for (int provider : new int[]{NekoConfig.AI_PROVIDER_OPENAI, NekoConfig.AI_PROVIDER_ANTHROPIC, NekoConfig.AI_PROVIDER_GEMINI}) {
                names.add(getProviderName(provider));
                types.add(provider);
            }
            showPopup(names, types.indexOf(NekoConfig.aiProvider), item, view, i -> {
                NekoConfig.setAiProvider(types.get(i));
                // the key, the model and the base URL row belong to the provider
                listView.adapter.update(true);
            });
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
                    NekoConfig.setAiApiKey("");
                }
                listView.adapter.update(true);
            });
        } else if (id == apiKeyRow) {
            // the saved key is not put back into the field: it is replaced, kept or deleted
            boolean hasKey = !TextUtils.isEmpty(NekoConfig.getAiApiKey());
            Runnable save = () -> {
                item.textValue = getApiKeyValue();
                listView.adapter.notifyItemChanged(position, PARTIAL);
            };
            showInput(LocaleController.getString(R.string.AiApiKey), "", hasKey ? getApiKeyValue().toString() : null, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, false, !hasKey ? null : () -> {
                NekoConfig.setAiApiKey("");
                save.run();
            }, value -> {
                value = AiProtocol.cleanKey(value);
                if (!value.isEmpty()) {
                    NekoConfig.setAiApiKey(value);
                    save.run();
                }
            });
        } else if (id == modelRow) {
            showInput(LocaleController.getString(R.string.AiModel), NekoConfig.getAiModel(), NekoConfig.getAiDefaultModel(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false, null, value -> {
                NekoConfig.setAiModel(value);
                item.textValue = NekoConfig.getAiModel();
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
        } else if (id == maxMessagesRow) {
            var names = new ArrayList<String>();
            int checked = -1;
            for (int i = 0; i < MAX_MESSAGES.length; i++) {
                names.add(String.valueOf(MAX_MESSAGES[i]));
                if (MAX_MESSAGES[i] == NekoConfig.aiSummaryMaxMessages) {
                    checked = i;
                }
            }
            showPopup(names, checked, item, view, i -> {
                NekoConfig.setAiSummaryMaxMessages(MAX_MESSAGES[i]);
                listView.adapter.notifyItemChanged(position, PARTIAL);
            });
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
        } else if (id == showButtonRow) {
            NekoConfig.toggleAiSummaryButton();
            item.checked = NekoConfig.aiSummaryButton;
            if (view instanceof TextCheckCell) {
                ((TextCheckCell) view).setChecked(NekoConfig.aiSummaryButton);
            }
        }
    }

    private static String hostOf(String baseUrl) throws IOException {
        return AiProtocol.openAiUrl(baseUrl).host();
    }

    private void showInput(String title, String value, String hint, int inputType, boolean multiline, Runnable onDelete, Consumer<String> onSave) {
        var context = getParentActivity();
        if (context == null) {
            return;
        }
        var editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider));
        editText.setHintColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, resourcesProvider));
        editText.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, resourcesProvider),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, resourcesProvider),
                Theme.getColor(Theme.key_text_RedRegular, resourcesProvider));
        editText.setText(value == null ? "" : value);
        if (hint != null) {
            editText.setHintText(hint);
        }
        editText.setInputType(inputType);
        editText.setSingleLine(!multiline);
        if (multiline) {
            editText.setMaxLines(6);
        } else {
            editText.setImeOptions(EditorInfo.IME_ACTION_DONE);
        }
        editText.setFocusable(true);
        editText.setBackground(null);
        editText.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        editText.setSelection(editText.length());

        var container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 0, 24, 0));

        var builder = new AlertDialog.Builder(context, resourcesProvider)
                .setTitle(title)
                .setCustomViewOffset(0)
                .setView(container)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.OK), (d, which) -> {
                    var text = editText.getText();
                    onSave.accept(text == null ? "" : text.toString().trim());
                });
        if (onDelete != null) {
            builder.setNeutralButton(LocaleController.getString(R.string.Delete), (d, which) -> onDelete.run());
        }
        showDialog(builder.create());
        editText.requestFocus();
        AndroidUtilities.showKeyboard(editText);
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiSettings);
    }
}
