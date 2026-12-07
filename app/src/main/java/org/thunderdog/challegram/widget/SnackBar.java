/*
 * This file is a part of Telegram X
 * Copyright © 2014 (tgx-android@pm.me)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * File created on 30/06/2019
 */
package org.thunderdog.challegram.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.support.ViewSupport;
import org.thunderdog.challegram.theme.ColorId;
import org.thunderdog.challegram.theme.Theme;
import org.thunderdog.challegram.tool.Screen;
import org.thunderdog.challegram.tool.Views;

import me.vkryl.android.AnimatorUtils;
import me.vkryl.android.animator.BoolAnimator;
import me.vkryl.android.animator.FactorAnimator;
import me.vkryl.android.widget.FrameLayoutFix;

public class SnackBar extends RelativeLayout {
  public interface Callback {
    void onSnackBarTransition (SnackBar v, float factor);
    default void onDestroySnackBar (SnackBar v) { }
  }

  private final LinearLayout contentRow;
  private final TextView textView;
  private final TextView dismissView;
  private final TextView actionView;
  private final ProgressLine progressLine;

  private final BoolAnimator isShowing;

  private @Nullable Runnable dismissAction;

  public SnackBar (Context context) {
    super(context);

    contentRow = new LinearLayout(context);
    contentRow.setOrientation(LinearLayout.HORIZONTAL);
    contentRow.setGravity(Gravity.CENTER_VERTICAL);
    contentRow.setId(View.generateViewId());
    RelativeLayout.LayoutParams rowParams = new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    rowParams.addRule(RelativeLayout.ALIGN_PARENT_TOP);
    contentRow.setLayoutParams(rowParams);

    textView = new TextView(context);
    textView.setTextColor(Theme.getColor(ColorId.snackbarUpdateText));
    textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    textView.setPadding(Screen.dp(12f), Screen.dp(12f), Screen.dp(4f), Screen.dp(12f));
    contentRow.addView(textView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    dismissView = new TextView(context);
    dismissView.setText("✕");
    dismissView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    dismissView.setTextColor(Theme.getColor(ColorId.snackbarUpdateText));
    dismissView.setPadding(Screen.dp(8f), Screen.dp(12f), Screen.dp(8f), Screen.dp(12f));
    dismissView.setVisibility(View.GONE);
    dismissView.setOnClickListener(v -> {
      if (dismissAction != null) {
        dismissAction.run();
      }
    });
    contentRow.addView(dismissView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    actionView = new TextView(context);
    actionView.setPadding(Screen.dp(12f), Screen.dp(12f), Screen.dp(12f), Screen.dp(12f));
    actionView.setTextColor(Theme.getColor(ColorId.snackbarUpdateAction));
    actionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    Views.setClickable(actionView);
    contentRow.addView(actionView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    addView(contentRow);

    progressLine = new ProgressLine(context);
    RelativeLayout.LayoutParams progressParams = new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Screen.dp(2f));
    progressParams.addRule(RelativeLayout.BELOW, contentRow.getId());
    progressLine.setLayoutParams(progressParams);
    progressLine.setVisibility(View.GONE);
    addView(progressLine);

    ViewSupport.setThemedBackground(this, ColorId.snackbarUpdate);

    isShowing = new BoolAnimator(0, new FactorAnimator.Target() {
      @Override
      public void onFactorChanged (int id, float factor, float fraction, FactorAnimator callee) {
        updateTranslation();
      }

      @Override
      public void onFactorChangeFinished (int id, float finalFactor, FactorAnimator callee) {
        updateTranslation();
        if (finalFactor == 0f && !isShowing.getValue() && callback != null) {
          callback.onDestroySnackBar(SnackBar.this);
        }
      }
    }, AnimatorUtils.DECELERATE_INTERPOLATOR, 180l);

    setLayoutParams(FrameLayoutFix.newParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    setOnTouchListener((v, e) -> true);
  }

  private Callback callback;

  public SnackBar setCallback (Callback callback) {
    this.callback = callback;
    return this;
  }

  public SnackBar setText (String text) {
    textView.setText(text);
    return this;
  }

  public SnackBar setAction (String action, Runnable callback, boolean dismissAutomatically) {
    Views.setMediumText(actionView, Lang.uppercase(action));
    actionView.setOnClickListener(v -> {
      callback.run();
      if (dismissAutomatically) {
        dismissSnackBar(true);
      }
    });
    return this;
  }

  /**
   * Shows a thin progress line at the bottom of the bar. Pass a value below {@code 0} to hide it.
   */
  public SnackBar setProgress (float progress) {
    progressLine.setProgress(progress);
    return this;
  }

  /**
   * Controls whether the bar can be closed by the user. Critical updates pass {@code false}, so the bar
   * stays until the new version is installed.
   */
  public SnackBar setDismissible (boolean dismissible, @Nullable Runnable onDismiss) {
    dismissAction = onDismiss;
    dismissView.setVisibility(dismissible ? View.VISIBLE : View.GONE);
    return this;
  }

  public SnackBar showSnackBar (boolean animated) {
    isShowing.setValue(true, animated);
    return this;
  }

  public SnackBar dismissSnackBar (boolean animated) {
    isShowing.setValue(false, animated);
    return this;
  }

  public SnackBar addThemeListeners (@Nullable ViewController<?> themeProvider) {
    if (themeProvider != null) {
      themeProvider.addThemeTextColorListener(actionView, ColorId.snackbarUpdateAction);
      themeProvider.addThemeTextColorListener(textView, ColorId.snackbarUpdateText);
      themeProvider.addThemeTextColorListener(dismissView, ColorId.snackbarUpdateText);
      themeProvider.addThemeInvalidateListener(progressLine);
      themeProvider.addThemeInvalidateListener(this);
    }
    return this;
  }

  public SnackBar removeThemeListeners (@Nullable ViewController<?> themeProvider) {
    if (themeProvider != null) {
      themeProvider.removeThemeListenerByTarget(textView);
      themeProvider.removeThemeListenerByTarget(dismissView);
      themeProvider.removeThemeListenerByTarget(actionView);
      themeProvider.removeThemeListenerByTarget(progressLine);
      themeProvider.removeThemeListenerByTarget(this);
    }
    return this;
  }

  private void updateTranslation () {
    float y = getMeasuredHeight() * (1f - isShowing.getFloatValue());
    if (getTranslationY() != y || y == 0) {
      if (callback != null) {
        callback.onSnackBarTransition(this, isShowing.getFloatValue());
      }
      setTranslationY(y);
    }
  }

  public float getVisibilityFactor () {
    return isShowing.getFloatValue();
  }

  @Override
  protected void onMeasure (int widthMeasureSpec, int heightMeasureSpec) {
    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    updateTranslation();
  }

  private static class ProgressLine extends View {
    private final Paint paint = new Paint();
    private float progress = -1f;

    ProgressLine (Context context) {
      super(context);
      paint.setColor(Theme.getColor(ColorId.snackbarUpdateAction));
    }

    void setProgress (float progress) {
      if (this.progress != progress) {
        this.progress = progress;
        setVisibility(progress >= 0f ? View.VISIBLE : View.GONE);
        invalidate();
      }
    }

    @Override
    protected void onDraw (Canvas canvas) {
      if (progress < 0f) {
        return;
      }
      paint.setColor(Theme.getColor(ColorId.snackbarUpdateAction));
      float fraction = Math.max(0f, Math.min(1f, progress));
      canvas.drawRect(0, 0, getMeasuredWidth() * fraction, getMeasuredHeight(), paint);
    }
  }
}
