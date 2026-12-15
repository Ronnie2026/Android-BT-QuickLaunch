package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Compact dark floating status card showing live speech transcription, MCP tool calls, and
 * Doubao replies. Falls back cleanly when overlay permission is not granted.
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
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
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
        });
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
}
