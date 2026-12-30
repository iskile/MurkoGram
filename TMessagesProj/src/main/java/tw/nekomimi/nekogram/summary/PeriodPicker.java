package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.NumberPicker;
import org.telegram.ui.Components.TextHelper;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Where the user chooses the time that a summary, a digest or a search is about. */
public final class PeriodPicker {

    private static final int[] LAST = {Period.HOUR, 3 * Period.HOUR, 12 * Period.HOUR, Period.DAY, 3 * Period.DAY, Period.WEEK};
    private static final int[] UNITS = {Period.MINUTE, Period.HOUR, Period.DAY, Period.WEEK};
    private static final int MAX_AMOUNT = 99;
    // as far back as Telegram itself goes
    private static final int MAX_DAYS = 14 * 365;

    private final Context context;
    private final Theme.ResourcesProvider resourcesProvider;
    private final Consumer<Period> onChosen;

    // of the first window
    private String usual;
    private Period current;
    private boolean fixed = true;
    private String kept;
    private Runnable openKept;

    // the list stays below the window that is opened from it
    private final ArrayList<BottomSheet> sheets = new ArrayList<>();

    /** The windows are shown over the one that is open, a screen would close it. */
    public PeriodPicker(Context context, Theme.ResourcesProvider resourcesProvider, Consumer<Period> onChosen) {
        this.context = context;
        this.resourcesProvider = resourcesProvider;
        this.onChosen = onChosen;
    }

    /** What there is without a period, it is chosen as null. */
    public PeriodPicker setUsual(String name) {
        usual = name;
        return this;
    }

    public PeriodPicker setCurrent(Period period) {
        current = period;
        return this;
    }

    /** Something that is done every day has no fixed time. */
    public PeriodPicker setOnlyLast() {
        fixed = false;
        return this;
    }

    /** A summary that is there already. */
    PeriodPicker setKept(Period period, int madeAt, Runnable open) {
        kept = LocaleController.formatString(R.string.AiPeriodKept, describe(period), formatMoment(madeAt));
        openKept = open;
        return this;
    }

    // --- texts ---

    private static String getUnitKey(int unit) {
        return unit == Period.WEEK ? "Weeks" : unit == Period.DAY ? "Days" : unit == Period.HOUR ? "Hours" : "Minutes";
    }

    static String formatMoment(long date) {
        return LocaleController.formatSmallDateChat(date) + ", " + UnreadSummaryHelper.formatClock((int) date);
    }

    /** From the first message to the last one. */
    static String describe(int from, int to) {
        return formatMoment(from).equals(formatMoment(to)) ? formatMoment(from) : formatRange(from, to);
    }

    private static String formatRange(int from, int to) {
        boolean sameDay = LocaleController.formatSmallDateChat(from).equals(LocaleController.formatSmallDateChat(to));
        return formatMoment(from) + " – " + (sameDay ? UnreadSummaryHelper.formatClock(to) : formatMoment(to));
    }

    /** In the middle of a line. */
    public static String describe(Period period) {
        if (period.last() == 0) {
            return period.goesOn() ? LocaleController.formatString(R.string.AiPeriodSince, formatMoment(period.from())) : formatRange(period.from(), period.to());
        }
        int unit = period.getUnit();
        if (period.getAmount() == 1) {
            return LocaleController.getString(unit == Period.HOUR ? R.string.AiPeriodLastHour : R.string.AiPeriodLastMinute);
        }
        return LocaleController.formatPluralString("AiPeriodLast" + getUnitKey(unit), period.getAmount());
    }

    /** Of a search, see {@link SearchPlan#getTimes}: whole days are told without the hours. */
    static String describe(List<SearchPlan.Range> ranges) {
        var parts = new ArrayList<String>();
        for (var range : ranges) {
            int from = range.after();
            int to = range.before();
            if (to == 0) {
                parts.add(formatMoment(from) + " – " + LocaleController.getString(R.string.AiPeriodNow));
            } else if (from == 0) {
                parts.add(LocaleController.formatString(R.string.AiPeriodUntil, formatMoment(to)));
            } else if (isMidnight(from) && isMidnight(to)) {
                String first = LocaleController.formatSmallDateChat(from);
                String last = LocaleController.formatSmallDateChat(to - 1);
                parts.add(first.equals(last) ? first : first + " – " + last);
            } else {
                parts.add(formatRange(from, to));
            }
        }
        return TextUtils.join("; ", parts);
    }

    private static boolean isMidnight(long date) {
        var day = Calendar.getInstance();
        day.setTimeInMillis(date * 1000);
        return day.get(Calendar.HOUR_OF_DAY) == 0 && day.get(Calendar.MINUTE) == 0;
    }

    /** On a line of its own. */
    public static String describeAlone(Period period) {
        String text = describe(period);
        return text.substring(0, 1).toUpperCase(LocaleController.getInstance().getCurrentLocale()) + text.substring(1);
    }

    // --- the windows ---

    public void show() {
        var layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        if (openKept != null) {
            layout.addView(createRow(kept, false, () -> choose(openKept)));
        }
        if (usual != null) {
            layout.addView(createRow(usual, current == null || describeAlone(current).equals(usual), () -> choose(() -> onChosen.accept(null))));
        }
        boolean known = usual != null && current != null && describeAlone(current).equals(usual);
        for (int seconds : LAST) {
            var period = Period.ofLast(seconds);
            if (describeAlone(period).equals(usual)) {
                // it is the first one already
                continue;
            }
            boolean chosen = period.equals(current);
            known |= chosen;
            layout.addView(createRow(describeAlone(period), chosen, () -> choose(() -> onChosen.accept(period))));
        }
        boolean other = current != null && !known;
        layout.addView(createOther(R.string.AiPeriodOther, other && current.last() > 0, this::showDuration));
        if (fixed) {
            layout.addView(createOther(R.string.AiPeriodFixed, other && current.last() == 0, this::showDates));
        }
        var scrollView = new NestedScrollView(context);
        scrollView.addView(layout, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        open(LocaleController.getString(R.string.AiPeriod), scrollView, null);
    }

    private View createOther(int name, boolean checked, Runnable action) {
        return createRow(checked ? describeAlone(current) : LocaleController.getString(name), checked, action);
    }

    private View createRow(String text, boolean checked, Runnable action) {
        var row = TextHelper.makeTextView(context, 16, checked ? Theme.key_dialogTextLink : Theme.key_dialogTextBlack, checked, resourcesProvider);
        row.setText(text);
        row.setMaxLines(2);
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(22), dp(8), dp(22), dp(8));
        row.setMinHeight(dp(46));
        row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourcesProvider), Theme.RIPPLE_MASK_ALL));
        row.setSelected(checked);
        row.setOnClickListener(v -> action.run());
        row.setLayoutParams(LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return row;
    }

    private void choose(Runnable action) {
        close();
        action.run();
    }

    /** The window under it is gone. */
    void close() {
        for (int i = sheets.size() - 1; i >= 0; i--) {
            sheets.get(i).dismiss();
        }
        sheets.clear();
    }

    /** @param onDone gives what is chosen, or null if there is something to change first; null if there is no button */
    private void open(String title, View content, Supplier<Period> onDone) {
        var sheet = new BottomSheet(context, false, resourcesProvider);
        sheet.fixNavigationBar();
        // the pickers and the list are moved with the same finger as the window
        sheet.setCanDismissWithSwipe(false);
        var layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        var titleView = TextHelper.makeTextView(context, 20, Theme.key_dialogTextBlack, true, resourcesProvider);
        titleView.setText(title);
        layout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 6));
        layout.addView(content, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f));
        if (onDone != null) {
            var button = new ButtonWithCounterView(context, true, resourcesProvider).setRound();
            button.setText(LocaleController.getString(R.string.Done), false);
            button.setOnClickListener(v -> {
                var period = onDone.get();
                if (period != null) {
                    choose(() -> onChosen.accept(period));
                }
            });
            layout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 14, 10, 14, 10));
        }
        sheet.setCustomView(layout);
        sheets.add(sheet);
        sheet.show();
    }

    private NumberPicker createPicker(int min, int max, int value, NumberPicker.Formatter formatter) {
        var picker = new NumberPicker(context, resourcesProvider);
        picker.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider));
        picker.setItemCount(AndroidUtilities.displaySize.x > AndroidUtilities.displaySize.y ? 3 : 5);
        picker.setMinValue(min);
        picker.setMaxValue(max);
        picker.setWrapSelectorWheel(false);
        picker.setFormatter(formatter);
        picker.setValue(value);
        return picker;
    }

    private LinearLayout createPickers(NumberPicker... pickers) {
        var row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < pickers.length; i++) {
            // the days have the longest texts
            row.addView(pickers[i], LayoutHelper.createLinear(0, NumberPicker.DEFAULT_SIZE_PER_COUNT * pickers[i].getItemsCount(), pickers.length == 3 && i == 0 ? 2f : 1f));
        }
        return row;
    }

    private void showDuration() {
        var period = current != null && current.last() > 0 && current.getAmount() <= MAX_AMOUNT ? current : Period.ofLast(6 * Period.HOUR);
        int unit = 0;
        while (UNITS[unit] != period.getUnit()) {
            unit++;
        }
        var amounts = createPicker(1, MAX_AMOUNT, period.getAmount(), null);
        var units = createPicker(0, UNITS.length - 1, unit, createUnits(period.getAmount()));
        // the word changes with the number
        amounts.setOnValueChangedListener((picker, oldValue, newValue) -> units.setFormatter(createUnits(newValue)));
        open(LocaleController.getString(R.string.AiPeriodOtherTitle), createPickers(amounts, units), () -> Period.ofLast(amounts.getValue() * UNITS[units.getValue()]));
    }

    private static NumberPicker.Formatter createUnits(int amount) {
        return value -> getUnitName(UNITS[value], amount);
    }

    /** "hours" of "5 hours" */
    private static String getUnitName(int unit, int amount) {
        return LocaleController.formatPluralString(getUnitKey(unit), amount).replaceFirst("[\\d\\s\\u00A0]+", "").trim();
    }

    private void showDates() {
        long now = System.currentTimeMillis() / 1000;
        var dates = new long[]{now - Period.DAY, 0};
        if (current != null && current.last() == 0) {
            dates[0] = current.from();
            dates[1] = current.to();
        }
        var edited = new int[]{0};

        var today = Calendar.getInstance();
        var day = createPicker(0, MAX_DAYS, MAX_DAYS, value -> {
            var date = (Calendar) today.clone();
            date.add(Calendar.DAY_OF_YEAR, value - MAX_DAYS);
            if (value == MAX_DAYS) {
                return LocaleController.getString(R.string.MessageScheduleToday);
            }
            var locale = LocaleController.getInstance();
            return (date.get(Calendar.YEAR) == today.get(Calendar.YEAR) ? locale.getFormatterScheduleDay() : locale.getFormatterScheduleYear()).format(date.getTimeInMillis());
        });
        NumberPicker.Formatter digits = value -> (value < 10 ? "0" : "") + value;
        var hour = createPicker(0, 23, 0, digits);
        var minute = createPicker(0, 59, 0, digits);

        var rows = new TextView[2];
        var problem = TextHelper.makeTextView(context, 14, Theme.key_text_RedRegular, false, resourcesProvider);
        problem.setGravity(Gravity.CENTER_HORIZONTAL);
        problem.setPadding(dp(22), dp(2), dp(22), dp(2));
        Runnable update = () -> {
            problem.setText("");
            for (int i = 0; i < 2; i++) {
                rows[i].setText(LocaleController.getString(i == 0 ? R.string.AiPeriodFrom : R.string.AiPeriodTo) + ": " + (dates[i] == 0 ? LocaleController.getString(R.string.AiPeriodNow) : formatMoment(dates[i])));
                rows[i].setTextColor(Theme.getColor(edited[0] == i ? Theme.key_dialogTextLink : Theme.key_dialogTextBlack, resourcesProvider));
                rows[i].setTypeface(edited[0] == i ? AndroidUtilities.bold() : null);
            }
        };
        Runnable load = () -> {
            var date = Calendar.getInstance();
            date.setTimeInMillis((dates[edited[0]] == 0 ? now : dates[edited[0]]) * 1000);
            day.setValue(Math.max(0, MAX_DAYS - countDays(date, today)));
            hour.setValue(date.get(Calendar.HOUR_OF_DAY));
            minute.setValue(date.get(Calendar.MINUTE));
        };
        NumberPicker.OnValueChangeListener onChange = (picker, oldValue, newValue) -> {
            var date = (Calendar) today.clone();
            date.add(Calendar.DAY_OF_YEAR, day.getValue() - MAX_DAYS);
            date.set(Calendar.HOUR_OF_DAY, hour.getValue());
            date.set(Calendar.MINUTE, minute.getValue());
            date.set(Calendar.SECOND, 0);
            dates[edited[0]] = date.getTimeInMillis() / 1000;
            update.run();
        };
        for (var picker : new NumberPicker[]{day, hour, minute}) {
            picker.setOnValueChangedListener(onChange);
        }

        var layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < 2; i++) {
            int index = i;
            var row = TextHelper.makeTextView(context, 16, Theme.key_dialogTextBlack, false, resourcesProvider);
            row.setPadding(dp(22), dp(8), dp(22), dp(8));
            row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourcesProvider), Theme.RIPPLE_MASK_ALL));
            row.setOnClickListener(v -> {
                edited[0] = index;
                load.run();
                update.run();
            });
            rows[i] = row;
            layout.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        layout.addView(createPickers(day, hour, minute), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
        var untilNow = TextHelper.makeTextView(context, 15, Theme.key_dialogTextLink, false, resourcesProvider);
        untilNow.setText(LocaleController.getString(R.string.AiPeriodUntilNow));
        untilNow.setGravity(Gravity.CENTER);
        untilNow.setPadding(dp(14), dp(8), dp(14), dp(8));
        untilNow.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourcesProvider), Theme.RIPPLE_MASK_ALL));
        untilNow.setOnClickListener(v -> {
            dates[1] = 0;
            edited[0] = 0;
            load.run();
            update.run();
        });
        layout.addView(untilNow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        layout.addView(problem, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        load.run();
        update.run();

        open(LocaleController.getString(R.string.AiPeriodFixedTitle), layout, () -> {
            long current = System.currentTimeMillis() / 1000;
            long end = dates[1] >= current ? 0 : dates[1];
            boolean future = dates[0] >= current;
            if (future || end != 0 && dates[0] >= end) {
                problem.setText(LocaleController.getString(future ? R.string.AiPeriodFuture : R.string.AiPeriodBackwards));
                AndroidUtilities.shakeViewSpring(rows[future ? 0 : 1]);
                return null;
            }
            return Period.between((int) dates[0], (int) end);
        });
    }

    /** Between the days and not in hours: some days have 23 of them. */
    private static int countDays(Calendar from, Calendar to) {
        var first = noon(from);
        var last = noon(to);
        return (int) Math.max(0, Math.round((last.getTimeInMillis() - first.getTimeInMillis()) / (double) (Period.DAY * 1000L)));
    }

    private static Calendar noon(Calendar date) {
        var noon = (Calendar) date.clone();
        noon.set(Calendar.HOUR_OF_DAY, 12);
        noon.set(Calendar.MINUTE, 0);
        noon.set(Calendar.SECOND, 0);
        noon.set(Calendar.MILLISECOND, 0);
        return noon;
    }
}
