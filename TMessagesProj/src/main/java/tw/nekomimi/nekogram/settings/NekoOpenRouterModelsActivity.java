package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.view.View;
import android.widget.EditText;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.summary.AiClient;
import tw.nekomimi.nekogram.summary.OpenRouter;
import tw.nekomimi.nekogram.summary.OpenRouterClient;

/** Chooses one of the models of OpenRouter: several hundred, with their prices. */
public class NekoOpenRouterModelsActivity extends BaseNekoSettingsActivity {

    private static final int MODEL_ROWS = 100;

    private final int freeRow = rowId++;
    private final int stateRow = rowId++;

    private final boolean decisions;
    private final String current;
    private final Consumer<String> listener;

    private List<OpenRouter.Model> models;
    private final ArrayList<OpenRouter.Model> shown = new ArrayList<>();
    private String error;
    private String query = "";
    private AiClient.Task task;

    /** @param decisions the models for the fast decisions, which write nothing */
    public NekoOpenRouterModelsActivity(boolean decisions, String current, Consumer<String> listener) {
        this.decisions = decisions;
        this.current = current;
        this.listener = listener;
        // the class itself does it only when its own screen is opened
        UItem.UItemFactory.setup(new NekoLanguagesSelectActivity.TextRadioCellFactory());
    }

    @Override
    public boolean onFragmentCreate() {
        models = OpenRouterClient.getModels(decisions);
        if (models == null) {
            load();
        }
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        if (task != null) {
            task.cancel();
        }
        super.onFragmentDestroy();
    }

    private void load() {
        error = null;
        task = OpenRouterClient.load(decisions, (loaded, failure) -> {
            task = null;
            models = loaded;
            error = failure == null ? null : failure.getLocalizedMessage();
            update();
        });
        update();
    }

    private void update() {
        if (listView != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    public View createView(Context context) {
        var view = super.createView(context);
        createSearchItem(simpleActionBar.createMenu(), new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchCollapse() {
                query = "";
                update();
            }

            @Override
            public void onTextChanged(EditText editText) {
                query = editText.getText().toString().trim();
                update();
            }
        });
        return view;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asCheck(freeRow, LocaleController.getString(R.string.AiRouterFreeOnly)).setChecked(NekoConfig.aiRouterFreeOnly));
        items.add(UItem.asShadow(LocaleController.getString(decisions ? R.string.AiRouterFreeDecisionsAbout : R.string.AiRouterFreeAbout)));
        shown.clear();
        if (models == null) {
            items.add(TextSettingsCellFactory.of(stateRow, LocaleController.getString(task != null ? R.string.AiRouterLoading : R.string.AiRouterLoadAgain), ""));
            items.add(UItem.asShadow(error));
            return;
        }
        for (var model : models) {
            if ((model.isFree || !NekoConfig.aiRouterFreeOnly) && model.matches(query)) {
                shown.add(model);
            }
        }
        for (int i = 0; i < shown.size(); i++) {
            var model = shown.get(i);
            var item = UItem.ofFactory(NekoLanguagesSelectActivity.TextRadioCellFactory.class);
            item.id = MODEL_ROWS + i;
            item.text = model.id.equals(OpenRouter.FREE) ? LocaleController.getString(R.string.AiRouterFree) : model.title;
            item.subtext = getAbout(model);
            item.checked = model.id.equals(current);
            items.add(item);
        }
        items.add(UItem.asShadow(shown.isEmpty() ? LocaleController.getString(R.string.AiRouterNothing) : null));
    }

    private String getAbout(OpenRouter.Model model) {
        String price;
        if (model.isFree) {
            price = LocaleController.getString(R.string.AiRouterPriceFree);
        } else if (model.prompt < 0) {
            price = LocaleController.getString(R.string.AiRouterPriceVaries);
        } else if (decisions) {
            price = LocaleController.formatString(R.string.AiRouterPriceDecisions, format(model.prompt));
        } else {
            price = LocaleController.formatString(R.string.AiRouterPrice, format(model.prompt), format(model.completion));
        }
        return model.context <= 0 ? price : price + " · " + LocaleController.formatString(R.string.AiRouterContext, model.context / 1000);
    }

    /** Two digits that are not zero: 0.0019, 0.3, 15. */
    private static String format(double dollars) {
        int digits = dollars >= 1 || dollars <= 0 ? 2 : Math.min(6, 1 - (int) Math.floor(Math.log10(dollars)));
        var text = String.format(Locale.US, "%." + digits + "f", dollars);
        return text.replaceFirst("\\.?0+$", "");
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        if (item.id == freeRow) {
            NekoConfig.setAiRouterFreeOnly(!NekoConfig.aiRouterFreeOnly);
            update();
        } else if (item.id == stateRow && task == null) {
            load();
        } else if (item.id >= MODEL_ROWS && item.id - MODEL_ROWS < shown.size()) {
            var model = shown.get(item.id - MODEL_ROWS);
            OpenRouterClient.remember(model);
            listener.accept(model.id);
            finishFragment();
        }
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(decisions ? R.string.AiRouterDecisionModel : R.string.AiModel);
    }
}
