package tw.nekomimi.nekogram.summary;

import android.app.Activity;
import android.graphics.Bitmap;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;

/**
 * A window of the AI. It outlives its view: when that is folded into the bar of Telegram, see {@link AiTabs}, the work
 * goes on, and what comes meanwhile is in the view that is made when the window opens again.
 */
final class AiWindow {

    /** Does the work and makes the text. */
    interface Owner {
        /** A view for this screen, the window is on it from now on. */
        SummaryBottomSheet create(BaseFragment fragment);

        /**
         * Puts the text into the new view, with everything that came while there was none.
         *
         * @return whether it goes to something new in the text; otherwise the text stays where it was
         */
        boolean render();

        /** Nothing would be lost with this window. */
        boolean isEmpty();

        /** The view is folded. The work goes on, but the screen can be gone before the window opens again. */
        void onFolded();

        /** The window is closed, the work stops. */
        void onClosed();
    }

    private static final ArrayList<AiWindow> open = new ArrayList<>();

    final Owner owner;
    final int account;
    final long user;
    final String key;
    private final String heading;
    private final String name;
    private boolean noforwards;
    private final WindowState state = new WindowState();
    // null while the window is folded
    private SummaryBottomSheet view;
    private Activity activity;
    // the text for the card, null if there is none or it must not be seen there
    private Bitmap picture;
    // it says that the answer is on its way
    private boolean pictureAsking;
    private boolean linkOpened;
    // the user has chosen what happens to the window
    private boolean folding;
    private boolean closing;
    private boolean closed;
    private final Runnable updateMark = this::updateMark;

    /**
     * @param key     of the same thing, there are no two windows about it
     * @param heading what the window is for
     * @param name    what it is about, for the bar
     */
    AiWindow(Owner owner, int account, String key, String heading, CharSequence name, boolean noforwards) {
        this.owner = owner;
        this.account = account;
        user = UserConfig.getInstance(account).getClientUserId();
        this.key = key;
        this.heading = heading;
        this.name = name == null ? "" : name.toString();
        this.noforwards = noforwards;
    }

    /** The windows on the screen make room for something else. */
    static void hideAll() {
        for (var window : new ArrayList<>(open)) {
            window.hide();
        }
    }

    /**
     * For the first time, or after {@link #open}.
     *
     * @return false if the screen cannot show it yet
     */
    boolean show(BaseFragment fragment) {
        var context = fragment.getParentActivity();
        if (context == null) {
            return false;
        }
        var created = owner.create(fragment);
        created.setOnDismissListener((Runnable) () -> onHidden(created));
        created.setOnClose(this::close);
        created.setOnFold(AiTabs.isAvailable(this, context) ? this::fold : null);
        // the window that is there now is folded by this, and it must not take the place of this one
        view = created;
        activity = context;
        linkOpened = false;
        folding = false;
        if (fragment.showDialog(created) == null) {
            view = null;
            activity = null;
            owner.onFolded();
            return false;
        }
        open.add(this);
        return true;
    }

    /**
     * Shows a folded window again.
     *
     * @return false if the screen cannot show it yet
     */
    boolean open(BaseFragment fragment) {
        if (closed) {
            return true;
        }
        if (view == null) {
            if (!show(fragment)) {
                return false;
            }
            AiTabs.remove(this);
            fill();
        }
        return true;
    }

    private void fill() {
        if (state.isFull()) {
            view.setFull();
        }
        if (state.getSubtitle() != null) {
            view.setSubtitle(state.getSubtitle());
        }
        view.setTyped(state.getTyped());
        var phase = state.getPhase();
        var text = state.getText();
        switch (phase) {
            case LOADING -> view.showLoading(text);
            case MESSAGE -> view.showMessage(text);
            case ERROR -> view.showError(text, state.getRetry());
            case RESULT, MORE -> {
                boolean moved = owner.render();
                if (phase == WindowState.Phase.MORE) {
                    showMoreLoading(text);
                }
                view.setAsking(state.isAsking());
                if (!moved && state.getScroll() > 0) {
                    view.setTextScroll(state.getScroll());
                }
            }
        }
    }

    /** The view leaves the screen, whoever has asked for it. */
    private void onHidden(SummaryBottomSheet hidden) {
        if (view != hidden) {
            return;
        }
        state.leave(hidden.getTyped(), hidden.getTextScroll(), hidden.isFull());
        // before anything changes in it
        pictureAsking = state.isAsking();
        picture = closing || noforwards || state.getPhase() != WindowState.Phase.RESULT && state.getPhase() != WindowState.Phase.MORE ? null : hidden.takePicture();
        linkOpened = hidden.isLinkOpened();
        var from = activity;
        view = null;
        activity = null;
        open.remove(this);
        if (!closing && (folding || state.isWorthKeeping(owner.isEmpty())) && AiTabs.add(this, from)) {
            hidden.setFoldPlace(AiTabs.getPlace());
            owner.onFolded();
        } else {
            finish();
        }
        // a question of it, or a list of messages
        hidden.dismissChild();
    }

    /** Into the bar, also when there is nothing in the window that would be lost. */
    private void fold() {
        folding = true;
        hide();
    }

    /** Into the bar if it is there and the window is worth it, otherwise it closes. */
    void hide() {
        if (view != null) {
            view.dismiss();
        }
    }

    void close() {
        closing = true;
        var shown = view;
        if (shown != null) {
            shown.dismiss();
            // does nothing if the listener has done it
            onHidden(shown);
        } else {
            AiTabs.remove(this);
            finish();
        }
    }

    /** The bar has dropped it, or it was not folded. */
    void finish() {
        if (!closed) {
            closed = true;
            owner.onClosed();
        }
    }

    boolean isOpen() {
        return view != null;
    }

    /** The answer is on its way. */
    boolean isWorking() {
        return state.isWorking();
    }

    /** There is no text, only a message why. */
    boolean hasFailed() {
        return state.hasFailed();
    }

    String getTitle() {
        var mark = switch (state.getMark()) {
            case NONE -> "";
            case READY -> LocaleController.getString(R.string.AiWindowReady);
            case FAILED -> LocaleController.getString(R.string.AiWindowFailed);
        };
        return WindowState.getTitle(mark, heading, name, noforwards);
    }

    Bitmap getPicture() {
        return picture;
    }

    /** What the bar says about a folded window has perhaps changed. Several changes at once are seen as one. */
    private void onChanged() {
        if (view == null && !closed) {
            AndroidUtilities.cancelRunOnUIThread(updateMark);
            AndroidUtilities.runOnUIThread(updateMark);
        }
    }

    private void updateMark() {
        if (view == null && !closed && state.updateMark()) {
            if (pictureAsking && state.getMark() != WindowState.Mark.NONE) {
                picture = null;
            }
            AiTabs.renew(this);
        }
    }

    /** Null while the window is folded. */
    SummaryBottomSheet getView() {
        return view;
    }

    /** The view has closed after a tap on a link in the text, which opens another screen. */
    boolean isLinkOpened() {
        return linkOpened && !closing;
    }

    int getTextScroll() {
        return view != null ? view.getTextScroll() : state.getScroll();
    }

    void setSubtitle(CharSequence subtitle) {
        state.setSubtitle(subtitle);
        if (view != null) {
            view.setSubtitle(subtitle);
        }
    }

    /** Of a question or of a part of the work, for the bar: the window itself tells why. */
    void setFailed() {
        state.setFailed();
    }

    void setAsking(boolean asking) {
        state.setAsking(asking);
        onChanged();
        if (view != null) {
            view.setAsking(asking);
        }
    }

    void setNoforwards() {
        if (noforwards) {
            return;
        }
        noforwards = true;
        picture = null;
        if (view != null) {
            view.setNoforwards(true);
        } else {
            // the name of the chat is in the bar already
            AiTabs.renew(this);
        }
    }

    void showLoading(CharSequence status) {
        state.setPhase(WindowState.Phase.LOADING, status, null);
        onChanged();
        if (view != null) {
            view.showLoading(status);
        }
    }

    void showMoreLoading(CharSequence status) {
        state.setPhase(WindowState.Phase.MORE, status, null);
        onChanged();
        if (view != null) {
            view.showMoreLoading(status);
        }
    }

    void showMessage(CharSequence text) {
        state.setPhase(WindowState.Phase.MESSAGE, text, null);
        onChanged();
        if (view != null) {
            view.showMessage(text);
        }
    }

    void showError(CharSequence text, Runnable retry) {
        state.setPhase(WindowState.Phase.ERROR, text, retry);
        onChanged();
        if (view != null) {
            view.showError(text, retry);
        }
    }

    /** The text is ready, or a new one: {@link Owner#render} puts it into the view, now or when there is one. */
    void setResult() {
        state.setPhase(WindowState.Phase.RESULT, null, null);
        onChanged();
    }

    /** @return false if the text has to be made again to show it */
    boolean replaceText(String old, String text) {
        // it is made again anyway when the window opens
        return view == null || view.replaceText(old, text);
    }
}
