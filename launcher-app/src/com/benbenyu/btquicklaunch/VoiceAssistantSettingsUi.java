package com.benbenyu.btquicklaunch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;

/** Settings UI for the Voice Assistant, Cloud ASR/TTS, Volcano Engine Ark, and MCP. */
final class VoiceAssistantSettingsUi {
  private static final Handler MAIN = new Handler(Looper.getMainLooper());

  static void show(final Activity activity, final SharedPreferences p, final boolean paper) {
    final Dialog dialog = new Dialog(activity);
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(IosUi.bg(paper));
    root.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 10));

    LinearLayout topBar = new LinearLayout(activity);
    topBar.setGravity(Gravity.CENTER_VERTICAL);
    topBar.setPadding(dp(activity, 4), dp(activity, 6), dp(activity, 4), dp(activity, 10));

    TextView title = new TextView(activity);
    title.setText("语音助手与 MCP");
    title.setTextSize(19);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setTextColor(IosUi.textPrimary(paper));
    topBar.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

    TextView close = new TextView(activity);
    close.setText("完成");
    close.setTextSize(16);
    close.setTypeface(Typeface.DEFAULT_BOLD);
    close.setTextColor(IosUi.accent(paper));
    close.setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 4), dp(activity, 6));
    close.setOnClickListener(v -> dialog.dismiss());
    topBar.addView(close);
    root.addView(topBar);

    ScrollView scroll = new ScrollView(activity);
    LinearLayout body = new LinearLayout(activity);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(0, 0, 0, dp(activity, 24));
    scroll.addView(body);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

    renderContent(activity, p, paper, body, dialog);

    dialog.setContentView(root);
    if (dialog.getWindow() != null) {
      dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
      dialog.show();
      dialog.getWindow().setLayout(-1, -1);
      dialog.getWindow().getDecorView().setSystemUiVisibility(5894);
    } else {
      dialog.show();
    }
  }

  private static void renderContent(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog) {
    body.removeAllViews();

    // 1. 基础开关与测试
    body.addView(IosUi.header(activity, "语音助手", paper));
    LinearLayout mainCard = IosUi.card(activity, paper);
    mainCard.addView(
        IosUi.switchRow(
            activity,
            "启用语音助手服务",
            VoiceAssistantConfig.isEnabled(p),
            paper,
            null,
            (v, on) -> {
              if (on && !hasMicPermission(activity)) {
                requestMicPermission(activity);
              }
              p.edit().putBoolean(VoiceAssistantConfig.PREF_ENABLED, on).apply();
              VoiceAssistantService.syncServiceState(activity);
            }));
    mainCard.addView(IosUi.divider(activity, paper));
    mainCard.addView(
        IosUi.switchRow(
            activity,
            "语音播报回复 (TTS)",
            VoiceAssistantConfig.isTtsEnabled(p),
            paper,
            null,
            (v, on) -> p.edit().putBoolean(VoiceAssistantConfig.PREF_TTS_ENABLED, on).apply()));
    mainCard.addView(IosUi.divider(activity, paper));
    mainCard.addView(
        IosUi.switchRow(
            activity,
            "全局悬浮状态卡片",
            VoiceAssistantConfig.isOverlayEnabled(p),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean(VoiceAssistantConfig.PREF_OVERLAY_ENABLED, on).apply();
              if (on && !VoiceOverlayPanel.canDrawOverlays(activity)) {
                Intent in =
                    new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(in);
              }
            }));
    mainCard.addView(IosUi.divider(activity, paper));
    mainCard.addView(
        IosUi.disclosureRow(
            activity,
            "立即语音唤醒测试",
            hasMicPermission(activity) ? "点击开始说话" : "需先授录音权限",
            paper,
            false,
            () -> {
              if (!hasMicPermission(activity)) {
                requestMicPermission(activity);
                return;
              }
              parentDialog.dismiss();
              VoiceAssistantService.triggerListening(activity);
            }));
    mainCard.addView(IosUi.divider(activity, paper));
    mainCard.addView(
        IosUi.disclosureRow(
            activity,
            "文字指令测试（豆包 + MCP）",
            "发一句话",
            paper,
            false,
            () -> promptTextQuery(activity, parentDialog)));
    body.addView(mainCard);

    // 2. 云端语音识别与播报 (OpenAI 兼容接口)
    body.addView(IosUi.header(activity, "云端语音识别与真人播报", paper));
    LinearLayout speechCard = IosUi.card(activity, paper);
    String curAsrEp = VoiceAssistantConfig.getAsrEndpoint(p);
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "云端 ASR 接口地址",
            curAsrEp,
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "云端语音识别 (ASR) Endpoint",
                    "OpenAI 兼容 /v1/audio/transcriptions 地址",
                    curAsrEp,
                    false,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ASR_ENDPOINT, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    speechCard.addView(IosUi.divider(activity, paper));
    String curAsrKey = p.getString(VoiceAssistantConfig.PREF_ASR_API_KEY, "").trim();
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "ASR API Key",
            curAsrKey.isEmpty() ? "默认复用方舟 Key" : maskSecret(curAsrKey),
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "云端 ASR API Key",
                    "留空则复用火山方舟 API Key",
                    curAsrKey,
                    true,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ASR_API_KEY, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    speechCard.addView(IosUi.divider(activity, paper));
    String curAsrModel = VoiceAssistantConfig.getAsrModel(p);
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "ASR 模型名",
            curAsrModel,
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "云端 ASR 模型",
                    "例如 whisper-1 / FunAudioLLM/SenseVoiceSmall",
                    curAsrModel,
                    false,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ASR_MODEL, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    speechCard.addView(IosUi.divider(activity, paper));
    String curTtsEp = VoiceAssistantConfig.getTtsEndpoint(p);
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "云端 TTS 接口地址",
            curTtsEp.isEmpty() ? "未配置（兜底用系统朗读）" : curTtsEp,
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "云端语音合成 (TTS) Endpoint",
                    "OpenAI 兼容 /v1/audio/speech 地址，留空用系统朗读",
                    curTtsEp,
                    false,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_TTS_ENDPOINT, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    speechCard.addView(IosUi.divider(activity, paper));
    String curTtsKey = p.getString(VoiceAssistantConfig.PREF_TTS_API_KEY, "").trim();
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "TTS API Key",
            curTtsKey.isEmpty() ? "默认复用 ASR/方舟 Key" : maskSecret(curTtsKey),
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "云端 TTS API Key",
                    "留空则复用 ASR 或方舟 API Key",
                    curTtsKey,
                    true,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_TTS_API_KEY, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    speechCard.addView(IosUi.divider(activity, paper));
    String curTtsModel = VoiceAssistantConfig.getTtsModel(p);
    String curTtsVoice = VoiceAssistantConfig.getTtsVoice(p);
    speechCard.addView(
        IosUi.disclosureRow(
            activity,
            "TTS 模型与音色",
            curTtsModel + " · " + curTtsVoice,
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "TTS 模型与音色 (逗号分隔)",
                    "例如 tts-1,alloy 或 FunAudioLLM/CosyVoice2-0.5B,alex",
                    curTtsModel + "," + curTtsVoice,
                    false,
                    val -> {
                      String[] parts = val.trim().split(",", 2);
                      if (parts.length >= 1 && !parts[0].trim().isEmpty()) {
                        p.edit().putString(VoiceAssistantConfig.PREF_TTS_MODEL, parts[0].trim()).apply();
                      }
                      if (parts.length == 2 && !parts[1].trim().isEmpty()) {
                        p.edit().putString(VoiceAssistantConfig.PREF_TTS_VOICE, parts[1].trim()).apply();
                      }
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    body.addView(speechCard);
    body.addView(
        IosUi.footer(
            activity,
            "本地仅做按键长按唤醒与波形采集，音频直接送云端 ASR 识别，回复优先调用云端真人 TTS 音频流播放（未配置时自动降级系统朗读）。",
            paper));

    // 3. 火山方舟豆包配置
    body.addView(IosUi.header(activity, "火山方舟豆包引擎", paper));
    LinearLayout arkCard = IosUi.card(activity, paper);
    String curKey = VoiceAssistantConfig.getArkApiKey(p);
    arkCard.addView(
        IosUi.disclosureRow(
            activity,
            "API Key",
            curKey.isEmpty() ? "未配置" : maskSecret(curKey),
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "火山方舟 API Key",
                    "请输入火山方舟控制台获取的 ARK API Key",
                    curKey,
                    true,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ARK_API_KEY, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    arkCard.addView(IosUi.divider(activity, paper));
    String curModel = VoiceAssistantConfig.getArkModel(p);
    arkCard.addView(
        IosUi.disclosureRow(
            activity,
            "模型 / Endpoint ID",
            curModel,
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "豆包模型或推理接入点 ID",
                    "例如 doubao-1-5-pro-32k-250115 或 ep-xxxxxxxx",
                    curModel,
                    false,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ARK_MODEL, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    arkCard.addView(IosUi.divider(activity, paper));
    String curEp = VoiceAssistantConfig.getArkEndpoint(p);
    arkCard.addView(
        IosUi.disclosureRow(
            activity,
            "API 地址",
            curEp.replace("https://", ""),
            paper,
            false,
            () ->
                editSingleText(
                    activity,
                    "火山方舟 API Endpoint",
                    "默认 https://ark.cn-beijing.volces.com/api/v3/chat/completions",
                    curEp,
                    false,
                    val -> {
                      p.edit().putString(VoiceAssistantConfig.PREF_ARK_ENDPOINT, val.trim()).apply();
                      renderContent(activity, p, paper, body, parentDialog);
                    })));
    arkCard.addView(IosUi.divider(activity, paper));
    arkCard.addView(
        IosUi.disclosureRow(
            activity,
            "System Prompt",
            "自定义人设",
            paper,
            false,
            () ->
                editMultiLineText(
                    activity,
                    "System Prompt",
                    VoiceAssistantConfig.getSystemPrompt(p),
                    val -> p.edit().putString(VoiceAssistantConfig.PREF_SYSTEM_PROMPT, val.trim()).apply())));
    arkCard.addView(IosUi.divider(activity, paper));
    arkCard.addView(
        IosUi.switchRow(
            activity,
            "推理前检查 Clash 代理",
            VoiceAssistantConfig.useProxyGuard(p),
            paper,
            null,
            (v, on) -> p.edit().putBoolean(VoiceAssistantConfig.PREF_USE_PROXY_GUARD, on).apply()));
    body.addView(arkCard);

    // 4. MCP Server 配置
    body.addView(IosUi.header(activity, "MCP 工具服务器", paper));
    LinearLayout mcpCard = IosUi.card(activity, paper);
    List<VoiceAssistantConfig.McpServerConfig> servers = VoiceAssistantConfig.getMcpServers(p);
    for (int i = 0; i < servers.size(); i++) {
      final int idx = i;
      final VoiceAssistantConfig.McpServerConfig srv = servers.get(i);
      String label = (srv.name == null || srv.name.isEmpty()) ? ("MCP #" + (i + 1)) : srv.name;
      String status = srv.enabled ? ("已启用 · " + srv.transport) : "已停用";
      mcpCard.addView(
          IosUi.disclosureRow(
              activity,
              label,
              status,
              paper,
              false,
              () -> showMcpServerEditor(activity, p, paper, body, parentDialog, idx)));
      mcpCard.addView(IosUi.divider(activity, paper));
    }
    mcpCard.addView(
        IosUi.disclosureRow(
            activity,
            "+ 添加 MCP Server",
            "HTTP / SSE",
            paper,
            false,
            () -> showMcpServerEditor(activity, p, paper, body, parentDialog, -1)));
    body.addView(mcpCard);
    body.addView(
        IosUi.footer(
            activity,
            "支持 Streamable HTTP 与 Legacy HTTP+SSE 协议的远程 MCP Server。云端豆包会自动发现已启用服务器上的工具并按需调用。",
            paper));
  }

  private static void showMcpServerEditor(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog,
      final int index) {
    final List<VoiceAssistantConfig.McpServerConfig> servers = VoiceAssistantConfig.getMcpServers(p);
    final VoiceAssistantConfig.McpServerConfig srv =
        (index >= 0 && index < servers.size())
            ? servers.get(index)
            : new VoiceAssistantConfig.McpServerConfig();
    if (index < 0) {
      srv.id = "mcp_" + System.currentTimeMillis();
      srv.enabled = true;
      srv.transport = VoiceAssistantConfig.TRANSPORT_AUTO;
    }

    LinearLayout form = new LinearLayout(activity);
    form.setOrientation(LinearLayout.VERTICAL);
    form.setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), dp(activity, 6));

    final EditText nameEt = makeEdit(activity, "名称（如 HomeAssistant）", srv.name, false);
    final EditText urlEt = makeEdit(activity, "URL（https://.../mcp 或 /sse）", srv.url, false);
    final EditText headersEt =
        makeEdit(
            activity,
            "自定义 Headers（每行 Key: Value，如 Authorization: Bearer xxx）",
            VoiceAssistantConfig.formatHeadersText(srv.headers),
            true);
    headersEt.setMinLines(3);

    final String[] modes = {
      VoiceAssistantConfig.TRANSPORT_AUTO,
      VoiceAssistantConfig.TRANSPORT_STREAMABLE_HTTP,
      VoiceAssistantConfig.TRANSPORT_SSE
    };
    final String[] modeLabels = {"自动识别 (auto)", "Streamable HTTP", "Legacy HTTP+SSE"};
    final int[] selectedMode = {0};
    for (int i = 0; i < modes.length; i++) {
      if (modes[i].equals(srv.transport)) selectedMode[0] = i;
    }

    final TextView modeBtn = new TextView(activity);
    modeBtn.setText("传输模式: " + modeLabels[selectedMode[0]]);
    modeBtn.setTextSize(14);
    modeBtn.setPadding(0, dp(activity, 10), 0, dp(activity, 6));
    modeBtn.setTextColor(0xff0a84ff);
    modeBtn.setOnClickListener(
        v -> {
          selectedMode[0] = (selectedMode[0] + 1) % modes.length;
          modeBtn.setText("传输模式: " + modeLabels[selectedMode[0]]);
        });

    final android.widget.CheckBox enabledBox = new android.widget.CheckBox(activity);
    enabledBox.setText("启用此 MCP Server");
    enabledBox.setChecked(srv.enabled);

    form.addView(nameEt);
    form.addView(urlEt);
    form.addView(headersEt);
    form.addView(modeBtn);
    form.addView(enabledBox);

    AlertDialog.Builder b =
        new AlertDialog.Builder(activity)
            .setTitle(index >= 0 ? "编辑 MCP Server" : "新增 MCP Server")
            .setView(form)
            .setPositiveButton(
                "保存",
                (d, w) -> {
                  String url = urlEt.getText().toString().trim();
                  if (url.isEmpty()) {
                    Toast.makeText(activity, "URL 不能为空", Toast.LENGTH_SHORT).show();
                    return;
                  }
                  srv.name = nameEt.getText().toString().trim();
                  srv.url = url;
                  srv.headers = VoiceAssistantConfig.parseHeadersText(headersEt.getText().toString());
                  srv.transport = modes[selectedMode[0]];
                  srv.enabled = enabledBox.isChecked();
                  if (index < 0) servers.add(srv);
                  VoiceAssistantConfig.saveMcpServers(p, servers);
                  renderContent(activity, p, paper, body, parentDialog);
                })
            .setNeutralButton(
                "测试连接",
                (d, w) -> {
                  VoiceAssistantConfig.McpServerConfig probe =
                      new VoiceAssistantConfig.McpServerConfig();
                  probe.name = nameEt.getText().toString().trim();
                  probe.url = urlEt.getText().toString().trim();
                  probe.headers =
                      VoiceAssistantConfig.parseHeadersText(headersEt.getText().toString());
                  probe.transport = modes[selectedMode[0]];
                  probe.enabled = true;
                  testMcpConnection(activity, probe);
                });
    if (index >= 0) {
      b.setNegativeButton(
          "删除",
          (d, w) -> {
            servers.remove(index);
            VoiceAssistantConfig.saveMcpServers(p, servers);
            renderContent(activity, p, paper, body, parentDialog);
          });
    } else {
      b.setNegativeButton("取消", null);
    }
    b.show();
  }

  private static void testMcpConnection(
      final Activity activity, final VoiceAssistantConfig.McpServerConfig probe) {
    Toast.makeText(activity, "正在连接并拉取 tools/list…", Toast.LENGTH_SHORT).show();
    new Thread(
            () -> {
              try {
                List<McpClient.McpTool> tools = McpClient.listTools(probe);
                StringBuilder sb = new StringBuilder();
                sb.append("共发现 ").append(tools.size()).append(" 个工具：\n\n");
                for (McpClient.McpTool t : tools) {
                  sb.append("• ").append(t.name);
                  if (!t.description.isEmpty()) sb.append("\n  ").append(t.description);
                  sb.append("\n");
                }
                MAIN.post(
                    () ->
                        new AlertDialog.Builder(activity)
                            .setTitle("MCP 连接成功")
                            .setMessage(sb.toString())
                            .setPositiveButton("确定", null)
                            .show());
              } catch (Exception e) {
                MAIN.post(
                    () ->
                        new AlertDialog.Builder(activity)
                            .setTitle("MCP 连接失败")
                            .setMessage(e.getMessage())
                            .setPositiveButton("确定", null)
                            .show());
              }
            },
            "mcp-test")
        .start();
  }

  private static void promptTextQuery(final Activity activity, final Dialog parentDialog) {
    editSingleText(
        activity,
        "文字指令测试",
        "例如：打开豆包 / 清理后台 / 帮我查询...",
        "",
        false,
        val -> {
          String q = val.trim();
          if (q.isEmpty()) return;
          parentDialog.dismiss();
          VoiceAssistantService.runTextQuery(activity, q);
        });
  }

  private static void reloadServiceIfEnabled(Activity activity, SharedPreferences p) {
    if (VoiceAssistantConfig.isEnabled(p)) {
      Intent in = new Intent(activity, VoiceAssistantService.class);
      in.setAction(VoiceAssistantService.ACTION_RELOAD);
      if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(in);
      else activity.startService(in);
    }
  }

  private static boolean hasMicPermission(Activity activity) {
    return Build.VERSION.SDK_INT < 23
        || activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
  }

  private static void requestMicPermission(Activity activity) {
    if (Build.VERSION.SDK_INT >= 23) {
      activity.requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 9201);
    }
  }

  private interface TextCallback {
    void onSave(String value);
  }

  private static void editSingleText(
      Activity activity,
      String title,
      String hint,
      String initial,
      boolean secret,
      TextCallback cb) {
    final EditText et = makeEdit(activity, hint, initial, false);
    if (secret) {
      et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    }
    LinearLayout wrap = new LinearLayout(activity);
    wrap.setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), 0);
    wrap.addView(et, new LinearLayout.LayoutParams(-1, -2));
    new AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(wrap)
        .setPositiveButton("保存", (d, w) -> cb.onSave(et.getText().toString()))
        .setNegativeButton("取消", null)
        .show();
  }

  private static void editMultiLineText(
      Activity activity, String title, String initial, TextCallback cb) {
    final EditText et = makeEdit(activity, "", initial, true);
    et.setMinLines(4);
    LinearLayout wrap = new LinearLayout(activity);
    wrap.setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), 0);
    wrap.addView(et, new LinearLayout.LayoutParams(-1, -2));
    new AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(wrap)
        .setPositiveButton("保存", (d, w) -> cb.onSave(et.getText().toString()))
        .setNegativeButton("取消", null)
        .show();
  }

  private static EditText makeEdit(Activity activity, String hint, String value, boolean multi) {
    EditText et = new EditText(activity);
    et.setHint(hint);
    et.setText(value == null ? "" : value);
    et.setSingleLine(!multi);
    et.setTextSize(14);
    return et;
  }

  private static String maskSecret(String s) {
    if (s.length() <= 8) return "****";
    return s.substring(0, 4) + "****" + s.substring(s.length() - 4);
  }

  private static int dp(Activity a, int v) {
    return (int) (v * a.getResources().getDisplayMetrics().density);
  }
}
