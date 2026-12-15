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

/** Settings UI for the Voice Assistant, sherpa-onnx wake word, Volcano Engine Ark, and MCP. */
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

    // 2. 离线唤醒词 (sherpa-onnx)
    body.addView(IosUi.header(activity, "离线唤醒词 (sherpa-onnx)", paper));
    LinearLayout kwsCard = IosUi.card(activity, paper);
    kwsCard.addView(
        IosUi.switchRow(
            activity,
            "开启后台唤醒词监听",
            VoiceAssistantConfig.isWakeWordEnabled(p),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean(VoiceAssistantConfig.PREF_WAKE_WORD_ENABLED, on).apply();
              reloadServiceIfEnabled(activity, p);
            }));
    kwsCard.addView(IosUi.divider(activity, paper));
    boolean modelReady = WakeWordEngine.isModelReady(activity);
    kwsCard.addView(
        IosUi.disclosureRow(
            activity,
            "中文唤醒词模型",
            modelReady ? "已就绪" : "未下载 (~14MB)",
            paper,
            false,
            () -> downloadKwsModel(activity, p, paper, body, parentDialog)));
    kwsCard.addView(IosUi.divider(activity, paper));
    boolean asrReady = OfflineAsrEngine.isModelReady(activity);
    kwsCard.addView(
        IosUi.disclosureRow(
            activity,
            "离线语音识别模型",
            asrReady ? "已就绪" : "未下载 (~74MB)",
            paper,
            false,
            () -> downloadAsrModel(activity, p, paper, body, parentDialog)));
    kwsCard.addView(IosUi.divider(activity, paper));
    kwsCard.addView(
        IosUi.switchRow(
            activity,
            "个人唤醒词波形比对",
            VoiceAssistantConfig.isPersonalWakeEnabled(p),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean(VoiceAssistantConfig.PREF_PERSONAL_WAKE_ENABLED, on).apply();
              reloadServiceIfEnabled(activity, p);
            }));
    kwsCard.addView(IosUi.divider(activity, paper));
    int vpCount = VoiceprintWakeEngine.countTemplates(activity);
    kwsCard.addView(
        IosUi.disclosureRow(
            activity,
            "录入个人唤醒词（波形模板）",
            vpCount > 0 ? ("已录入 " + vpCount + " 条样本") : "未录入（建议录 2~3 遍）",
            paper,
            false,
            () -> showPersonalWakeRecorder(activity, p, paper, body, parentDialog)));
    kwsCard.addView(IosUi.divider(activity, paper));
    kwsCard.addView(
        IosUi.disclosureRow(
            activity,
            "唤醒词配置 (keywords.txt)",
            "自定义",
            paper,
            false,
            () -> editWakeWords(activity, p, paper, body, parentDialog)));
    kwsCard.addView(IosUi.divider(activity, paper));
    LinearLayout threshRow = new LinearLayout(activity);
    threshRow.setOrientation(LinearLayout.VERTICAL);
    threshRow.setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 12));
    LinearLayout threshTop = new LinearLayout(activity);
    TextView threshLabel = new TextView(activity);
    threshLabel.setText("唤醒判定阈值");
    threshLabel.setTextSize(16);
    threshLabel.setTextColor(IosUi.textPrimary(paper));
    threshTop.addView(threshLabel, new LinearLayout.LayoutParams(0, -2, 1f));
    int curPct = p.getInt(VoiceAssistantConfig.PREF_KWS_THRESHOLD, 25);
    TextView threshVal = new TextView(activity);
    threshVal.setText(String.format(java.util.Locale.ROOT, "%.2f", curPct / 100f));
    threshVal.setTextSize(15);
    threshVal.setTextColor(IosUi.textSecondary(paper));
    threshTop.addView(threshVal);
    threshRow.addView(threshTop);
    SeekBar seek = new SeekBar(activity);
    seek.setMax(85); // 10..95
    seek.setProgress(Math.max(0, Math.min(85, curPct - 10)));
    seek.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
            int val = progress + 10;
            threshVal.setText(String.format(java.util.Locale.ROOT, "%.2f", val / 100f));
          }

          @Override
          public void onStartTrackingTouch(SeekBar sb) {}

          @Override
          public void onStopTrackingTouch(SeekBar sb) {
            p.edit().putInt(VoiceAssistantConfig.PREF_KWS_THRESHOLD, sb.getProgress() + 10).apply();
            reloadServiceIfEnabled(activity, p);
          }
        });
    threshRow.addView(seek);
    kwsCard.addView(threshRow);
    body.addView(kwsCard);
    body.addView(
        IosUi.footer(
            activity,
            "唤醒词阈值越低越容易触发（建议 0.20~0.35）。模型使用 sherpa-onnx WenetSpeech，唤醒词格式为带声调拼音空格分隔 + @显示名。",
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

  private static void downloadAsrModel(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog) {
    final AlertDialog progress =
        new AlertDialog.Builder(activity)
            .setTitle("下载离线语音识别模型")
            .setMessage("准备下载…")
            .setCancelable(false)
            .create();
    progress.show();
    new Thread(
            () -> {
              try {
                OfflineAsrEngine.downloadAndInstallModel(
                    activity, status -> MAIN.post(() -> progress.setMessage(status)));
                MAIN.post(
                    () -> {
                      progress.dismiss();
                      Toast.makeText(activity, "离线语音识别模型已就绪", Toast.LENGTH_SHORT).show();
                      renderContent(activity, p, paper, body, parentDialog);
                    });
              } catch (Exception e) {
                MAIN.post(
                    () -> {
                      progress.dismiss();
                      new AlertDialog.Builder(activity)
                          .setTitle("模型下载失败")
                          .setMessage(e.getMessage())
                          .setPositiveButton("确定", null)
                          .show();
                    });
              }
            },
            "asr-download")
        .start();
  }

  private static void downloadKwsModel(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog) {
    final AlertDialog progress =
        new AlertDialog.Builder(activity)
            .setTitle("下载唤醒词模型")
            .setMessage("准备下载…")
            .setCancelable(false)
            .create();
    progress.show();
    new Thread(
            () -> {
              try {
                WakeWordEngine.downloadAndInstallModel(
                    activity, status -> MAIN.post(() -> progress.setMessage(status)));
                MAIN.post(
                    () -> {
                      progress.dismiss();
                      Toast.makeText(activity, "唤醒词模型已就绪", Toast.LENGTH_SHORT).show();
                      reloadServiceIfEnabled(activity, p);
                      renderContent(activity, p, paper, body, parentDialog);
                    });
              } catch (Exception e) {
                MAIN.post(
                    () -> {
                      progress.dismiss();
                      new AlertDialog.Builder(activity)
                          .setTitle("模型下载失败")
                          .setMessage(e.getMessage())
                          .setPositiveButton("确定", null)
                          .show();
                    });
              }
            },
            "kws-download")
        .start();
  }

  private static void showPersonalWakeRecorder(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog) {
    if (!hasMicPermission(activity)) {
      requestMicPermission(activity);
      return;
    }
    if (VoiceAssistantConfig.isEnabled(p)) {
      Intent pause = new Intent(activity, VoiceAssistantService.class);
      pause.setAction(VoiceAssistantService.ACTION_PAUSE_MIC);
      if (Build.VERSION.SDK_INT >= 26) activity.startForegroundService(pause);
      else activity.startService(pause);
    }

    LinearLayout box = new LinearLayout(activity);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 8));

    final EditText labelEt = makeEdit(activity, "唤醒词名称（如 你好豆包）", "你好豆包", false);
    box.addView(labelEt);

    final VoiceOverlayPanel.SiriWaveformView wave = new VoiceOverlayPanel.SiriWaveformView(activity);
    LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-1, dp(activity, 48));
    wp.topMargin = dp(activity, 10);
    box.addView(wave, wp);

    final TextView infoTv = new TextView(activity);
    infoTv.setText("当前已录入 " + VoiceprintWakeEngine.countTemplates(activity) + " 条样本。建议同一唤醒词连续录制 2~3 遍以提高个人音色匹配率。");
    infoTv.setTextSize(13);
    infoTv.setPadding(0, dp(activity, 8), 0, dp(activity, 8));
    box.addView(infoTv);

    final boolean[] recording = {false};
    final TextView recBtn = new TextView(activity);
    recBtn.setText("开始录制（说完自动停止，约 2 秒）");
    recBtn.setTextSize(15);
    recBtn.setTypeface(Typeface.DEFAULT_BOLD);
    recBtn.setGravity(Gravity.CENTER);
    recBtn.setTextColor(0xffffffff);
    recBtn.setBackground(IosUi.roundRect(0xff0a84ff, 12, activity));
    recBtn.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
    box.addView(recBtn);

    recBtn.setOnClickListener(
        v -> {
          if (recording[0]) return;
          recording[0] = true;
          recBtn.setText("请说出唤醒词…");
          recBtn.setBackground(IosUi.roundRect(0xffff3b30, 12, activity));
          wave.startAnim();
          new Thread(
                  () -> {
                    android.media.AudioRecord rec = null;
                    try {
                      int sr = 16000;
                      int minBuf =
                          android.media.AudioRecord.getMinBufferSize(
                              sr,
                              android.media.AudioFormat.CHANNEL_IN_MONO,
                              android.media.AudioFormat.ENCODING_PCM_16BIT);
                      int[] srcs = {
                        android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        android.media.MediaRecorder.AudioSource.MIC
                      };
                      for (int s : srcs) {
                        android.media.AudioRecord cand =
                            new android.media.AudioRecord(
                                s,
                                sr,
                                android.media.AudioFormat.CHANNEL_IN_MONO,
                                android.media.AudioFormat.ENCODING_PCM_16BIT,
                                Math.max(minBuf, sr / 2));
                        if (cand.getState() == android.media.AudioRecord.STATE_INITIALIZED) {
                          rec = cand;
                          break;
                        }
                        cand.release();
                      }
                      if (rec == null) throw new IllegalStateException("麦克风打开失败");
                      rec.startRecording();
                      short[] buf = new short[1600]; // 100ms
                      java.io.ByteArrayOutputStream pcmOut = new java.io.ByteArrayOutputStream();
                      boolean started = false;
                      int silent = 0;
                      for (int c = 0; c < 30; c++) { // up to 3s
                        int r = rec.read(buf, 0, buf.length);
                        if (r <= 0) continue;
                        double sum = 0;
                        for (int i = 0; i < r; i++) {
                          sum += buf[i] * (double) buf[i];
                          pcmOut.write(buf[i] & 0xff);
                          pcmOut.write((buf[i] >> 8) & 0xff);
                        }
                        double rms = Math.sqrt(sum / r);
                        float lvl = (float) Math.max(0.08, Math.min(1.0, (rms - 40.0) / 1200.0));
                        MAIN.post(() -> wave.setAudioLevel(lvl));
                        if (rms >= 95.0) {
                          started = true;
                          silent = 0;
                        } else if (started) {
                          silent++;
                          if (silent >= 5) break;
                        }
                      }
                      byte[] bytes = pcmOut.toByteArray();
                      short[] samples = new short[bytes.length / 2];
                      for (int i = 0; i < samples.length; i++) {
                        samples[i] =
                            (short) ((bytes[i * 2] & 0xff) | ((bytes[i * 2 + 1] & 0xff) << 8));
                      }
                      String lbl = labelEt.getText().toString().trim();
                      VoiceprintWakeEngine.saveTemplate(
                          activity, lbl.isEmpty() ? "个人唤醒词" : lbl, samples);
                      int cnt = VoiceprintWakeEngine.countTemplates(activity);
                      MAIN.post(
                          () -> {
                            recording[0] = false;
                            wave.stopAnim();
                            recBtn.setText("继续录制下一遍（已存 " + cnt + " 条）");
                            recBtn.setBackground(IosUi.roundRect(0xff0a84ff, 12, activity));
                            infoTv.setText("录入成功！当前已存 " + cnt + " 条波形模板。");
                          });
                    } catch (Throwable t) {
                      MAIN.post(
                          () -> {
                            recording[0] = false;
                            wave.stopAnim();
                            recBtn.setText("重试录制");
                            recBtn.setBackground(IosUi.roundRect(0xff0a84ff, 12, activity));
                            infoTv.setText("录制失败：" + t.getMessage());
                          });
                    } finally {
                      if (rec != null) {
                        try {
                          rec.stop();
                        } catch (Throwable ignored) {
                        }
                        try {
                          rec.release();
                        } catch (Throwable ignored) {
                        }
                      }
                    }
                  },
                  "vp-record")
              .start();
        });

    new AlertDialog.Builder(activity)
        .setTitle("录入个人唤醒词（波形模板）")
        .setView(box)
        .setPositiveButton(
            "完成",
            (d, w) -> {
              wave.stopAnim();
              reloadServiceIfEnabled(activity, p);
              renderContent(activity, p, paper, body, parentDialog);
            })
        .setNeutralButton(
            "清空样本",
            (d, w) -> {
              wave.stopAnim();
              VoiceprintWakeEngine.clearTemplates(activity);
              Toast.makeText(activity, "已清空个人唤醒词样本", Toast.LENGTH_SHORT).show();
              reloadServiceIfEnabled(activity, p);
              renderContent(activity, p, paper, body, parentDialog);
            })
        .setOnDismissListener(
            d -> {
              wave.stopAnim();
              reloadServiceIfEnabled(activity, p);
            })
        .show();
  }

  private static void editWakeWords(
      final Activity activity,
      final SharedPreferences p,
      final boolean paper,
      final LinearLayout body,
      final Dialog parentDialog) {
    String cur = p.getString(VoiceAssistantConfig.PREF_WAKE_WORDS, "").trim();
    if (cur.isEmpty() || !cur.contains(" ")) cur = WakeWordEngine.DEFAULT_KEYWORDS_TEXT;
    editMultiLineText(
        activity,
        "唤醒词配置 (每行一条)",
        cur,
        val -> {
          p.edit().putString(VoiceAssistantConfig.PREF_WAKE_WORDS, val.trim()).apply();
          reloadServiceIfEnabled(activity, p);
          renderContent(activity, p, paper, body, parentDialog);
        });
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
