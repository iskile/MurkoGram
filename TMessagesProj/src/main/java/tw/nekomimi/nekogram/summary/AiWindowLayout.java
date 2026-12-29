package tw.nekomimi.nekogram.summary;

import android.animation.ValueAnimator;
import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.core.widget.NestedScrollView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.CubicBezierInterpolator;

import java.util.function.BooleanSupplier;

/**
 * What a window of the AI consists of, from top to bottom. It has two heights, like the window of a mini app: a part of
 * the screen and all of it. A drag of the text or of the header changes between them, and a question needs all of it.
 * The sheet around it sees only the drags down of a low window.
 */
class AiWindowLayout extends LinearLayout {

    private static final float LOW_PART = 0.6f;
    private static final int DURATION_MS = 220;
    // the text of a low window
    private static final int MIN_CONTENT_DP = 180;

    private final BooleanSupplier keyboard;
    private final int touchSlop;
    // the text, it scrolls when there is nothing left to grow
    private NestedScrollView scrollView;

    // 0 is the part of the screen, 1 is all of it
    private float expansion;
    private ValueAnimator animator;
    private int lowHeight;
    private int fullHeight;

    // in the coordinates of the screen: the window itself moves under the finger
    private float downX;
    private float downY;
    private float lastY;
    private float downExpansion;
    private boolean onText;
    private boolean dragging;
    private VelocityTracker velocity;

    /** @param keyboard whether it is on the screen */
    AiWindowLayout(Context context, BooleanSupplier keyboard) {
        super(context);
        this.keyboard = keyboard;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(VERTICAL);
    }

    void setScrollView(NestedScrollView view) {
        scrollView = view;
    }

    /** It takes the drags in both directions, and the sheet none. */
    boolean isExpanded() {
        return hasTwoHeights() && expansion > 0;
    }

    /** The user, or a question, has made it so. */
    boolean isFull() {
        return expansion >= 0.5f;
    }

    void setFull() {
        cancelAnimator();
        expansion = 1f;
        requestLayout();
    }

    /** The screen of a phone that lies is low, and so is what the keyboard leaves. */
    private boolean hasTwoHeights() {
        return lowHeight < fullHeight;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            boolean typing = keyboard.getAsBoolean();
            // it can still be the one of the chat behind
            if (typing && findFocus() instanceof EditText) {
                cancelAnimator();
                expansion = 1f;
            }
            fullHeight = SummaryBottomSheet.getRoom(MeasureSpec.getSize(heightMeasureSpec));
            lowHeight = typing || SummaryBottomSheet.isLow() ? fullHeight : Math.round(fullHeight * LOW_PART);
            int height = lowHeight + Math.round((fullHeight - lowHeight) * expansion);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            int needed = Math.min(fullHeight, getFixedHeight() + AndroidUtilities.dp(MIN_CONTENT_DP));
            if (needed <= lowHeight) {
                return;
            }
            // a small screen or large letters: the low window is as high as it has to be
            lowHeight = needed;
            heightMeasureSpec = MeasureSpec.makeMeasureSpec(lowHeight + Math.round((fullHeight - lowHeight) * expansion), MeasureSpec.EXACTLY);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    /** Of everything but the view that takes what is left. */
    private int getFixedHeight() {
        int height = getPaddingTop() + getPaddingBottom();
        for (int i = 0; i < getChildCount(); i++) {
            var child = getChildAt(i);
            if (child.getVisibility() != GONE) {
                var params = (LayoutParams) child.getLayoutParams();
                height += params.topMargin + params.bottomMargin + (params.weight > 0 ? 0 : child.getMeasuredHeight());
            }
        }
        return height;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        return hasTwoHeights() && track(event) || super.onInterceptTouchEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!hasTwoHeights() && !dragging) {
            return super.onTouchEvent(event);
        }
        track(event);
        // the empty places of the header can be dragged too
        return true;
    }

    /** The sheet moves with a text that is pulled over its end, which is only for a low window. */
    @Override
    public boolean onStartNestedScroll(View child, View target, int axes) {
        return isExpanded();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        cancelAnimator();
        recycleVelocity();
    }

    /** @return whether the finger drags the window */
    private boolean track(MotionEvent event) {
        float x = event.getRawX();
        float y = event.getRawY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                recycleVelocity();
                velocity = VelocityTracker.obtain();
                downX = x;
                downY = lastY = y;
                downExpansion = expansion;
                onText = isOnText(event);
                dragging = false;
            }
            case MotionEvent.ACTION_MOVE -> {
                addVelocity(event);
                if (!dragging && canDrag(x - downX, y - downY)) {
                    dragging = true;
                    cancelAnimator();
                    // without a jump over the slop
                    lastY = y;
                }
                if (dragging) {
                    drag(y - lastY);
                    lastY = y;
                }
            }
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getActionMasked() == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == 0) {
                    // the first finger leaves, and the next one takes its place
                    x += event.getX(1) - event.getX(0);
                    y += event.getY(1) - event.getY(0);
                }
                downX = x;
                downY = lastY = y;
                if (velocity != null) {
                    velocity.clear();
                }
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                boolean dragged = dragging;
                dragging = false;
                if (dragged) {
                    settle(event.getActionMasked() == MotionEvent.ACTION_UP ? getVelocity() : 0);
                }
                recycleVelocity();
                return dragged;
            }
        }
        return dragging;
    }

    private boolean isOnText(MotionEvent event) {
        if (scrollView == null || scrollView.getVisibility() != VISIBLE) {
            return false;
        }
        var parent = (View) scrollView.getParent();
        return event.getY() >= parent.getTop() && event.getY() < parent.getBottom();
    }

    private boolean canDrag(float dx, float dy) {
        if (Math.abs(dy) < touchSlop || Math.abs(dy) < Math.abs(dx)) {
            return false;
        }
        // a scrolled text goes back first
        return dy < 0 ? expansion < 1f : expansion > 0f && !(onText && scrollView.canScrollVertically(-1));
    }

    private void drag(float dy) {
        float range = fullHeight - lowHeight;
        if (range <= 0) {
            return;
        }
        // back to the beginning of the text, if this drag has scrolled it
        if (dy > 0 && onText && scrollView.canScrollVertically(-1)) {
            scrollView.scrollBy(0, -Math.round(dy));
            return;
        }
        float next = expansion - dy / range;
        if (next > 1f && onText) {
            scrollView.scrollBy(0, Math.round((next - 1f) * range));
        }
        next = Math.max(0f, Math.min(1f, next));
        if (next != expansion) {
            expansion = next;
            requestLayout();
        }
    }

    /** The finger has gone: it stays at one of the two heights. */
    private void settle(float speed) {
        boolean fast = Math.abs(speed) > AndroidUtilities.dp(300);
        if (expansion >= 1f && fast && speed < 0) {
            if (onText) {
                scrollView.fling(-Math.round(speed));
            }
            return;
        }
        boolean full;
        if (fast) {
            full = speed < 0;
        } else {
            float moved = (expansion - downExpansion) * (fullHeight - lowHeight);
            boolean enough = Math.abs(moved) > Math.min(AndroidUtilities.dp(40), (fullHeight - lowHeight) / 3f);
            full = enough ? moved > 0 : downExpansion >= 0.5f;
        }
        animate(full ? 1f : 0f);
    }

    private void animate(float to) {
        cancelAnimator();
        if (expansion == to) {
            return;
        }
        var started = ValueAnimator.ofFloat(expansion, to);
        started.addUpdateListener(animation -> {
            expansion = (float) animation.getAnimatedValue();
            requestLayout();
        });
        started.setDuration(DURATION_MS);
        started.setInterpolator(CubicBezierInterpolator.DEFAULT);
        animator = started;
        started.start();
    }

    private void cancelAnimator() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    private void addVelocity(MotionEvent event) {
        if (velocity == null) {
            velocity = VelocityTracker.obtain();
        }
        var moved = MotionEvent.obtain(event);
        moved.setLocation(event.getRawX(), event.getRawY());
        velocity.addMovement(moved);
        moved.recycle();
    }

    private float getVelocity() {
        if (velocity == null) {
            return 0;
        }
        velocity.computeCurrentVelocity(1000);
        return velocity.getYVelocity();
    }

    private void recycleVelocity() {
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }
}
