package com.benbenyu.btquicklaunch;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Floating voice assistant status card paired with an Apple Intelligence / Siri-style animated
 * rainbow edge-glow marquee around the screen perimeter.
 */
final class VoiceOverlayPanel {
  interface Actions {
    void onSpeakAgain();

    void onDismiss();
  }

  private final Context appContext;
  private final WindowManager wm;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Actions actions;

  private SiriEdgeGlowView edgeGlowView;
  private boolean glowAttached = false;

  private LinearLayout rootView;
  private TextView statusText;
  private TextView userText;
  private TextView toolText;
  private TextView replyText;
  private boolean attached = false;

  VoiceOverlayPanel(Context context, Actions actions) {
    this.appContext = context.getApplicationContext();
    this.wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
    this.actions = actions;
  }

  static boolean canDrawOverlays(Context c) {
    return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
  }

  void show(final String status, final String user, final String tool, final String reply) {
    main.post(
        () -> {
          if (!canDrawOverlays(appContext) || wm == null) return;
          ensureGlowAttached();
          ensureView();
          if (!attached) {
            WindowManager.LayoutParams lp =
                new WindowManager.LayoutParams(
                    dp(340),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(42);
            try {
              wm.addView(rootView, lp);
              attached = true;
            } catch (Throwable t) {
              AppLog.write("OVERLAY_ADD_ERR " + t.getMessage(), t);
              return;
            }
          }
          if (status != null) statusText.setText(status);
          updateText(userText, user == null || user.isEmpty() ? null : "你： " + user);
          updateText(toolText, tool == null || tool.isEmpty() ? null : "工具： " + tool);
          updateText(replyText, reply);
        });
  }

  void hide() {
    main.post(
        () -> {
          if (attached && wm != null && rootView != null) {
            try {
              wm.removeViewImmediate(rootView);
            } catch (Throwable ignored) {
            }
          }
          attached = false;
          if (glowAttached && wm != null && edgeGlowView != null) {
            edgeGlowView.stopAnim();
            try {
              wm.removeViewImmediate(edgeGlowView);
            } catch (Throwable ignored) {
            }
          }
          glowAttached = false;
        });
  }

  private void ensureGlowAttached() {
    if (edgeGlowView == null) {
      edgeGlowView = new SiriEdgeGlowView(appContext);
    }
    if (!glowAttached) {
      WindowManager.LayoutParams lp =
          new WindowManager.LayoutParams(
              WindowManager.LayoutParams.MATCH_PARENT,
              WindowManager.LayoutParams.MATCH_PARENT,
              Build.VERSION.SDK_INT >= 26
                  ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                  : WindowManager.LayoutParams.TYPE_PHONE,
              WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                  | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                  | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                  | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                  | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                  | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                  | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
              PixelFormat.TRANSLUCENT);
      try {
        wm.addView(edgeGlowView, lp);
        glowAttached = true;
      } catch (Throwable t) {
        AppLog.write("GLOW_ADD_ERR " + t.getMessage(), t);
      }
    }
    edgeGlowView.startAnim();
  }

  private void updateText(TextView tv, String text) {
    if (text == null || text.trim().isEmpty()) {
      tv.setVisibility(View.GONE);
      tv.setText("");
    } else {
      tv.setVisibility(View.VISIBLE);
      tv.setText(text.trim());
    }
  }

  private void ensureView() {
    if (rootView != null) return;
    LinearLayout card = new LinearLayout(appContext);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(16), dp(14), dp(16), dp(14));
    card.setBackground(IosUi.roundRect(0xEB1C1C1E, 18, appContext));

    LinearLayout top = new LinearLayout(appContext);
    top.setGravity(Gravity.CENTER_VERTICAL);
    statusText = new TextView(appContext);
    statusText.setTextSize(14);
    statusText.setTypeface(Typeface.DEFAULT_BOLD);
    statusText.setTextColor(0xff0a84ff);
    top.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1f));

    TextView closeBtn = new TextView(appContext);
    closeBtn.setText("关闭");
    closeBtn.setTextSize(13);
    closeBtn.setTextColor(0xffaeaeb2);
    closeBtn.setPadding(dp(10), dp(4), dp(4), dp(4));
    closeBtn.setOnClickListener(
        v -> {
          hide();
          if (actions != null) actions.onDismiss();
        });
    top.addView(closeBtn);
    card.addView(top);

    userText = new TextView(appContext);
    userText.setTextSize(14);
    userText.setTextColor(0xffd1d1d6);
    userText.setPadding(0, dp(8), 0, 0);
    userText.setVisibility(View.GONE);
    card.addView(userText);

    toolText = new TextView(appContext);
    toolText.setTextSize(12);
    toolText.setTextColor(0xff30d158);
    toolText.setPadding(0, dp(6), 0, 0);
    toolText.setVisibility(View.GONE);
    card.addView(toolText);

    ScrollView scroll = new ScrollView(appContext);
    LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
    sp.topMargin = dp(8);
    replyText = new TextView(appContext);
    replyText.setTextSize(16);
    replyText.setTextColor(Color.WHITE);
    replyText.setLineSpacing(dp(3), 1f);
    replyText.setMaxLines(8);
    replyText.setVisibility(View.GONE);
    scroll.addView(replyText);
    card.addView(scroll, sp);

    LinearLayout bottom = new LinearLayout(appContext);
    bottom.setGravity(Gravity.END);
    bottom.setPadding(0, dp(10), 0, 0);

    TextView speakBtn = new TextView(appContext);
    speakBtn.setText("继续对话");
    speakBtn.setTextSize(13);
    speakBtn.setTypeface(Typeface.DEFAULT_BOLD);
    speakBtn.setTextColor(Color.WHITE);
    speakBtn.setBackground(IosUi.roundRect(0xff0a84ff, 12, appContext));
    speakBtn.setPadding(dp(14), dp(7), dp(14), dp(7));
    speakBtn.setOnClickListener(
        v -> {
          if (actions != null) actions.onSpeakAgain();
        });
    bottom.addView(speakBtn);
    card.addView(bottom);

    rootView = card;
  }

  private int dp(int v) {
    return (int) (v * appContext.getResources().getDisplayMetrics().density);
  }

  /** Animated Apple Intelligence / Siri-style colorful edge-glow marquee view. */
  static final class SiriEdgeGlowView extends View {
    private static final int[] SIRI_COLORS = {
      0xFFFF2E93, // Magenta
      0xFFA855F7, // Purple
      0xFF3B82F6, // Blue
      0xFF06B6D4, // Cyan
      0xFFF97316, // Warm Amber
      0xFFFF2E93  // Loop back to Magenta
    };

    private final Paint outerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerCrispPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private final RectF rect = new RectF();
    private SweepGradient shader;
    private ValueAnimator animator;
    private float angle = 0f;
    private float pulse = 0f;

    SiriEdgeGlowView(Context c) {
      super(c);
      setLayerType(LAYER_TYPE_SOFTWARE, null);
      float d = c.getResources().getDisplayMetrics().density;

      outerGlowPaint.setStyle(Paint.Style.STROKE);
      outerGlowPaint.setStrokeWidth(16f * d);
      outerGlowPaint.setMaskFilter(
          new android.graphics.BlurMaskFilter(14f * d, android.graphics.BlurMaskFilter.Blur.NORMAL));

      innerCrispPaint.setStyle(Paint.Style.STROKE);
      innerCrispPaint.setStrokeWidth(4.5f * d);
      innerCrispPaint.setMaskFilter(
          new android.graphics.BlurMaskFilter(2.5f * d, android.graphics.BlurMaskFilter.Blur.NORMAL));
    }

    void startAnim() {
      if (animator != null && animator.isRunning()) return;
      animator = ValueAnimator.ofFloat(0f, 360f);
      animator.setDuration(2400L);
      animator.setRepeatCount(ValueAnimator.INFINITE);
      animator.setInterpolator(new LinearInterpolator());
      animator.addUpdateListener(
          a -> {
            angle = (float) a.getAnimatedValue();
            pulse = (float) (0.82 + 0.18 * Math.sin(Math.toRadians(angle * 2f)));
            invalidate();
          });
      animator.start();
    }

    void stopAnim() {
      if (animator != null) {
        animator.cancel();
        animator = null;
      }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
      super.onSizeChanged(w, h, oldw, oldh);
      if (w > 0 && h > 0) {
        shader = new SweepGradient(w / 2f, h / 2f, SIRI_COLORS, null);
        outerGlowPaint.setShader(shader);
        innerCrispPaint.setShader(shader);
      }
    }

    @Override
    protected void onDraw(Canvas canvas) {
      super.onDraw(canvas);
      int w = getWidth();
      int h = getHeight();
      if (w <= 0 || h <= 0 || shader == null) return;

      matrix.setRotate(angle, w / 2f, h / 2f);
      shader.setLocalMatrix(matrix);

      float d = getResources().getDisplayMetrics().density;
      float inset = 2f * d;
      float radius = 26f * d;
      rect.set(inset, inset, w - inset, h - inset);

      outerGlowPaint.setAlpha((int) (215 * pulse));
      innerCrispPaint.setAlpha(245);
      canvas.drawRoundRect(rect, radius, radius, outerGlowPaint);
      canvas.drawRoundRect(rect, radius, radius, innerCrispPaint);
    }
  }
}
