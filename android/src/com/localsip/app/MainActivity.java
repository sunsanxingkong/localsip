package com.localsip.app;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends Activity implements SipEngine.Listener {
    private SipEngine engine;
    private TextView statusView;
    private TextView logView;
    private EditText serverField;
    private EditText portField;
    private EditText extField;
    private EditText passwordField;
    private EditText dialField;
    private Button callButton;
    private Button hangupButton;
    private Button answerButton;
    private Button rejectButton;
    private Button speakerButton;
    private Button muteButton;
    private LanDiscovery discovery;
    private WebGuestServer webServer;
    private TextView webLinkView;
    private Button callGuestButton;
    private volatile boolean webCallActive;
    private boolean autoAnswer;
    private Button autoAnswerButton;
    private LinearLayout devicesContainer;
    private LinearLayout callOverlay;
    private TextView overlayName;
    private TextView overlayStatus;
    private Button overlayAccept;
    private Button overlayReject;
    private Button overlayHangup;
    private Button overlayMute;
    private Button overlaySpeaker;
    private TextView historyView;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private long callStartedAt;
    private boolean overlayTimerRunning;
    // call-history tracking
    private String trackExt = "";
    private String trackDirection = "";
    private long trackStart;
    private boolean trackAnswered;
    private boolean speakerOn;
    private boolean muted;
    private Ringtone ringtone;
    private Vibrator vibrator;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = new SipEngine(this, this);
        setContentView(buildUi());
        loadPrefs();
        autoAnswer = getSharedPreferences("localsip", MODE_PRIVATE)
                .getBoolean("autoAnswer", false);
        updateAutoAnswerButton();
        SharedPreferences prefs = getSharedPreferences("localsip", MODE_PRIVATE);
        String deviceId = prefs.getString("deviceId", null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            prefs.edit().putString("deviceId", deviceId).apply();
        }
        discovery = new LanDiscovery(this, deviceId);
        discovery.setIdentity(extField.getText().toString().trim(), 5060);
        discovery.startListening();
        engine.startListening(extField.getText().toString().trim());
        try {
            startForegroundService(new Intent(this, SipService.class));
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
        refreshHistory();
        uiHandler.postDelayed(() -> scanDevices(true), 1200);
        webServer = new WebGuestServer(this, new WebGuestServer.Listener() {
            @Override public void onGuestConnected(String ip) {
                runOnUiThread(() -> {
                    appendLog("网页访客已打开页面 " + ip);
                    setStatus("网页访客已连接，可以呼叫他");
                    if (callGuestButton != null) callGuestButton.setEnabled(true);
                });
            }
            @Override public void onGuestCallRequest() {
                runOnUiThread(() -> {
                    webCallActive = true;
                    trackExt = "网页访客";
                    trackDirection = "来电";
                    trackStart = System.currentTimeMillis();
                    trackAnswered = false;
                    setStatus("网页访客来电");
                    appendLog("网页访客来电");
                    showOverlay("网页访客", "来电 …", true);
                    showIncomingNotification("网页访客");
                    getWindow().addFlags(
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (autoAnswer) {
                        appendLog("自动接听网页访客");
                        uiHandler.postDelayed(() -> {
                            stopRinging();
                            cancelIncomingNotification();
                            trackAnswered = true;
                            webServer.acceptGuestCall();
                            overlayAccept.setVisibility(View.GONE);
                            overlayReject.setVisibility(View.GONE);
                            overlayHangup.setVisibility(View.VISIBLE);
                            startOverlayTimer();
                        }, 600);
                    } else {
                        startRinging();
                    }
                });
            }
            @Override public void onGuestAccepted() {
                runOnUiThread(() -> {
                    trackAnswered = true;
                    setStatus("与网页访客通话中");
                    overlayAccept.setVisibility(View.GONE);
                    overlayReject.setVisibility(View.GONE);
                    overlayHangup.setVisibility(View.VISIBLE);
                    startOverlayTimer();
                });
            }
            @Override public void onGuestHangup(String detail) {
                runOnUiThread(() -> {
                    webCallActive = false;
                    stopRinging();
                    cancelIncomingNotification();
                    hideOverlay();
                    setStatus(detail);
                    appendLog(detail);
                    recordHistory();
                });
            }
            @Override public void onGuestDisconnected() {
                runOnUiThread(() -> {
                    appendLog("网页访客已离开页面");
                    if (callGuestButton != null) callGuestButton.setEnabled(false);
                });
            }
            @Override public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });
        webServer.start();
        updateWebLink();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
        appendLog("局域网直连不用服务器：两台手机开着本 App、连同一 WiFi，点「扫描」就能互打。");
    }

    // ---------------- UI construction ----------------

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("LocalSIP 本地电话");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("未注册");
        statusView.setTextSize(17);
        statusView.setPadding(0, dp(6), 0, dp(12));
        root.addView(statusView);

        TextView directTitle = new TextView(this);
        directTitle.setText("局域网直连（不用服务器）");
        directTitle.setTextSize(17);
        directTitle.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(directTitle);
        TextView directHint = new TextView(this);
        directHint.setText("两台手机连同一 WiFi、都打开本 App，扫描后点对方就能直接打。");
        directHint.setTextSize(13);
        root.addView(directHint);
        LinearLayout scanRow = row(root);
        button(scanRow, "🔍 扫描局域网设备", 0xFF00838F, v -> scanDevices(false));
        devicesContainer = new LinearLayout(this);
        devicesContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(devicesContainer);
        LinearLayout autoRow = row(root);
        autoAnswerButton = button(autoRow, "自动接听: 关", 0xFF6A1B9A,
                v -> toggleAutoAnswer());
        TextView autoHint = new TextView(this);
        autoHint.setText("开自动接听后，别人打进来直接接通、不用点接听（对讲模式）。"
                + "给对方手机开这个，你打过去他什么都不用做。");
        autoHint.setTextSize(12);
        root.addView(autoHint);

        TextView webTitle = new TextView(this);
        webTitle.setText("免安装网页通话（对方不用装 App）");
        webTitle.setTextSize(17);
        webTitle.setTypeface(Typeface.DEFAULT_BOLD);
        webTitle.setPadding(0, dp(14), 0, 0);
        root.addView(webTitle);
        TextView webHint = new TextView(this);
        webHint.setText("让对方连同一 WiFi，用手机浏览器打开下面链接，"
                + "证书警告点「继续访问」，就能和你通话。");
        webHint.setTextSize(13);
        root.addView(webHint);
        webLinkView = new TextView(this);
        webLinkView.setTextSize(18);
        webLinkView.setTypeface(Typeface.DEFAULT_BOLD);
        webLinkView.setTextIsSelectable(true);
        webLinkView.setPadding(0, dp(6), 0, dp(6));
        root.addView(webLinkView);
        LinearLayout webRow = row(root);
        button(webRow, "分享链接", 0xFF00838F, v -> shareWebLink());
        callGuestButton = button(webRow, "📞 呼叫网页访客", 0xFF2E7D32, v -> {
            if (webServer == null || !webServer.isGuestConnected()) {
                toast("对方还没打开网页链接");
                return;
            }
            webCallActive = true;
            trackExt = "网页访客";
            trackDirection = "呼出";
            trackStart = System.currentTimeMillis();
            trackAnswered = false;
            showOverlay("网页访客", "正在呼叫 …", false);
            webServer.callGuest();
        });
        callGuestButton.setEnabled(false);

        TextView serverTitle = new TextView(this);
        serverTitle.setText("服务器模式（可选）");
        serverTitle.setTextSize(17);
        serverTitle.setTypeface(Typeface.DEFAULT_BOLD);
        serverTitle.setPadding(0, dp(14), 0, 0);
        root.addView(serverTitle);
        serverField = field(root, "服务器地址（部署服务器那台机器的局域网 IP）",
                "点下面「自动发现服务器」可自动填", InputType.TYPE_CLASS_TEXT);
        LinearLayout row1 = row(root);
        portField = fieldIn(row1, "端口", "5060", InputType.TYPE_CLASS_NUMBER, 1);
        extField = fieldIn(row1, "分机号", "1001", InputType.TYPE_CLASS_NUMBER, 1);
        passwordField = field(root, "密码", "123456",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        LinearLayout row2 = row(root);
        Button register = button(row2, "注册", 0xFF1976D2, v -> doRegister());
        button(row2, "注销", 0xFF757575, v -> engine.unregister());
        register.setLayoutParams(weightParams());
        LinearLayout rowDiscover = row(root);
        button(rowDiscover, "🔍 自动发现服务器", 0xFF00838F, v -> scanDevices(false));

        dialField = field(root, "拨打分机", "1002 或 9999 回声测试",
                InputType.TYPE_CLASS_PHONE);
        dialField.setTextSize(22);
        dialField.setGravity(Gravity.CENTER);

        String[][] keys = {{"1", "2", "3"}, {"4", "5", "6"}, {"7", "8", "9"},
                {"*", "0", "#"}};
        for (String[] keyRow : keys) {
            LinearLayout r = row(root);
            for (String key : keyRow) {
                button(r, key, 0xFFEEEEEE, v -> onKey(key)).setTextColor(Color.BLACK);
            }
        }
        LinearLayout row3 = row(root);
        button(row3, "⌫ 删除", 0xFFEEEEEE, v -> {
            String s = dialField.getText().toString();
            if (!s.isEmpty()) dialField.setText(s.substring(0, s.length() - 1));
        }).setTextColor(Color.BLACK);

        LinearLayout row4 = row(root);
        callButton = button(row4, "📞 拨打", 0xFF2E7D32, v -> doCall());
        hangupButton = button(row4, "挂断", 0xFFC62828, v -> {
            stopRinging();
            engine.hangup();
        });
        hangupButton.setVisibility(View.GONE);

        LinearLayout row5 = row(root);
        answerButton = button(row5, "接听", 0xFF2E7D32, v -> {
            stopRinging();
            engine.answer();
        });
        rejectButton = button(row5, "拒绝", 0xFFC62828, v -> {
            stopRinging();
            engine.reject();
        });
        answerButton.setVisibility(View.GONE);
        rejectButton.setVisibility(View.GONE);

        LinearLayout row6 = row(root);
        speakerButton = button(row6, "免提: 关", 0xFF455A64, v -> toggleSpeaker());
        muteButton = button(row6, "静音: 关", 0xFF455A64, v -> toggleMute());
        speakerButton.setVisibility(View.GONE);
        muteButton.setVisibility(View.GONE);

        TextView hint = new TextView(this);
        hint.setText("直连：扫描到对方点一下就打。服务器模式：另一台注册 1002 后互拨分机；"
                + "9999 是服务器回声测试。");
        hint.setTextSize(13);
        hint.setPadding(0, dp(10), 0, dp(6));
        root.addView(hint);

        TextView historyTitle = new TextView(this);
        historyTitle.setText("通话记录");
        historyTitle.setTextSize(15);
        historyTitle.setTypeface(Typeface.DEFAULT_BOLD);
        historyTitle.setPadding(0, dp(12), 0, dp(4));
        root.addView(historyTitle);
        historyView = new TextView(this);
        historyView.setTextSize(13);
        root.addView(historyView);

        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTypeface(Typeface.MONOSPACE);
        root.addView(logView);

        FrameLayout frame = new FrameLayout(this);
        frame.addView(scroll);
        frame.addView(buildCallOverlay());
        return frame;
    }

    /** Full-screen call page, like the system dialer. */
    private View buildCallOverlay() {
        callOverlay = new LinearLayout(this);
        callOverlay.setOrientation(LinearLayout.VERTICAL);
        callOverlay.setGravity(Gravity.CENTER_HORIZONTAL);
        callOverlay.setPadding(dp(24), dp(64), dp(24), dp(32));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF263238, 0xFF00695C});
        callOverlay.setBackground(bg);
        callOverlay.setVisibility(View.GONE);
        callOverlay.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        TextView avatar = new TextView(this);
        avatar.setText("☎");
        avatar.setTextSize(56);
        avatar.setTextColor(Color.WHITE);
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xFF00897B);
        avatar.setBackground(circle);
        LinearLayout.LayoutParams avatarParams =
                new LinearLayout.LayoutParams(dp(120), dp(120));
        avatarParams.gravity = Gravity.CENTER_HORIZONTAL;
        avatar.setLayoutParams(avatarParams);
        callOverlay.addView(avatar);

        overlayName = new TextView(this);
        overlayName.setTextSize(30);
        overlayName.setTypeface(Typeface.DEFAULT_BOLD);
        overlayName.setTextColor(Color.WHITE);
        overlayName.setGravity(Gravity.CENTER);
        overlayName.setPadding(0, dp(20), 0, dp(6));
        callOverlay.addView(overlayName);

        overlayStatus = new TextView(this);
        overlayStatus.setTextSize(17);
        overlayStatus.setTextColor(0xFFB2DFDB);
        overlayStatus.setGravity(Gravity.CENTER);
        callOverlay.addView(overlayStatus);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        callOverlay.addView(spacer);

        LinearLayout rowToggles = new LinearLayout(this);
        rowToggles.setOrientation(LinearLayout.HORIZONTAL);
        callOverlay.addView(rowToggles);
        overlayMute = button(rowToggles, "静音: 关", 0xFF455A64, v -> toggleMute());
        overlaySpeaker = button(rowToggles, "免提: 关", 0xFF455A64,
                v -> toggleSpeaker());

        LinearLayout rowMain = new LinearLayout(this);
        rowMain.setOrientation(LinearLayout.HORIZONTAL);
        callOverlay.addView(rowMain);
        overlayAccept = button(rowMain, "📞 接听", 0xFF2E7D32, v -> {
            stopRinging();
            cancelIncomingNotification();
            if (webCallActive) {
                trackAnswered = true;
                webServer.acceptGuestCall();
                overlayAccept.setVisibility(View.GONE);
                overlayReject.setVisibility(View.GONE);
                overlayHangup.setVisibility(View.VISIBLE);
                startOverlayTimer();
            } else {
                engine.answer();
            }
        });
        overlayReject = button(rowMain, "拒绝", 0xFFC62828, v -> {
            stopRinging();
            cancelIncomingNotification();
            if (webCallActive) {
                webCallActive = false;
                webServer.rejectGuestCall();
                hideOverlay();
                recordHistory();
            } else {
                engine.reject();
            }
        });
        overlayHangup = button(rowMain, "挂断", 0xFFC62828, v -> {
            stopRinging();
            cancelIncomingNotification();
            if (webCallActive) {
                webCallActive = false;
                webServer.hangupGuest();
                hideOverlay();
                setStatus("通话结束");
                recordHistory();
            } else {
                engine.hangup();
            }
        });
        return callOverlay;
    }

    private void showOverlay(String name, String status, boolean incoming) {
        overlayName.setText(name);
        overlayStatus.setText(status);
        overlayAccept.setVisibility(incoming ? View.VISIBLE : View.GONE);
        overlayReject.setVisibility(incoming ? View.VISIBLE : View.GONE);
        overlayHangup.setVisibility(incoming ? View.GONE : View.VISIBLE);
        callOverlay.setVisibility(View.VISIBLE);
        callOverlay.bringToFront();
    }

    private void hideOverlay() {
        callOverlay.setVisibility(View.GONE);
        overlayTimerRunning = false;
    }

    private void startOverlayTimer() {
        callStartedAt = System.currentTimeMillis();
        if (overlayTimerRunning) return;
        overlayTimerRunning = true;
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!overlayTimerRunning
                        || (engine.callState() != SipEngine.CallState.IN_CALL
                                && !webCallActive)) {
                    overlayTimerRunning = false;
                    return;
                }
                long sec = (System.currentTimeMillis() - callStartedAt) / 1000;
                overlayStatus.setText(String.format(Locale.US,
                        "通话中 %02d:%02d", sec / 60, sec % 60));
                uiHandler.postDelayed(this, 1000);
            }
        });
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(r);
        return r;
    }

    private LinearLayout.LayoutParams weightParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        p.setMargins(dp(4), dp(4), dp(4), dp(4));
        return p;
    }

    private EditText field(LinearLayout parent, String label, String hint, int inputType) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(13);
        parent.addView(tv);
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        parent.addView(et);
        return et;
    }

    private EditText fieldIn(LinearLayout parent, String label, String hint,
                             int inputType, float weight) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        p.setMargins(dp(4), 0, dp(4), 0);
        col.setLayoutParams(p);
        parent.addView(col);
        return field(col, label, hint, inputType);
    }

    private Button button(LinearLayout parent, String text, int color,
                          View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        b.setLayoutParams(weightParams());
        b.setOnClickListener(listener);
        parent.addView(b);
        return b;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    // ---------------- actions ----------------

    private void toggleAutoAnswer() {
        autoAnswer = !autoAnswer;
        getSharedPreferences("localsip", MODE_PRIVATE).edit()
                .putBoolean("autoAnswer", autoAnswer).apply();
        updateAutoAnswerButton();
        updateWebLink();
        toast(autoAnswer ? "自动接听已开：来电直接接通" : "自动接听已关");
    }

    private void updateAutoAnswerButton() {
        if (autoAnswerButton != null) {
            autoAnswerButton.setText(autoAnswer ? "自动接听: 开" : "自动接听: 关");
        }
    }

    private void scanDevices(boolean silent) {
        String myExt = extField.getText().toString().trim();
        if (myExt.isEmpty()) myExt = "1001";
        engine.startListening(myExt);
        discovery.setIdentity(myExt, engine.localPort());
        devicesContainer.removeAllViews();
        if (!silent) {
            setStatus("扫描中 …");
            appendLog("广播扫描局域网设备 …");
        }
        discovery.scan(new LanDiscovery.Callback() {
            @Override
            public void onDevice(LanDiscovery.Device device) {
                runOnUiThread(() -> {
                    appendLog("发现设备 " + device.name + " 分机 " + device.ext
                            + " " + device.ip);
                    LinearLayout r = row(devicesContainer);
                    button(r, "📱 " + device.name + "（分机 " + device.ext + "）"
                                    + device.ip + " — 点我拨打",
                            0xFF2E7D32, v -> {
                                savePrefs();
                                trackExt = device.ext;
                                trackDirection = "呼出";
                                trackStart = System.currentTimeMillis();
                                trackAnswered = false;
                                showOverlay(device.name + "（" + device.ext + "）",
                                        "正在呼叫 …", false);
                                engine.callDirect(device.ip, device.sipPort,
                                        device.ext,
                                        extField.getText().toString().trim());
                            });
                });
            }

            @Override
            public void onServer(String ip, int sipPort) {
                runOnUiThread(() -> {
                    appendLog("发现服务器 " + ip + ":" + sipPort);
                    serverField.setText(ip);
                    portField.setText(String.valueOf(sipPort));
                    toast("已自动填入服务器 " + ip);
                });
            }

            @Override
            public void onScanDone(int deviceCount, int serverCount) {
                runOnUiThread(() -> {
                    if (silent && deviceCount == 0 && serverCount == 0) {
                        return;
                    }
                    if (deviceCount == 0 && serverCount == 0) {
                        setStatus("没扫到设备：确认两台手机同一 WiFi、对方 App 开着");
                        appendLog("扫描完成：无设备（同一 WiFi？对方 App 开着？）");
                    } else {
                        setStatus("扫到 " + deviceCount + " 台设备"
                                + (serverCount > 0 ? "、" + serverCount + " 台服务器" : ""));
                    }
                });
            }

            @Override
            public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });
    }

    private void doRegister() {
        String server = serverField.getText().toString().trim();
        String ext = extField.getText().toString().trim();
        if (server.isEmpty() || ext.isEmpty()) {
            toast("先填服务器地址和分机号");
            return;
        }
        int port = 5060;
        try {
            port = Integer.parseInt(portField.getText().toString().trim());
        } catch (Exception ignored) {}
        savePrefs();
        discovery.setIdentity(ext, engine.localPort());
        setStatus("注册中 …");
        engine.configureAndRegister(server, port, ext,
                passwordField.getText().toString());
    }

    private void doCall() {
        String target = dialField.getText().toString().trim();
        if (target.isEmpty()) {
            toast("先输入要拨的分机号");
            return;
        }
        if (!engine.isRegistered()) {
            toast("还没注册，先注册");
            return;
        }
        savePrefs();
        trackExt = target;
        trackDirection = "呼出";
        trackStart = System.currentTimeMillis();
        trackAnswered = false;
        showOverlay(target, "正在呼叫 …", false);
        engine.call(target);
    }

    private void onKey(String key) {
        if (engine.callState() == SipEngine.CallState.IN_CALL) {
            engine.sendDtmf(key.charAt(0));
            appendLog("DTMF " + key);
        } else {
            dialField.append(key);
        }
    }

    private void toggleSpeaker() {
        speakerOn = !speakerOn;
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) am.setSpeakerphoneOn(speakerOn);
        speakerButton.setText(speakerOn ? "免提: 开" : "免提: 关");
        if (overlaySpeaker != null) {
            overlaySpeaker.setText(speakerOn ? "免提: 开" : "免提: 关");
        }
    }

    private void toggleMute() {
        muted = !muted;
        engine.setMuted(muted);
        muteButton.setText(muted ? "静音: 开" : "静音: 关");
        if (overlayMute != null) {
            overlayMute.setText(muted ? "静音: 开" : "静音: 关");
        }
    }

    private void startRinging() {
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            ringtone = RingtoneManager.getRingtone(this, uri);
            if (ringtone != null) ringtone.play();
        } catch (Exception ignored) {}
        try {
            vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator != null) {
                vibrator.vibrate(VibrationEffect.createWaveform(
                        new long[]{0, 600, 400, 600, 400}, 0));
            }
        } catch (Exception ignored) {}
    }

    private void stopRinging() {
        if (ringtone != null) {
            ringtone.stop();
            ringtone = null;
        }
        if (vibrator != null) vibrator.cancel();
    }

    // ---------------- SipEngine.Listener ----------------

    @Override
    public void onRegistration(boolean registered, String detail) {
        runOnUiThread(() -> {
            setStatus(detail);
            appendLog(detail);
        });
    }

    @Override
    public void onIncomingCall(String fromExt) {
        runOnUiThread(() -> {
            setStatus("来电: " + fromExt);
            appendLog("来电 " + fromExt);
            trackExt = fromExt;
            trackDirection = "来电";
            trackStart = System.currentTimeMillis();
            trackAnswered = false;
            showOverlay(fromExt, "来电 …", true);
            showIncomingNotification(fromExt);
            if (autoAnswer) {
                appendLog("自动接听来电 " + fromExt);
                uiHandler.postDelayed(() -> {
                    stopRinging();
                    cancelIncomingNotification();
                    engine.answer();
                }, 600);
            }
            answerButton.setVisibility(View.VISIBLE);
            rejectButton.setVisibility(View.VISIBLE);
            callButton.setVisibility(View.GONE);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            startRinging();
        });
    }

    @Override
    public void onCallState(String state, String detail) {
        runOnUiThread(() -> {
            setStatus(detail);
            appendLog(detail);
            boolean inCall = state.equals("IN_CALL");
            boolean calling = state.equals("CALLING");
            if (inCall) {
                trackAnswered = true;
                cancelIncomingNotification();
                if (callOverlay.getVisibility() != View.VISIBLE) {
                    showOverlay(engine.remoteExt(), detail, false);
                } else {
                    overlayAccept.setVisibility(View.GONE);
                    overlayReject.setVisibility(View.GONE);
                    overlayHangup.setVisibility(View.VISIBLE);
                }
                startOverlayTimer();
            } else if (calling) {
                if (callOverlay.getVisibility() != View.VISIBLE) {
                    showOverlay(engine.remoteExt(), detail, false);
                } else {
                    overlayStatus.setText(detail);
                }
            } else {
                hideOverlay();
                cancelIncomingNotification();
                recordHistory();
            }
            callButton.setVisibility(inCall || calling ? View.GONE : View.VISIBLE);
            hangupButton.setVisibility(inCall || calling ? View.VISIBLE : View.GONE);
            answerButton.setVisibility(View.GONE);
            rejectButton.setVisibility(View.GONE);
            speakerButton.setVisibility(inCall ? View.VISIBLE : View.GONE);
            muteButton.setVisibility(inCall ? View.VISIBLE : View.GONE);
            if (inCall) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else if (!calling) {
                stopRinging();
                speakerOn = false;
                muted = false;
                speakerButton.setText("免提: 关");
                muteButton.setText("静音: 关");
                if (overlaySpeaker != null) overlaySpeaker.setText("免提: 关");
                if (overlayMute != null) overlayMute.setText("静音: 关");
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(() -> appendLog(line));
    }

    private String webLink() {
        String ip = LanDiscovery.bestLanIp();
        return "https://" + (ip != null ? ip : "本机IP") + ":"
                + WebGuestServer.PORT + "/" + (autoAnswer ? "?auto=1" : "");
    }

    private void updateWebLink() {
        if (webLinkView != null) webLinkView.setText(webLink());
    }

    private void shareWebLink() {
        updateWebLink();
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT,
                "打开这个链接就能和我局域网通话（不用装 App）：" + webLink());
        startActivity(Intent.createChooser(intent, "分享通话链接"));
    }

    // ---------------- history / notifications ----------------

    private void recordHistory() {
        if (trackDirection.isEmpty() || trackExt.isEmpty()) return;
        long sec = Math.max(0, (System.currentTimeMillis() - trackStart) / 1000);
        String time = new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                .format(new Date(trackStart));
        String entry = time + "  " + trackDirection + " " + trackExt + "  "
                + (trackAnswered
                        ? String.format(Locale.US, "通话 %02d:%02d", sec / 60, sec % 60)
                        : (trackDirection.equals("来电") ? "未接" : "未接通"));
        SharedPreferences prefs = getSharedPreferences("localsip", MODE_PRIVATE);
        String old = prefs.getString("history", "");
        String[] lines = old.isEmpty() ? new String[0] : old.split("\n");
        StringBuilder sb = new StringBuilder(entry);
        for (int i = 0; i < Math.min(lines.length, 19); i++) {
            sb.append("\n").append(lines[i]);
        }
        prefs.edit().putString("history", sb.toString()).apply();
        trackDirection = "";
        trackExt = "";
        refreshHistory();
    }

    private void refreshHistory() {
        if (historyView == null) return;
        String history = getSharedPreferences("localsip", MODE_PRIVATE)
                .getString("history", "");
        historyView.setText(history.isEmpty() ? "暂无记录" : history);
    }

    private void showIncomingNotification(String fromExt) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            String channelId = "localsip_call";
            if (nm.getNotificationChannel(channelId) == null) {
                NotificationChannel channel = new NotificationChannel(
                        channelId, "LocalSIP 来电",
                        NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(channel);
            }
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pending = PendingIntent.getActivity(this, 1, open,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            int icon = getResources().getIdentifier(
                    "ic_launcher", "drawable", getPackageName());
            Notification notification = new Notification.Builder(this, channelId)
                    .setSmallIcon(icon)
                    .setContentTitle("LocalSIP 来电")
                    .setContentText(fromExt + " 正在呼叫你")
                    .setCategory(Notification.CATEGORY_CALL)
                    .setContentIntent(pending)
                    .setFullScreenIntent(pending, true)
                    .setAutoCancel(true)
                    .build();
            nm.notify(1002, notification);
        } catch (Exception ignored) {}
    }

    private void cancelIncomingNotification() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(1002);
        } catch (Exception ignored) {}
    }

    // ---------------- misc ----------------

    private void setStatus(String text) {
        statusView.setText(text);
    }

    private void appendLog(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String current = logView.getText().toString();
        String[] lines = current.split("\n");
        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, lines.length - 60);
        for (int i = start; i < lines.length; i++) {
            if (!lines[i].isEmpty()) sb.append(lines[i]).append("\n");
        }
        sb.append(time).append(' ').append(line);
        logView.setText(sb.toString());
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void savePrefs() {
        SharedPreferences p = getSharedPreferences("localsip", MODE_PRIVATE);
        p.edit()
                .putString("server", serverField.getText().toString().trim())
                .putString("port", portField.getText().toString().trim())
                .putString("ext", extField.getText().toString().trim())
                .putString("password", passwordField.getText().toString())
                .putString("dial", dialField.getText().toString().trim())
                .apply();
    }

    private void loadPrefs() {
        SharedPreferences p = getSharedPreferences("localsip", MODE_PRIVATE);
        serverField.setText(p.getString("server", ""));
        portField.setText(p.getString("port", "5060"));
        extField.setText(p.getString("ext", "1001"));
        passwordField.setText(p.getString("password", "123456"));
        dialField.setText(p.getString("dial", ""));
    }
}
