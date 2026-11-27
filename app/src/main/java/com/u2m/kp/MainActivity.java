package com.u2m.kp;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.http.SslError;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;
import android.text.Html;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

import java.util.ArrayList;
import java.util.List;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.File;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "KioskWebViewJS";
    // 평문 대신 SHA-256 해시로 저장 — 소스가 공개 저장소에 있어도 비밀번호 원문이 그대로 보이지 않게 한다.
    private static final String ADMIN_PASSWORD_HASH = "7f6a1b1ad20c02938a31632cc095da8cc463a7f31a736d2c07182d7e0e031cf9";
    // 📷 QR로 관리자 종료를 트리거하는 코드도 같은 방식(해시)으로 저장한다.
    private static final String QR_ADMIN_EXIT_CODE_HASH = "8ff601bbac417981c69f3ecacbcd6495cf5770d9a2ff6ef28f1e1b9daf5efc6a";

    private static String sha256(String input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hashBytes) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isAdminPasswordCorrect(String input) {
        return sha256(input).equals(ADMIN_PASSWORD_HASH);
    }

    // 🌐 브라우저 — 새 탭을 열면 보이는 시작 페이지(우리 사이트가 제공: 로그인 배너 + 바로가기 타일)
    private static final String START_URL = "https://u2mkst.github.io/home/start.html";
    // 태블릿 메모리를 생각해서 동시에 열 수 있는 탭 수를 제한한다.
    private static final int MAX_TABS = 6;

    // 어떤 사이트를 열 수 있는지 판정. 허용 목록은 마스터 화면에서 정한 값을 서버에서 받아 갱신한다(TabletSitesSync).
    private final SiteAccessPolicy sitePolicy = new SiteAccessPolicy();
    private static final long SITES_REFRESH_MS = 10 * 60 * 1000;
    private static final long SITES_RESUME_REFRESH_MS = 2 * 60 * 1000;
    private long lastSitesSyncAt = 0;
    private final Handler sitesHandler = new Handler(Looper.getMainLooper());
    private final Runnable sitesRunnable = new Runnable() {
        @Override
        public void run() {
            refreshAllowedSites();
            sitesHandler.postDelayed(this, SITES_REFRESH_MS);
        }
    };

    // 📶 인터넷이 안 되거나 느릴 때 하얀 화면으로 두지 않기 위한 장치들
    // - 진행이 STALL_TIMEOUT_MS 동안 멈춘 채 절반도 못 불러왔으면 오류 화면으로 넘긴다.
    // - 오류 화면이 떠 있는 탭은 NETWORK_RETRY_MS마다(그리고 연결이 돌아오는 즉시) 저절로 다시 불러온다.
    private static final long STALL_TIMEOUT_MS = 15 * 1000;
    private static final long NETWORK_RETRY_MS = 10 * 1000;
    private final Handler stallHandler = new Handler(Looper.getMainLooper());
    private final Handler networkRetryHandler = new Handler(Looper.getMainLooper());
    private final Runnable networkRetryRunnable = new Runnable() {
        @Override
        public void run() {
            retryNetworkErrorTabs();
            networkRetryHandler.postDelayed(this, NETWORK_RETRY_MS);
        }
    };
    /** 마지막 불러오기가 연결 문제로 실패했는가(와이파이만 붙고 인터넷이 안 되는 경우를 상태 아이콘에 반영). */
    private boolean internetReachable = true;
    private final List<BrowserTab> tabs = new ArrayList<>();
    private BrowserTab currentTab;
    // 우리 사이트에만 열어주는 앱 연동 브릿지(로그인 정보 전달 등)와, 모든 사이트에 열어주는 이어폰 확인 전용 브릿지
    private final AndroidBridge androidBridge = new AndroidBridge();
    private final KpGuard kpGuard = new KpGuard();

    private SwipeRefreshLayout swipeRefreshLayout;
    private FrameLayout webContainer;
    private LinearLayout tabContainer;
    private HorizontalScrollView tabScroll;
    private View toolbarView;
    private EditText etAddress;
    private ImageView ivBack;
    private ImageView ivForward;
    private ImageView ivReload;
    private ImageView ivHome;
    private ImageView ivNewTab;
    private ProgressBar pbLoading;

    // 📶 상단 상태 표시 (시각 / 배터리 / 네트워크 / 종료)
    private TextView tvClock;
    private TextView tvBattery;
    private ImageView ivBattery;
    private ImageView ivNetworkStatus;
    private ImageView ivQuit;
    private ImageView ivQrScan;
    private ImageView ivBluetooth;
    private final Handler clockHandler = new Handler(Looper.getMainLooper());
    private Runnable clockRunnable;

    private final ActivityResultLauncher<String> bluetoothPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    showBluetoothDialog();
                } else {
                    Toast.makeText(this, "블루투스 정보를 보려면 권한이 필요합니다.", Toast.LENGTH_SHORT).show();
                }
            });

    // 🐶 워치독 — 우리 사이트를 보는 중에 페이지의 JS가 하트비트를 못 보낼 만큼 오래 멈춰있으면(먹통)
    // 자동으로 새로고침한다. 하트비트는 앱 브릿지가 열린 우리 사이트만 보낼 수 있으므로, 다른
    // 사이트를 보는 동안에는 먹통 판정을 하지 않는다.
    private static final long WATCHDOG_TIMEOUT_MS = 5 * 60 * 1000;
    private static final long WATCHDOG_CHECK_INTERVAL_MS = 60 * 1000;
    private volatile long lastHeartbeatAt = System.currentTimeMillis();
    private Long lastRendererCrashAt = null;
    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            BrowserTab tab = currentTab;
            boolean heartbeatExpected = tab != null && !tab.showingNetworkError && !tab.blocked
                    && SiteAccessPolicy.isCoreSite(tab.url);
            if (!heartbeatExpected) {
                lastHeartbeatAt = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - lastHeartbeatAt > WATCHDOG_TIMEOUT_MS) {
                Log.e(TAG, "🐶 워치독: " + (WATCHDOG_TIMEOUT_MS / 60000) + "분간 응답 없음 — 현재 탭을 새로고침합니다.");
                lastHeartbeatAt = System.currentTimeMillis(); // 재시도 직후 곧바로 다시 발동하는 것 방지
                tab.webView.reload();
            }
            // 📶 Wi-Fi 신호 세기는 연결/해제 이벤트 없이도 계속 바뀌므로, 같은 주기로 같이 갱신한다.
            updateNetworkStatusIcon();
            watchdogHandler.postDelayed(this, WATCHDOG_CHECK_INTERVAL_MS);
        }
    };

    // 📷 QR 스캔 — 결과 콜백/권한 요청은 onCreate 이전(필드 초기화 시점)에 등록해야 한다.
    private final ActivityResultLauncher<ScanOptions> qrScanLauncher =
            registerForActivityResult(new ScanContract(), result -> {
                if (result.getContents() != null) {
                    onQrCodeScanned(result.getContents());
                }
            });
    private final ActivityResultLauncher<String> cameraPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    launchQrScanner();
                } else {
                    Toast.makeText(this, "QR 스캔을 위해 카메라 권한이 필요합니다.", Toast.LENGTH_SHORT).show();
                }
            });

    // 🏠 홈 앱 역할 요청 — 결과와 무관하게, 응답 후 다시 상태를 확인해 안내창을 갱신한다.
    private final ActivityResultLauncher<Intent> homeRoleRequestLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> checkAndRequestHomeApp());

    // 자동 로그인 계정 저장 변수
    private String savedU2mId = "";
    private String savedPhone = "";
    private String savedMathflatPw = "";
    private String savedStudentPhone = "";

    // 시스템 브로드캐스트 리시버 및 네트워크 모니터링
    private BroadcastReceiver screenOffReceiver = null;
    private BroadcastReceiver headsetPlugReceiver = null;
    private BroadcastReceiver batteryReceiver = null;
    private BroadcastReceiver downloadCompleteReceiver = null;
    private ConnectivityManager.NetworkCallback networkCallback = null;

    private boolean isPendingScreenOffLogout = false;
    private boolean isLowBatteryWarned = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 🚨 1. 치명적 크래시 발생 시 자동 재시작 복구 핸들러
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            Log.e(TAG, "🚨 치명적 크래시 발생! 앱을 자동으로 재시작합니다: " + throwable.getMessage());
            restartApp();
        });

        super.onCreate(savedInstanceState);

        // 🏠 2. 기본 홈 앱 설정 여부 확인 및 요청
        checkAndRequestHomeApp();

        try {
            // 🔒 캡처 및 화면 녹화 차단 (보안)
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

            // 💡 앱 사용 중 화면 꺼짐 방지
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            setContentView(R.layout.activity_main);

            // 🎨 몰입형 몰입 모드 (상단바/하단바 숨김)
            if (getWindow() != null && getWindow().getDecorView() != null) {
                getWindow().getDecorView().post(() -> hideSystemUI());

                // 🩹 입력창을 탭해서 키보드가 뜨는 것처럼, 창 포커스는 그대로 유지된 채
                // 시스템 바만 다시 나타나는 경우가 있어 onWindowFocusChanged만으로는 못 잡는다.
                // 시스템 바 표시 상태가 바뀔 때마다(원인 불문) 곧바로 다시 숨긴다.
                getWindow().getDecorView().setOnSystemUiVisibilityChangeListener(visibility -> {
                    if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                        hideSystemUI();
                    }
                });
            }

            swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout);
            webContainer = findViewById(R.id.webContainer);
            tabContainer = findViewById(R.id.tabContainer);
            tabScroll = findViewById(R.id.tabScroll);
            toolbarView = findViewById(R.id.toolbar);
            etAddress = findViewById(R.id.etAddress);
            ivBack = findViewById(R.id.ivBack);
            ivForward = findViewById(R.id.ivForward);
            ivReload = findViewById(R.id.ivReload);
            ivHome = findViewById(R.id.ivHome);
            ivNewTab = findViewById(R.id.ivNewTab);
            pbLoading = findViewById(R.id.pbLoading);
            tvClock = findViewById(R.id.tvClock);
            tvBattery = findViewById(R.id.tvBattery);
            ivBattery = findViewById(R.id.ivBattery);
            ivNetworkStatus = findViewById(R.id.ivNetworkStatus);
            ivQuit = findViewById(R.id.ivQuit);
            ivQrScan = findViewById(R.id.ivQrScan);
            ivBluetooth = findViewById(R.id.ivBluetooth);

            if (webContainer == null || tabContainer == null || etAddress == null) {
                throw new NullPointerException("❌ [XML 매칭 실패] activity_main.xml에 webContainer/tabContainer/etAddress ID가 존재하지 않습니다.");
            }

            // 🕒 상단 오른쪽 — 오늘 날짜(요일)와 시각. 분 단위로만 보여주므로 15초마다 갱신하면 충분하다.
            if (tvClock != null) {
                clockRunnable = new Runnable() {
                    private final java.text.SimpleDateFormat format =
                            new java.text.SimpleDateFormat("M/d(E) HH:mm", java.util.Locale.KOREAN);

                    @Override
                    public void run() {
                        tvClock.setText(format.format(new java.util.Date()));
                        clockHandler.postDelayed(this, 15000);
                    }
                };
                clockHandler.post(clockRunnable);
            }

            // 📶 상단 상태 바 네트워크 아이콘 — 앱이 화면 고정(Lock Task) 상태라 시스템
            // 설정 화면으로는 어차피 못 나가므로, 대신 앱 안에서 바로 네트워크 정보를 보여준다.
            if (ivNetworkStatus != null) {
                ivNetworkStatus.setOnClickListener(v -> showNetworkInfoDialog());
                updateNetworkStatusIcon();
            }

            // 🔵 상단 상태 바 블루투스 아이콘 — 네트워크 아이콘과 같은 이유로 설정 화면 대신
            // 앱 안에서 블루투스 상태/페어링된 기기 목록을 보여준다.
            if (ivBluetooth != null) {
                ivBluetooth.setOnClickListener(v -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                            || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                                    == PackageManager.PERMISSION_GRANTED) {
                        showBluetoothDialog();
                    } else {
                        bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT);
                    }
                });
            }

            // 🐶 워치독 시작 — 첫 페이지가 뜨기 전까지는 하트비트가 없는 게 정상이므로
            // 시작 시각을 기준으로 삼고, 첫 체크 주기가 지날 때까지는 발동하지 않는다.
            lastHeartbeatAt = System.currentTimeMillis();
            watchdogHandler.postDelayed(watchdogRunnable, WATCHDOG_CHECK_INTERVAL_MS);

            updateBatteryStatusText();

            // ⛔ 상단 상태 바 종료 버튼 — 관리자 비밀번호 확인 후 앱 종료
            if (ivQuit != null) {
                ivQuit.setOnClickListener(v -> showAdminPasswordDialog());
            }

            // 📷 상단 상태 바 QR 스캔 버튼
            if (ivQrScan != null) {
                ivQrScan.setOnClickListener(v -> {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                            == PackageManager.PERMISSION_GRANTED) {
                        launchQrScanner();
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
                    }
                });
            }

            setupSwipeRefresh();
            setupToolbar();

            // 🔐 앱을 완전히 종료했다 다시 켜는 경우(화면 꺼짐이 아니라 프로세스 자체가
            // 새로 시작하는 경우)에는 화면 꺼짐 브로드캐스트가 못 잡으므로, 매 콜드 스타트마다
            // 한 번 더 세션을 정리해서 이전 사용자로 자동 로그인되는 일을 막는다.
            executeSessionClear();
            // 🌐 마지막으로 받아 둔 허용 사이트 목록을 먼저 적용하고(인터넷이 없어도 유지), 최신 목록을 받아 온다.
            TabletSitesSync.loadCached(this, sitePolicy);
            openTab(START_URL);

            // ⬅️ 시스템 뒤로가기 — 현재 탭의 이전 페이지로만 이동한다. 더 갈 곳이 없어도 앱은 종료되지
            // 않는다(관리자 종료는 상단 종료 아이콘으로만 가능).
            getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    if (currentTab != null && currentTab.webView.canGoBack()) {
                        goBack(currentTab);
                    } else {
                        Toast.makeText(MainActivity.this, "더 이상 뒤로 갈 수 없어요.", Toast.LENGTH_SHORT).show();
                    }
                }
            });

            registerSystemReceivers();
            registerNetworkCallback();
            sitesHandler.post(sitesRunnable);
            networkRetryHandler.postDelayed(networkRetryRunnable, NETWORK_RETRY_MS);

        } catch (Exception e) {
            showEmergencyDiagnosticScreen(e);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 🌐 브라우저: 툴바 / 탭 / 주소창
    // ---------------------------------------------------------------------------------------------

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // 🔄 당겨서 새로고침
    // WebView는 NestedScrollingChild를 구현하지 않아 SwipeRefreshLayout이 제스처를
    // 가로챌지 판단할 때 getScrollY() 값이 터치 이벤트와 정확히 동기화되지 않는
    // 경우가 있다 — 이 때문에 맨 위가 아닌 곳에서 위로 스크롤해도 새로고침이 발동하는
    // 문제가 생긴다. canScrollVertically(-1)로 판단을 대체하고, 탭마다 스크롤 위치에 따라
    // 제스처 자체를 껐다 켰다 해서 스크롤 맨 위에서만 새로고침이 가능하도록 이중으로 막는다.
    private void setupSwipeRefresh() {
        if (swipeRefreshLayout == null) return;
        swipeRefreshLayout.setOnRefreshListener(() -> {
            if (currentTab != null) reloadTab(currentTab);
            // 새로고침이 시작되지 않는 경우(차단 화면 등)에도 표시가 계속 남지 않게 한다.
            swipeRefreshLayout.postDelayed(() -> swipeRefreshLayout.setRefreshing(false), 8000);
        });
        swipeRefreshLayout.setOnChildScrollUpCallback((parent, child) ->
                currentTab != null && currentTab.webView.canScrollVertically(-1));
    }

    private void setupToolbar() {
        ivBack.setOnClickListener(v -> {
            if (currentTab != null) goBack(currentTab);
        });
        ivForward.setOnClickListener(v -> {
            if (currentTab != null) goForward(currentTab);
        });
        ivReload.setOnClickListener(v -> {
            if (currentTab == null) return;
            if (currentTab.loading) currentTab.webView.stopLoading();
            else reloadTab(currentTab);
        });
        ivHome.setOnClickListener(v -> {
            if (currentTab != null) navigate(currentTab, START_URL);
        });
        ivNewTab.setOnClickListener(v -> openTab(START_URL));

        etAddress.setOnEditorActionListener((v, actionId, event) -> {
            boolean isGo = actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN);
            if (!isGo) return false;
            submitAddress(v.getText().toString());
            return true;
        });
        // 주소창에서 빠져나오면(다른 곳을 눌러 포커스를 잃으면) 현재 탭의 주소로 되돌려 보여준다.
        etAddress.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) updateAddressBar();
        });
        updateNavButtons();
    }

    private void submitAddress(String raw) {
        BrowserTab tab = currentTab;
        hideKeyboard();
        if (tab == null) return;
        String typed = raw == null ? "" : raw.trim();
        if (typed.isEmpty()) {
            updateAddressBar();
            return;
        }
        String url = SiteAccessPolicy.normalizeTypedInput(typed);
        if (url == null) {
            // 주소처럼 보이지 않는 글자(검색어 등)는 검색하지 않고 안내 화면으로 보낸다.
            showBlockedPage(tab, typed, true);
        } else {
            navigate(tab, url);
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && etAddress != null) imm.hideSoftInputFromWindow(etAddress.getWindowToken(), 0);
            // EditText가 포커스를 다시 가져가 키보드가 도로 뜨지 않도록 툴바 배경으로 포커스를 옮긴다.
            if (toolbarView != null) toolbarView.requestFocus();
        } catch (Exception e) {
            Log.e(TAG, "키보드 숨김 실패: " + e.getMessage());
        }
        hideSystemUI();
    }

    private void updateAddressBar() {
        if (etAddress == null || etAddress.hasFocus()) return;
        BrowserTab tab = currentTab;
        String shown = "";
        if (tab != null && tab.url != null && !tab.url.isEmpty() && !tab.url.equals(START_URL)) {
            shown = tab.url.replaceFirst("^https?://", "");
            if (shown.endsWith("/")) shown = shown.substring(0, shown.length() - 1);
        }
        etAddress.setText(shown);
    }

    private void updateNavButtons() {
        if (ivBack == null) return;
        BrowserTab tab = currentTab;
        boolean canBack = tab != null && tab.webView.canGoBack();
        boolean canForward = tab != null && tab.webView.canGoForward();
        ivBack.setAlpha(canBack ? 1f : 0.35f);
        ivBack.setEnabled(canBack);
        ivForward.setAlpha(canForward ? 1f : 0.35f);
        ivForward.setEnabled(canForward);
        ivReload.setImageResource(tab != null && tab.loading ? R.drawable.ic_close : R.drawable.ic_refresh);
    }

    private void updateLoadingUi() {
        if (pbLoading == null) return;
        BrowserTab tab = currentTab;
        if (tab != null && tab.loading && tab.progress < 100) {
            pbLoading.setVisibility(View.VISIBLE);
            pbLoading.setProgress(tab.progress);
        } else {
            pbLoading.setVisibility(View.GONE);
        }
    }

    // 새 탭을 열고 url을 불러온다. 최대 개수를 넘으면 열지 않고 null.
    private BrowserTab openTab(String url) {
        if (tabs.size() >= MAX_TABS) {
            Toast.makeText(this, "탭은 최대 " + MAX_TABS + "개까지 열 수 있어요.", Toast.LENGTH_SHORT).show();
            return null;
        }
        WebView webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setVisibility(View.GONE);
        BrowserTab tab = new BrowserTab(webView);
        configureWebView(tab);

        tabs.add(tab);
        webContainer.addView(webView);
        createTabView(tab);
        switchToTab(tab);
        navigate(tab, url);
        return tab;
    }

    private void createTabView(BrowserTab tab) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(12), 0, dp(4), 0);
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(dp(170), dp(34));
        itemParams.setMargins(dp(2), dp(6), 0, 0);
        item.setLayoutParams(itemParams);

        TextView title = new TextView(this);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setText(tab.title);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView close = new ImageView(this);
        close.setImageResource(R.drawable.ic_close);
        close.setPadding(dp(6), dp(6), dp(6), dp(6));
        close.setContentDescription("탭 닫기");
        close.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
        close.setOnClickListener(v -> closeTab(tab));

        item.addView(title);
        item.addView(close);
        item.setOnClickListener(v -> switchToTab(tab));

        tab.tabView = item;
        tab.titleView = title;
        tab.closeView = close;
        tabContainer.addView(item);
        styleTabView(tab, false);
    }

    private void styleTabView(BrowserTab tab, boolean selected) {
        if (tab.tabView == null) return;
        float r = dp(10);
        GradientDrawable bg = new GradientDrawable();
        // 선택된 탭은 아래 툴바와 같은 면 색, 나머지는 탭 줄 배경에 녹아들게 한다 (라이트/다크 자동 대응).
        bg.setColor(selected ? ContextCompat.getColor(this, R.color.kp_surface) : Color.TRANSPARENT);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        tab.tabView.setBackground(bg);
        tab.titleView.setTextColor(ContextCompat.getColor(this, selected ? R.color.kp_text : R.color.kp_muted));
        tab.closeView.setColorFilter(ContextCompat.getColor(this, R.color.kp_icon));
    }

    private void updateTabTitle(BrowserTab tab) {
        if (tab.titleView == null) return;
        String shown = tab.title;
        if (shown == null || shown.trim().isEmpty()) {
            String host = SiteAccessPolicy.hostOf(tab.url);
            shown = host != null ? host : "새 탭";
        }
        tab.titleView.setText(shown);
    }

    private void switchToTab(BrowserTab target) {
        if (target == null) return;
        for (BrowserTab tab : tabs) {
            boolean selected = tab == target;
            tab.webView.setVisibility(selected ? View.VISIBLE : View.GONE);
            if (selected) tab.webView.onResume();
            else tab.webView.onPause();
            styleTabView(tab, selected);
        }
        currentTab = target;
        if (target.tabView != null && tabScroll != null) {
            tabScroll.post(() -> tabScroll.smoothScrollTo(Math.max(0, target.tabView.getLeft() - dp(40)), 0));
        }
        if (swipeRefreshLayout != null) swipeRefreshLayout.setEnabled(true);
        if (etAddress != null && etAddress.hasFocus()) hideKeyboard();
        updateAddressBar();
        updateNavButtons();
        updateLoadingUi();
    }

    private void closeTab(BrowserTab tab) {
        int index = tabs.indexOf(tab);
        if (index < 0) return;
        tabs.remove(tab);
        cancelStallTimer(tab);
        if (tab.tabView != null) tabContainer.removeView(tab.tabView);
        destroyTabWebView(tab);

        if (tabs.isEmpty()) {
            currentTab = null;
            openTab(START_URL);
        } else if (tab == currentTab) {
            switchToTab(tabs.get(Math.min(index, tabs.size() - 1)));
        }
    }

    private void destroyTabWebView(BrowserTab tab) {
        try {
            tab.webView.stopLoading();
            webContainer.removeView(tab.webView);
            tab.webView.destroy();
        } catch (Exception e) {
            Log.e(TAG, "탭 정리 실패: " + e.getMessage());
        }
    }

    // 모든 탭을 닫고 시작 페이지 탭 하나만 새로 연다 (화면 꺼짐 후 재진입 등).
    private void resetToStartTab() {
        for (BrowserTab tab : new ArrayList<>(tabs)) {
            destroyTabWebView(tab);
        }
        tabs.clear();
        tabContainer.removeAllViews();
        currentTab = null;
        openTab(START_URL);
    }

    private void reloadTab(BrowserTab tab) {
        if (tab.blocked || tab.showingNetworkError) {
            // 안내 화면 상태에서는 같은 주소를 다시 판정해서 연다 (그 사이 허용 목록이 바뀌었을 수 있다).
            String retry = SiteAccessPolicy.normalizeTypedInput(tab.url);
            if (retry != null) navigate(tab, retry);
            else showBlockedPage(tab, tab.url, true);
        } else {
            tab.webView.reload();
        }
    }

    // 앱 브릿지(로그인 정보 전달 등)는 우리 사이트에서만 열고, 다른 사이트에는 거둔다.
    // 이동 직전에 호출해야 다음 페이지 로드부터 반영된다.
    private void applyBridgePolicy(WebView webView, String url) {
        if (SiteAccessPolicy.isCoreSite(url)) {
            webView.addJavascriptInterface(androidBridge, "AndroidApp");
        } else {
            webView.removeJavascriptInterface("AndroidApp");
        }
    }

    // 뒤로/앞으로 이동은 shouldOverrideUrlLoading을 거치지 않으므로, 이동할 페이지 기준으로 브릿지를 미리 맞춘다.
    private void goBack(BrowserTab tab) {
        WebBackForwardList list = tab.webView.copyBackForwardList();
        int index = list.getCurrentIndex();
        if (index <= 0) return;
        applyBridgePolicy(tab.webView, list.getItemAtIndex(index - 1).getUrl());
        tab.webView.goBack();
    }

    private void goForward(BrowserTab tab) {
        WebBackForwardList list = tab.webView.copyBackForwardList();
        int index = list.getCurrentIndex();
        if (index < 0 || index >= list.getSize() - 1) return;
        applyBridgePolicy(tab.webView, list.getItemAtIndex(index + 1).getUrl());
        tab.webView.goForward();
    }

    // http → https 업그레이드가 서버 리다이렉트와 맞물려 무한 반복되는 걸 막기 위한 기록
    private String lastUpgradedUrl = null;
    private long lastUpgradedAt = 0;

    // 탭의 모든 이동은 여기를 거친다: 허용 여부 판정 → (필요하면) https 올리기 → 브릿지 설정 → 로드.
    private void navigate(BrowserTab tab, String url) {
        if (url == null) return;
        String target = url;

        // 🔒 유투엠은 로그인 직후 학원 전용 서브도메인으로 "http://" 주소를 내려준다
        // (예: http://swgwanggyo.u2math.co.kr/Login/Go?info=...). 이 앱은
        // usesCleartextTraffic=false라 그대로는 ERR_CLEARTEXT_NOT_PERMITTED로 막히므로,
        // 허용된 호스트에 한해 https로 올려서 연다(해당 호스트들은 https로도 서비스된다).
        if (target.startsWith("http://")) {
            String upgraded = "https://" + target.substring("http://".length());
            long now = System.currentTimeMillis();
            boolean loopSuspected = upgraded.equals(lastUpgradedUrl) && now - lastUpgradedAt < 3000;
            if (!loopSuspected && sitePolicy.isAllowed(upgraded)) {
                lastUpgradedUrl = upgraded;
                lastUpgradedAt = now;
                target = upgraded;
            }
        }

        if (!sitePolicy.isAllowed(target)) {
            showBlockedPage(tab, target, false);
            return;
        }

        tab.blocked = false;
        tab.showingNetworkError = false;
        tab.url = target;
        // 새 페이지 제목이 오기 전까지는 호스트를 탭 이름으로 보여준다.
        tab.title = target.equals(START_URL) ? "새 탭" : String.valueOf(SiteAccessPolicy.hostOf(target));
        updateTabTitle(tab);
        applyBridgePolicy(tab.webView, target);
        tab.webView.loadUrl(target);
        if (tab == currentTab) updateAddressBar();
    }

    // ---------------------------------------------------------------------------------------------
    // 🚫 안내 화면 (허용되지 않은 사이트 / 네트워크 오류)
    // ---------------------------------------------------------------------------------------------

    private static String pageShell(String iconHtml, String title, String message, String detail,
                                    String buttonUrl, String buttonText) {
        return "<!DOCTYPE html>" +
                "<html><head><meta charset='UTF-8'>" +
                "<title>" + Html.escapeHtml(title) + "</title>" +
                "<meta name='viewport' content='width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no'>" +
                "<style>" +
                "* { margin: 0; padding: 0; box-sizing: border-box; }" +
                "html, body { width: 100%; height: 100%; background: #F2F4F6; " +
                "  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, 'Malgun Gothic', sans-serif; }" +
                ".wrap { width: 100vw; height: 100vh; display: flex; flex-direction: column; " +
                "  align-items: center; justify-content: center; padding: 24px; text-align: center; }" +
                ".icon { width: 56px; height: 56px; margin-bottom: 22px; font-size: 48px; line-height: 56px; }" +
                "h1 { font-size: 20px; font-weight: 800; color: #191F28; margin-bottom: 8px; }" +
                "p { font-size: 13.5px; color: #8B95A1; line-height: 1.6; margin-bottom: 8px; }" +
                ".detail { font-size: 12.5px; color: #4E5968; word-break: break-all; margin-bottom: 26px; max-width: 520px; }" +
                "a.btn { display: inline-block; text-decoration: none; font-size: 15px; font-weight: 700; color: #FFFFFF; " +
                "  background: #004BBF; border-radius: 14px; padding: 14px 34px; margin-top: 8px; }" +
                "a.btn:active { opacity: 0.85; }" +
                "</style></head><body>" +
                "<div class='wrap'>" +
                iconHtml +
                "  <h1>" + Html.escapeHtml(title) + "</h1>" +
                "  <p>" + message + "</p>" +
                "  <div class='detail'>" + Html.escapeHtml(detail) + "</div>" +
                "  <a class='btn' href=\"" + Html.escapeHtml(buttonUrl) + "\">" + Html.escapeHtml(buttonText) + "</a>" +
                "</div>" +
                "</body></html>";
    }

    // 허용 목록 밖이라 열 수 없는 주소(또는 주소가 아닌 검색어)를 안내 화면으로 보여준다.
    private void showBlockedPage(BrowserTab tab, String attempted, boolean isSearchText) {
        tab.blocked = true;
        tab.showingNetworkError = false;
        tab.url = attempted;
        tab.title = "열 수 없는 사이트";
        updateTabTitle(tab);

        String detail = attempted;
        if (!isSearchText) {
            String host = SiteAccessPolicy.hostOf(attempted);
            if (host != null) detail = host;
        }
        String message = isSearchText
                ? "이 앱에서는 검색을 할 수 없어요.<br>선생님이 허용한 사이트 주소만 열 수 있어요."
                : "선생님이 허용한 사이트만 열 수 있어요.";
        String html = pageShell("<div class='icon'>🔒</div>", "열 수 없는 사이트예요", message, detail,
                START_URL, "시작 페이지로");
        tab.webView.removeJavascriptInterface("AndroidApp");
        tab.webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        if (tab == currentTab) {
            updateAddressBar();
            updateNavButtons();
        }
    }

    private void showNetworkErrorPage(BrowserTab tab, String failedUrl) {
        cancelStallTimer(tab);
        boolean noNetwork = !hasNetwork();

        // 사용자가 "다시 시도"를 눌렀는데 또 실패했다면, 아무 일도 없던 것처럼 보이지 않게 알려 준다.
        if (tab.retrying) {
            tab.retrying = false;
            Toast.makeText(this, noNetwork ? "아직 인터넷에 연결되지 않았어요." : "아직 불러오지 못했어요. 잠시 후 다시 시도해 주세요.",
                    Toast.LENGTH_SHORT).show();
        }

        tab.showingNetworkError = true;
        tab.loading = false;
        tab.url = failedUrl;

        String icon = "<svg class='icon' viewBox='0 0 24 24' fill='none' stroke='#004BBF' stroke-width='2' " +
                "stroke-linecap='round' stroke-linejoin='round'>" +
                "<path d='M2 2l20 20'/><path d='M8.5 16.5a5 5 0 0 1 7 0'/><path d='M2 8.8a15 15 0 0 1 4.2-2.6'/>" +
                "<path d='M10.7 5.1A15 15 0 0 1 22 8.8'/><path d='M5 12.9a10 10 0 0 1 5.2-2.7'/>" +
                "<path d='M13.9 10.4A10 10 0 0 1 19 12.9'/><path d='M12 20h.01'/></svg>";
        boolean offline = noNetwork || !internetReachable;
        String title = offline ? "인터넷에 연결되어 있지 않아요" : "페이지를 불러오지 못했어요";
        String message = offline
                ? "와이파이 연결을 확인해 주세요.<br>연결이 돌아오면 자동으로 다시 불러와요."
                : "연결이 느리거나 사이트가 응답하지 않아요.<br>잠시 후 자동으로 다시 시도해요.";
        String host = SiteAccessPolicy.hostOf(failedUrl);
        String html = pageShell(icon, title, message, host == null ? "" : host, failedUrl, "다시 시도");
        tab.webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        if (tab == currentTab) updateLoadingUi();
    }

    // 와이파이 등 네트워크 자체가 있는가 (인터넷이 실제로 되는지는 별개 — 그건 internetReachable로 따로 본다).
    private boolean hasNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = cm != null ? cm.getNetworkCapabilities(cm.getActiveNetwork()) : null;
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true; // 알 수 없으면 있는 것으로 보고 시도해 본다
        }
    }

    // 로딩이 멈췄을 때 하얀 화면으로 두지 않는다: 진행이 STALL_TIMEOUT_MS 동안 없고 절반도 못 불러왔다면 오류 화면으로 넘긴다.
    private void armStallTimer(BrowserTab tab) {
        cancelStallTimer(tab);
        tab.stallRunnable = () -> {
            tab.stallRunnable = null;
            if (!tabs.contains(tab) || !tab.loading || tab.progress >= 50 || tab.blocked || tab.showingNetworkError) return;
            String url = tab.url;
            if (url == null || url.isEmpty() || BrowserTab.isInternalPageUrl(url)) return;
            Log.w(TAG, "⏱️ 로딩 멈춤 — 오류 화면으로 전환: " + SiteAccessPolicy.hostOf(url));
            tab.webView.stopLoading();
            if (internetReachable) { internetReachable = false; updateNetworkStatusIcon(); }
            showNetworkErrorPage(tab, url);
        };
        stallHandler.postDelayed(tab.stallRunnable, STALL_TIMEOUT_MS);
    }

    private void cancelStallTimer(BrowserTab tab) {
        if (tab.stallRunnable != null) {
            stallHandler.removeCallbacks(tab.stallRunnable);
            tab.stallRunnable = null;
        }
    }

    // 오류 화면이 떠 있는 탭을 다시 불러온다(연결이 돌아왔을 때, 그리고 주기적으로).
    private void retryNetworkErrorTabs() {
        if (!hasNetwork()) return;
        for (BrowserTab tab : new ArrayList<>(tabs)) {
            if (tab.showingNetworkError && !tab.loading) reloadTab(tab);
        }
    }

    // 허용 사이트 목록을 서버에서 새로 받는다(실패하면 지금 목록 유지).
    private void refreshAllowedSites() {
        lastSitesSyncAt = System.currentTimeMillis();
        TabletSitesSync.refreshAsync(this, sitePolicy);
    }

    // ---------------------------------------------------------------------------------------------
    // 🌐 탭 웹뷰 설정
    // ---------------------------------------------------------------------------------------------

    private void configureWebView(BrowserTab tab) {
        WebView webView = tab.webView;

        WebSettings webSettings = webView.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setUseWideViewPort(true);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setJavaScriptCanOpenWindowsAutomatically(true);
        webSettings.setDatabaseEnabled(true);
        webSettings.setCacheMode(WebSettings.LOAD_DEFAULT);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webSettings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        // 🍪 쿠키 허용 설정 (로그인 세션 유지)
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(webView, true);
        }

        // 구글이 "; wv" 토큰으로 임베디드 웹뷰를 감지해 reCAPTCHA/로그인 등을 차단하므로
        // 커스텀 문자열은 덧붙이지 않고 표준 크롬 브라우저처럼 보이도록 wv 토큰만 제거한다.
        String defaultUserAgent = webSettings.getUserAgentString();
        webSettings.setUserAgentString(defaultUserAgent.replace("; wv", ""));

        webView.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (tab == currentTab && swipeRefreshLayout != null) swipeRefreshLayout.setEnabled(scrollY == 0);
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                Log.d(TAG, "[WebConsole] " + consoleMessage.message());
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                tab.progress = newProgress;
                // 진행이 계속되는 동안에는 멈춤 판정을 미룬다.
                if (newProgress < 100 && tab.loading) armStallTimer(tab);
                if (tab == currentTab) updateLoadingUi();
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                if (title == null || title.trim().isEmpty() || BrowserTab.isInternalPageUrl(title)) return;
                tab.title = title.trim();
                updateTabTitle(tab);
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                String host = SiteAccessPolicy.hostOf(url);

                // iframe 등 프레임 안의 이동: 허용된 사이트면 그대로 두고, 아니면 막는다.
                if (!request.isForMainFrame()) {
                    if (host != null) return !sitePolicy.isAllowed(url);
                    String scheme = request.getUrl().getScheme();
                    return !("about".equals(scheme) || "blob".equals(scheme) || "data".equals(scheme));
                }

                // 🔒 http/https가 아닌 모든 링크(intent:, tel:, file: 등)와 시스템 설정 진입은 막는다.
                if (host == null) {
                    if (url.startsWith("intent:") && url.contains("com.android.settings")) {
                        Toast.makeText(MainActivity.this, "🔒 시스템 설정 진입이 제한되어 있습니다.", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(MainActivity.this, "보안 정책상 허용되지 않은 링크입니다.", Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }

                if (url.contains("swgwanggyo.u2math.co.kr/Main/Iu2mfc")) {
                    navigate(tab, "https://swgwanggyo.u2math.co.kr/Mypage/MyMenu/");
                    return true;
                }

                // 앱 설치 파일은 우리 사이트가 내려주는 것만 받는다.
                if (url.toLowerCase().contains(".apk")) {
                    if (SiteAccessPolicy.isCoreSite(url)) {
                        downloadApkFile(url);
                    } else {
                        Toast.makeText(MainActivity.this, "보안 정책상 허용되지 않은 파일입니다.", Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }

                // 오류 화면의 "다시 시도" 버튼으로 온 이동이면, 또 실패했을 때 알려 주려고 표시해 둔다.
                if (tab.showingNetworkError) tab.retrying = true;
                navigate(tab, url);
                return true;
            }

            // 🔒 잘못된(자체서명/만료/호스트 불일치) 인증서는 무조건 거부한다.
            // proceed()로 무시하면 같은 네트워크의 공격자가 중간자 공격으로
            // 모든 HTTPS 트래픽을 가로챌 수 있게 되므로 절대 허용하지 않는다.
            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                Log.e(TAG, "SSL 인증서 오류로 접속 차단: " + error);
                Toast.makeText(MainActivity.this, "🔒 안전하지 않은 연결이라 접속을 차단했습니다.", Toast.LENGTH_SHORT).show();
                handler.cancel();
            }

            // 🩹 WebView 렌더러 프로세스가 (메모리 부족 등으로) 따로 죽는 경우 —
            // 일반 크래시 핸들러로는 못 잡기 때문에 화면이 그대로 멈춰버릴 수 있다.
            // 죽은 렌더러가 붙어있던 WebView는 재사용이 안 되므로 앱 자체를 재시작한다.
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                lastRendererCrashAt = System.currentTimeMillis();
                Log.e(TAG, "🚨 WebView 렌더러 프로세스 종료 감지(crashed=" + detail.didCrash() + ") — 앱을 재시작합니다.");
                if (view != null) view.destroy();
                restartApp();
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);

                if (swipeRefreshLayout != null && swipeRefreshLayout.isRefreshing()) {
                    swipeRefreshLayout.setRefreshing(false);
                }

                if (request.isForMainFrame()) {
                    Log.w(TAG, "⚠️ 네트워크 끊김 감지: " + error.getDescription());
                    cancelStallTimer(tab);
                    int code = error.getErrorCode();
                    boolean connectivity = code == WebViewClient.ERROR_HOST_LOOKUP || code == WebViewClient.ERROR_CONNECT
                            || code == WebViewClient.ERROR_TIMEOUT || code == WebViewClient.ERROR_IO;
                    if (connectivity && internetReachable) { internetReachable = false; updateNetworkStatusIcon(); }

                    String failedUrl = request.getUrl() != null ? request.getUrl().toString() : START_URL;

                    // 🩹 화면에 이미 같은 페이지가 떠 있던 상태에서 잠깐 끊긴 거라면, 화면 전체를
                    // 에러 페이지로 덮어써서 지우는 대신 작은 안내만 띄운다 — 재연결되면
                    // registerNetworkCallback()의 onAvailable()이 알아서 새로고침해준다.
                    if (tab.loadedOnce && !tab.showingNetworkError && failedUrl.equals(view.getUrl())) {
                        Toast.makeText(MainActivity.this, "📶 인터넷 연결이 끊겼습니다. 재연결되면 자동으로 새로고침됩니다.", Toast.LENGTH_LONG).show();
                        return;
                    }
                    showNetworkErrorPage(tab, failedUrl);
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                tab.loading = true;
                tab.progress = 0;
                if (!BrowserTab.isInternalPageUrl(url)) {
                    armStallTimer(tab);
                    // 🔒 뒤로가기 기록, 서버 리다이렉트 등 어떤 경로로 왔든 허용 목록 밖이면 여기서도 막는다.
                    if (!sitePolicy.isAllowed(url)) {
                        view.stopLoading();
                        showBlockedPage(tab, url, false);
                        return;
                    }
                    tab.onUrlChanged(url);
                    if (!SiteAccessPolicy.isCoreSite(url)) view.removeJavascriptInterface("AndroidApp");
                }
                if (tab == currentTab) {
                    updateAddressBar();
                    updateNavButtons();
                    updateLoadingUi();
                }
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                tab.onUrlChanged(url);
                if (tab == currentTab) {
                    updateAddressBar();
                    updateNavButtons();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);

                cancelStallTimer(tab);
                tab.loading = false;
                tab.progress = 100;
                if (swipeRefreshLayout != null && swipeRefreshLayout.isRefreshing()) {
                    swipeRefreshLayout.setRefreshing(false);
                }

                // 직접 그린 안내 화면(차단/네트워크 오류)은 내용이 로드된 것으로 치지 않는다.
                if (!BrowserTab.isInternalPageUrl(url)) {
                    tab.showingNetworkError = false;
                    tab.retrying = false;
                    tab.loadedOnce = true;
                    if (!internetReachable) { internetReachable = true; updateNetworkStatusIcon(); }
                }
                if (tab == currentTab) {
                    updateNavButtons();
                    updateLoadingUi();
                }

                if (BrowserTab.isInternalPageUrl(url)) return;

                injectHeartbeatBridge(view);
                injectScrollBridge(view);

                if (url.contains("swgwanggyo.u2math.co.kr/Main/Iu2mfc")) {
                    navigate(tab, "https://swgwanggyo.u2math.co.kr/Mypage/MyMenu/");
                    return;
                }

                // 🍪 쿠키 플러시 (세션 동기화 유지)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    CookieManager.getInstance().flush();
                }

                // 🔑 계정 주입 및 자동 로그인 실행 — 주소 글자가 아니라 "호스트"가 유투엠/매쓰플랫일 때만.
                boolean isAlreadyLoggedInPage = url.contains("Mypage") || url.contains("MyMenu") || url.contains("mypage");

                if (SiteAccessPolicy.isU2mSite(url) && !isAlreadyLoggedInPage && !savedU2mId.isEmpty() && !savedPhone.isEmpty()) {
                    injectOriginalU2MCode(view, savedU2mId, savedPhone);
                } else if (SiteAccessPolicy.isMathflatSite(url) && !url.contains("/student/")) {
                    if (!savedStudentPhone.isEmpty() && !savedMathflatPw.isEmpty()) {
                        injectMathflatCode(view, savedStudentPhone, savedMathflatPw);
                    }
                }

                // 🎧 동영상 재생 시 이어폰 착용 여부 감지 스크립트 오버라이드 (모든 사이트 공통: KpGuard)
                String earphoneJs = "javascript:(function() {" +
                        "    var videos = document.getElementsByTagName('video');" +
                        "    for (var i = 0; i < videos.length; i++) {" +
                        "        videos[i].addEventListener('play', function(e) {" +
                        "            if (window.KpGuard && !window.KpGuard.isEarphonesPlugged()) {" +
                        "                this.pause();" +
                        "                window.KpGuard.checkEarphonesBeforeVideo();" +
                        "            }" +
                        "        });" +
                        "    }" +
                        "})()";
                view.evaluateJavascript(earphoneJs, null);
            }
        });

        // 모든 사이트에 열리는 건 이어폰 확인용 최소 브릿지뿐이다. 앱 연동 브릿지(AndroidApp)는
        // 이동할 때마다 우리 사이트에서만 붙는다(applyBridgePolicy).
        webView.addJavascriptInterface(kpGuard, "KpGuard");
    }

    // ---------------------------------------------------------------------------------------------
    // 📌 [신규 추가] 포커스 변경 및 화면 상태 제어 (앱 고정 & 상단바 끌어내림 차단)
    // ---------------------------------------------------------------------------------------------

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // 사용자가 상단바를 쓸어내려 포커스가 이탈되었다가 돌아올 때 상단바 즉시 강제 숨김
            hideSystemUI();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (getWindow() != null && getWindow().getDecorView() != null) {
            getWindow().getDecorView().post(() -> hideSystemUI());
        }

        // 🔒 [추가] 앱 고정 모드(Lock Task) 자동 요청
        requestAppPinning();

        // 화면이 다시 켜졌을 때 허용 사이트 목록이 오래됐으면 바로 새로 받는다.
        if (System.currentTimeMillis() - lastSitesSyncAt > SITES_RESUME_REFRESH_MS) refreshAllowedSites();

        if (isPendingScreenOffLogout) {
            isPendingScreenOffLogout = false;
            executeSessionClear();
            // 화면이 꺼졌다 켜지면 이전 학생의 탭이 남지 않도록 전부 닫고 시작 페이지부터 다시 연다.
            resetToStartTab();
        }
    }

    // 🔒 [추가] 앱 고정(App Pinning) 요청 메서드
    private void requestAppPinning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am != null) {
                int lockTaskMode = am.getLockTaskModeState();
                if (lockTaskMode == ActivityManager.LOCK_TASK_MODE_NONE) {
                    startLockTask();
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "앱 고정 요청 실패: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 🛠️ 브로드캐스트 리시버 및 네트워킹 제어부
    // ---------------------------------------------------------------------------------------------

    private void registerSystemReceivers() {
        screenOffReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    Log.d(TAG, "🎯 [보안] 태블릿 화면 꺼짐 감지 -> 데이터 삭제 및 로그아웃 대기 플래그 세팅");
                    executeSessionClear();
                    isPendingScreenOffLogout = true;
                }
            }
        };

        headsetPlugReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_HEADSET_PLUG.equals(intent.getAction())) {
                    int state = intent.getIntExtra("state", -1);
                    if (state == 1) {
                        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                        if (am != null) {
                            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                            int targetVol = (int) (maxVol * 0.4);
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0);
                            Toast.makeText(MainActivity.this, "🎧 이어폰 연결됨: 볼륨이 적정 높이(40%)로 설정되었습니다.", Toast.LENGTH_SHORT).show();
                        }
                    }
                }
            }
        };

        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                    int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                    int batteryPct = (int) ((level / (float) scale) * 100);

                    int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                    boolean isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

                    applyBatteryUi(batteryPct, isCharging);

                    if (batteryPct <= 15 && !isCharging && !isLowBatteryWarned) {
                        isLowBatteryWarned = true;
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("🔋 배터리 부족 경고")
                                .setMessage("현재 배터리가 " + batteryPct + "% 남았습니다.\n원활한 수업 진행을 위해 충전기를 연결해 주세요.")
                                .setPositiveButton("확인", null)
                                .show();
                    } else if (batteryPct > 20) {
                        isLowBatteryWarned = false;
                    }
                }
            }
        };

        downloadCompleteReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                    Toast.makeText(context, "📦 업데이트 파일 다운로드 완료! 설치를 진행합니다.", Toast.LENGTH_LONG).show();
                    promptInstallApk();
                }
            }
        };

        IntentFilter screenOffFilter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        IntentFilter headsetFilter = new IntentFilter(Intent.ACTION_HEADSET_PLUG);
        IntentFilter batteryFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        IntentFilter downloadFilter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);

        ContextCompat.registerReceiver(this, screenOffReceiver, screenOffFilter, ContextCompat.RECEIVER_EXPORTED);
        ContextCompat.registerReceiver(this, headsetPlugReceiver, headsetFilter, ContextCompat.RECEIVER_EXPORTED);
        ContextCompat.registerReceiver(this, batteryReceiver, batteryFilter, ContextCompat.RECEIVER_EXPORTED);
        ContextCompat.registerReceiver(this, downloadCompleteReceiver, downloadFilter, ContextCompat.RECEIVER_EXPORTED);
    }

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();

                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        runOnUiThread(() -> {
                            updateNetworkStatusIcon();
                            boolean reloaded = false;
                            for (BrowserTab tab : new ArrayList<>(tabs)) {
                                if (tab.showingNetworkError) {
                                    reloadTab(tab);
                                    reloaded = true;
                                }
                            }
                            if (reloaded) {
                                Toast.makeText(MainActivity.this, "📶 인터넷이 재연결되었습니다. 페이지를 새로고칩니다.", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }

                    @Override
                    public void onLost(Network network) {
                        runOnUiThread(MainActivity.this::updateNetworkStatusIcon);
                    }

                    // 같은 와이파이에 붙어 있다가 인터넷이 다시 되기 시작한 경우(공유기 복구 등)에는 onAvailable이 안 오므로 여기서 잡는다.
                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        runOnUiThread(() -> {
                            updateNetworkStatusIcon();
                            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) retryNetworkErrorTabs();
                        });
                    }
                };
                cm.registerNetworkCallback(request, networkCallback);
            }
        } catch (Exception e) {
            Log.e(TAG, "네트워크 모니터링 등록 실패: " + e.getMessage());
        }
    }

    // 🐶 워치독 하트비트 — 페이지의 JS 실행이 살아있다는 걸 30초마다 네이티브에 알린다.
    // 이 신호가 WATCHDOG_TIMEOUT_MS 이상 끊기면 페이지가 먹통이 된 것으로 보고 자동 새로고침한다.
    private void injectHeartbeatBridge(WebView view) {
        if (view == null) return;
        String js = "(function(){" +
                "if(window.__kpHeartbeatInstalled)return;" +
                "window.__kpHeartbeatInstalled=true;" +
                "function beat(){window.AndroidApp&&window.AndroidApp.reportHeartbeat&&window.AndroidApp.reportHeartbeat();}" +
                "beat();" +
                "setInterval(beat,30000);" +
                "})();";
        view.evaluateJavascript(js, null);
    }

    // 🔄 페이지 안의 내부 스크롤 div(랭킹/시간표 패널 등)까지 감안한 당겨서 새로고침 제어.
    // WebView 자체(document)는 스크롤이 안 되고 내부 div가 overflow-y로 스크롤되는
    // 화면에서는 canScrollVertically(-1)/getScrollY()가 항상 0을 가리켜서, 내부 스크롤이
    // 맨 위가 아닌데도 새로고침이 발동한다. capture 단계로 모든 하위 요소의 'scroll'
    // 이벤트를 잡아 실제로 스크롤된 요소의 scrollTop을 네이티브로 그대로 전달한다.
    private void injectScrollBridge(WebView view) {
        if (view == null) return;
        String js = "(function(){" +
                "if(window.__kpScrollBridgeInstalled)return;" +
                "window.__kpScrollBridgeInstalled=true;" +
                "document.addEventListener('scroll',function(e){" +
                "var el=(e.target===document)?document.scrollingElement:e.target;" +
                "if(el&&window.AndroidApp&&window.AndroidApp.reportScrollTop){" +
                "window.AndroidApp.reportScrollTop(el.scrollTop<=0);" +
                "}" +
                "},true);" +
                "})();";
        view.evaluateJavascript(js, null);
    }

    // 📶 상단 상태 바의 네트워크 아이콘을 현재 연결 상태로 갱신. Wi-Fi로 붙어있을 때는
    // 연결/끊김 2단계 대신 실제 신호 세기(0~4단계) 막대로 보여줘서, "왜 느린지"를
    // 다이얼로그를 열어보지 않아도 한눈에 알 수 있게 한다.
    private void updateNetworkStatusIcon() {
        if (ivNetworkStatus == null) return;
        boolean hasInternet = false;
        boolean isWifi = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities capabilities = cm != null ? cm.getNetworkCapabilities(cm.getActiveNetwork()) : null;
            hasInternet = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            isWifi = capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            Log.e(TAG, "네트워크 상태 확인 실패: " + e.getMessage());
        }

        if (!hasInternet || !internetReachable) {
            ivNetworkStatus.setImageResource(R.drawable.ic_network_disconnected);
            return;
        }

        if (isWifi) {
            ivNetworkStatus.setImageResource(getWifiSignalIcon());
        } else {
            ivNetworkStatus.setImageResource(R.drawable.ic_network_connected);
        }
    }

    // 📶 현재 Wi-Fi RSSI를 0~4단계로 환산해 그에 맞는 신호 막대 아이콘을 고른다.
    private int getWifiSignalIcon() {
        try {
            android.net.wifi.WifiManager wifiManager =
                    (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            android.net.wifi.WifiInfo wifiInfo = wifiManager != null ? wifiManager.getConnectionInfo() : null;
            if (wifiInfo == null) return R.drawable.ic_network_connected;

            int level = android.net.wifi.WifiManager.calculateSignalLevel(wifiInfo.getRssi(), 5); // 0~4
            switch (level) {
                case 0: return R.drawable.ic_wifi_signal_0;
                case 1: return R.drawable.ic_wifi_signal_1;
                case 2: return R.drawable.ic_wifi_signal_2;
                case 3: return R.drawable.ic_wifi_signal_3;
                default: return R.drawable.ic_network_connected; // 4단계(최대) = 기존 풀 신호 아이콘
            }
        } catch (Exception e) {
            return R.drawable.ic_network_connected;
        }
    }

    // 📶 시스템 설정으로 못 나가는 화면 고정 상태를 위한 대체 화면 — 네트워크 상태를
    // 직접 조회해서 앱 안 다이얼로그로 보여준다.
    private void showNetworkInfoDialog() {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network activeNetwork = cm != null ? cm.getActiveNetwork() : null;
            NetworkCapabilities capabilities = cm != null && activeNetwork != null ? cm.getNetworkCapabilities(activeNetwork) : null;

            boolean hasInternet = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            boolean validated = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            sb.append("연결 상태: ").append(hasInternet ? (validated ? "정상 연결됨" : "연결됨 (인터넷 확인 안 됨)") : "연결 안 됨").append("\n");

            String type = "알 수 없음";
            if (capabilities != null) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = "Wi-Fi";
                else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = "모바일 데이터";
                else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = "이더넷";
            } else {
                type = "없음";
            }
            sb.append("연결 종류: ").append(type).append("\n");

            android.net.LinkProperties linkProperties = cm != null && activeNetwork != null ? cm.getLinkProperties(activeNetwork) : null;
            if (linkProperties != null && !linkProperties.getLinkAddresses().isEmpty()) {
                sb.append("IP 주소: ").append(linkProperties.getLinkAddresses().get(0).getAddress().getHostAddress()).append("\n");
            }

            if ("Wi-Fi".equals(type)) {
                android.net.wifi.WifiManager wifiManager =
                        (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wifiManager != null) {
                    android.net.wifi.WifiInfo wifiInfo = wifiManager.getConnectionInfo();
                    if (wifiInfo != null) {
                        String ssid = wifiInfo.getSSID();
                        if (ssid != null && !ssid.equals("<unknown ssid>")) {
                            sb.append("SSID: ").append(ssid.replace("\"", "")).append("\n");
                        }
                        int level = android.net.wifi.WifiManager.calculateSignalLevel(wifiInfo.getRssi(), 5);
                        sb.append("신호 세기: ").append(level).append("/4 (").append(wifiInfo.getRssi()).append(" dBm)\n");
                        sb.append("속도: ").append(wifiInfo.getLinkSpeed()).append(" Mbps");
                    }
                }
            }
        } catch (Exception e) {
            sb.append("네트워크 정보를 가져오는 중 오류가 발생했습니다: ").append(e.getMessage());
        }

        new AlertDialog.Builder(this)
                .setTitle("📶 네트워크 상태")
                .setMessage(sb.toString().trim())
                .setPositiveButton("Wi-Fi 재연결", (dialog, which) -> reconnectWifi())
                .setNegativeButton("닫기", null)
                .show();
    }

    // 📶 상단 바 네트워크 버튼의 핵심 기능 — 화면 고정 모드에서는 설정 앱으로 나가서
    // Wi-Fi를 끄고 켜거나 다시 잡아줄 방법이 없으므로, 이미 등록된 네트워크로
    // 시스템이 알아서 다시 붙도록 직접 재연결을 요청한다.
    private void reconnectWifi() {
        try {
            android.net.wifi.WifiManager wifiManager =
                    (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiManager == null) {
                Toast.makeText(this, "Wi-Fi를 제어할 수 없는 기기입니다.", Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(this, "📶 Wi-Fi 재연결을 시도합니다...", Toast.LENGTH_SHORT).show();
            wifiManager.disconnect();
            wifiManager.reconnect();
        } catch (Exception e) {
            Log.e(TAG, "Wi-Fi 재연결 실패: " + e.getMessage());
            Toast.makeText(this, "Wi-Fi 재연결에 실패했습니다.", Toast.LENGTH_SHORT).show();
        }
    }

    // 🔵 블루투스도 네트워크와 같은 이유로 시스템 설정 대신 앱 안에서 상태를 보여준다.
    private void showBluetoothDialog() {
        StringBuilder sb = new StringBuilder();
        sb.append("⚠️ 블루투스는 선생님의 허락을 받고 사용해주세요.\n\n");
        try {
            android.bluetooth.BluetoothManager bluetoothManager =
                    (android.bluetooth.BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            android.bluetooth.BluetoothAdapter adapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;

            if (adapter == null) {
                sb.append("이 기기는 블루투스를 지원하지 않습니다.");
            } else if (!adapter.isEnabled()) {
                sb.append("블루투스가 꺼져 있습니다.");
            } else {
                sb.append("블루투스: 켜짐\n\n페어링된 기기:");
                try {
                    java.util.Set<android.bluetooth.BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded == null || bonded.isEmpty()) {
                        sb.append("\n(없음)");
                    } else {
                        for (android.bluetooth.BluetoothDevice device : bonded) {
                            sb.append("\n• ").append(device.getName());
                        }
                    }
                } catch (SecurityException se) {
                    sb.append("\n(권한이 없어 목록을 볼 수 없습니다)");
                }
            }
        } catch (Exception e) {
            sb.append("블루투스 정보를 가져오는 중 오류가 발생했습니다: ").append(e.getMessage());
        }

        new AlertDialog.Builder(this)
                .setTitle("🔵 블루투스 상태")
                .setMessage(sb.toString().trim())
                .setPositiveButton("확인", null)
                .show();
    }

    // 🩺 관리자 창의 "진단 정보 보기" — 태블릿까지 직접 가지 않고도 원격으로 물어봐서
    // 확인할 수 있게, 문제 파악에 필요한 값들을 한 화면에 모아 보여준다.
    private void showDiagnosticsDialog() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("Android 버전: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");

            android.content.pm.PackageInfo webViewPackage = WebView.getCurrentWebViewPackage();
            sb.append("WebView 버전: ").append(webViewPackage != null ? webViewPackage.versionName : "확인 불가").append("\n");

            android.os.StatFs statFs = new android.os.StatFs(Environment.getDataDirectory().getPath());
            long freeMb = (statFs.getAvailableBlocksLong() * statFs.getBlockSizeLong()) / (1024 * 1024);
            sb.append("저장공간 여유: ").append(freeMb).append(" MB\n");

            long secondsSinceHeartbeat = (System.currentTimeMillis() - lastHeartbeatAt) / 1000;
            sb.append("마지막 페이지 응답: ").append(secondsSinceHeartbeat).append("초 전\n");

            if (lastRendererCrashAt != null) {
                long minutesAgo = (System.currentTimeMillis() - lastRendererCrashAt) / 60000;
                sb.append("마지막 WebView 크래시: ").append(minutesAgo).append("분 전\n");
            } else {
                sb.append("마지막 WebView 크래시: 없음\n");
            }

            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities capabilities = cm != null ? cm.getNetworkCapabilities(cm.getActiveNetwork()) : null;
            boolean hasInternet = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            sb.append("네트워크: ").append(hasInternet ? "연결됨" : "끊김");
        } catch (Exception e) {
            sb.append("\n(일부 정보를 가져오지 못했습니다: ").append(e.getMessage()).append(")");
        }

        new AlertDialog.Builder(this)
                .setTitle("🩺 진단 정보")
                .setMessage(sb.toString().trim())
                .setPositiveButton("확인", null)
                .show();
    }

    // 🔋 상단 상태 바의 배터리 표시를 현재 잔량으로 초기화
    private void updateBatteryStatusText() {
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent batteryStatus = registerReceiver(null, filter);
            if (batteryStatus != null) {
                int level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
                int batteryPct = (int) ((level / (float) scale) * 100);
                applyBatteryUi(batteryPct, isCharging);
            }
        } catch (Exception e) {
            Log.e(TAG, "배터리 상태 초기화 실패: " + e.getMessage());
        }
    }

    // 🔋 배터리 아이콘/퍼센트 텍스트를 함께 갱신 (충전 중이면 번개 아이콘으로 전환)
    private void applyBatteryUi(int batteryPct, boolean isCharging) {
        if (tvBattery != null) {
            tvBattery.setText(batteryPct + "%");
        }
        if (ivBattery != null) {
            ivBattery.setImageResource(isCharging ? R.drawable.ic_battery_charging : R.drawable.ic_battery);
        }
    }

    // 🚨 크래시/워치독/렌더러 프로세스 종료 등에서 공통으로 쓰는 자동 재시작.
    private void restartApp() {
        Intent intent = new Intent(MainActivity.this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
        Process.killProcess(Process.myPid());
        System.exit(10);
    }

    // ⛔ 상단 상태 바 종료 버튼 — 관리자 비밀번호 확인 후 앱 완전 종료
    // ⛔ 앱 고정(Lock Task) 상태를 해제하고 앱을 완전히 종료
    private void quitApp() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE) {
                stopLockTask();
            }
        } catch (Exception e) {
            Log.e(TAG, "앱 고정 해제 실패: " + e.getMessage());
        }

        // 🏠 우리 앱이 기본 홈(런처)으로 지정돼 있으면, 그냥 종료해도 시스템이
        // "홈 화면이 항상 떠 있어야 한다"는 규칙 때문에 즉시 우리 앱을 다시 띄워버린다.
        // "항상 이 앱으로" 선택을 초기화하고, 태블릿에 설치된 다른 실제 런처가 있으면
        // 그 화면을 직접 띄운 뒤에 우리 앱을 종료해야 진짜 바탕화면으로 빠져나갈 수 있다.
        try {
            PackageManager pm = getPackageManager();
            pm.clearPackagePreferredActivities(getPackageName());

            Intent homeIntent = new Intent(Intent.ACTION_MAIN);
            homeIntent.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> resolveInfos = pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
            for (ResolveInfo info : resolveInfos) {
                String pkg = info.activityInfo.packageName;
                if (pkg != null && !pkg.equals(getPackageName())) {
                    homeIntent.setClassName(pkg, info.activityInfo.name);
                    homeIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(homeIntent);
                    break;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "다른 런처로 전환 실패: " + e.getMessage());
        }

        finishAffinity();
        System.exit(0);
    }

    // ---------------------------------------------------------------------------------------------
    // 📱 앱 버전 및 APK 자동 설치 보조
    // ---------------------------------------------------------------------------------------------

    private String getAppVersionName() {
        try {
            PackageInfo pInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pInfo.versionName;
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private void promptInstallApk() {
        try {
            File apkFile = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "kst.apk");
            if (apkFile.exists()) {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                Uri apkUri;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    apkUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apkFile);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } else {
                    apkUri = Uri.fromFile(apkFile);
                }
                intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }
        } catch (Exception e) {
            Log.e(TAG, "APK 설치 인텐트 실행 실패: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 📷 QR 코드 스캔
    // ---------------------------------------------------------------------------------------------

    private void launchQrScanner() {
        ScanOptions options = new ScanOptions();
        options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        options.setPrompt("QR 코드를 스캔해 주세요");
        options.setBeepEnabled(true);
        options.setOrientationLocked(true);
        // 태블릿을 화면이 보이는 방향(사용자 쪽)으로 거치해두고 쓰는 경우가 많아, 뒤집지
        // 않고 바로 스캔할 수 있도록 후면 대신 전면(셀카) 카메라를 강제로 사용한다.
        options.setCameraId(1); // 0 = 후면, 1 = 전면
        qrScanLauncher.launch(options);
    }

    // 🔮 지금은 스캔 결과를 웹 페이지로 그대로 전달해주기만 한다 — QR을 찍었을 때 실제로
    // 무엇을 보여줄지(이벤트, 쿠폰, 특정 페이지 이동 등)는 아직 정해지지 않았으므로,
    // index.html 쪽에서 window.onKstQrScanned(content)를 구현하면 그 내용으로 원하는
    // 동작을 나중에 자유롭게 확장할 수 있도록 훅만 걸어둔다.
    private void onQrCodeScanned(String content) {
        Log.d(TAG, "QR 스캔 결과: " + content);

        // 🔑 관리자 종료 코드 QR — 비밀번호 입력 없이 이 QR을 스캔하면 바로 앱을 종료한다.
        if (sha256(content).equals(QR_ADMIN_EXIT_CODE_HASH)) {
            quitApp();
            return;
        }

        // 스캔 결과는 우리 사이트를 보고 있을 때만 페이지로 넘긴다 (다른 사이트에는 전달하지 않는다).
        BrowserTab tab = currentTab;
        if (tab != null && SiteAccessPolicy.isCoreSite(tab.url)) {
            String js = "window.onKstQrScanned && window.onKstQrScanned(" + toJsStringLiteral(content) + ");";
            tab.webView.evaluateJavascript(js, null);
        }
        Toast.makeText(this, "QR 스캔 완료", Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------------------------------------
    // ⚙️ 관리자 모드 비밀번호 다이얼로그
    // ---------------------------------------------------------------------------------------------

    private void showAdminPasswordDialog() {
        try {
            View dialogView = getLayoutInflater().inflate(R.layout.dialog_admin, null);
            AlertDialog dialog = new AlertDialog.Builder(this).setView(dialogView).setCancelable(true).create();
            if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

            EditText etPassword = dialogView.findViewById(R.id.et_password);
            Button btnExit = dialogView.findViewById(R.id.btn_exit);
            TextView btnCancel = dialogView.findViewById(R.id.btn_cancel);
            TextView tvCurrentVersion = dialogView.findViewById(R.id.tv_current_version);
            TextView tvUpdateStatus = dialogView.findViewById(R.id.tv_update_status);
            Button btnUpdate = dialogView.findViewById(R.id.btn_update);
            TextView tvBatteryInfo = dialogView.findViewById(R.id.tv_battery_info);
            TextView tvEarphoneInfo = dialogView.findViewById(R.id.tv_earphone_info);
            TextView btnDiagnostics = dialogView.findViewById(R.id.btn_diagnostics);

            tvCurrentVersion.setText("v" + getAppVersionName());
            tvBatteryInfo.setText(getBatteryLevel() + "%");
            tvEarphoneInfo.setText(isEarphonesPlugged() ? "연결됨" : "미연결");

            btnExit.setOnClickListener(v -> {
                if (isAdminPasswordCorrect(etPassword.getText().toString())) {
                    dialog.dismiss();
                    quitApp();
                } else {
                    Toast.makeText(this, "비밀번호가 올바르지 않습니다.", Toast.LENGTH_SHORT).show();
                }
            });

            btnCancel.setOnClickListener(v -> dialog.dismiss());
            if (btnDiagnostics != null) {
                btnDiagnostics.setOnClickListener(v -> showDiagnosticsDialog());
            }

            checkForAppUpdate(tvUpdateStatus, btnUpdate);

            dialog.show();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // 🆕 u2mkst/app의 최신 GitHub Release와 현재 앱 버전을 비교해 업데이트 여부를 표시.
    // 다르면 "업데이트" 버튼을 노출하고, 누르면 바로 최신 apk 다운로드를 시작한다.
    private void checkForAppUpdate(TextView tvUpdateStatus, Button btnUpdate) {
        new Thread(() -> {
            String latestVersion = null;
            try {
                java.net.URL url = new java.net.URL("https://api.github.com/repos/u2mkst/app/releases/latest");
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");

                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) sb.append(line);
                }
                String tagName = new org.json.JSONObject(sb.toString()).optString("tag_name", "");
                if (tagName.startsWith("v")) tagName = tagName.substring(1);
                if (!tagName.isEmpty()) latestVersion = tagName;
            } catch (Exception e) {
                Log.e(TAG, "업데이트 확인 실패: " + e.getMessage());
            }

            final String finalLatest = latestVersion;
            runOnUiThread(() -> {
                if (finalLatest == null) {
                    tvUpdateStatus.setText("확인 실패");
                    return;
                }
                if (finalLatest.equals(getAppVersionName())) {
                    tvUpdateStatus.setText("최신 버전");
                    btnUpdate.setVisibility(View.GONE);
                } else {
                    tvUpdateStatus.setVisibility(View.GONE);
                    btnUpdate.setText("v" + finalLatest + " 업데이트");
                    btnUpdate.setVisibility(View.VISIBLE);
                    btnUpdate.setOnClickListener(v -> {
                        btnUpdate.setEnabled(false);
                        btnUpdate.setText("다운로드 중...");
                        downloadApkFile("https://u2mkst.github.io/home/kst.apk?t=" + System.currentTimeMillis());
                    });
                }
            });
        }).start();
    }

    // ---------------------------------------------------------------------------------------------
    // 유틸리티 및 라이프사이클 메서드
    // ---------------------------------------------------------------------------------------------

    // 🩹 [수정] 예전에는 ACTION_MAIN+CATEGORY_HOME 인텐트를 그냥 startActivity()했는데,
    // 이건 이미 다른 런처가 "항상"으로 지정되어 있으면 그 런처를 조용히 다시 띄워버릴 뿐
    // 선택 다이얼로그 자체가 아예 안 뜬다(네오탭/갤럭시에서 버튼을 눌러도 반응이 없던 원인).
    // Settings.ACTION_HOME_SETTINGS는 제조사와 무관하게 "기본 홈 앱" 설정 화면을 직접 열어서
    // 이미 "항상"이 걸려있어도 사용자가 다시 선택할 수 있게 해준다.
    private void checkAndRequestHomeApp() {
        try {
            Intent probeIntent = new Intent(Intent.ACTION_MAIN);
            probeIntent.addCategory(Intent.CATEGORY_HOME);

            android.content.pm.ResolveInfo resolveInfo = getPackageManager().resolveActivity(probeIntent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            String currentHomePackage = resolveInfo != null ? resolveInfo.activityInfo.packageName : "";

            if (!getPackageName().equals(currentHomePackage)) {
                new AlertDialog.Builder(this)
                        .setTitle("🏠 키오스크 홈 화면 설정")
                        .setMessage("안전한 학습 환경을 위해 이 앱을 태블릿의 '기본 홈 앱'으로 설정해야 합니다.\n\n[설정하기]를 누른 뒤, 목록에서 이 앱을 선택하고 '항상'을 눌러주세요.")
                        .setCancelable(false)
                        .setPositiveButton("설정하기", (dialog, which) -> {
                            // 1순위: RoleManager의 "홈 앱 되기" 전용 시스템 다이얼로그(API 29+) —
                            // 제조사 커스터마이징에 가장 덜 휘둘리는, 이 목적을 위한 표준 API.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                try {
                                    android.app.role.RoleManager roleManager =
                                            (android.app.role.RoleManager) getSystemService(Context.ROLE_SERVICE);
                                    if (roleManager != null && roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME)
                                            && !roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_HOME)) {
                                        homeRoleRequestLauncher.launch(roleManager.createRequestRoleIntent(android.app.role.RoleManager.ROLE_HOME));
                                        return;
                                    }
                                } catch (Exception e) {
                                    Log.e(TAG, "RoleManager 홈 역할 요청 실패: " + e.getMessage());
                                }
                            }
                            // 2순위: 기본 홈 앱 설정 화면.
                            try {
                                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
                            } catch (Exception e) {
                                // 3순위: 일부 제조사 커스텀 롬은 위 화면이 없을 수 있어, 예전 방식으로 대체.
                                try {
                                    startActivity(probeIntent);
                                } catch (Exception e2) {
                                    Toast.makeText(this, "설정 화면을 열 수 없습니다.", Toast.LENGTH_SHORT).show();
                                }
                            }
                        })
                        .show();
            }
        } catch (Exception e) {
            Log.e(TAG, "홈 앱 상태 확인 실패: " + e.getMessage());
        }
    }

    private void downloadApkFile(String url) {
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setMimeType("application/vnd.android.package-archive");
            request.setDescription("K&P 수학입시학원 키오스크 설치 파일 다운로드 중...");
            request.setTitle("kst.apk");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "kst.apk");

            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(request);
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "📥 APK 다운로드를 시작합니다.\n다운로드가 끝나면 설치 창이 자동으로 나타납니다.", Toast.LENGTH_LONG).show());
            }
        } catch (Exception e) {
            Log.e(TAG, "APK 다운로드 빌더 오류: " + e.getMessage());
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "❌ 다운로드 실패: " + e.getMessage(), Toast.LENGTH_SHORT).show());
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        Toast.makeText(this, "보안 규정상 캡처 및 화면 녹화를 할 수 없습니다.", Toast.LENGTH_SHORT).show();
    }

    private void showEmergencyDiagnosticScreen(Exception e) {
        try {
            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(LinearLayout.VERTICAL);
            layout.setBackgroundColor(Color.parseColor("#121212"));
            layout.setPadding(50, 80, 50, 50);

            TextView title = new TextView(this);
            title.setText("Error Code");
            title.setTextColor(Color.RED);
            title.setTextSize(22);
            title.setPadding(0, 0, 0, 40);
            layout.addView(title);

            TextView subtitle = new TextView(this);
            subtitle.setText("관리자에게 아래 에러코드를 알려주세요:");
            subtitle.setTextColor(Color.WHITE);
            subtitle.setTextSize(14);
            subtitle.setPadding(0, 0, 0, 40);
            layout.addView(subtitle);

            ScrollView scrollView = new ScrollView(this);
            TextView errorText = new TextView(this);
            errorText.setText(Log.getStackTraceString(e));
            errorText.setTextColor(Color.YELLOW);
            errorText.setTextSize(13);
            scrollView.addView(errorText);

            layout.addView(scrollView);
            setContentView(layout);
        } catch (Exception fatal) {
            fatal.printStackTrace();
        }
    }

    private void executeSessionClear() {
        savedU2mId = ""; savedPhone = ""; savedMathflatPw = ""; savedStudentPhone = "";
        try {
            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.removeAllCookies(value -> { if (value) cookieManager.flush(); });

            WebStorage.getInstance().deleteAllData();

            runOnUiThread(() -> {
                for (BrowserTab tab : tabs) {
                    tab.webView.clearCache(true);
                    tab.webView.clearFormData();
                    tab.webView.clearHistory();
                    tab.webView.evaluateJavascript("window.localStorage.clear(); window.sessionStorage.clear();", null);
                }
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // 🔒 JS 문자열 리터럴에 값을 끼워 넣기 전, 따옴표/역슬래시 등을 이스케이프한다.
    // (org.json.JSONObject.quote()는 앞뒤 큰따옴표까지 포함한 안전한 JS 문자열을 만들어준다.)
    private static String toJsStringLiteral(String value) {
        return org.json.JSONObject.quote(value == null ? "" : value);
    }

    // 🔑 유투엠(U2M) 자동 로그인 JS 코드 주입
    private void injectOriginalU2MCode(WebView view, final String id, final String pw) {
        String jsId = toJsStringLiteral(id);
        String jsPw = toJsStringLiteral(pw);
        String jsCode = "javascript:(function() {" +
                "    var idInput = document.getElementById('input_01') || document.querySelector('input[name=\"LOGIN_ID\"]');" +
                "    var pwInput = document.getElementById('input_02') || document.querySelector('input[name=\"LOGIN_PWD\"]');" +
                "    var loginBtn = document.querySelector('.login_btn');" +
                "    if (idInput && pwInput && loginBtn && idInput.value === '') {" +
                "        idInput.value = " + jsId + ";" +
                "        pwInput.value = " + jsPw + ";" +
                "        setTimeout(function() { loginBtn.click(); }, 200);" +
                "    }" +
                "})()";
        view.evaluateJavascript(jsCode, null);
    }

    // 🔑 매스플랫(Mathflat) 자동 로그인 JS 코드 주입
    private void injectMathflatCode(WebView view, final String id, final String pw) {
        String jsId = toJsStringLiteral(id);
        String jsPw = toJsStringLiteral(pw);
        String jsCode = "javascript:(function() {" +
                "    var maxAttempts = 40;" +
                "    var attempts = 0;" +
                "    var checkExist = setInterval(function() {" +
                "        var idInput = document.querySelector('input[name=\"id\"]') || document.querySelector('input[type=\"text\"]');" +
                "        var pwInput = document.querySelector('input[name=\"password\"]') || document.querySelector('input[type=\"password\"]');" +
                "        var loginBtn = document.querySelector('button.submit-button') || document.querySelector('button[data-track=\"시작하기\"]') || document.querySelector('button[type=\"submit\"]');" +
                "        if (idInput && pwInput && loginBtn) {" +
                "            clearInterval(checkExist);" +
                "            var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;" +
                "            if (nativeSetter) {" +
                "                nativeSetter.call(idInput, " + jsId + ");" +
                "                idInput.dispatchEvent(new Event('input', { bubbles: true }));" +
                "                nativeSetter.call(pwInput, " + jsPw + ");" +
                "                pwInput.dispatchEvent(new Event('input', { bubbles: true }));" +
                "            } else {" +
                "                idInput.value = " + jsId + ";" +
                "                pwInput.value = " + jsPw + ";" +
                "            }" +
                "            setTimeout(function() { loginBtn.click(); }, 200);" +
                "        }" +
                "        attempts++;" +
                "        if (attempts >= maxAttempts) { clearInterval(checkExist); }" +
                "    }, 150);" +
                "})()";
        view.evaluateJavascript(jsCode, null);
    }

    private void hideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (getWindow() != null) {
                    final WindowInsetsController controller = getWindow().getInsetsController();
                    if (controller != null) {
                        controller.hide(WindowInsets.Type.navigationBars() | WindowInsets.Type.statusBars());
                        controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    }
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                );
            }
        } catch (Exception e) {
            Log.e(TAG, "하단바 제어 우회: " + e.getMessage());
        }
    }

    private boolean isEarphonesPlugged() {
        try {
            AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                return audioManager.isWiredHeadsetOn() || audioManager.isBluetoothA2dpOn();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return false;
    }

    private int getBatteryLevel() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return 100;
    }

    // 🌉 JavaScript 연동 인터페이스
    private class AndroidBridge {
        // 🐶 페이지의 JS가 살아있다는 하트비트 — injectHeartbeatBridge()가 30초마다 호출한다.
        @JavascriptInterface
        public void reportHeartbeat() {
            lastHeartbeatAt = System.currentTimeMillis();
        }

        @JavascriptInterface
        public void loginToU2M(String u2mId, String phone, String mathflatPw) { loginToU2M(u2mId, phone, mathflatPw, ""); }
        @JavascriptInterface
        public void loginToU2M(String u2mId, String phone, String mathflatPw, String studentPhone) {
            savedU2mId = u2mId; savedPhone = phone; savedMathflatPw = mathflatPw; savedStudentPhone = studentPhone;
        }
        @JavascriptInterface
        public void logoutAll() { executeSessionClear(); }

        @JavascriptInterface
        public void reportScrollTop(boolean atTop) {
            runOnUiThread(() -> {
                if (swipeRefreshLayout != null) swipeRefreshLayout.setEnabled(atTop);
            });
        }

        @JavascriptInterface
        public int getBatteryLevel() { return MainActivity.this.getBatteryLevel(); }

        @JavascriptInterface
        public boolean isEarphonesPlugged() { return MainActivity.this.isEarphonesPlugged(); }

        @JavascriptInterface
        public void checkEarphonesBeforeVideo() { showEarphoneRequiredDialog(); }
    }

    // 🎧 모든 사이트(탭)에 열려 있는 최소 브릿지 — 영상 재생 전 이어폰 확인만 할 수 있다.
    // 로그인 정보 전달 같은 앱 연동은 AndroidApp(우리 사이트 전용)에만 있다.
    private class KpGuard {
        @JavascriptInterface
        public boolean isEarphonesPlugged() { return MainActivity.this.isEarphonesPlugged(); }

        @JavascriptInterface
        public void checkEarphonesBeforeVideo() { showEarphoneRequiredDialog(); }
    }

    private void showEarphoneRequiredDialog() {
        runOnUiThread(() -> {
            if (!isEarphonesPlugged()) {
                AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (audioManager != null) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
                }

                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("🎧 이어폰 착용 안내")
                        .setMessage("스마트룸 에티켓을 위해 이어폰을 반드시 착용해 주세요.\n이어폰이 연결되지 않으면 영상이 재생되지 않습니다.")
                        .setCancelable(false)
                        .setPositiveButton("확인", (dialog, which) -> dialog.dismiss())
                        .show();
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        try {
            if (screenOffReceiver != null) unregisterReceiver(screenOffReceiver);
            if (headsetPlugReceiver != null) unregisterReceiver(headsetPlugReceiver);
            if (batteryReceiver != null) unregisterReceiver(batteryReceiver);
            if (downloadCompleteReceiver != null) unregisterReceiver(downloadCompleteReceiver);

            if (networkCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        if (clockRunnable != null) clockHandler.removeCallbacks(clockRunnable);
        watchdogHandler.removeCallbacks(watchdogRunnable);
        sitesHandler.removeCallbacks(sitesRunnable);
        networkRetryHandler.removeCallbacks(networkRetryRunnable);
        stallHandler.removeCallbacksAndMessages(null);
    }
}