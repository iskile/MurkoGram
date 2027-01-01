package tw.nekomimi.nekogram.settings;

import android.os.SystemClock;
import android.text.InputType;
import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import tw.nekomimi.nekogram.summary.AiClient;
import tw.nekomimi.nekogram.summary.Decisions;

/** Shows what the fast decisions answer to a question about a text, and how long it takes. Nothing here is saved. */
public class NekoDecisionsTestActivity extends BaseNekoSettingsActivity {

    private static final int INPUT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE;

    private record Attempt(String title, String about) {
    }

    private final int textRow = rowId++;
    private final int questionRow = rowId++;
    private final int checkRow = rowId++;
    private final int resultRows = rowId++;

    private String text = LocaleController.getString(R.string.AiDecisionsTestText);
    private String question = LocaleController.getString(R.string.AiDecisionsTestQuestion);
    // the newest first
    private final ArrayList<Attempt> attempts = new ArrayList<>();
    private AiClient.Task task;
    // who is asked: NekoConfig.AI_DECISIONS_*
    private final int decisions;

    public NekoDecisionsTestActivity(int decisions) {
        this.decisions = decisions;
    }

    @Override
    public void onFragmentDestroy() {
        if (task != null) {
            task.cancel();
        }
        super.onFragmentDestroy();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(TextDetailSettingsCellFactory.of(textRow, LocaleController.getString(R.string.AiDecisionsTestTextTitle), text));
        items.add(TextDetailSettingsCellFactory.of(questionRow, LocaleController.getString(R.string.AiDecisionsTestQuestionTitle), question));
        items.add(UItem.asButton(checkRow, R.drawable.msg_bot, LocaleController.getString(task == null ? R.string.AiDecisionsTestCheck : R.string.AiDecisionsTestChecking)).accent());
        items.add(UItem.asShadow(LocaleController.formatString(R.string.AiDecisionsTestAbout, Decisions.getTitle(decisions))));
        if (!attempts.isEmpty()) {
            items.add(UItem.asHeader(LocaleController.getString(R.string.AiDecisionsTestResults)));
            for (int i = 0; i < attempts.size(); i++) {
                items.add(TextDetailSettingsCellFactory.of(resultRows + i, attempts.get(i).title, attempts.get(i).about));
            }
            items.add(UItem.asShadow(null));
        }
    }

    @Override
    protected void onItemClick(UItem item, View view, int position, float x, float y) {
        if (item.id == textRow) {
            showInput(LocaleController.getString(R.string.AiDecisionsTestTextTitle), text, null, INPUT, true, null, value -> {
                text = value.isEmpty() ? text : value;
                listView.adapter.update(true);
            });
        } else if (item.id == questionRow) {
            showInput(LocaleController.getString(R.string.AiDecisionsTestQuestionTitle), question, null, INPUT, true, null, value -> {
                question = value.isEmpty() ? question : value;
                listView.adapter.update(true);
            });
        } else if (item.id == checkRow && task == null) {
            check();
        }
    }

    private void check() {
        String title = Decisions.getTitle(decisions);
        String asked = question + "\n" + text;
        long start = SystemClock.elapsedRealtime();
        task = Decisions.ask(decisions, List.of(new Decisions.Item(question, text)), true, (probabilities, error) -> {
            task = null;
            String time = String.format(Locale.getDefault(), "%.1f", (SystemClock.elapsedRealtime() - start) / 1000f);
            String result;
            if (error != null) {
                result = LocaleController.formatString(R.string.AiDecisionsTestError, error.getMessage());
            } else if (Double.isNaN(probabilities[0])) {
                result = LocaleController.getString(R.string.AiDecisionsTestNoAnswer);
            } else {
                result = LocaleController.formatString(R.string.AiDecisionsTestResult, (int) Math.round(probabilities[0] * 100));
            }
            attempts.add(0, new Attempt(result, LocaleController.formatString(R.string.AiDecisionsTestResultAbout, title, time) + "\n" + asked));
            listView.adapter.update(true);
        });
        listView.adapter.update(true);
    }

    @Override
    protected String getActionBarTitle() {
        return LocaleController.getString(R.string.AiDecisionsTest);
    }
}
