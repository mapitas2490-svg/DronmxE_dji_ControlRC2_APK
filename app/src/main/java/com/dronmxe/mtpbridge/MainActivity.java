package com.dronmxe.mtpbridge;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.webkit.ValueCallback;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements MtpHelper.LogCallback {

    private static final String TAG = "MainActivity";
    private WebView webView;
    private MtpHelper mtpHelper;
    private final List<File> availableKmzFiles = new ArrayList<>();
    private boolean isPageLoaded = false;
    private final List<String> pendingJsCalls = new ArrayList<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private static volatile boolean simulateRc2Mode = false;
    private static volatile String simulatedRc2WaypointPath = null;

    private ValueCallback<Uri[]> mUploadMessage;
    private final ActivityResultLauncher<Intent> chromeFilePickerLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (mUploadMessage != null) {
                    Uri[] results = null;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        if (data.getClipData() != null) {
                            int count = data.getClipData().getItemCount();
                            results = new Uri[count];
                            for (int i = 0; i < count; i++) {
                                results[i] = data.getClipData().getItemAt(i).getUri();
                            }
                        } else if (data.getData() != null) {
                            results = new Uri[]{data.getData()};
                        }
                    }
                    mUploadMessage.onReceiveValue(results);
                    mUploadMessage = null;
                }
            }
    );

    private final ActivityResultLauncher<Intent> filePickerLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) {
                        ioExecutor.execute(() -> handleSelectedUri(uri));
                    }
                }
            }
    );

    private final ActivityResultLauncher<Intent> djiWaypointTreeLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri treeUri = result.getData().getData();
                    if (treeUri != null) {
                        try {
                            int flags = result.getData().getFlags()
                                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                            if (flags == 0) {
                                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                            }
                            getContentResolver().takePersistableUriPermission(treeUri, flags);
                        } catch (Exception ignored) {}
                        Rc2SafStorage.saveTreeUri(MainActivity.this, treeUri);
                        onLog("[SAF] ✅ Permiso concedido para carpeta DJI Fly waypoint.");
                        showToast("✅ Carpeta DJI Fly autorizada. Cargando misiones...");
                        notifyJs("refreshDeviceSlots();");
                    }
                }
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        webView.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(webView);

        WebView.setWebContentsDebuggingEnabled(true);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setDatabaseEnabled(true);
        settings.setGeolocationEnabled(true);

        webView.addJavascriptInterface(new BridgeInterface(), "AndroidBridge");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("dronmxE")
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setCancelable(false)
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("dronmxE MTP")
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> result.cancel())
                        .setCancelable(false)
                        .show();
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (mUploadMessage != null) {
                    mUploadMessage.onReceiveValue(null);
                    mUploadMessage = null;
                }
                mUploadMessage = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    chromeFilePickerLauncher.launch(intent);
                } catch (Exception e) {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    chromeFilePickerLauncher.launch(intent);
                }
                return true;
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }
        });
        webView.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                isPageLoaded = true;
                Log.d(TAG, "Page finished loading: " + url);
                flushPendingJs();
                notifyJs("refreshAll();");
            }
        });

        mtpHelper = new MtpHelper(this, this);
        webView.loadUrl("file:///android_asset/index.html");

        handleIncomingIntent(getIntent());
        checkAndRequestPermissions();
    }

    private synchronized void flushPendingJs() {
        runOnUiThread(() -> {
            for (String script : pendingJsCalls) {
                webView.evaluateJavascript(script, null);
            }
            pendingJsCalls.clear();
        });
    }

    private void checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.addCategory("android.intent.category.DEFAULT");
                    intent.setData(Uri.parse(String.format("package:%s", getPackageName())));
                    startActivity(intent);
                } catch (Exception e) {
                    Intent intent = new Intent();
                    intent.setAction(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivity(intent);
                }
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, 100);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Solo buscar USB OTG si NO estamos corriendo localmente en el RC 2 (evita refrescos innecesarios)
        if (!isDjiRcDevice()) {
            new Thread(() -> {
                mtpHelper.findAndConnectDevice();
            }).start();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if (intent.hasExtra("simulate_rc2")) {
            simulateRc2Mode = intent.getBooleanExtra("simulate_rc2", false);
        }
        if (intent.hasExtra("rc2_sim_root")) {
            String customRoot = intent.getStringExtra("rc2_sim_root");
            if (customRoot != null && !customRoot.trim().isEmpty()) {
                simulatedRc2WaypointPath = customRoot.trim();
                simulateRc2Mode = true;
            }
        }
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                ioExecutor.execute(() -> handleSelectedUri(uri));
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (uri != null) {
                ioExecutor.execute(() -> handleSelectedUri(uri));
            }
        }
    }

    private void handleSelectedUri(Uri uri) {
        try {
            String displayName = "mision_" + System.currentTimeMillis() + ".kmz";
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (nameIndex != -1) {
                        String realName = cursor.getString(nameIndex);
                        if (realName != null && !realName.isEmpty()) displayName = realName;
                    }
                }
            }

            File saveDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "dronmxE");
            if (!saveDir.exists()) saveDir.mkdirs();
            File tempFile = new File(saveDir, displayName);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(tempFile)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }

            if (displayName.toLowerCase().endsWith(".kml") || displayName.toLowerCase().endsWith(".kmz")) {
                try {
                    byte[] fileBytes = java.nio.file.Files.readAllBytes(tempFile.toPath());
                    String b64 = Base64.encodeToString(fileBytes, Base64.NO_WRAP);
                    String safeName = JSONObject.quote(displayName);
                    notifyJs("handleImportedKmlBase64('" + b64 + "', " + safeName + ");");
                } catch (Exception ignored) {}
            }

            if (displayName.toLowerCase().endsWith(".kmz")) {
                synchronized (availableKmzFiles) {
                    if (!availableKmzFiles.contains(tempFile)) {
                        availableKmzFiles.add(0, tempFile);
                    }
                }
                notifyJs("refreshLocalMissions();");
            }

            showToast("Archivo cargado: " + displayName);
        } catch (Exception e) {
            showToast("Error leyendo archivo: " + e.getMessage());
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mtpHelper != null) {
            mtpHelper.unregister();
        }
        ioExecutor.shutdown();
    }

    @Override
    public void onLog(String message) {
        Log.i("MtpHelper", message);
        runOnUiThread(() -> {
            String safe = JSONObject.quote(message);
            notifyJs("onLogMessage(" + safe + ");");
        });
    }

    @Override
    public void onDeviceStatus(boolean connected, String description) {
        runOnUiThread(() -> {
            String safe = JSONObject.quote(description != null ? description : "");
            notifyJs("onDeviceStatusChanged(" + connected + ", " + safe + ");");
        });
    }

    private synchronized void notifyJs(String script) {
        if (webView != null) {
            runOnUiThread(() -> {
                if (isPageLoaded) {
                    webView.evaluateJavascript(script, null);
                } else {
                    pendingJsCalls.add(script);
                }
            });
        }
    }

    private void triggerHaptic() {
        try {
            Vibrator vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 150, 100, 250}, -1));
                } else {
                    vibrator.vibrate(new long[]{0, 150, 100, 250}, -1);
                }
            }
        } catch (Exception ignored) {}
    }

    private void showToast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    public static boolean isDjiRcDevice() {
        if (simulateRc2Mode) {
            return true;
        }
        String manufacturer = Build.MANUFACTURER != null ? Build.MANUFACTURER.toUpperCase() : "";
        String model = Build.MODEL != null ? Build.MODEL.toUpperCase() : "";
        String product = Build.PRODUCT != null ? Build.PRODUCT.toUpperCase() : "";
        String brand = Build.BRAND != null ? Build.BRAND.toUpperCase() : "";
        String hardware = Build.HARDWARE != null ? Build.HARDWARE.toUpperCase() : "";

        if (manufacturer.contains("DJI") || model.contains("RC 2") || model.contains("RC2")
                || model.contains("RM330") || model.contains("RC331") || model.contains("RM331")
                || model.contains("TK11") || model.contains("KATMAI") || product.contains("KATMAI")
                || product.contains("DJI") || brand.contains("DJI")
                || hardware.contains("DJI")) {
            return true;
        }

        File djiSys = new File("/system/priv-app/dji.go.v5");
        File djiSys2 = new File("/system/app/dji.go.v5");
        return djiSys.exists() || djiSys2.exists();
    }

    private static List<File> getRc2WaypointCandidateDirs() {
        List<File> dirs = new ArrayList<>();
        if (simulatedRc2WaypointPath != null && !simulatedRc2WaypointPath.isEmpty()) {
            dirs.add(new File(simulatedRc2WaypointPath));
        }
        if (simulateRc2Mode) {
            dirs.add(new File(Environment.getExternalStorageDirectory(), "dronmxE_rc2_sim/Android/data/dji.go.v5/files/waypoint"));
        }
        for (String p : Rc2StorageManager.DEFAULT_DJI_WAYPOINT_DIRS) {
            dirs.add(new File(p));
        }
        return dirs;
    }

    public class BridgeInterface {

        @JavascriptInterface
        public boolean isDjiRcDevice() {
            return MainActivity.isDjiRcDevice();
        }

        @JavascriptInterface
        public void openDjiFlyAppSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    intent.setData(Uri.parse("package:dji.go.v5"));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    showToast("Pulsa 'Forzar detención' → 'Almacenamiento' → 'Borrar caché'");
                } catch (Exception e) {
                    showToast("No se pudo abrir Ajustes de DJI Fly: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void requestDjiWaypointAccess() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                                Uri.parse(Rc2SafStorage.INITIAL_DJI_WAYPOINT_DOC_URI));
                    }
                    djiWaypointTreeLauncher.launch(intent);
                } catch (Exception e) {
                    showToast("Error abriendo selector SAF: " + e.getMessage());
                }
            });
        }

        private List<MtpHelper.DeviceSlotInfo> getLocalRc2DownloadSlots() {
            // 0. Si el usuario ya autorizó la carpeta DJI Fly waypoint vía SAF (Android 11), leer directamente de ahí
            Uri savedTree = Rc2SafStorage.getSavedTreeUri(MainActivity.this);
            if (savedTree != null) {
                List<MtpHelper.DeviceSlotInfo> safSlots = Rc2SafStorage.scanWaypointTree(MainActivity.this, savedTree);
                if (!safSlots.isEmpty()) {
                    onLog("[RC2-SAF] Ranuras reales de DJI Fly detectadas (" + safSlots.size() + ")");
                    return safSlots;
                }
            }

            // 1. Escanear la carpeta real (o simulada) de DJI Fly Waypoint en el RC 2
            for (File wpDir : getRc2WaypointCandidateDirs()) {
                if (wpDir != null && wpDir.exists()) {
                    List<MtpHelper.DeviceSlotInfo> djiSlots = Rc2StorageManager.scanWaypointDirectory(wpDir);
                    if (!djiSlots.isEmpty()) {
                        onLog("[RC2] Ranuras reales de DJI Fly detectadas (" + djiSlots.size() + ") en: " + wpDir.getAbsolutePath());
                        return djiSlots;
                    }
                }
            }

            onLog("[RC2] Falta autorizar la carpeta Android/data/dji.go.v5/files/waypoint (pulsa 'Autorizar carpeta DJI Fly').");
            return new ArrayList<>();
        }

        @JavascriptInterface
        public void openNativeKmlPicker() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    String[] mimeTypes = {"application/vnd.google-earth.kml+xml", "application/vnd.google-earth.kmz", "application/octet-stream", "text/xml", "*/*"};
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
                    filePickerLauncher.launch(intent);
                } catch (Exception e) {
                    showToast("Error abriendo selector: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public String getDeviceSlotsJson() {
            try {
                List<MtpHelper.DeviceSlotInfo> slots = new ArrayList<>();
                boolean isUsbConnected = (mtpHelper != null && mtpHelper.isDeviceConnected());
                boolean isRc = MainActivity.isDjiRcDevice();

                if (isUsbConnected) {
                    slots = mtpHelper.getDeviceSlotsDetailed();
                } else if (isRc) {
                    slots = getLocalRc2DownloadSlots();
                } else {
                    slots = mtpHelper.getDeviceSlotsDetailed();
                }

                if (slots == null) slots = new ArrayList<>();

                JSONArray arr = new JSONArray();

                for (MtpHelper.DeviceSlotInfo s : slots) {
                    JSONObject obj = new JSONObject();
                    obj.put("guid", s.guid);
                    obj.put("displayName", (s.displayName != null && !s.displayName.isEmpty()) ? s.displayName : s.guid);
                    obj.put("dateModified", s.dateModified);
                    obj.put("size", s.size);
                    obj.put("wpCount", s.wpCount);
                    if (s.coords != null && !s.coords.isEmpty()) {
                        JSONArray coordsArr = new JSONArray();
                        for (double[] pt : s.coords) {
                            JSONArray ptArr = new JSONArray();
                            ptArr.put(pt[0]);
                            ptArr.put(pt[1]);
                            coordsArr.put(ptArr);
                        }
                        obj.put("coords", coordsArr);
                    } else if (s.base64 != null && !s.base64.isEmpty()) {
                        obj.put("base64", s.base64);
                    }
                    arr.put(obj);
                }
                return arr.toString();
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public String dumpWaypointTreeRaw() {
            return mtpHelper != null ? mtpHelper.dumpWaypointTreeRaw() : "NO_HELPER";
        }

        @JavascriptInterface
        public void fetchDeviceSlotsAsync() {
            new Thread(() -> {
                String json = getDeviceSlotsJson();
                notifyJs("onDeviceSlotsLoaded(" + json + ");");
            }).start();
        }

        @JavascriptInterface
        public String getLocalMissionsJson() {
            try {
                synchronized (availableKmzFiles) {
                    availableKmzFiles.clear();
                    List<File> searchDirs = new ArrayList<>();
                    File ext = Environment.getExternalStorageDirectory();
                    File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File doc = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);

                    searchDirs.add(getExternalFilesDir(null));
                    searchDirs.add(getFilesDir());
                    searchDirs.add(dl);
                    searchDirs.add(new File(dl, "dronmxE"));
                    searchDirs.add(doc);
                    searchDirs.add(new File(doc, "dronmxE"));
                    searchDirs.add(new File(ext, "helpers"));
                    searchDirs.add(new File(ext, "DJI"));
                    searchDirs.add(new File(ext, "dronmxE"));
                    searchDirs.add(new File(ext, ".waypoint"));
                    searchDirs.add(getExternalFilesDir(null));
                    searchDirs.add(new File("/sdcard/Download"));
                    searchDirs.add(new File("/sdcard/Download/dronmxE"));
                    searchDirs.add(new File("/sdcard/helpers"));
                    searchDirs.add(new File("/sdcard/DJI"));
                    searchDirs.add(new File("/sdcard/dronmxE"));
                    searchDirs.add(new File("/sdcard/.waypoint"));
                    searchDirs.add(new File("/sdcard/Android/data/dji.go.v5/files/Waypoint"));
                    searchDirs.add(new File("/sdcard/Android/data/dji.go.v5/files/waypoint"));
                    searchDirs.add(new File("/sdcard/Android/data/com.dji.industry.pilot/files/Waypoint"));
                    searchDirs.add(new File("/sdcard/Android/data/com.dji.industry.pilot/files/waypoint"));

                    for (File dir : searchDirs) {
                        if (dir == null || !dir.exists() || !dir.isDirectory()) continue;
                        File[] list = dir.listFiles();
                        if (list != null) {
                            for (File f : list) {
                                if (f.isFile() && f.getName().toLowerCase().endsWith(".kmz") && !f.getName().startsWith("pure_dji_") && !f.getName().startsWith("rc2_dl_") && !f.getName().startsWith("dump_")) {
                                    boolean duplicate = false;
                                    for (File existing : availableKmzFiles) {
                                        if (existing.getAbsolutePath().equalsIgnoreCase(f.getAbsolutePath()) ||
                                            (existing.getName().equalsIgnoreCase(f.getName()) && existing.length() == f.length())) {
                                            duplicate = true; break;
                                        }
                                    }
                                    if (!duplicate) availableKmzFiles.add(f);
                                } else if (f.isDirectory() && !f.getName().startsWith(".") && !f.getName().equalsIgnoreCase("cache")) {
                                    // Escaneo 1 nivel adentro de subcarpetas
                                    File[] subList = f.listFiles((d, name) -> name != null && name.toLowerCase().endsWith(".kmz") && !name.startsWith("pure_dji_") && !name.startsWith("rc2_dl_"));
                                    if (subList != null) {
                                        for (File sf : subList) {
                                            boolean dup = false;
                                            for (File existing : availableKmzFiles) {
                                                if (existing.getAbsolutePath().equalsIgnoreCase(sf.getAbsolutePath()) ||
                                                    (existing.getName().equalsIgnoreCase(sf.getName()) && existing.length() == sf.length())) {
                                                    dup = true; break;
                                                }
                                            }
                                            if (!dup) availableKmzFiles.add(sf);
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // MediaStore scan
                    try {
                        Uri collection = MediaStore.Files.getContentUri("external");
                        String[] projection = {MediaStore.Files.FileColumns.DATA};
                        String selection = MediaStore.Files.FileColumns.DISPLAY_NAME + " LIKE '%.kmz'";
                        try (Cursor cursor = getContentResolver().query(collection, projection, selection, null, null)) {
                            if (cursor != null) {
                                int dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA);
                                while (cursor.moveToNext()) {
                                    String path = cursor.getString(dataIdx);
                                    if (path != null) {
                                        File f = new File(path);
                                        if (f.exists() && !f.getName().startsWith("pure_dji_") && !f.getName().startsWith("rc2_dl_")) {
                                            boolean dup = false;
                                            for (File existing : availableKmzFiles) {
                                                if (existing.getName().equalsIgnoreCase(f.getName())) {
                                                    dup = true; break;
                                                }
                                            }
                                            if (!dup) availableKmzFiles.add(f);
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {}

                    Collections.sort(availableKmzFiles, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

                    JSONArray arr = new JSONArray();
                    for (File f : availableKmzFiles) {
                        try {
                            JSONObject obj = new JSONObject();
                            obj.put("name", f.getName());
                            obj.put("path", f.getAbsolutePath());
                            obj.put("size", f.length());
                            obj.put("dateModified", f.lastModified());

                            String tag = "Descargas";
                            if (f.getParent() != null) {
                                String parent = new File(f.getParent()).getName();
                                if (parent.equals("cache")) tag = "Compartido";
                                else if (parent.equalsIgnoreCase("Download")) tag = "Descargas";
                                else if (parent.equalsIgnoreCase("dronmxE")) tag = "dronmxE";
                                else if (parent.equalsIgnoreCase("helpers")) tag = "helpers";
                                else tag = parent;
                            }
                            obj.put("tag", tag);

                            List<WpmlKmzBuilder.Waypoint> wps = new ArrayList<>();
                            try {
                                wps = WpmlKmzBuilder.extractWaypoints(f);
                            } catch (Exception ignored) {}

                            obj.put("wpCount", wps.size());
                            JSONArray coordsArr = new JSONArray();
                            for (WpmlKmzBuilder.Waypoint wp : wps) {
                                JSONArray pt = new JSONArray();
                                pt.put(wp.lon);
                                pt.put(wp.lat);
                                coordsArr.put(pt);
                            }
                            obj.put("coords", coordsArr);

                            if (wps.isEmpty() && f.length() > 0 && f.length() < 4000000) {
                                try (FileInputStream fis = new FileInputStream(f)) {
                                    byte[] b = new byte[(int) f.length()];
                                    int r = 0;
                                    while (r < b.length) {
                                        int n = fis.read(b, r, b.length - r);
                                        if (n == -1) break;
                                        r += n;
                                    }
                                    obj.put("base64", android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP));
                                } catch (Exception ignored) {}
                            }

                            arr.put(obj);
                        } catch (Exception ex) {
                            Log.e(TAG, "Error serializando archivo kmz: " + f.getName(), ex);
                        }
                    }

                    // Scan RC2 Download folder via MTP (si está conectado por cable USB)
                    if (mtpHelper != null && mtpHelper.isDeviceConnected()) {
                        try {
                            List<MtpHelper.RemoteKmzFile> remoteKmzFiles = mtpHelper.scanDownloadKmzFiles();
                            for (MtpHelper.RemoteKmzFile rk : remoteKmzFiles) {
                                boolean alreadyHave = false;
                                for (File f : availableKmzFiles) {
                                    if (f.getName().equalsIgnoreCase(rk.name)) { alreadyHave = true; break; }
                                }
                                if (alreadyHave) continue;

                                JSONObject obj = new JSONObject();
                                obj.put("name", rk.name);
                                obj.put("path", "mtp://rc2/Download/" + rk.name);
                                obj.put("size", rk.size);
                                obj.put("dateModified", rk.dateModified);
                                obj.put("tag", "RC2-Download");
                                obj.put("remoteHandle", rk.handle);

                                if (rk.size > 0 && rk.size < 3000000) {
                                    byte[] data = mtpHelper.readRemoteBytes(rk.handle, (int) rk.size);
                                    if (data != null && data.length > 0) {
                                        MtpHelper.KmzParsedInfo pi = mtpHelper.parseKmzFast(data);
                                        obj.put("wpCount", pi.wpCount);
                                        JSONArray cArr = new JSONArray();
                                        for (double[] pt : pi.coords) {
                                            JSONArray p = new JSONArray();
                                            p.put(pt[0]);
                                            p.put(pt[1]);
                                            cArr.put(p);
                                        }
                                        obj.put("coords", cArr);
                                    }
                                }
                                arr.put(obj);
                            }
                        } catch (Exception ignored) {}
                    }

                    return arr.toString();
                }
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void fetchLocalMissionsAsync() {
            new Thread(() -> {
                String json = getLocalMissionsJson();
                notifyJs("onLocalMissionsLoaded(" + json + ");");
            }).start();
        }

        private File resolveTargetKmzFile(String localFileNameOrPath) {
            if (localFileNameOrPath == null || localFileNameOrPath.trim().isEmpty()) return null;
            String clean = localFileNameOrPath.trim();

            // 1. Ruta directa
            File direct = new File(clean);
            if (direct.exists() && direct.isFile()) return direct;

            if (!clean.endsWith(".kmz") && !clean.endsWith(".kml")) {
                File directKmz = new File(clean + ".kmz");
                if (directKmz.exists() && directKmz.isFile()) return directKmz;
            }

            // 2. Buscar en availableKmzFiles
            synchronized (availableKmzFiles) {
                for (File f : availableKmzFiles) {
                    if (f.getAbsolutePath().equalsIgnoreCase(clean) || f.getName().equalsIgnoreCase(clean)
                            || f.getName().equalsIgnoreCase(clean + ".kmz")) {
                        return f;
                    }
                }
            }

            // 3. Fallback exhaustivo de carpetas comunes
            File ext = Environment.getExternalStorageDirectory();
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            String nameWithKmz = clean.endsWith(".kmz") ? clean : (clean + ".kmz");
            File[] candidates = new File[]{
                    new File(dl, clean),
                    new File(dl, nameWithKmz),
                    new File(new File(dl, "dronmxE"), clean),
                    new File(new File(dl, "dronmxE"), nameWithKmz),
                    new File(new File(ext, "helpers"), clean),
                    new File(new File(ext, "helpers"), nameWithKmz),
                    new File(new File(ext, "DJI"), clean),
                    new File(new File(ext, "DJI"), nameWithKmz),
                    new File(new File(ext, "dronmxE"), clean),
                    new File(new File(ext, "dronmxE"), nameWithKmz),
                    new File(getCacheDir(), clean),
                    new File(getCacheDir(), nameWithKmz),
                    new File(getFilesDir(), clean),
                    new File(getFilesDir(), nameWithKmz),
                    new File("/sdcard/Download/" + clean),
                    new File("/sdcard/Download/" + nameWithKmz),
                    new File("/sdcard/Download/dronmxE/" + clean),
                    new File("/sdcard/Download/dronmxE/" + nameWithKmz),
                    new File("/sdcard/helpers/" + clean),
                    new File("/sdcard/DJI/" + clean),
                    new File("/sdcard/dronmxE/" + clean)
            };
            for (File c : candidates) {
                if (c.exists() && c.isFile()) return c;
            }
            return null;
        }

        @JavascriptInterface
        public boolean overwriteSlotFromLocal(String slotGuid, String localFileName) {
            new Thread(() -> {
                File targetFile = null;
                File tempDownloaded = null;

                try {
                    if (localFileName != null && localFileName.startsWith("mtp://")) {
                        onLog("[MTP] Descargando misión remota desde RC 2: " + localFileName);
                        String remoteName = localFileName.replace("mtp://rc2/Download/", "").trim();
                        List<MtpHelper.RemoteKmzFile> remoteList = mtpHelper.scanDownloadKmzFiles();
                        int remoteHandle = -1;
                        long remoteSize = 0;
                        for (MtpHelper.RemoteKmzFile rk : remoteList) {
                            if (rk.name.equalsIgnoreCase(remoteName)) {
                                remoteHandle = rk.handle;
                                remoteSize = rk.size;
                                break;
                            }
                        }
                        if (remoteHandle > 0 && remoteSize > 0) {
                            byte[] data = mtpHelper.readRemoteBytes(remoteHandle, (int) remoteSize);
                            if (data != null && data.length > 0) {
                                String cleanFileName = remoteName.endsWith(".kmz") ? remoteName : (remoteName + ".kmz");
                                tempDownloaded = new File(getCacheDir(), cleanFileName);
                                try (FileOutputStream fos = new FileOutputStream(tempDownloaded)) {
                                    fos.write(data);
                                }
                                targetFile = tempDownloaded;
                                onLog("[OK] Misión remota " + remoteName + " descargada temporalmente (" + data.length + " bytes)");
                            }
                        }
                    }

                    if (targetFile == null) {
                        targetFile = resolveTargetKmzFile(localFileName);
                    }

                    if (targetFile == null || !targetFile.exists()) {
                        runOnUiThread(() -> showToast("Archivo no encontrado: " + localFileName));
                        onLog("[ERR] Archivo no encontrado para sobreescribir: " + localFileName);
                        return;
                    }

                    boolean isUsbConnected = (mtpHelper != null && mtpHelper.isDeviceConnected());
                    boolean isRc = !isUsbConnected && MainActivity.isDjiRcDevice();
                    boolean ok = false;

                    if (isRc) {
                        onLog("[RC2] Empaquetando Pure DJI KMZ (WPML 1.0.6) y copiando a DJI Fly: " + targetFile.getName() + " -> " + slotGuid);
                        Uri savedTree = Rc2SafStorage.getSavedTreeUri(MainActivity.this);
                        if (savedTree != null) {
                            ok = Rc2SafStorage.overwriteSlotInTree(MainActivity.this, savedTree, slotGuid, targetFile, getCacheDir());
                            if (ok) {
                                onLog("[RC2-SAF] ✅ Misión y miniatura sobreescritas en DJI Fly: " + slotGuid);
                            }
                        }
                        if (!ok) {
                            for (File djiRoot : getRc2WaypointCandidateDirs()) {
                                if (djiRoot != null && djiRoot.exists() && djiRoot.isDirectory()) {
                                    ok = Rc2StorageManager.overwriteSlotInDirectory(djiRoot, slotGuid, targetFile, getCacheDir());
                                    if (ok) {
                                        onLog("[RC2] ✅ Misión sobreescrita en " + djiRoot.getAbsolutePath() + "/" + slotGuid);
                                        break;
                                    }
                                }
                            }
                        }
                    } else {
                        onLog("[MTP] Iniciando inyección de " + targetFile.getName() + " hacia ranura " + slotGuid);
                        ok = mtpHelper.overwriteMissionKmz(slotGuid, targetFile);
                    }

                    boolean finalOk = ok;
                    runOnUiThread(() -> {
                        if (finalOk) {
                            triggerHaptic();
                            showToast("🎉 ¡Misión inyectada con éxito en RC 2!");
                            notifyJs("refreshDeviceSlots();");
                        } else {
                            showToast("Error en la transferencia. Revisa el log.");
                        }
                    });
                } catch (Exception e) {
                    onLog("[ERR] Excepción sobreescribiendo ranura: " + e.getMessage());
                } finally {
                    if (tempDownloaded != null && tempDownloaded.exists()) {
                        try { tempDownloaded.delete(); } catch (Exception ignored) {}
                    }
                }
            }).start();
            return true;
        }

        @JavascriptInterface
        public boolean createNewSlotFromLocal(String localFileName) {
            new Thread(() -> {
                File targetFile = null;
                File tempDownloaded = null;

                try {
                    if (localFileName != null && localFileName.startsWith("mtp://")) {
                        onLog("[MTP] Descargando misión remota desde RC 2: " + localFileName);
                        String remoteName = localFileName.replace("mtp://rc2/Download/", "").trim();
                        List<MtpHelper.RemoteKmzFile> remoteList = mtpHelper.scanDownloadKmzFiles();
                        int remoteHandle = -1;
                        long remoteSize = 0;
                        for (MtpHelper.RemoteKmzFile rk : remoteList) {
                            if (rk.name.equalsIgnoreCase(remoteName)) {
                                remoteHandle = rk.handle;
                                remoteSize = rk.size;
                                break;
                            }
                        }
                        if (remoteHandle > 0 && remoteSize > 0) {
                            byte[] data = mtpHelper.readRemoteBytes(remoteHandle, (int) remoteSize);
                            if (data != null && data.length > 0) {
                                String cleanFileName = remoteName.endsWith(".kmz") ? remoteName : (remoteName + ".kmz");
                                tempDownloaded = new File(getCacheDir(), cleanFileName);
                                try (FileOutputStream fos = new FileOutputStream(tempDownloaded)) {
                                    fos.write(data);
                                }
                                targetFile = tempDownloaded;
                            }
                        }
                    }

                    if (targetFile == null) {
                        targetFile = resolveTargetKmzFile(localFileName);
                    }

                    if (targetFile == null || !targetFile.exists()) {
                        runOnUiThread(() -> showToast("Archivo no encontrado: " + localFileName));
                        onLog("[ERR] Archivo no encontrado para crear nueva ranura: " + localFileName);
                        return;
                    }

                    boolean isUsbConnected = (mtpHelper != null && mtpHelper.isDeviceConnected());
                    boolean isRc = !isUsbConnected && MainActivity.isDjiRcDevice();
                    boolean ok = false;

                    if (isRc) {
                        String newGuid = java.util.UUID.randomUUID().toString().toUpperCase();
                        onLog("[RC2] Creando nueva ranura local en DJI Fly: " + newGuid);
                        String[] directDjiDirs = new String[]{
                            "/storage/emulated/0/Android/data/dji.go.v5/files/waypoint",
                            "/sdcard/Android/data/dji.go.v5/files/waypoint",
                            "/storage/emulated/0/Android/data/dji.go.v5/files/Waypoint",
                            "/sdcard/Android/data/dji.go.v5/files/Waypoint"
                        };
                        for (String djiRootPath : directDjiDirs) {
                            try {
                                File djiRoot = new File(djiRootPath);
                                if (djiRoot.exists() && djiRoot.isDirectory()) {
                                    File slotFolder = new File(djiRoot, newGuid);
                                    if (!slotFolder.exists()) slotFolder.mkdirs();
                                    File slotKmz = new File(slotFolder, newGuid + ".kmz");
                                    try (FileInputStream in = new FileInputStream(targetFile);
                                         FileOutputStream out = new FileOutputStream(slotKmz)) {
                                        byte[] buf = new byte[8192];
                                        int len;
                                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                                        ok = true;
                                    } catch (Exception ex) {
                                        Process p = Runtime.getRuntime().exec(new String[]{
                                            "sh", "-c", "cp -f \"" + targetFile.getAbsolutePath() + "\" \"" + slotKmz.getAbsolutePath() + "\" && chmod 666 \"" + slotKmz.getAbsolutePath() + "\""
                                        });
                                        p.waitFor();
                                        if (slotKmz.exists() && slotKmz.length() > 0) ok = true;
                                    }
                                    if (ok) {
                                        slotKmz.setLastModified(System.currentTimeMillis());
                                        slotFolder.setLastModified(System.currentTimeMillis());
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                        // Copiar también en /Download/
                        try {
                            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                            File dlFile = new File(dl, targetFile.getName());
                            if (!dlFile.getAbsolutePath().equalsIgnoreCase(targetFile.getAbsolutePath())) {
                                try (FileInputStream in = new FileInputStream(targetFile);
                                     FileOutputStream out = new FileOutputStream(dlFile)) {
                                    byte[] buf = new byte[8192];
                                    int len;
                                    while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                                }
                            }
                            ok = true;
                        } catch (Exception ignored) {}
                    } else {
                        onLog("[MTP] Creando nueva ranura en RC 2 desde: " + targetFile.getName());
                        ok = mtpHelper.createNewMissionSlot(targetFile);
                    }

                    boolean finalOk = ok;
                    runOnUiThread(() -> {
                        if (finalOk) {
                            triggerHaptic();
                            showToast("🎉 ¡Nueva misión creada en RC 2!");
                            notifyJs("refreshDeviceSlots();");
                        } else {
                            showToast("Error al crear la misión en RC 2. Revisa el log.");
                        }
                    });
                } catch (Exception e) {
                    onLog("[ERR] Excepción creando ranura: " + e.getMessage());
                } finally {
                    if (tempDownloaded != null && tempDownloaded.exists()) {
                        try { tempDownloaded.delete(); } catch (Exception ignored) {}
                    }
                }
            }).start();
            return true;
        }

        @JavascriptInterface
        public void downloadDeviceSlot(String slotGuid) {
            new Thread(() -> {
                boolean isUsbConnected = (mtpHelper != null && mtpHelper.isDeviceConnected());
                if (!isUsbConnected && MainActivity.isDjiRcDevice()) {
                    showToast("✅ La misión ya se encuentra en Almacenamiento interno/Download");
                    return;
                }
                List<MtpHelper.DeviceSlotInfo> slots = mtpHelper.getDeviceSlotsDetailed();
                int kmzHandle = -1;
                long size = 0;
                for (MtpHelper.DeviceSlotInfo s : slots) {
                    if (s.guid.equalsIgnoreCase(slotGuid)) {
                        kmzHandle = s.kmzHandle;
                        size = s.size;
                        break;
                    }
                }

                if (kmzHandle <= 0) {
                    showToast("No se encontró el archivo KMZ en el control.");
                    return;
                }

                String b64 = mtpHelper.readSlotKmzBase64(kmzHandle, (int) size);
                if (b64 != null && !b64.isEmpty()) {
                    try {
                        byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        if (!downloads.exists()) downloads.mkdirs();
                        File out = new File(downloads, slotGuid + ".kmz");
                        try (FileOutputStream fos = new FileOutputStream(out)) {
                            fos.write(bytes);
                        }
                        showToast("✅ Misión descargada a /Download/" + slotGuid + ".kmz");
                        // Asegurar compatibilidad universal (doc.kml para Google Earth y wpmz para DJI Fly)
                        try {
                            WpmlKmzBuilder.ensureDjiWpmlKmz(out, downloads);
                        } catch (Exception ignored) {}
                        notifyJs("refreshLocalMissions();");
                    } catch (Exception e) {
                        showToast("Error guardando misión: " + e.getMessage());
                    }
                } else {
                    showToast("Fallo al descargar KMZ desde el control.");
                }
            }).start();
        }


        @JavascriptInterface
        public void openInGoogleEarth(String fileNameOrGuid) {
            new Thread(() -> {
                File fileToOpen = null;
                synchronized (availableKmzFiles) {
                    for (File f : availableKmzFiles) {
                        if (f.getName().equalsIgnoreCase(fileNameOrGuid) || f.getName().equalsIgnoreCase(fileNameOrGuid + ".kmz")) {
                            fileToOpen = f;
                            break;
                        }
                    }
                }
                if (fileToOpen == null) {
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File candidate = new File(downloads, fileNameOrGuid.endsWith(".kmz") ? fileNameOrGuid : (fileNameOrGuid + ".kmz"));
                    if (candidate.exists()) fileToOpen = candidate;
                }

                if (fileToOpen == null || !fileToOpen.exists()) {
                    showToast("No se encontró el archivo: " + fileNameOrGuid);
                    return;
                }

                try {
                    // Asegurar que contenga doc.kml para Google Earth y wpmz/ para DJI Fly
                    File universalFile = WpmlKmzBuilder.ensureDjiWpmlKmz(fileToOpen, getCacheDir());

                    Uri contentUri = androidx.core.content.FileProvider.getUriForFile(
                            MainActivity.this,
                            getPackageName() + ".fileprovider",
                            universalFile
                    );

                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(contentUri, "application/vnd.google-earth.kmz");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

                    // Intentar abrir con Google Earth si está instalado
                    intent.setPackage("com.google.earth");
                    try {
                        startActivity(intent);
                        showToast("Abriendo en Google Earth...");
                    } catch (Exception e1) {
                        // Si falla directo al package, abrir selector general de apps
                        intent.setPackage(null);
                        Intent chooser = Intent.createChooser(intent, "Abrir misión KMZ con");
                        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(chooser);
                    }
                } catch (Exception e) {
                    showToast("Error abriendo en Google Earth: " + e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void shareLocalKmzFile(String fileNameOrPath) {
            new Thread(() -> {
                File fileToShare = resolveTargetKmzFile(fileNameOrPath);
                if (fileToShare == null || !fileToShare.exists()) {
                    showToast("No se encontró el archivo para compartir: " + fileNameOrPath);
                    return;
                }
                try {
                    File universalFile = WpmlKmzBuilder.ensureDjiWpmlKmz(fileToShare, getCacheDir());
                    Uri contentUri = androidx.core.content.FileProvider.getUriForFile(
                            MainActivity.this,
                            getPackageName() + ".fileprovider",
                            universalFile
                    );

                    Intent intent = new Intent(Intent.ACTION_SEND);
                    intent.setType("application/vnd.google-earth.kmz");
                    intent.putExtra(Intent.EXTRA_STREAM, contentUri);
                    intent.putExtra(Intent.EXTRA_SUBJECT, fileToShare.getName());
                    intent.putExtra(Intent.EXTRA_TEXT, "Misión de vuelo dronmxE: " + fileToShare.getName());
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

                    Intent chooser = Intent.createChooser(intent, "Compartir misión KMZ (" + fileToShare.getName() + ")");
                    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(chooser);
                } catch (Exception ex) {
                    showToast("Error al compartir misión: " + ex.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void exportUniversalKmz(String fileName) {
            new Thread(() -> {
                File targetFile = null;
                synchronized (availableKmzFiles) {
                    for (File f : availableKmzFiles) {
                        if (f.getName().equalsIgnoreCase(fileName)) {
                            targetFile = f; break;
                        }
                    }
                }
                if (targetFile == null) {
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File candidate = new File(downloads, fileName);
                    if (candidate.exists()) targetFile = candidate;
                }
                if (targetFile == null || !targetFile.exists()) {
                    showToast("Archivo no encontrado: " + fileName);
                    return;
                }
                try {
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File result = WpmlKmzBuilder.ensureDjiWpmlKmz(targetFile, downloads);
                    showToast("✅ KMZ Universal exportado: " + result.getName());
                    notifyJs("refreshLocalMissions();");
                } catch (Exception e) {
                    showToast("Error exportando: " + e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void refreshUsb() {
            new Thread(() -> {
                if (mtpHelper != null) {
                    mtpHelper.forceReconnect();
                    try { Thread.sleep(1200); } catch (Exception ignored) {}
                    fetchDeviceSlotsAsync();
                }
            }).start();
        }

        @JavascriptInterface
        public void setCustomRc2Path(String pathStr) {
            if (mtpHelper != null) {
                mtpHelper.setCustomWaypointPath(pathStr);
            }
        }

        @JavascriptInterface
        public String getCustomRc2Path() {
            return (mtpHelper != null) ? mtpHelper.getCustomWaypointPath() : "";
        }

        @JavascriptInterface
        public void pickFile() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            String[] mimeTypes = {"application/vnd.google-earth.kmz", "application/zip", "application/octet-stream"};
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            filePickerLauncher.launch(intent);
        }


        @JavascriptInterface
        public boolean deleteLocalMission(String localFileName) {
            boolean deletedAny = false;
            List<File> toRemove = new ArrayList<>();
            String baseNoExt = localFileName != null ? localFileName.replaceAll("(?i)\\.(kmz|kml)$", "").trim() : "";
            String withKmz = baseNoExt.isEmpty() ? "" : (baseNoExt + ".kmz");

            List<File> searchDirs = new ArrayList<>();
            searchDirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
            searchDirs.add(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "dronmxE"));
            searchDirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS));
            searchDirs.add(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "dronmxE"));
            searchDirs.add(getExternalFilesDir(null));
            searchDirs.add(getFilesDir());
            searchDirs.add(getCacheDir());

            for (File dir : searchDirs) {
                if (dir != null && dir.exists() && dir.isDirectory()) {
                    File[] files = dir.listFiles((d, name) -> name != null && (name.equalsIgnoreCase(localFileName) || name.equalsIgnoreCase(withKmz)));
                    if (files != null) {
                        for (File f : files) {
                            if (f.exists()) {
                                if (f.delete()) {
                                    deletedAny = true;
                                    toRemove.add(f);
                                }
                            }
                        }
                    }
                }
            }

            synchronized (availableKmzFiles) {
                for (File f : availableKmzFiles) {
                    if (f.getName().equalsIgnoreCase(localFileName)) {
                        if (f.exists()) f.delete();
                        toRemove.add(f);
                    }
                }
                availableKmzFiles.removeAll(toRemove);
            }

            try {
                Uri collection = MediaStore.Files.getContentUri("external");
                getContentResolver().delete(collection, MediaStore.Files.FileColumns.DISPLAY_NAME + "=?", new String[]{localFileName});
            } catch (Exception ignored) {}

            if (deletedAny || toRemove.size() > 0) {
                showToast("🗑️ Archivo eliminado.");
                triggerHaptic();
                notifyJs("refreshLocalMissions();");
                return true;
            }
            return false;
        }

        @JavascriptInterface
        public boolean deleteDeviceSlot(String slotGuid) {
            new Thread(() -> {
                boolean isUsbConnected = (mtpHelper != null && mtpHelper.isDeviceConnected());
                boolean isRc = !isUsbConnected && MainActivity.isDjiRcDevice();
                boolean ok = false;
                if (isRc) {
                    try {
                        File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        File target = new File(downloadDir, slotGuid.endsWith(".kmz") ? slotGuid : (slotGuid + ".kmz"));
                        if (target.exists()) {
                            ok = target.delete();
                        }
                        String[] directDjiDirs = new String[]{
                            "/storage/emulated/0/Android/data/dji.go.v5/files/waypoint",
                            "/sdcard/Android/data/dji.go.v5/files/waypoint",
                            "/storage/emulated/0/Android/data/dji.go.v5/files/Waypoint",
                            "/sdcard/Android/data/dji.go.v5/files/Waypoint"
                        };
                        for (String root : directDjiDirs) {
                            File f = new File(root, slotGuid);
                            if (f.exists()) {
                                if (f.isDirectory()) {
                                    File[] sub = f.listFiles();
                                    if (sub != null) for (File s : sub) s.delete();
                                }
                                f.delete();
                                ok = true;
                            }
                        }
                    } catch (Exception ignored) {}
                } else {
                    ok = mtpHelper.deleteDeviceSlot(slotGuid);
                }

                boolean finalOk = ok;
                runOnUiThread(() -> {
                    if (finalOk) {
                        triggerHaptic();
                        showToast("🗑️ Misión eliminada.");
                        notifyJs("refreshDeviceSlots();");
                    } else {
                        showToast("Fallo al eliminar misión.");
                    }
                });
            }).start();
            return true;
        }

        @JavascriptInterface
        public void showToast(String msg) {
            MainActivity.this.showToast(msg);
        }

        @JavascriptInterface
        public void vibrate() {
            triggerHaptic();
        }

        @JavascriptInterface
        public void copyToClipboard(String text, String label) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData clip = ClipData.newPlainText(label != null ? label : "dronmxE", text);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(clip);
                        triggerHaptic();
                        showToast("📋 " + (label != null ? label : "Dato") + " copiado al portapapeles");
                    }
                } catch (Exception e) {
                    showToast("Error al copiar: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void openWhatsApp(String phone, String message) {
            runOnUiThread(() -> {
                try {
                    String cleanPhone = phone.replaceAll("[^0-9]", "");
                    if (cleanPhone.length() == 10) cleanPhone = "52" + cleanPhone;
                    String url = "https://api.whatsapp.com/send?phone=" + cleanPhone;
                    if (message != null && !message.isEmpty()) {
                        url += "&text=" + Uri.encode(message);
                    }
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Exception e) {
                    showToast("No se pudo abrir WhatsApp: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public String saveKmzMission(String base64Data, String missionName, String targetSlotGuid) {
            JSONObject result = new JSONObject();
            try {
                if (base64Data == null || base64Data.trim().isEmpty()) {
                    result.put("success", false);
                    result.put("error", "Empty base64 data");
                    return result.toString();
                }
                String cleanB64 = base64Data.trim();
                if (cleanB64.contains(",")) {
                    cleanB64 = cleanB64.substring(cleanB64.indexOf(",") + 1);
                }
                cleanB64 = cleanB64.replaceAll("\\s+", "");

                byte[] decodedBytes;
                try {
                    decodedBytes = android.util.Base64.decode(cleanB64, android.util.Base64.DEFAULT);
                } catch (Exception ex) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        decodedBytes = java.util.Base64.getDecoder().decode(cleanB64);
                    } else {
                        throw ex;
                    }
                }

                String safeMissionName = (missionName != null && !missionName.trim().isEmpty())
                        ? missionName.trim().replaceAll("(?i)\\.(kmz|kml)$", "").replaceAll("[\\\\/:*?\"<>|]", "_").trim()
                        : ("Mision_" + System.currentTimeMillis());
                if (safeMissionName.isEmpty()) safeMissionName = "Mision_" + System.currentTimeMillis();

                File primarySavedFile = null;
                List<String> scanPaths = new ArrayList<>();

                // 1. Siempre guardar copia garantizada en almacenamiento privado externo de la app (no requiere permiso especial en Android 11+ / RC 2)
                File appExtDir = getExternalFilesDir(null);
                if (appExtDir == null) appExtDir = getFilesDir();
                if (!appExtDir.exists()) appExtDir.mkdirs();
                File kmzAppFile = new File(appExtDir, safeMissionName + ".kmz");
                try (FileOutputStream fos = new FileOutputStream(kmzAppFile)) {
                    fos.write(decodedBytes);
                    fos.flush();
                    primarySavedFile = kmzAppFile;
                    scanPaths.add(kmzAppFile.getAbsolutePath());
                } catch (Exception ignored) {}

                // 2. Guardar en /sdcard/Download/{safeMissionName}.kmz
                File kmzFile = null;
                File kmzDronmxe = null;
                try {
                    File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!downloadDir.exists()) downloadDir.mkdirs();
                    kmzFile = new File(downloadDir, safeMissionName + ".kmz");
                    try (FileOutputStream fos = new FileOutputStream(kmzFile)) {
                        fos.write(decodedBytes);
                        fos.flush();
                        primarySavedFile = kmzFile;
                        scanPaths.add(kmzFile.getAbsolutePath());
                    }

                    // 3. Guardar también en /sdcard/Download/dronmxE/{safeMissionName}.kmz
                    File dronmxeDir = new File(downloadDir, "dronmxE");
                    if (!dronmxeDir.exists()) dronmxeDir.mkdirs();
                    kmzDronmxe = new File(dronmxeDir, safeMissionName + ".kmz");
                    try (FileOutputStream fos = new FileOutputStream(kmzDronmxe)) {
                        fos.write(decodedBytes);
                        fos.flush();
                        scanPaths.add(kmzDronmxe.getAbsolutePath());
                    } catch (Exception ignored) {}
                } catch (Exception dlEx) {
                    onLog("[WARN] Sin permiso de escritura en /Download público; guardado en almacenamiento interno de dronmxE: " + dlEx.getMessage());
                }

                if (primarySavedFile == null || !primarySavedFile.exists()) {
                    throw new java.io.IOException("No se pudo escribir el archivo KMZ en ningún almacenamiento.");
                }

                // Notificar al MediaScanner inmediatamente
                try {
                    if (!scanPaths.isEmpty()) {
                        String[] pathsArr = scanPaths.toArray(new String[0]);
                        String[] mimesArr = new String[pathsArr.length];
                        java.util.Arrays.fill(mimesArr, "application/vnd.google-earth.kmz");
                        MediaScannerConnection.scanFile(MainActivity.this, pathsArr, mimesArr, null);
                    }
                } catch (Exception ignored) {}

                boolean isRc = MainActivity.isDjiRcDevice();

                synchronized (availableKmzFiles) {
                    if (kmzAppFile.exists() && !availableKmzFiles.contains(kmzAppFile)) {
                        availableKmzFiles.add(0, kmzAppFile);
                    }
                    if (kmzDronmxe != null && kmzDronmxe.exists() && !availableKmzFiles.contains(kmzDronmxe)) {
                        availableKmzFiles.add(0, kmzDronmxe);
                    }
                    if (kmzFile != null && kmzFile.exists() && !availableKmzFiles.contains(kmzFile)) {
                        availableKmzFiles.add(0, kmzFile);
                    }
                }

                result.put("downloadPath", primarySavedFile.getAbsolutePath());
                result.put("missionName", safeMissionName);
                result.put("success", true);

                fetchLocalMissionsAsync();

                final String toastName = safeMissionName;
                runOnUiThread(() -> {
                    String msg = isRc
                        ? "✅ Misión '" + toastName + "' guardada en RC 2"
                        : "✅ Misión exportada: " + toastName + ".kmz";
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    notifyJs("refreshLocalMissions();");
                });
            } catch (Exception e) {
                try {
                    result.put("success", false);
                    result.put("error", e.getMessage());
                } catch (Exception ignored) {}
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Error al guardar: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
            return result.toString();
        }

        @JavascriptInterface
        public void shareKmz(String base64Data, String missionName) {
            new Thread(() -> {
                try {
                    byte[] decodedBytes;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        decodedBytes = java.util.Base64.getDecoder().decode(base64Data);
                    } else {
                        decodedBytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT);
                    }
                    File cacheFile = new File(getCacheDir(), missionName + ".kmz");
                    FileOutputStream fos = new FileOutputStream(cacheFile);
                    fos.write(decodedBytes);
                    fos.close();

                    Uri contentUri = androidx.core.content.FileProvider.getUriForFile(
                            MainActivity.this,
                            getPackageName() + ".fileprovider",
                            cacheFile
                    );

                    Intent shareIntent = new Intent(Intent.ACTION_SEND);
                    shareIntent.setType("application/vnd.google-earth.kmz");
                    shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
                    shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(shareIntent, "Compartir Misión KMZ"));
                } catch (Exception e) {
                    showToast("Error al compartir: " + e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void openNativeFilePicker() {
            pickFile();
        }

        @JavascriptInterface
        public void openEmail(String email) {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_SENDTO);
                    intent.setData(Uri.parse("mailto:" + email + "?subject=dronmxE%20Misiones"));
                    startActivity(intent);
                } catch (Exception e) {
                    showToast("Correo: " + email);
                }
            });
        }

        private String httpGetSimple(String urlStr) {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(12000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "dronmxE/2.1");
                if (conn.getResponseCode() == 200) {
                    try (InputStream is = conn.getInputStream();
                         java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
                        byte[] buf = new byte[4096];
                        int r;
                        while ((r = is.read(buf)) != -1) baos.write(buf, 0, r);
                        return new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "httpGetSimple error (" + urlStr + "): " + e.getMessage());
            }
            return null;
        }

        @JavascriptInterface
        public String fetchElevationsNative(String latsCsv, String lngsCsv) {
            try {
                String[] lats = latsCsv.split(",");
                String[] lngs = lngsCsv.split(",");
                if (lats.length == 0 || lats.length != lngs.length) return "";

                StringBuilder locPipe = new StringBuilder();
                for (int i = 0; i < lats.length; i++) {
                    if (i > 0) locPipe.append("|");
                    locPipe.append(lats[i].trim()).append(",").append(lngs[i].trim());
                }

                // 1. Primario: OpenTopoData SRTM 30m (hasta 100 pts por petición, sin 429 en 1 consulta)
                String topoRaw = httpGetSimple("https://api.opentopodata.org/v1/srtm30m?locations=" + locPipe);
                if (topoRaw != null && topoRaw.contains("\"results\"")) {
                    JSONObject obj = new JSONObject(topoRaw);
                    JSONArray results = obj.optJSONArray("results");
                    if (results != null && results.length() == lats.length) {
                        JSONArray elevs = new JSONArray();
                        for (int i = 0; i < results.length(); i++) {
                            double ev = results.getJSONObject(i).optDouble("elevation", 0.0);
                            if (Double.isNaN(ev)) ev = 0.0;
                            elevs.put(ev);
                        }
                        JSONObject out = new JSONObject();
                        out.put("elevation", elevs);
                        out.put("provider", "opentopodata-srtm30m");
                        return out.toString();
                    }
                }

                // 2. Respaldo 1: Open-Meteo Elevation
                String meteoRaw = httpGetSimple("https://api.open-meteo.com/v1/elevation?latitude=" + latsCsv + "&longitude=" + lngsCsv);
                if (meteoRaw != null && meteoRaw.contains("\"elevation\"")) {
                    return meteoRaw;
                }

                // 3. Respaldo 2: Open-Elevation
                String oeRaw = httpGetSimple("https://api.open-elevation.com/api/v1/lookup?locations=" + locPipe);
                if (oeRaw != null && oeRaw.contains("\"results\"")) {
                    JSONObject obj = new JSONObject(oeRaw);
                    JSONArray results = obj.optJSONArray("results");
                    if (results != null && results.length() == lats.length) {
                        JSONArray elevs = new JSONArray();
                        for (int i = 0; i < results.length(); i++) {
                            elevs.put(results.getJSONObject(i).optDouble("elevation", 0.0));
                        }
                        JSONObject out = new JSONObject();
                        out.put("elevation", elevs);
                        out.put("provider", "open-elevation");
                        return out.toString();
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "fetchElevationsNative error: " + e.getMessage());
            }
            return "";
        }

        @JavascriptInterface
        public String getGpsLocation() {
            try {
                android.location.LocationManager lm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) {
                    if (androidx.core.content.ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                        androidx.core.content.ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                        List<String> providers = lm.getProviders(true);
                        android.location.Location bestLoc = null;
                        if (providers != null) {
                            for (String provider : providers) {
                                android.location.Location l = lm.getLastKnownLocation(provider);
                                if (l != null && (bestLoc == null || l.getAccuracy() < bestLoc.getAccuracy())) {
                                    bestLoc = l;
                                }
                            }
                        }
                        if (bestLoc != null) {
                            JSONObject json = new JSONObject();
                            json.put("lat", bestLoc.getLatitude());
                            json.put("lng", bestLoc.getLongitude());
                            json.put("accuracy", bestLoc.hasAccuracy() ? bestLoc.getAccuracy() : 15.0);
                            return json.toString();
                        }
                    }
                }
            } catch (Exception ignored) {}
            return "";
        }
    }
}
