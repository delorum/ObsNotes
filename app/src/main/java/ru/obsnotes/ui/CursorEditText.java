package ru.obsnotes.ui;

import android.content.Context;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import com.google.android.material.textfield.TextInputEditText;
import java.util.function.IntConsumer;

/** Reports taps, selection handles and hardware/IME cursor movements without changing focus. */
final class CursorEditText extends TextInputEditText {
  private IntConsumer selection, tap;
  private float downX, downY;
  private boolean tapping;

  void watchTap(IntConsumer listener) {
    tap = listener;
  }

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    if (tap == null) return super.onTouchEvent(event);
    float x = event.getX(), y = event.getY();
    if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
      tapping = !hasSelection();
      downX = x;
      downY = y;
    }
    if (tapping
        && (event.getPointerCount() != 1
            || Math.hypot(x - downX, y - downY)
                > ViewConfiguration.get(getContext()).getScaledTouchSlop())) tapping = false;
    boolean handled = super.onTouchEvent(event);
    if (tapping
        && event.getActionMasked() == MotionEvent.ACTION_UP
        && !hasSelection()
        && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()) {
      var layout = getLayout();
      float localX = x - getTotalPaddingLeft() + getScrollX();
      int localY = (int) y - getTotalPaddingTop() + getScrollY();
      int line = layout == null ? -1 : layout.getLineForVertical(localY);
      if (line >= 0
          && localY >= layout.getLineTop(line)
          && localY < layout.getLineBottom(line)
          && localX >= layout.getLineLeft(line)
          && localX <= layout.getLineRight(line)) tap.accept(getOffsetForPosition(x, y));
    }
    return handled;
  }

  CursorEditText(Context context) {
    super(context);
  }

  void watchSelection(IntConsumer listener) {
    selection = listener;
  }

  @Override
  protected void onSelectionChanged(int start, int end) {
    super.onSelectionChanged(start, end);
    if (selection != null) selection.accept(Math.max(0, start));
  }
}
