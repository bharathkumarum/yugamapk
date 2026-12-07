package com.realty.crm;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    static final int REQ_PERMS = 7;
    static final int REQ_FILE = 8;
    static final int BRAND = 0xFF0F2A44;

    WebView web;
    ValueCallback<Uri[]> fileCallback;
    boolean showingSettings = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BRAND);
        Notify.channels(this);
        if (CallSync.ready(this)) {
            showWeb(routeFrom(getIntent()));
            askPermissionsIfNeeded();
        } else {
            showSettings();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String route = routeFrom(intent);
        if (route != null && CallSync.ready(this)) showWeb(route);
    }

    static String routeFrom(Intent i) {
        if (i == null) return null;
        String r = i.getStringExtra("route");
        return (r != null && r.startsWith("#/")) ? r : null;
    }

    /* While the app is open: keep sending calls and recordings every 30 seconds.
       This is what makes recordings arrive even when the battery is set to "Restricted". */
    boolean resumed = false;
    final Handler loop = new Handler(Looper.getMainLooper());
    final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            final Context app = getApplicationContext();
            if (CallSync.ready(app)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try { CallSync.syncNow(app); } catch (Exception ignored) { }
                        try { CallSync.processRecordings(app); } catch (Exception ignored) { }
                        try { WaListener.flush(app); } catch (Exception ignored) { }
                        try { CallSync.reportStatus(app, false); } catch (Exception ignored) { }
                    }
                }).start();
            }
            loop.postDelayed(this, 30000);
        }
    };

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        loop.removeCallbacks(tick);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        loop.removeCallbacks(tick);
        loop.postDelayed(tick, 20000);
        if (showingSettings && CallSync.ready(this)) showSettings();   // e.g. back from "Notification access"
        if (CallSync.ready(this) && CallSync.hasPermission(this)) {
            SyncJobService.schedule(this);
            final Context app = getApplicationContext();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    SyncJobService.runAll(app);
                }
            }).start();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  CRM screen (the web CRM inside the app)                            */
    /* ------------------------------------------------------------------ */

    void showWeb(String route) {
        showingSettings = false;
        if (web == null) {
            web = new WebView(this);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setMediaPlaybackRequiresUserGesture(false);
            s.setSupportMultipleWindows(false);
            s.setUserAgentString(s.getUserAgentString() + " RealtyCRMApp/2.0");

            web.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return handleLink(request.getUrl(), request.isForMainFrame());
                }
            });

            web.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                 FileChooserParams params) {
                    if (fileCallback != null) fileCallback.onReceiveValue(null);
                    fileCallback = callback;
                    try {
                        startActivityForResult(params.createIntent(), REQ_FILE);
                    } catch (ActivityNotFoundException e) {
                        fileCallback = null;
                        toast("No file picker found");
                        return false;
                    }
                    return true;
                }
            });

            // Excel / CSV downloads open in the phone's browser, which saves them to Downloads
            web.setDownloadListener(new DownloadListener() {
                @Override
                public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long length) {
                    openOutside(Uri.parse(url));
                }
            });
        }
        setContentView(web);
        try {
            String base = CallSync.baseUrl(this);
            String url = base + "index.php?t=" + URLEncoder.encode(CallSync.token(this), "UTF-8") + (route != null ? route : "");
            web.loadUrl(url);
        } catch (Exception e) {
            toast("Could not open the CRM");
        }
    }

    /** CRM pages stay inside the app. Phone, WhatsApp, Maps, downloads open in their own apps. */
    boolean handleLink(Uri uri, boolean mainFrame) {
        if (uri == null) return false;
        String scheme = uri.getScheme() == null ? "" : uri.getScheme();
        String host = uri.getHost() == null ? "" : uri.getHost();
        boolean isWeb = scheme.equals("https") || scheme.equals("http");
        if (isWeb && !mainFrame) return false;
        if (scheme.equals("crmapp")) {
            showSettings();
            return true;
        }
        String crmHost = Uri.parse(CallSync.baseUrl(this)).getHost();
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (isWeb && host.equalsIgnoreCase(crmHost == null ? "" : crmHost) && !path.endsWith("export.php")) {
            return false;
        }
        openOutside(uri);
        return true;
    }

    void openOutside(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException e) {
            toast("No app found to open this link");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (showingSettings && CallSync.ready(this)) {
            showWeb(null);
        } else if (!showingSettings && web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Settings screen (first open + "Phone app settings" in the CRM)     */
    /* ------------------------------------------------------------------ */

    void showSettings() {
        showingSettings = true;
        final SharedPreferences p = CallSync.prefs(this);
        final boolean loggedIn = CallSync.ready(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFF5F6F8);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(36), dp(24), dp(40));
        scroll.addView(box);

        box.addView(text(getString(R.string.app_name), 26, BRAND, true));

        if (!loggedIn) {
            box.addView(text("Log in once on this phone. After that, every call is saved to the CRM automatically.", 15, 0xFF4B5563, false));
            space(box, 20);
            box.addView(text("CRM address", 13, 0xFF374151, true));
            final EditText urlIn = input("https://crm.yourdomain.com", false, false);
            urlIn.setText(CallSync.baseUrl(this));
            box.addView(urlIn);
            space(box, 14);
            box.addView(text("Your mobile number", 13, 0xFF374151, true));
            final EditText phoneIn = input("Mobile number", false, true);
            box.addView(phoneIn);
            space(box, 14);
            box.addView(text("Password", 13, 0xFF374151, true));
            final EditText passIn = input("Password given by your admin", true, false);
            box.addView(passIn);
            space(box, 20);
            final Button login = button("Log in", BRAND, Color.WHITE);
            box.addView(login);
            login.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    final String url = String.valueOf(urlIn.getText()).trim();
                    final String phone = String.valueOf(phoneIn.getText()).trim();
                    final String pass = String.valueOf(passIn.getText());
                    if (url.isEmpty() || phone.isEmpty() || pass.isEmpty()) {
                        toast("Please fill in all three boxes");
                        return;
                    }
                    login.setEnabled(false);
                    login.setText("Logging in…");
                    final Context app = getApplicationContext();
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            final String err = CallSync.login(app, url, phone, pass);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (err != null) {
                                        toast(err);
                                        login.setEnabled(true);
                                        login.setText("Log in");
                                        return;
                                    }
                                    CallSync.startFromNowIfNeeded(MainActivity.this);
                                    if (web != null) web.clearHistory();
                                    showWeb(null);
                                    askPermissionsIfNeeded();
                                }
                            });
                        }
                    }).start();
                }
            });
            setContentView(scroll);
            return;
        }

        box.addView(text("Logged in as " + p.getString("userName", "") + "\n" + CallSync.baseUrl(this), 14, 0xFF4B5563, false));
        space(box, 18);

        // --- Status ---
        box.addView(text("Automatic call saving", 17, 0xFF111827, true));
        String status;
        if (!CallSync.hasPermission(this)) {
            status = "OFF — tap 'Allow permissions' below and allow 'Call logs' and 'Phone'.";
        } else {
            long lastSync = p.getLong("lastSyncAt", 0L);
            status = "ON ✔  Calls saved so far: " + p.getInt("syncedCount", 0)
                    + (lastSync > 0 ? "\nLast saved: " + DateFormat.format("dd MMM, hh:mm a", lastSync) : "")
                    + "\nRecordings uploaded: " + p.getInt("recCount", 0)
                    + (CallSync.pendingRecordings(this) > 0 ? " (looking for " + CallSync.pendingRecordings(this) + " more)" : "");
            String err = p.getString("lastError", "");
            if (err != null && err.length() > 0) status += "\nProblem: " + err;
        }
        box.addView(text(status, 14, 0xFF374151, false));
        space(box, 10);

        Button syncBtn = button("Send new calls now", Color.WHITE, BRAND);
        box.addView(syncBtn);
        syncBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toast("Sending…");
                final Context app = getApplicationContext();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final int n = CallSync.syncNow(app);
                        CallSync.processRecordings(app);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                toast(n > 0 ? n + " call(s) sent" : "No new calls to send");
                                showSettings();
                            }
                        });
                    }
                }).start();
            }
        });
        space(box, 8);
        Button permBtn = button("Allow permissions", Color.WHITE, BRAND);
        box.addView(permBtn);
        permBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askPermissionsIfNeeded();
                if (missingPermissions().isEmpty()) toast("All permissions are already allowed");
            }
        });

        // --- Options ---
        space(box, 22);
        box.addView(text("Options", 17, 0xFF111827, true));
        String sm = p.getString("simMode", "both");
        box.addView(text("Calls saved from: " + (sm.equals("1") ? "SIM 1 only" : sm.equals("2") ? "SIM 2 only" : "both SIMs")
                + " (set by the Super admin in the CRM)", 14, 0xFF374151, false));
        box.addView(check("Ask for a label right after each call", "popupAfterCall", true));
        if (!Notify.canPopup(this)) {
            box.addView(text("To open the label screen by itself after a call, allow 'Display over other apps'. "
                    + "Without it you get a notification to tap instead.", 13, 0xFF4B5563, false));
            Button over = button("Allow pop-up after calls", Color.WHITE, BRAND);
            box.addView(over);
            over.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        toast("Open phone Settings → Apps → " + getString(R.string.app_name) + " → Display over other apps");
                    }
                }
            });
            space(box, 8);
        }
        box.addView(check("Upload the phone's call recordings", "uploadRecordings", true));
        box.addView(text("Turn on call recording in your phone's Phone app (Settings → Record calls → All calls). "
                + "This app finds each recording and uploads it to the CRM.", 13, 0xFF4B5563, false));
        if (Build.VERSION.SDK_INT >= 30 && !CallSync.hasAllFiles(this)) {
            box.addView(text("Recordings saved as .wav or in a hidden folder? Allow 'All files access' so the app can find them.", 13, 0xFF4B5563, false));
            Button af = button("Allow all files access (for recordings)", Color.WHITE, BRAND);
            box.addView(af);
            af.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startActivity(new Intent("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", Uri.parse("package:" + getPackageName())));
                        toast("Switch on 'Allow access to manage all files'");
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION"));
                        } catch (Exception e2) {
                            toast("Open phone Settings → Apps → " + getString(R.string.app_name) + " → Permissions → Files");
                        }
                    }
                }
            });
            space(box, 8);
        }
        Button chk = button("Check recordings on this phone", Color.WHITE, BRAND);
        box.addView(chk);
        chk.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final Context app = getApplicationContext();
                toast("Checking…");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try { CallSync.processRecordings(app); } catch (Exception ignored) { }
                        final String report = CallSync.recordingReport(app);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                new android.app.AlertDialog.Builder(MainActivity.this)
                                        .setTitle("Recordings on this phone")
                                        .setMessage(report + "\nTake a screenshot of this if recordings are not reaching the CRM.")
                                        .setPositiveButton("OK", null)
                                        .show();
                            }
                        });
                    }
                }).start();
            }
        });
        box.addView(check("Save only work-hour calls (Mon–Sat, 8 AM – 9 PM)", "workHoursOnly", false));

        // --- WhatsApp chats ---
        space(box, 22);
        box.addView(text("WhatsApp chats", 17, 0xFF111827, true));
        box.addView(text("To save a full chat: in WhatsApp open the chat → ⋮ → More → Export chat → Without media → Save to Yugam CRM.", 14, 0xFF374151, false));
        if (checkSelfPermission("android.permission.READ_CONTACTS") != PackageManager.PERMISSION_GRANTED) {
            box.addView(text("Allow Contacts so chats of people saved in your phone are matched to the right number.", 13, 0xFF4B5563, false));
            Button cb = button("Allow Contacts", Color.WHITE, BRAND);
            box.addView(cb);
            cb.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    requestPermissions(new String[]{"android.permission.READ_CONTACTS"}, REQ_PERMS);
                }
            });
        }

        // --- Battery ---
        space(box, 22);
        box.addView(text("Battery", 17, 0xFF111827, true));
        if (CallSync.batteryRestricted(this)) {
            box.addView(text("⚠ Battery is set to 'Restricted'. Android stops this app in the background, so calls and recordings are sent "
                    + "ONLY while the app is open. Keep the app open for a minute after calls, or fix it:\n"
                    + "App info → Battery → choose 'Unrestricted'.", 14, 0xFFB91C1C, true));
        } else {
            box.addView(text("OK ✔ — calls and recordings are sent in the background."
                    + (CallSync.batteryOptimised(this) ? " For the most reliable sending, also allow the app to run in the background." : ""), 14, 0xFF374151, false));
        }
        if (CallSync.batteryRestricted(this) || CallSync.batteryOptimised(this)) {
            if (CallSync.batteryOptimised(this)) {
                Button bg = button("Allow running in the background", Color.WHITE, BRAND);
                box.addView(bg);
                bg.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        try {
                            startActivity(new Intent("android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            toast("Open phone Settings → Apps → " + getString(R.string.app_name) + " → Battery → Unrestricted");
                        }
                    }
                });
                space(box, 8);
            }
            Button bat = button("Open App info → Battery", Color.WHITE, BRAND);
            box.addView(bat);
            bat.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                        toast("Tap Battery → Unrestricted");
                    } catch (Exception e) {
                        toast("Open phone Settings → Apps → " + getString(R.string.app_name) + " → Battery");
                    }
                }
            });
        }
        space(box, 18);
        Button open = button("Open the CRM", BRAND, Color.WHITE);
        box.addView(open);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showWeb(null);
            }
        });
        space(box, 8);
        Button logout = button("Log out of this phone", Color.WHITE, 0xFFB91C1C);
        box.addView(logout);
        logout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                p.edit().remove("token").remove("userName").apply();
                if (web != null) {
                    web.clearCache(false);
                    web.loadUrl("about:blank");
                }
                showSettings();
            }
        });

        setContentView(scroll);
    }

    CheckBox check(String label, final String key, boolean def) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cb.setPadding(0, dp(8), 0, dp(8));
        cb.setChecked(CallSync.prefs(this).getBoolean(key, def));
        cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean on) {
                CallSync.prefs(MainActivity.this).edit().putBoolean(key, on).apply();
                if (on && key.equals("uploadRecordings")) askPermissionsIfNeeded();
            }
        });
        return cb;
    }

    List<String> missingPermissions() {
        List<String> need = new ArrayList<String>();
        String[] all = {"android.permission.READ_CALL_LOG", "android.permission.READ_PHONE_STATE", CallSync.audioPermission()};
        for (String s : all) if (checkSelfPermission(s) != PackageManager.PERMISSION_GRANTED) need.add(s);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        return need;
    }

    void askPermissionsIfNeeded() {
        List<String> need = missingPermissions();
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        } else {
            SyncJobService.schedule(this);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMS) return;
        if (showingSettings && CallSync.ready(this)) showSettings();
        if (CallSync.hasPermission(this)) {
            CallSync.startFromNowIfNeeded(this);
            SyncJobService.schedule(this);
            toast(CallSync.hasAudioPermission(this) ? "Calls and recordings will be saved automatically"
                    : "Calls will be saved. Allow 'Music and audio' to upload recordings too.");
        } else {
            toast("Call saving is OFF. You can still use the CRM and add contacts by hand.");
        }
        if (showingSettings) showSettings();
    }

    /* ------------------------------------------------------------------ */
    /*  Small UI helpers                                                   */
    /* ------------------------------------------------------------------ */

    int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        return t;
    }

    EditText input(String hint, boolean password, boolean phone) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        e.setBackgroundColor(Color.WHITE);
        e.setPadding(dp(14), dp(14), dp(14), dp(14));
        if (password) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        else if (phone) e.setInputType(InputType.TYPE_CLASS_PHONE);
        else e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }

    Button button(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackgroundColor(bg);
        b.setTextColor(fg);
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        return b;
    }

    void space(LinearLayout box, int heightDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));
        box.addView(v);
    }

    void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
