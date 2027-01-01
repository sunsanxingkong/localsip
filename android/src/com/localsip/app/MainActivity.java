package com.localsip.app;

import android.Manifest;
import androidx.activity.ComponentActivity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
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

public class MainActivity extends ComponentActivity implements SipEngine.Listener {
    private SipEngine engine;
    private final HomeUi home = new HomeUi();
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
    private PortalServer portalServer;
    private HotspotHelper hotspotHelper;
    private HotspotConfig customHotspot;
    private boolean waitingForHotspotPermission;
    private String hotspotShareInfo;
    private volatile boolean webCallActive;
    private boolean autoAnswer;
    private SystemSipClient systemSip;
    private volatile boolean systemCallActive;
    private volatile boolean bridgeActive;
    private final java.util.List<LanDiscovery.Device> discoveredDevices =
            new java.util.ArrayList<>();
    private LinearLayout lanContainer;
    private final java.util.Map<String, Button> lanButtons =
            new java.util.LinkedHashMap<>();
    private LanDeviceScanner lanScanner;
    private final CallUi callUi = home.getCall();
    private BluetoothCall bluetoothCall;
    private boolean btActive;
    private MovieCapture movie;
    private FrameLayout rootFrame;
    private int moviePickerCall = -1, cameraRequestSession, headsetRequestCall;
    private static final int REQUEST_MOVIE = 42, REQUEST_AUDIO = 43;
    private android.graphics.Bitmap remoteBitmap;
    private int localRotation, remoteRotation, cameraPermissionCall = -1;
    private volatile int callGeneration;
    private int cameraGeneration;
    private final Runnable clearStaleVideo = this::clearRemoteVideo;
    private VideoChannel videoChannel;
    private CameraCapture cameraCapture;
    private boolean bluetoothOn;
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
        {
            TelecomBridge.listener = new TelecomBridge.Listener() {
                @Override public void onAnswer() {
                    runOnUiThread(() -> {
                        stopRinging();
                        cancelIncomingNotification();
                        if (!webCallActive && !btActive && !systemCallActive) answerIncoming();
                    });
                }
                @Override public void onReject() {
                    runOnUiThread(() -> {
                        stopRinging();
                        cancelIncomingNotification();
                        if (!webCallActive && !btActive && !systemCallActive) engine.reject();
                    });
                }
                @Override public void onDisconnect() {
                    runOnUiThread(() -> {
                        stopRinging();
                        cancelIncomingNotification();
                        if (!webCallActive && !btActive && !systemCallActive) engine.hangup();
                    });
                }
                @Override public void onLog(String line) {
                    runOnUiThread(() -> appendLog(line));
                }
            };
            appendLog(TelecomBridge.registerAccount(this));
        }
        autoAnswer = getSharedPreferences("localsip", MODE_PRIVATE)
                .getBoolean("autoAnswer", false);
        updateAutoAnswerButton();
        setupBluetoothCalls();
        updateAlertLabels();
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
        refreshHistory();
        uiHandler.postDelayed(() -> scanDevices(true), 1200);
        webServer = new WebGuestServer(this, new WebGuestServer.Listener() {
            @Override public void onGuestConnected(String ip) {
                runOnUiThread(() -> {
                    appendLog("网页访客已打开页面 " + ip);
                    setStatus("网页访客已连接，可以呼叫他");
                    home.setGuest(ip);
                    refreshDeviceSelection();
                    sendDevicesToGuest();
                });
            }
            @Override public void onGuestVideo(byte[] jpeg) {
                receiveVideo(jpeg, true, callGeneration);
            }
            @Override public void onGuestCameraOff() {
                int call = callGeneration;
                runOnUiThread(() -> {
                    if (call == callGeneration && webCallActive) clearRemoteVideo();
                });
            }
            @Override public void onGuestListRequest() {
                runOnUiThread(() -> {
                    sendDevicesToGuest();
                    scanDevices(true);
                });
            }
            @Override public void onGuestCallDevice(String ext, String ip,
                                                    int port) {
                runOnUiThread(() -> {
                    if (busyForGuest() || !webServer.startBridge()) return;
                    appendLog("网页访客请求呼叫设备 " + ext + " " + ip);
                    bridgeActive = true;
                    webCallActive = true;
                    trackExt = ext;
                    trackDirection = "网页桥接";
                    trackStart = System.currentTimeMillis();
                    trackAnswered = false;
                    engine.setMediaBridge(pcm -> webServer.sendPcm(pcm),
                            webServer.bridgeQueue());
                    showOverlay(ext, "网页访客桥接呼叫中 …", false);
                    engine.callDirect(ip, port, ext,
                            extField.getText().toString().trim());
                });
            }
            @Override public void onGuestDtmf(char digit) {
                runOnUiThread(() -> {
                    appendLog("网页访客 DTMF " + digit);
                    if (bridgeActive || engine.callState()
                            == SipEngine.CallState.IN_CALL) {
                        engine.sendDtmf(digit);
                    }
                });
            }
            @Override public void onGuestCallRequest() {
                runOnUiThread(() -> {
                    if (busyForGuest()) return;
                    webCallActive = true;
                    trackExt = "网页访客";
                    trackDirection = "来电";
                    trackStart = System.currentTimeMillis();
                    trackAnswered = false;
                    setStatus("网页访客来电");
                    appendLog("网页访客来电");
                    showOverlay("网页访客", "来电 …", true);
                    alertIncoming("网页访客");
                });
            }
            @Override public void onGuestAccepted() {
                runOnUiThread(MainActivity.this::guestAnswered);
            }
            @Override public void onGuestHangup(String detail) {
                runOnUiThread(() -> {
                    if (!webCallActive) return;
                    if (bridgeActive) {
                        bridgeActive = false;
                        engine.clearMediaBridge();
                        engine.hangup();
                    }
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
                    if (engine.callState() == SipEngine.CallState.IDLE && !systemCallActive)
                        setStatus("网页访客已离开");
                    home.setGuest("");
                    refreshDeviceSelection();
                });
            }
            @Override public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });
        webServer.start();
        uiHandler.postDelayed(this::updateWebLink, 800);
        updateWebLink();
        systemSip = new SystemSipClient(this, new SystemSipClient.Listener() {
            @Override public void onStatus(String detail) {
                runOnUiThread(() -> setStatus(detail));
            }
            @Override public void onIncoming(String fromExt) {
                runOnUiThread(() -> {
                    if (inUse()) { systemSip.hangup(); return; }
                    systemCallActive = true;
                    trackExt = fromExt;
                    trackDirection = "来电";
                    trackStart = System.currentTimeMillis();
                    trackAnswered = false;
                    showOverlay(fromExt, "来电（系统SIP）…", true);
                    alertIncoming(fromExt);
                });
            }
            @Override public void onCallState(String state, String detail) {
                runOnUiThread(() -> {
                    if (!systemCallActive) return;
                    setStatus(detail);
                    appendLog(detail);
                    if ("IN_CALL".equals(state)) {
                        startOverlayTimer();
                    } else if ("IDLE".equals(state)) {
                        systemCallActive = false;
                        hideOverlay();
                        recordHistory();
                    } else if (callUi.getPhase() == CallUi.Phase.OUTGOING) {
                        callUi.setStatus(detail);
                    }
                });
            }
            @Override public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });
        java.util.List<String> permissions = new java.util.ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!permissions.isEmpty()) requestPermissions(permissions.toArray(new String[0]), 1);
        appendLog("局域网直连不用服务器：两台手机开着本 App、连同一 WiFi，点「扫描」就能互打。");
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code == 7) onHotspotPermissionResult();
        if (code == 9 && callGeneration == headsetRequestCall && overlayTimerRunning
                && hasBluetoothPermission()) toggleBluetooth();
        if (code == 10 || code == 11) {
            if (!hasBluetoothPermission() || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) toast("蓝牙通话需要附近设备和麦克风权限");
            else if (!inUse()) {
                if (code == 10) toggleListening(); else pickBluetoothPeer();
            }
        }
        if (code == 8 && cameraPermissionCall == callGeneration) {
            cameraPermissionCall = -1;
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                if (cameraGeneration == cameraRequestSession) startVideo(null);
            } else toast("摄像头权限未允许，仍可接收对方画面");
        }
    }

    @Override protected void onDestroy() {
        hideOverlay();
        stopRinging();
        stopHotspot();
        if (bluetoothCall != null) bluetoothCall.stop();
        if (webServer != null) webServer.stop();
        uiHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------- UI construction ----------------

    private View buildUi() {
        getWindow().setStatusBarColor(0xFFF5F6FA);
        getWindow().setNavigationBarColor(0xFFF5F6FA);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        LinearLayout settings = new LinearLayout(this);
        settings.setOrientation(LinearLayout.VERTICAL);
        LinearLayout root = settings;
        TextView lanTitle = new TextView(this);
        lanTitle.setText("局域网设备");
        lanTitle.setTextSize(17);
        lanTitle.setTypeface(Typeface.DEFAULT_BOLD);
        lanTitle.setPadding(0, dp(14), 0, 0);
        root.addView(lanTitle);
        LinearLayout lanRow = row(root);
        button(lanRow, "扫描全部设备", 0xFF1565C0, v -> scanAllDevices());
        lanContainer = new LinearLayout(this);
        lanContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(lanContainer);

        {
            TextView docTitle = new TextView(this);
            docTitle.setText("系统SIP服务诊断");
            docTitle.setTextSize(17);
            docTitle.setTypeface(Typeface.DEFAULT_BOLD);
            docTitle.setPadding(0, dp(14), 0, 0);
            root.addView(docTitle);
            LinearLayout docRow = row(root);
            button(docRow, "诊断 SipService", 0xFF6A1B9A,
                    v -> diagnoseSipService());
            button(docRow, "复制启用命令", 0xFF6A1B9A,
                    v -> copySipEnableCommands());
            LinearLayout docRow2 = row(root);
            button(docRow2, "打开电话应用设置", 0xFF455A64, v -> {
                try {
                    Intent intent = new Intent(
                            android.provider.Settings
                                    .ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:com.android.phone"));
                    startActivity(intent);
                } catch (Exception e) {
                    toast("打不开: " + e);
                }
            });
            TextView docHint = new TextView(this);
            docHint.setText("先点诊断看组件是被禁用还是缺失。被禁用可用电脑 adb "
                    + "或 Shizuku 执行复制的命令启用；缺失则此路不通，用系统拨号版。");
            docHint.setTextSize(12);
            root.addView(docHint);
        }
        {
            TextView telTitle = new TextView(this);
            telTitle.setText("Telecom 系统通话（系统拨号）");
            telTitle.setTextSize(17);
            telTitle.setTypeface(Typeface.DEFAULT_BOLD);
            telTitle.setPadding(0, dp(14), 0, 0);
            root.addView(telTitle);
            LinearLayout telRow = row(root);
            button(telRow, "注册通话账号", 0xFF1565C0, v -> {
                String result = TelecomBridge.registerAccount(this);
                setStatus(result);
                appendLog(result);
            });
            button(telRow, "申请默认拨号应用", 0xFF1565C0,
                    v -> requestDialerRole());
            TextView telHint = new TextView(this);
            telHint.setText("来电/呼出会同步上报系统 Telecom，蓝牙耳机按键、"
                    + "系统音频路由按系统电话走。设为默认拨号应用后系统来电界面接管。");
            telHint.setTextSize(12);
            root.addView(telHint);
        }

        LinearLayout dialer = new LinearLayout(this);
        dialer.setOrientation(LinearLayout.VERTICAL);
        root = dialer;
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
        LinearLayout rowSys = row(root);
        button(rowSys, "系统SIP注册", 0xFF4527A0, v -> {
            savePrefs();
            String server = serverField.getText().toString().trim();
            if (server.isEmpty()) {
                toast("先填服务器地址");
                return;
            }
            systemSip.register(server, currentPort(),
                    extField.getText().toString().trim(),
                    passwordField.getText().toString());
        });
        button(rowSys, "系统SIP拨打", 0xFF4527A0, v -> {
            String target = dialField.getText().toString().trim();
            if (target.isEmpty()) {
                toast("先填要拨的分机号");
                return;
            }
            systemCallActive = true;
            trackExt = target;
            trackDirection = "呼出";
            trackStart = System.currentTimeMillis();
            trackAnswered = false;
            showOverlay(target, "正在呼叫（系统SIP）…", false);
            systemSip.call(target);
        });
        TextView sysHint = new TextView(this);
        sysHint.setText(SystemSipClient.isSupported(this)
                ? "此手机支持系统 SIP 栈，可用上面两个按钮走系统栈注册/拨打。"
                : "此手机系统 SIP 栈不可用（厂商已移除），上面按钮会提示，请用直连/服务器模式。");
        sysHint.setTextSize(12);
        root.addView(sysHint);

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

        root = settings;
        TextView logTitle = new TextView(this);
        logTitle.setText("运行日志");
        logTitle.setTextSize(17);
        logTitle.setPadding(0, dp(18), 0, dp(6));
        root.addView(logTitle);
        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTypeface(Typeface.MONOSPACE);
        root.addView(logView);

        rootFrame = new FrameLayout(this);
        rootFrame.addView(home.create(this, dialer, settings));
        return rootFrame;
    }

    private boolean inUse() {
        return callUi.getPhase() != CallUi.Phase.IDLE || webCallActive || systemCallActive
                || btActive || engine.callState() != SipEngine.CallState.IDLE;
    }

    private void showOverlay(String name, String status, boolean incoming) {
        callGeneration++;
        callUi.setPeer(name);
        callUi.setTransport(btActive ? "蓝牙直连 · 语音" : bridgeActive ? "网页桥接"
                : webCallActive ? "网页通话" : systemCallActive ? "系统 SIP" : "LocalSIP");
        callUi.setBridge(bridgeActive);
        callUi.setStatus(incoming ? (autoAnswer ? "来电 · 即将自动接听" : "来电") : status);
        callUi.setPhase(incoming ? CallUi.Phase.INCOMING : CallUi.Phase.OUTGOING);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void alertIncoming(String name) {
        final int call = callGeneration;
        if (!autoAnswer) {
            showIncomingNotification(name);
            startRinging();
            return;
        }
        uiHandler.postDelayed(() -> {
            if (call == callGeneration && autoAnswer && callUi.getPhase() == CallUi.Phase.INCOMING
                    && !isFinishing() && !isDestroyed()) answerIncoming();
        }, 600);
    }

    void answerIncoming() {
        if (callUi.getPhase() != CallUi.Phase.INCOMING) return;
        callUi.setPhase(CallUi.Phase.ANSWERING);
        callUi.setStatus("正在接听…");
        stopRinging();
        cancelIncomingNotification();
        if (btActive) bluetoothCall.answer();
        else if (systemCallActive) systemSip.answer();
        else if (webCallActive) {
            if (webServer.acceptGuestCall()) guestAnswered();
        } else engine.answer();
    }

    void confirmEndCall() {
        final int call = callGeneration;
        new AlertDialog.Builder(this).setMessage(overlayTimerRunning ? "结束当前通话？" : "取消本次呼叫？")
                .setNegativeButton("返回", null).setPositiveButton("结束", (d, i) -> {
                    if (call == callGeneration) endCall();
                }).show();
    }

    void endCall() {
        if (callUi.getPhase() == CallUi.Phase.IDLE) return;
        boolean reject = callUi.getPhase() == CallUi.Phase.INCOMING;
        stopRinging();
        cancelIncomingNotification();
        if (btActive) {
            if (reject) bluetoothCall.reject(); else bluetoothCall.hangup();
            return; // onEnded owns cleanup
        }
        if (systemCallActive) {
            systemCallActive = false;
            systemSip.hangup();
        } else if (webCallActive) {
            if (reject) webServer.rejectGuestCall(); else webServer.hangupGuest();
            if (bridgeActive) {
                bridgeActive = false;
                engine.clearMediaBridge();
                engine.hangup();
            }
            webCallActive = false;
        } else {
            if (reject) engine.reject(); else engine.hangup();
            return; // onCallState owns cleanup
        }
        hideOverlay();
        setStatus(reject ? "已拒绝来电" : "通话结束");
        recordHistory();
    }

    private void hideOverlay() {
        callGeneration++;
        stopRinging();
        cancelIncomingNotification();
        stopCamera();
        if (videoChannel != null) videoChannel.stop();
        videoChannel = null;
        clearRemoteVideo();
        localRotation = remoteRotation = 0;
        muted = speakerOn = false;
        if (bluetoothOn) stopHeadset();
        callUi.setVideoAvailable(false);
        callUi.setMuted(false);
        callUi.setSpeaker(false);
        callUi.setPhase(CallUi.Phase.IDLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        overlayTimerRunning = false;
    }

    private void startOverlayTimer() {
        if (overlayTimerRunning || callUi.getPhase() == CallUi.Phase.IDLE) return;
        stopRinging();
        cancelIncomingNotification();
        trackAnswered = true;
        int call = callGeneration;
        overlayTimerRunning = true;
        callStartedAt = android.os.SystemClock.elapsedRealtime();
        callUi.setPhase(CallUi.Phase.ACTIVE);
        callUi.setStatus("通话中  00:00");
        startVideoReceiver(call);
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (callGeneration != call || !overlayTimerRunning) return;
                long sec = (android.os.SystemClock.elapsedRealtime() - callStartedAt) / 1000;
                callUi.setStatus(String.format(Locale.US, "通话中  %02d:%02d", sec / 60, sec % 60));
                uiHandler.postDelayed(this, 1000);
            }
        }, 1000);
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
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setPadding(dp(8), dp(10), dp(8), dp(10));
        b.setStateListAnimator(null);
        if (color == 0xFF455A64 || color == 0xFF00695C) color = 0xFF455572;
        else if (color == 0xFF2E7D32) color = 0xFF139665;
        else if (color == 0xFFC62828) color = 0xFFE33B50;
        else if (color != 0xFFEEEEEE) {
            color = 0xFFEAF2FF;
            b.setTextColor(0xFF185DCB);
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(16));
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

    void toggleAutoAnswer() {
        autoAnswer = !autoAnswer;
        getSharedPreferences("localsip", MODE_PRIVATE).edit()
                .putBoolean("autoAnswer", autoAnswer).apply();
        updateAutoAnswerButton();
        updateWebLink();
        toast(autoAnswer ? "自动接听已开：来电直接接通" : "自动接听已关");
    }

    private void updateAutoAnswerButton() {
        home.setAutoAnswer(autoAnswer);
    }

    private int currentPort() {
        try {
            return Integer.parseInt(portField.getText().toString().trim());
        } catch (Exception e) {
            return 5060;
        }
    }

    /** Unified "choose who to call" list: LAN devices + web guest. */
    private void refreshDeviceSelection() {
        home.setDevices(new java.util.ArrayList<>(discoveredDevices));
    }

    void dialDevice(LanDiscovery.Device device) {
        if (inUse()) return;
        savePrefs();
        trackExt = device.ext;
        trackDirection = "呼出";
        trackStart = System.currentTimeMillis();
        trackAnswered = false;
        showOverlay(device.name + "（" + device.ext + "）", "正在呼叫 …", false);
        engine.callDirect(device.ip, device.sipPort, device.ext,
                extField.getText().toString().trim());
    }

    private boolean busyForGuest() {
        if (!inUse()) return false;
        webServer.rejectGuestCall();
        return true;
    }

    private void guestAnswered() {
        if (!webCallActive || !webServer.isInCall()) return;
        setStatus("与网页访客通话中");
        startOverlayTimer();
    }

    void callWebGuest() {
        if (inUse()) return;
        if (webServer == null || !webServer.isGuestConnected()) {
            toast("对方还没打开网页链接");
            return;
        }
        if (!webServer.callGuest()) return;
        webCallActive = true;
        trackExt = "网页访客";
        trackDirection = "呼出";
        trackStart = System.currentTimeMillis();
        trackAnswered = false;
        showOverlay("网页访客", "正在呼叫 …", false);
        int call = callGeneration;
        uiHandler.postDelayed(() -> {
            if (call == callGeneration && webCallActive && !webServer.isInCall()
                    && callUi.getPhase() == CallUi.Phase.OUTGOING) {
                endCall();
                setStatus("网页访客未接听");
            }
        }, 60000);
    }

    private void sendDevicesToGuest() {
        if (webServer == null || !webServer.isGuestConnected()) return;
        StringBuilder sb = new StringBuilder();
        for (LanDiscovery.Device d : discoveredDevices) {
            if (sb.length() > 0) sb.append(';');
            sb.append(d.name.replace('|', ' ').replace(';', ' '))
                    .append('|').append(d.ext)
                    .append('|').append(d.ip)
                    .append('|').append(d.sipPort);
        }
        webServer.sendDevices(sb.toString());
    }

    private void diagnoseSipService() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("SipManager API支持: ")
                    .append(android.net.sip.SipManager.isApiSupported(this))
                    .append("\nVoIP支持: ")
                    .append(android.net.sip.SipManager.isVoipSupported(this))
                    .append("\n仅WiFi: ")
                    .append(android.net.sip.SipManager.isSipWifiOnly(this));
        } catch (Exception e) {
            sb.append("SipManager检测失败: ").append(e);
        }
        String[][] components = {
                {"com.android.phone", "com.android.phone.sip.SipService"},
                {"com.android.phone",
                        "com.android.phone.sip.SipIncomingCallReceiver"},
                {"com.android.phone", "com.android.phone.sip.SipCallOptionHandler"},
        };
        for (String[] comp : components) {
            android.content.ComponentName cn =
                    new android.content.ComponentName(comp[0], comp[1]);
            int setting = getPackageManager()
                    .getComponentEnabledSetting(cn);
            String state;
            switch (setting) {
                case android.content.pm.PackageManager
                        .COMPONENT_ENABLED_STATE_ENABLED:
                    state = "已启用";
                    break;
                case android.content.pm.PackageManager
                        .COMPONENT_ENABLED_STATE_DISABLED:
                case android.content.pm.PackageManager
                        .COMPONENT_ENABLED_STATE_DISABLED_USER:
                    state = "被禁用（可尝试启用）";
                    break;
                default:
                    state = "默认状态";
                    break;
            }
            boolean exists;
            try {
                getPackageManager().getServiceInfo(cn, 0);
                exists = true;
            } catch (Exception e) {
                try {
                    getPackageManager().getReceiverInfo(cn, 0);
                    exists = true;
                } catch (Exception e2) {
                    exists = false;
                }
            }
            sb.append("\n").append(comp[1]).append(": ")
                    .append(exists ? "存在" : "缺失").append(" / ").append(state);
        }
        try {
            android.content.pm.ApplicationInfo phone = getPackageManager()
                    .getApplicationInfo("com.android.phone", 0);
            sb.append("\ncom.android.phone: 存在 enabled=")
                    .append(phone.enabled);
        } catch (Exception e) {
            sb.append("\ncom.android.phone: 缺失");
        }
        appendLog(sb.toString());
        setStatus("SipService诊断完成，看日志");
        new AlertDialog.Builder(this)
                .setTitle("SipService 诊断")
                .setMessage(sb.toString())
                .setPositiveButton("知道了", null)
                .show();
    }

    private void copySipEnableCommands() {
        String pkg = getPackageName();
        String commands =
                "adb shell pm enable com.android.phone/com.android.phone.sip.SipService\n"
                + "adb shell pm enable com.android.phone/com.android.phone.sip.SipIncomingCallReceiver\n"
                + "adb shell pm enable com.android.phone/com.android.phone.sip.SipCallOptionHandler\n"
                + "adb shell pm grant " + pkg + " android.permission.USE_SIP\n"
                + "adb shell appops set " + pkg + " USE_SIP allow";
        ClipboardManager cm = (ClipboardManager)
                getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("adb", commands));
        }
        appendLog(commands);
        toast("启用命令已复制");
    }

    private void requestDialerRole() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.app.role.RoleManager rm =
                        (android.app.role.RoleManager) getSystemService(
                                android.app.role.RoleManager.class);
                if (rm != null && rm.isRoleAvailable(
                        android.app.role.RoleManager.ROLE_DIALER)) {
                    if (rm.isRoleHeld(
                            android.app.role.RoleManager.ROLE_DIALER)) {
                        toast("已是默认拨号应用");
                        return;
                    }
                    startActivityForResult(rm.createRequestRoleIntent(
                            android.app.role.RoleManager.ROLE_DIALER), 42);
                    return;
                }
            }
            Intent intent = new Intent(
                    android.telecom.TelecomManager
                            .ACTION_CHANGE_DEFAULT_DIALER);
            intent.putExtra(android.telecom.TelecomManager
                    .EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME,
                    getPackageName());
            startActivity(intent);
        } catch (Exception e) {
            toast("申请失败: " + e);
            appendLog("request dialer role error: " + e);
        }
    }

    private void scanAllDevices() {
        if (lanScanner == null) lanScanner = new LanDeviceScanner(this);
        lanButtons.clear();
        lanContainer.removeAllViews();
        setStatus("扫描局域网全部设备中 …");
        lanScanner.scan(new LanDeviceScanner.Callback() {
            @Override
            public void onFound(LanDeviceScanner.Found device) {
                runOnUiThread(() -> {
                    Button existing = lanButtons.get(device.ip);
                    if (existing != null) {
                        existing.setText("🌐 " + device.label());
                        return;
                    }
                    LinearLayout r = row(lanContainer);
                    Button b = button(r, "🌐 " + device.label(), 0xFF37474F,
                            v -> showLanDeviceActions(device));
                    lanButtons.put(device.ip, b);
                });
            }

            @Override
            public void onDone(int count) {
                runOnUiThread(() -> {
                    setStatus("局域网扫描完成：发现 " + count + " 台设备");
                    appendLog("全部设备扫描完成 " + count + " 台");
                });
            }

            @Override
            public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });
    }

    private void showLanDeviceActions(LanDeviceScanner.Found device) {
        boolean sipOpen = device.openPorts.contains(5060);
        String[] actions = {
                "打开网页 http://" + device.ip,
                "SIP直拨 " + device.ip + ":5060（分机1001）"
                        + (sipOpen ? "" : "（未开5060，大概率打不通）"),
                "分享网页通话链接给对方（免安装）",
                "复制 IP",
        };
        new AlertDialog.Builder(this)
                .setTitle(device.label())
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW,
                                    Uri.parse("http://" + device.ip)));
                        } catch (Exception e) {
                            toast("打不开网页: " + e);
                        }
                    } else if (which == 1) {
                        trackExt = "1001@" + device.ip;
                        trackDirection = "呼出";
                        trackStart = System.currentTimeMillis();
                        trackAnswered = false;
                        showOverlay(device.ip, "SIP直拨中 …", false);
                        engine.callDirect(device.ip, 5060, "1001",
                                extField.getText().toString().trim());
                    } else if (which == 2) {
                        shareWebLink();
                    } else {
                        ClipboardManager cm = (ClipboardManager)
                                getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText(
                                    "ip", device.ip));
                            toast("已复制 " + device.ip);
                        }
                    }
                })
                .show();
    }

    void scanDevices(boolean silent) {
        String myExt = extField.getText().toString().trim();
        if (myExt.isEmpty()) myExt = "1001";
        engine.startListening(myExt);
        discovery.setIdentity(myExt, engine.localPort());
        discoveredDevices.clear();
        refreshDeviceSelection();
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
                    boolean exists = false;
                    for (LanDiscovery.Device d : discoveredDevices) {
                        if (d.ip.equals(device.ip) && d.ext.equals(device.ext)) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) discoveredDevices.add(device);
                    refreshDeviceSelection();
                    sendDevicesToGuest();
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
                    sendDevicesToGuest();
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

    void toggleSpeaker() {
        speakerOn = !speakerOn;
        if (systemCallActive) {
            systemSip.setSpeaker(speakerOn);
        }
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) am.setSpeakerphoneOn(speakerOn);
        speakerButton.setText(speakerOn ? "免提: 开" : "免提: 关");
        callUi.setSpeaker(speakerOn);
    }

    void toggleMute() {
        muted = !muted;
        if (btActive) bluetoothCall.setMuted(muted);
        else if (systemCallActive) {
            systemSip.toggleMute();
        } else if (webCallActive && !bridgeActive) {
            webServer.setMuted(muted);
        } else {
            engine.setMuted(muted);
        }
        muteButton.setText(muted ? "静音: 开" : "静音: 关");
        callUi.setMuted(muted);
    }

    private void setupBluetoothCalls() {
        bluetoothCall = new BluetoothCall(this, new BluetoothCall.Listener() {
            @Override public void onListening(boolean active, String detail) {
                uiHandler.post(() -> {
                    home.setListening(active);
                    home.setBluetoothStatus(detail);
                });
            }
            @Override public void onIncoming(String name) {
                uiHandler.post(() -> {
                    if (inUse() || isDestroyed()) { bluetoothCall.reject(); return; }
                    beginBluetoothCall(name, true);
                    alertIncoming(name);
                });
            }
            @Override public void onConnected() {
                uiHandler.post(() -> {
                    if (btActive && !isDestroyed()) startOverlayTimer();
                });
            }
            @Override public void onEnded(String detail) {
                uiHandler.post(() -> {
                    if (!btActive || isDestroyed()) return;
                    btActive = false;
                    hideOverlay();
                    recordHistory();
                    setStatus(detail);
                });
            }
            @Override public void onLog(String line) { MainActivity.this.onLog(line); }
        });
    }

    private void beginBluetoothCall(String name, boolean incoming) {
        btActive = true;
        trackStart = System.currentTimeMillis();
        trackAnswered = false;
        trackDirection = incoming ? "来电" : "呼出";
        trackExt = "蓝牙 · " + name;
        showOverlay(name, "正在连接，等待对方接听…", incoming);
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    void openPairing() {
        try { startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)); }
        catch (RuntimeException e) { toast("请在系统蓝牙设置中配对两台手机"); }
    }

    private android.bluetooth.BluetoothAdapter bluetoothAdapter(int request) {
        java.util.List<String> needed = new java.util.ArrayList<>();
        if (!hasBluetoothPermission()) needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.RECORD_AUDIO);
        if (!needed.isEmpty()) { requestPermissions(needed.toArray(new String[0]), request); return null; }
        android.bluetooth.BluetoothManager manager = getSystemService(android.bluetooth.BluetoothManager.class);
        android.bluetooth.BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) { toast("此设备不支持蓝牙"); return null; }
        if (!adapter.isEnabled()) { toast("请先打开蓝牙并配对"); openPairing(); return null; }
        return adapter;
    }

    void toggleListening() {
        if (inUse()) return;
        if (home.getListening()) bluetoothCall.stop();
        else if (bluetoothAdapter(10) != null) {
            home.setBluetoothStatus("正在开启蓝牙监听…");
            bluetoothCall.start();
        }
    }

    void pickBluetoothPeer() {
        if (inUse()) return;
        android.bluetooth.BluetoothAdapter adapter = bluetoothAdapter(11);
        if (adapter == null) return;
        java.util.List<android.bluetooth.BluetoothDevice> peers = new java.util.ArrayList<>(adapter.getBondedDevices());
        if (peers.isEmpty()) { toast("请先在系统中配对两台手机"); openPairing(); return; }
        String[] names = new String[peers.size()];
        for (int i=0; i<names.length; i++) {
            android.bluetooth.BluetoothDevice peer = peers.get(i);
            names[i] = (peer.getName() == null ? "未命名设备" : peer.getName()) + "\n" + peer.getAddress();
        }
        new AlertDialog.Builder(this).setTitle("选择已开启 LocalSIP 蓝牙监听的手机")
                .setItems(names, (d,i) -> {
                    if (inUse()) return;
                    if (bluetoothCall.call(peers.get(i))) beginBluetoothCall(names[i].split("\n")[0], false);
                    else toast("已有蓝牙呼叫");
                }).show();
    }

    private static final String[] VIBRATIONS = {"关闭", "标准", "短促双振", "长振"};
    private static final long[][] PATTERNS = {{}, {0,600,600}, {0,140,100,140,900}, {0,1100,900}};
    private SharedPreferences alertPrefs() { return getSharedPreferences("localsip", MODE_PRIVATE); }

    private void updateAlertLabels() {
        home.setRingtone(alertPrefs().getString("ringName", "系统默认"));
        home.setVibration(VIBRATIONS[alertPrefs().getInt("vibration", 1)]);
    }

    void pickVibration() {
        new AlertDialog.Builder(this).setTitle("来电振动").setSingleChoiceItems(VIBRATIONS,
                alertPrefs().getInt("vibration", 1), (d, i) -> {
                    alertPrefs().edit().putInt("vibration", i).apply();
                    updateAlertLabels();
                    if (i > 0) vibrate(i, -1);
                    d.dismiss();
                }).show();
    }

    void pickRingtone() {
        new AlertDialog.Builder(this).setTitle("来电铃声")
                .setItems(new String[]{"系统默认", "选择本地音乐", "静音"}, (d,i) -> {
                    if (i == 1) pickFile("audio/*", REQUEST_AUDIO);
                    else saveTone(i == 0 ? "default" : "silent", i == 0 ? "系统默认" : "静音");
                }).show();
    }

    private void saveTone(String value, String name) {
        String old = alertPrefs().getString("ringUri", "default");
        if (old.startsWith("content:") && !old.equals(value)) {
            try { getContentResolver().releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (SecurityException ignored) {}
        }
        alertPrefs().edit().putString("ringUri", value).putString("ringName", name).apply();
        updateAlertLabels();
    }

    private void pickFile(String type, int request) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(picker, request); }
        catch (RuntimeException e) { toast("系统没有可用的文件选择器"); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) return;
        if (code == REQUEST_MOVIE && moviePickerCall == callGeneration) {
            moviePickerCall = -1;
            startVideo(uri);
        } else if (code == REQUEST_AUDIO) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                String name = "本地音乐";
                String field = android.provider.OpenableColumns.DISPLAY_NAME;
                try (android.database.Cursor cursor = getContentResolver().query(uri,new String[]{field},null,null,null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
                }
                saveTone(uri.toString(), name);
            } catch (RuntimeException e) { toast("无法保留此文件的访问权限，请选择其他音乐"); }
        }
    }

    private void startRinging() {
        AudioManager am = getSystemService(AudioManager.class);
        if (am == null || am.getRingerMode() == AudioManager.RINGER_MODE_SILENT) return;
        String value = alertPrefs().getString("ringUri", "default");
        try {
            if (!value.equals("silent") && am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL) {
                Uri uri = value.equals("default") ? RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) : Uri.parse(value);
                ringtone = RingtoneManager.getRingtone(this, uri);
                if (ringtone != null) {
                    if (Build.VERSION.SDK_INT >= 28) ringtone.setLooping(true);
                    ringtone.play();
                }
            }
        } catch (Exception e) { appendLog("来电铃声不可用，请重新选择"); }
        vibrate(alertPrefs().getInt("vibration", 1), 0);
    }

    private void vibrate(int pattern, int repeat) {
        if (pattern == 0) return;
        try {
            vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator != null) {
                vibrator.vibrate(VibrationEffect.createWaveform(PATTERNS[pattern], repeat));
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
            if (engine.callState() != SipEngine.CallState.RINGING_IN) return;
            if (btActive || webCallActive || systemCallActive) {
                engine.reject();
                return;
            }
            setStatus("来电: " + fromExt);
            appendLog("来电 " + fromExt);
            trackExt = fromExt;
            trackDirection = "来电";
            trackStart = System.currentTimeMillis();
            trackAnswered = false;
            showOverlay(fromExt, "来电 …", true);
            TelecomBridge.reportIncoming(this, fromExt);
            alertIncoming(fromExt);
        });
    }

    @Override
    public void onCallState(String state, String detail) {
        runOnUiThread(() -> {
            if (btActive || (webCallActive && !bridgeActive) || systemCallActive) return;
            if ("CALLING".equals(state) && engine.callState() != SipEngine.CallState.CALLING) return;
            if ("IN_CALL".equals(state) && engine.callState() != SipEngine.CallState.IN_CALL) return;
            setStatus(detail);
            appendLog(detail);
            boolean inCall = state.equals("IN_CALL");
            boolean calling = state.equals("CALLING");
            if (inCall) {
                if (bridgeActive) webServer.bridgeConnected();
                TelecomBridge.setActive();
                if (callUi.getPhase() == CallUi.Phase.IDLE) showOverlay(engine.remoteExt(), detail, false);
                startOverlayTimer();
            } else if (calling) {
                if (callUi.getPhase() == CallUi.Phase.IDLE) showOverlay(engine.remoteExt(), detail, false);
                else if (callUi.getPhase() == CallUi.Phase.OUTGOING) callUi.setStatus(detail);
            } else {
                TelecomBridge.setDisconnected(detail);
                if (bridgeActive) {
                    bridgeActive = false;
                    webCallActive = false;
                    engine.clearMediaBridge();
                    webServer.hangupGuest();
                }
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
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(() -> appendLog(line));
    }

    private String webLink() {
        String ip = null;
        if (portalServer != null) {
            ip = LanDiscovery.hotspotIp();
        }
        if (ip == null) ip = LanDiscovery.bestLanIp();
        return "https://" + (ip != null ? ip : "本机IP") + ":"
                + WebGuestServer.activePort + "/";
    }

    private void updateWebLink() {
        String link = webLink();
        home.setLink(link);
        if (portalServer != null && portalServer.silent) portalServer.targetUrl = link;
    }

    void editHotspot() {
        if (!HotspotHelper.supportsCustom()) {
            openHotspotSettings();
            return;
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(10), dp(20), dp(6));
        EditText name = field(content, "Wi-Fi 名称（最多 32 字节）", "LocalSIP",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setText(customHotspot == null ? "LocalSIP" : customHotspot.ssid);
        android.widget.CheckBox secure = new android.widget.CheckBox(this);
        secure.setText("启用 WPA2 密码");
        secure.setChecked(customHotspot == null || customHotspot.password != null);
        content.addView(secure);
        EditText password = field(content, "密码（8–63 位半角字符）", "请输入 Wi-Fi 密码",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setEnabled(secure.isChecked());
        if (customHotspot != null) password.setText(customHotspot.password);
        TextView warning = new TextView(this);
        warning.setText("开放热点：附近任何人都能免密连接。");
        warning.setVisibility(secure.isChecked() ? View.GONE : View.VISIBLE);
        content.addView(warning);
        secure.setOnCheckedChangeListener((box, checked) -> {
            password.setEnabled(checked);
            warning.setVisibility(checked ? View.GONE : View.VISIBLE);
        });
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("自定义热点")
                .setView(scroll).setNegativeButton("取消", null)
                .setNeutralButton("系统设置", (d, i) -> openHotspotSettings())
                .setPositiveButton("开热点+门户", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                customHotspot = new HotspotConfig(name.getText().toString(),
                        secure.isChecked(), password.getText().toString());
            } catch (IllegalArgumentException e) {
                toast(e.getMessage());
                return;
            }
            dialog.dismiss();
            requestHotspot(customHotspot);
        });
    }

    private void openHotspotSettings() {
        toast("在「热点与网络共享」中配置并打开热点，再回来点「仅开门户」");
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS));
        } catch (RuntimeException unavailable) {
            startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
        }
    }

    void toggleHotspot() {
        if (hotspotHelper != null || portalServer != null) {
            stopHotspot();
        } else {
            requestHotspot(null);
        }
    }

    private String hotspotPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    private void requestHotspot(HotspotConfig config) {
        if (checkSelfPermission(hotspotPermission()) != PackageManager.PERMISSION_GRANTED) {
            waitingForHotspotPermission = true;
            customHotspot = config;
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.NEARBY_WIFI_DEVICES}
                    : new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION}, 7);
            return;
        }
        home.setHotspotAction("取消开热点");
        home.setHotspotInfo("正在开热点…");
        hotspotHelper = new HotspotHelper(this, new HotspotHelper.Listener() {
            @Override public void onStarted(String ssid, String password, boolean open) {
                String info = "热点：" + (ssid == null ? "未能读到名称" : ssid)
                        + (open ? "\n开放热点（免密）" : "\n密码："
                        + (password == null ? "未能读取" : password));
                if (config != null && !config.matches(ssid, password, open)) {
                    stopHotspot();
                    home.setHotspotInfo("无法确认系统已应用指定的热点配置，已停止。请改用系统设置。");
                    return;
                }
                startPortal(info);
            }

            @Override public void onStopped() {
                stopHotspot();
                appendLog("系统已停止热点");
            }

            @Override public void onFailed(String reason) {
                stopHotspot();
                home.setHotspotInfo(reason + "。可在系统设置中手动开启热点，再点「仅开门户」。");
                appendLog("开热点失败：" + reason);
            }
        });
        hotspotHelper.start(config);
    }

    private void onHotspotPermissionResult() {
        if (!waitingForHotspotPermission) return;
        waitingForHotspotPermission = false;
        if (checkSelfPermission(hotspotPermission()) == PackageManager.PERMISSION_GRANTED) {
            requestHotspot(customHotspot);
        } else {
            toast(Build.VERSION.SDK_INT >= 33 ? "开热点需要附近设备权限" : "开热点需要精确定位权限");
        }
    }

    private void stopHotspot() {
        waitingForHotspotPermission = false;
        if (hotspotHelper != null) hotspotHelper.stop();
        hotspotHelper = null;
        if (portalServer != null) portalServer.stop();
        portalServer = null;
        hotspotShareInfo = null;
        home.setHotspotAction("");
        home.setHotspotInfo("");
        updateWebLink();
    }

    void portalOnly() {
        if (hotspotHelper == null && portalServer == null)
            startPortal("请连接已开启的系统热点，名称与密码以系统设置为准");
    }

    void silentPortal() {
        if (portalServer != null) {
            portalServer.silent = true;
            updateWebLink();
            appendLog("门户已恢复静默");
            toast("已恢复静默");
        }
    }

    private void startPortal(String info) {
        home.setHotspotAction(hotspotHelper != null ? "关闭热点+门户" : "仅关门户");
        PortalServer server = new PortalServer(line -> runOnUiThread(() -> appendLog(line)));
        portalServer = server;
        updateWebLink();
        server.start();
        home.setHotspotInfo(info);
        uiHandler.postDelayed(() -> {
            if (portalServer != server) return;
            updateWebLink();
            String gateway = LanDiscovery.hotspotIp();
            if (gateway == null) gateway = LanDiscovery.bestLanIp();
            if (gateway == null) {
                home.setHotspotInfo(info + "\n尚未获取局域网地址，请检查热点后重试");
                return;
            }
            hotspotShareInfo = info + (server.isRunning() && server.boundPort > 0
                    ? "\n通话入口：http://" + gateway + ":" + server.boundPort
                    : "\n门户未启动，请直接访问：" + webLink());
            home.setHotspotInfo(hotspotShareInfo);
        }, 1500);
    }

    void callHotspotGuest() {
        if (portalServer == null || !portalServer.isRunning()) {
            toast("先开热点+门户");
            return;
        }
        if (webServer.isGuestConnected()) callWebGuest();
        portalServer.targetUrl = webLink();
        portalServer.silent = false;
        appendLog(portalServer.boundPort == 80 ? "已切到呼叫模式，若未弹窗请手动打开链接"
                : "需要访客用浏览器打开通话链接");
    }

    void shareHotspotInfo() {
        if (hotspotShareInfo == null) {
            toast("请先开启热点和门户，等待链接生成");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT,
                "连上热点后用浏览器打开链接即可通话：\n" + hotspotShareInfo);
        startActivity(Intent.createChooser(intent, "分享热点信息"));
    }

    // Receive from the moment a call is answered, independently of camera consent.
    private void startVideoReceiver(int call) {
        if (btActive || systemCallActive || bridgeActive) return;
        if (!webCallActive) {
            String peer = engine.peerIp();
            if (peer == null || peer.isEmpty()) return;
            videoChannel = new VideoChannel(new VideoChannel.Listener() {
                @Override public void onFrame(byte[] jpeg) { receiveVideo(jpeg, false, call); }
                @Override public void onCameraOff() {
                    runOnUiThread(() -> { if (call == callGeneration) clearRemoteVideo(); });
                }
                @Override public void onLog(String line) { MainActivity.this.onLog(line); }
            });
            videoChannel.start(peer);
        }
        callUi.setVideoAvailable(true);
    }

    private void receiveVideo(byte[] jpeg, boolean web, int call) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 1280
                || bounds.outHeight > 1280) return;
        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (bitmap == null) return;
        runOnUiThread(() -> {
            if (call != callGeneration || web != webCallActive || !overlayTimerRunning
                    || bridgeActive || systemCallActive || btActive) return;
            remoteBitmap = bitmap;
            renderRemote();
            uiHandler.removeCallbacks(clearStaleVideo);
            uiHandler.postDelayed(clearStaleVideo, 2000);
        });
    }

    private void renderRemote() {
        if (remoteBitmap == null) return;
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.setRotate(remoteRotation);
        callUi.setRemote(android.graphics.Bitmap.createBitmap(remoteBitmap,
                0, 0, remoteBitmap.getWidth(), remoteBitmap.getHeight(), matrix, true));
    }

    private void clearRemoteVideo() {
        uiHandler.removeCallbacks(clearStaleVideo);
        remoteBitmap = null;
        callUi.setRemote(null);
    }

    void rotateSelf() {
        localRotation = (localRotation + 90) % 360;
        if (cameraCapture != null) cameraCapture.setRotation(localRotation);
        if (movie != null) movie.setRotation(localRotation);
    }

    void rotatePeer() {
        remoteRotation = (remoteRotation + 90) % 360;
        renderRemote();
    }

    private void stopCamera() {
        cameraGeneration++;
        if (cameraCapture != null || movie != null) {
            if (cameraCapture != null) cameraCapture.stop();
            if (movie != null) movie.stop();
            cameraCapture = null;
            movie = null;
            if (videoChannel != null) videoChannel.sendCameraOff();
            else if (webCallActive) webServer.sendCameraOff();
        }
        callUi.setLocal(null);
        callUi.setSource("");
    }

    void toggleVideo() {
        if (cameraCapture != null || movie != null) stopCamera();
        else startVideo(null);
    }

    void chooseVideoSource() {
        int call = callGeneration;
        new AlertDialog.Builder(this).setTitle("选择发送给对方的画面")
                .setItems(new String[]{"手机摄像头", "本地视频", "网络视频 · HTTPS"}, (d, i) -> {
                    if (call != callGeneration || !overlayTimerRunning) return;
                    if (i == 0) startVideo(null);
                    else if (i == 1) {
                        moviePickerCall = call;
                        pickFile("video/*", REQUEST_MOVIE);
                    } else {
                        EditText url = new EditText(this);
                        url.setSingleLine();
                        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                        url.setHint("https://…/video.mp4");
                        new AlertDialog.Builder(this).setTitle("网络视频直链")
                                .setMessage("只发送画面，声音仍来自麦克风。网络视频可能消耗流量。")
                                .setView(url).setNegativeButton("取消", null)
                                .setPositiveButton("开始发送", (dialog, which) -> {
                                    if (call != callGeneration) return;
                                    Uri uri = Uri.parse(url.getText().toString().trim());
                                    if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
                                        toast("请输入可直接播放的 HTTPS 视频地址");
                                        return;
                                    }
                                    startVideo(uri);
                                }).show();
                    }
                }).show();
    }

    private void startVideo(Uri uri) {
        if (!overlayTimerRunning || !callUi.getVideoAvailable()) return;
        if (uri == null && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionCall = callGeneration;
            cameraRequestSession = cameraGeneration;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 8);
            return;
        }
        stopCamera();
        localRotation = 0;
        int session = cameraGeneration;
        CameraCapture.Listener listener = new CameraCapture.Listener() {
            @Override public void onJpeg(byte[] jpeg) {
                android.graphics.Bitmap preview = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                runOnUiThread(() -> {
                    if (session != cameraGeneration || preview == null || !overlayTimerRunning) return;
                    if (webCallActive) webServer.sendVideo(jpeg);
                    else if (videoChannel != null) videoChannel.sendFrame(jpeg);
                    callUi.setLocal(preview);
                });
            }
            @Override public void onLog(String line) { MainActivity.this.onLog(line); }
            @Override public void onFailure(String reason) {
                runOnUiThread(() -> {
                    if (session != cameraGeneration) return;
                    stopCamera();
                    appendLog(reason);
                    toast(reason);
                });
            }
        };
        if (uri == null) {
            callUi.setSource("相机");
            cameraCapture = new CameraCapture(this, listener);
            cameraCapture.start();
        } else {
            callUi.setSource("content".equals(uri.getScheme()) ? "本地" : "网络");
            movie = new MovieCapture(rootFrame, uri, listener);
            movie.start();
        }
    }

    private void stopHeadset() {
        bluetoothOn = false;
        callUi.setHeadset(false);
        try {
            AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            audio.setBluetoothScoOn(false);
            audio.stopBluetoothSco();
        } catch (RuntimeException ignored) {}
    }

    void toggleBluetooth() {
        if (!overlayTimerRunning) return;
        if (!hasBluetoothPermission()) {
            headsetRequestCall = callGeneration;
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 9);
            return;
        }
        if (bluetoothOn) { stopHeadset(); return; }
        AudioManager audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio == null || !audio.isBluetoothScoAvailableOffCall()) {
            toast("这台手机不支持蓝牙耳机通话");
            return;
        }
        try {
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audio.startBluetoothSco();
            audio.setBluetoothScoOn(true);
            bluetoothOn = true;
            callUi.setHeadset(true);
        } catch (RuntimeException e) { toast("蓝牙耳机开启失败"); }
    }

    void shareWebLink() {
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
        long sec = Math.max(0, (android.os.SystemClock.elapsedRealtime() - callStartedAt) / 1000);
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
        String history = getSharedPreferences("localsip", MODE_PRIVATE)
                .getString("history", "");
        home.setHistory(history);
    }

    private void showIncomingNotification(String fromExt) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            String channelId = "localsip_call_visual";
            if (nm.getNotificationChannel(channelId) == null) {
                NotificationChannel channel = new NotificationChannel(
                        channelId, "LocalSIP 来电",
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setSound(null, null);
                channel.enableVibration(false);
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
        home.setStatus(text);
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
