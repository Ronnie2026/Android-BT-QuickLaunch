package com.benbenyu.btquicklaunch;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Floating voice assistant status card paired with an Apple Intelligence / Siri-style animated
 * rainbow edge-glow marquee and a live flowing audio waveform.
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
  private SiriWaveformView waveformView;
  private TextView statusText;
  private TextView userText;
  private TextView toolText;
  private TextView replyText;
  private boolean attached = false;
  private long attachedAtMs = 0L;

  VoiceOverlayPanel(Context context, Actions actions) {
    this.appContext = context.getApplicationContext();
    this.wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
    this.actions = actions;
  }

  static boolean canDrawOverlays(Context c) {
    return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
  }

  void setAudioLevel(final float level) {
    main.post(
        () -> {
          if (edgeGlowView != null && glowAttached) edgeGlowView.setAudioLevel(level);
          if (waveformView != null && attached) waveformView.setAudioLevel(level);
        });
  }

  void setThinking(final boolean thinking) {
    main.post(
        () -> {
          if (edgeGlowView != null && glowAttached) edgeGlowView.setThinking(thinking);
        });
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
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(42);
            try {
              wm.addView(rootView, lp);
              attached = true;
              attachedAtMs = SystemClock.uptimeMillis();
            } catch (Throwable t) {
              AppLog.write("OVERLAY_ADD_ERR " + t.getMessage(), t);
              return;
            }
          }
          if (waveformView != null) waveformView.startAnim();
          if (status != null) statusText.setText(status);
          updateText(userText, user == null || user.isEmpty() ? null : "你： " + user);
          updateText(toolText, tool == null || tool.isEmpty() ? null : "工具： " + tool);
          updateText(replyText, reply);
        });
  }

  void hide() {
    main.post(
        () -> {
          if (waveformView != null) waveformView.stopAnim();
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
    card.setOnTouchListener(
        (v, ev) -> {
          if (ev != null
              && ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE
              && SystemClock.uptimeMillis() - attachedAtMs > 250L) {
            if (actions != null) actions.onDismiss();
            else hide();
            return true;
          }
          return false;
        });

    LinearLayout top = new LinearLayout(appContext);
    top.setGravity(Gravity.CENTER_VERTICAL);
    statusText = new TextView(appContext);
    statusText.setTextSize(14);
    statusText.setTypeface(Typeface.DEFAULT_BOLD);
    statusText.setTextColor(0xff0a84ff);
    top.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1f));
    card.addView(top);

    waveformView = new SiriWaveformView(appContext);
    LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-1, dp(36));
    wp.topMargin = dp(6);
    card.addView(waveformView, wp);

    userText = new TextView(appContext);
    userText.setTextSize(14);
    userText.setTextColor(0xffd1d1d6);
    userText.setPadding(0, dp(6), 0, 0);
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
    bottom.setOrientation(LinearLayout.HORIZONTAL);
    bottom.setGravity(Gravity.CENTER_VERTICAL);
    bottom.setPadding(0, dp(12), 0, 0);

    TextView closeBtn = new TextView(appContext);
    closeBtn.setText("退出关闭");
    closeBtn.setTextSize(15);
    closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
    closeBtn.setGravity(Gravity.CENTER);
    closeBtn.setTextColor(Color.WHITE);
    closeBtn.setBackground(IosUi.roundRect(0xff3a3a3c, 14, appContext));
    closeBtn.setMinHeight(dp(44));
    closeBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
    closeBtn.setOnClickListener(
        v -> {
          if (actions != null) actions.onDismiss();
          else hide();
        });
    LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(0, -2, 1f);
    closeLp.rightMargin = dp(10);
    bottom.addView(closeBtn, closeLp);

    TextView speakBtn = new TextView(appContext);
    speakBtn.setText("继续对话");
    speakBtn.setTextSize(15);
    speakBtn.setTypeface(Typeface.DEFAULT_BOLD);
    speakBtn.setGravity(Gravity.CENTER);
    speakBtn.setTextColor(Color.WHITE);
    speakBtn.setBackground(IosUi.roundRect(0xff0a84ff, 14, appContext));
    speakBtn.setMinHeight(dp(44));
    speakBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
    speakBtn.setOnClickListener(
        v -> {
          if (actions != null) actions.onSpeakAgain();
        });
    bottom.addView(speakBtn, new LinearLayout.LayoutParams(0, -2, 1f));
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
      0xFFFF2E93
    };

    private final Paint outerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerCrispPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private final RectF rect = new RectF();
    private SweepGradient shader;
    private ValueAnimator animator;
    private float angle = 0f;
    private float pulse = 0f;
    private float targetLevel = 0.15f;
    private float smoothLevel = 0.15f;
    private boolean thinking = false;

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

    void setAudioLevel(float level) {
      this.targetLevel = Math.max(0.08f, Math.min(1.0f, level));
    }

    void setThinking(boolean thinking) {
      this.thinking = thinking;
      invalidate();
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
            if (thinking) {
              double breath = 0.5 + 0.5 * Math.sin(Math.toRadians(angle * 2f));
              smoothLevel = (float) (0.25 + 0.65 * breath);
              pulse = (float) (0.38 + 0.62 * breath);
            } else {
              smoothLevel += (targetLevel - smoothLevel) * 0.25f;
              pulse = (float) (0.80 + 0.20 * Math.sin(Math.toRadians(angle * 2f)));
            }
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
      outerGlowPaint.setStrokeWidth((14f + 12f * smoothLevel) * d);
      float inset = 2f * d;
      float radius = 26f * d;
      rect.set(inset, inset, w - inset, h - inset);

      outerGlowPaint.setAlpha((int) Math.min(255, (195 + 55 * smoothLevel) * pulse));
      innerCrispPaint.setAlpha(245);
      canvas.drawRoundRect(rect, radius, radius, outerGlowPaint);
      canvas.drawRoundRect(rect, radius, radius, innerCrispPaint);
    }
  }

  /** Multi-ribbon flowing Siri-style audio waveform driven by live microphone energy. */
  static final class SiriWaveformView extends View {
    private static final int[] WAVE_COLORS = {0xFFFF2E93, 0xFFA855F7, 0xFF3B82F6, 0xFF06B6D4};
    private static final int[] PRIMARY_GRADIENT_COLORS = {
      0x00FF2E93, 0xFFFF2E93, 0xFF3B82F6, 0xFF06B6D4, 0x0006B6D4
    };
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private LinearGradient primaryShader;
    private ValueAnimator animator;
    private float phase = 0f;
    private float targetLevel = 0.12f;
    private float smoothLevel = 0.12f;

    SiriWaveformView(Context c) {
      super(c);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void setAudioLevel(float level) {
      this.targetLevel = Math.max(0.08f, Math.min(1.0f, level));
    }

    void startAnim() {
      if (animator != null && animator.isRunning()) return;
      animator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2.0));
      animator.setDuration(1200L);
      animator.setRepeatCount(ValueAnimator.INFINITE);
      animator.setInterpolator(new LinearInterpolator());
      animator.addUpdateListener(
          a -> {
            phase = (float) a.getAnimatedValue();
            smoothLevel += (targetLevel - smoothLevel) * 0.25f;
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
      if (w > 0) {
        primaryShader =
            new LinearGradient(0, 0, w, 0, PRIMARY_GRADIENT_COLORS, null, Shader.TileMode.CLAMP);
      } else {
        primaryShader = null;
      }
    }

    @Override
    protected void onDraw(Canvas canvas) {
      super.onDraw(canvas);
      int w = getWidth();
      int h = getHeight();
      if (w <= 0 || h <= 0) return;

      float d = getResources().getDisplayMetrics().density;
      float cy = h / 2f;
      float maxAmp = h * 0.42f * (0.20f + 0.80f * smoothLevel);

      for (int layer = 0; layer < 4; layer++) {
        path.reset();
        float freq = 2.0f + layer * 0.65f;
        float layerPhase = phase * (1.0f + layer * 0.35f) + layer * 1.1f;
        float amp = maxAmp * (1.0f - layer * 0.16f);

        paint.setColor(WAVE_COLORS[layer]);
        paint.setAlpha(layer == 0 ? 235 : 155);
        paint.setStrokeWidth((layer == 0 ? 2.4f : 1.7f) * d);
        paint.setShader(layer == 0 ? primaryShader : null);

        int steps = 48;
        for (int i = 0; i <= steps; i++) {
          float t = i / (float) steps;
          float x = t * w;
          // Taper ends smoothly to 0 so edges look like Siri ribbons
          float env = (float) Math.sin(t * Math.PI);
          float y = cy + (float) Math.sin(t * Math.PI * 2.0 * freq - layerPhase) * amp * env;
          if (i == 0) path.moveTo(x, y);
          else path.lineTo(x, y);
        }
        canvas.drawPath(path, paint);
      }
    }
  }
}
