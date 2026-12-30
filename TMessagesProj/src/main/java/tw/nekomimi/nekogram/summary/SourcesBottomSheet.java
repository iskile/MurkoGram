package tw.nekomimi.nekogram.summary;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.TextHelper;

import java.util.List;

/** The messages behind one point of a summary: each one opens in its chat. */
class SourcesBottomSheet extends BottomSheet {

    private static final int MAX_LINES = 4;
    // all the found posts can be a thousand, the others are added when the end is near
    private static final int ROWS = 50;

    /**
     * @param color of the sender, 0 if it is unknown
     * @param text  can be empty for a message without text
     */
    record Source(String sender, int color, String time, String text, Runnable open) {
    }

    private int rows;

    /**
     * @param point      the text of the point
     * @param noforwards the texts must not be copied, also from the screen
     */
    SourcesBottomSheet(Context context, Theme.ResourcesProvider resourcesProvider, CharSequence point, List<Source> sources, boolean noforwards) {
        this(context, resourcesProvider, LocaleController.getString(R.string.AiSummarySources), point, sources, noforwards);
    }

    SourcesBottomSheet(Context context, Theme.ResourcesProvider resourcesProvider, CharSequence title, CharSequence point, List<Source> sources, boolean noforwards) {
        super(context, false, resourcesProvider);
        if (noforwards) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        fixNavigationBar();

        var layout = new SummaryBottomSheet.ContentLayout(context);
        var titleView = TextHelper.makeTextView(context, 20, Theme.key_dialogTextBlack, true, resourcesProvider);
        titleView.setText(title);
        layout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 6, 22, 0));
        var pointView = TextHelper.makeTextView(context, 14, Theme.key_dialogTextGray2, false, resourcesProvider);
        pointView.setText(point);
        pointView.setMaxLines(2);
        pointView.setEllipsize(TextUtils.TruncateAt.END);
        layout.addView(pointView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 4, 22, 8));

        var list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        addRows(list, sources);
        var scrollView = new NestedScrollView(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, SummaryBottomSheet.limitHeight(heightMeasureSpec, 0.6f));
            }
        };
        scrollView.setOnScrollChangeListener((NestedScrollView.OnScrollChangeListener) (v, x, y, oldX, oldY) -> {
            if (y + 2 * v.getHeight() > list.getHeight() && !list.isLayoutRequested()) {
                addRows(list, sources);
            }
        });
        scrollView.addView(list, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        layout.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 0, 8));
        setCustomView(layout);
    }

    private void addRows(LinearLayout list, List<Source> sources) {
        var context = list.getContext();
        int end = Math.min(sources.size(), rows + ROWS);
        for (; rows < end; rows++) {
            if (rows > 0) {
                var divider = new View(context);
                divider.setBackgroundColor(Theme.getColor(Theme.key_divider, resourcesProvider));
                list.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
            }
            list.addView(createRow(context, sources.get(rows)), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
    }

    private View createRow(Context context, Source source) {
        var header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        var senderView = TextHelper.makeTextView(context, 15, Theme.key_dialogTextLink, true, resourcesProvider);
        senderView.setSingleLine(true);
        senderView.setEllipsize(TextUtils.TruncateAt.END);
        senderView.setText(source.sender);
        if (source.color != 0) {
            senderView.setTextColor(source.color);
        }
        header.addView(senderView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));
        var timeView = TextHelper.makeTextView(context, 13, Theme.key_dialogTextGray2, false, resourcesProvider);
        timeView.setText(source.time);
        header.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        var row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(22), dp(10), dp(22), dp(11));
        row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourcesProvider), Theme.RIPPLE_MASK_ALL));
        row.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (!source.text.isEmpty()) {
            var textView = TextHelper.makeTextView(context, 15, Theme.key_dialogTextBlack, false, resourcesProvider);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, SummaryBottomSheet.getTextSize(15));
            textView.setMaxLines(MAX_LINES);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setText(source.text);
            row.addView(textView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
        }
        row.setOnClickListener(v -> {
            dismiss();
            source.open.run();
        });
        return row;
    }
}
