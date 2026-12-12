package com.orsaymirror.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    public static final String EXTRA_AUTO_MIRROR = "auto_mirror";

    private static final int REQ_SCREEN_CAPTURE = 5101;
    private static final int REQ_PICK_PHOTO = 5102;
    private static final int REQ_PICK_VIDEO = 5103;
    private static final int REQ_NOTIF_PERM = 5104;

    private static final String PREFS_NAME = "orsay_mirror_mobile_prefs";
    private static final String DEFAULT_TV_IP = "192.168.1.9";

    private WebView webView;
    private SharedPreferences prefs;
    private LocalMirrorServer localServer;
    private MediaProjectionManager projectionManager;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    private int pendingMaxDim = 960;
    private int pendingFps = 20;
    private int pendingQuality = 72;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        localServer = LocalMirrorServer.getInstance(getApplicationContext());
        localServer.start();

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
            }
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF070D18);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new MirrorBridge(), "OrsayMirrorAndroid");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");

        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @SuppressWarnings("deprecation")
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_MIRROR, false)) {
            intent.removeExtra(EXTRA_AUTO_MIRROR);
            if (!localServer.isMirroringActive() && projectionManager != null) {
                pendingMaxDim = 960;
                pendingFps = 20;
                pendingQuality = 72;
                startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE);
            }
            return;
        }

        String action = intent.getAction();
        String type = intent.getType();
        if (Intent.ACTION_SEND.equals(action)) {
            if ("text/plain".equals(type)) {
                String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (sharedText != null) {
                    String trimmed = sharedText.trim();
                    int httpIdx = trimmed.indexOf("http://");
                    if (httpIdx < 0) { httpIdx = trimmed.indexOf("https://"); }
                    if (httpIdx >= 0) {
                        String urlPart = trimmed.substring(httpIdx).split("\\s+")[0];
                        localServer.setCastState("video", urlPart, urlPart, "", "");
                        Toast.makeText(this, "Video baglantisi TV'ye gonderildi!", Toast.LENGTH_SHORT).show();
                    } else {
                        localServer.setCastState("text", "", "", "PAYLASILAN METIN", trimmed);
                    }
                }
                return;
            }
            Uri streamUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (streamUri != null) {
                castSharedUri(streamUri, type);
            }
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            castSharedUri(intent.getData(), type);
        }
    }

    private void castSharedUri(final Uri uri, final String mimeHint) {
        executor.execute(() -> {
            String detectedMime = mimeHint;
            if (detectedMime == null || detectedMime.isEmpty()) {
                detectedMime = getContentResolver().getType(uri);
            }
            final boolean isPhoto = detectedMime != null && detectedMime.startsWith("image/");
            String relUrl = localServer.registerMediaUri(uri, isPhoto ? "image/jpeg" : "video/mp4");
            String name = localServer.getLastMediaName();
            localServer.setCastState(
                isPhoto ? "photo" : "video",
                relUrl,
                (name != null && !name.isEmpty()) ? name : (isPhoto ? "Telefon Fotografi" : "Telefon Filmi"),
                "",
                ""
            );
            runOnUiThread(() -> Toast.makeText(
                MainActivity.this,
                isPhoto ? "Fotograf TV'ye yansitiliyor!" : "Film TV'ye yansitiliyor!",
                Toast.LENGTH_SHORT
            ).show());
        });
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SCREEN_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                Intent svc = new Intent(this, ScreenMirrorService.class);
                svc.setAction(ScreenMirrorService.ACTION_START);
                svc.putExtra(ScreenMirrorService.EXTRA_RESULT_CODE, resultCode);
                svc.putExtra(ScreenMirrorService.EXTRA_DATA_INTENT, data);
                svc.putExtra(ScreenMirrorService.EXTRA_MAX_DIM, pendingMaxDim);
                svc.putExtra(ScreenMirrorService.EXTRA_FPS, pendingFps);
                svc.putExtra(ScreenMirrorService.EXTRA_QUALITY, pendingQuality);
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                notifyJs("window.onMirrorPermissionResult && window.onMirrorPermissionResult(true);");
            } else {
                Toast.makeText(this, "Ekran yansitma izni verilmedi", Toast.LENGTH_SHORT).show();
                notifyJs("window.onMirrorPermissionResult && window.onMirrorPermissionResult(false);");
            }
            return;
        }

        if ((requestCode == REQ_PICK_PHOTO || requestCode == REQ_PICK_VIDEO)
                && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            final boolean isVideo = (requestCode == REQ_PICK_VIDEO);
            executor.execute(() -> {
                String relUrl = localServer.registerMediaUri(uri, isVideo ? "video/mp4" : "image/jpeg");
                String name = localServer.getLastMediaName();
                localServer.setCastState(isVideo ? "video" : "photo", relUrl,
                    (name != null && !name.isEmpty()) ? name : (isVideo ? "Telefon Filmi" : "Telefon Fotografi"), "", "");
                runOnUiThread(() -> Toast.makeText(
                    MainActivity.this,
                    isVideo ? "Film TV'ye gonderildi" : "Fotograf TV'ye gonderildi",
                    Toast.LENGTH_SHORT
                ).show());
            });
        }
    }

    private void notifyJs(final String script) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private static String escapeXml(String s) {
        if (s == null) { return ""; }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private class MirrorBridge {

        @JavascriptInterface
        public String getStatusJson() {
            return localServer.getStatusJson();
        }

        @JavascriptInterface
        public String getLastMediaFullUrl() {
            return localServer.getLastMediaFullUrl();
        }

        @JavascriptInterface
        public String getTvIp() {
            return prefs.getString("tv_ip", DEFAULT_TV_IP);
        }

        @JavascriptInterface
        public void setTvIp(String ip) {
            if (ip != null && !ip.trim().isEmpty()) {
                prefs.edit().putString("tv_ip", ip.trim()).apply();
            }
        }

        @JavascriptInterface
        public void startScreenMirror(int maxDim, int fps, int quality) {
            pendingMaxDim = maxDim > 0 ? maxDim : 960;
            pendingFps = fps > 0 ? fps : 20;
            pendingQuality = quality > 0 ? quality : 72;
            runOnUiThread(() -> {
                if (projectionManager != null) {
                    startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE);
                }
            });
        }

        @JavascriptInterface
        public void updateMirrorConfig(int maxDim, int fps, int quality) {
            Intent svc = new Intent(MainActivity.this, ScreenMirrorService.class);
            svc.setAction(ScreenMirrorService.ACTION_UPDATE_CONFIG);
            svc.putExtra(ScreenMirrorService.EXTRA_MAX_DIM, maxDim);
            svc.putExtra(ScreenMirrorService.EXTRA_FPS, fps);
            svc.putExtra(ScreenMirrorService.EXTRA_QUALITY, quality);
            startService(svc);
        }

        @JavascriptInterface
        public void stopScreenMirror() {
            Intent svc = new Intent(MainActivity.this, ScreenMirrorService.class);
            svc.setAction(ScreenMirrorService.ACTION_STOP);
            startService(svc);
            localServer.setCastState("idle", "", "", "", "");
        }

        @JavascriptInterface
        public void pickPhoto() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                startActivityForResult(i, REQ_PICK_PHOTO);
            });
        }

        @JavascriptInterface
        public void pickVideo() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("video/*");
                startActivityForResult(i, REQ_PICK_VIDEO);
            });
        }

        @JavascriptInterface
        public void sendText(String title, String body) {
            localServer.setCastState("text", "", "", title, body);
        }

        @JavascriptInterface
        public void castUrl(String mode, String url) {
            localServer.setCastState(mode, url, url, "", "");
        }

        @JavascriptInterface
        public void sendCommand(String cmdType) {
            localServer.enqueueCommand(cmdType);
        }

        @JavascriptInterface
        public void showToast(final String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void directUpnpAsync(final String reqId, final String tvIp, final String action, final String argVal) {
            executor.execute(() -> {
                String path = "/smp_13_";
                String urn = "urn:schemas-upnp-org:service:RenderingControl:1";
                String soapActionName;
                String innerXml;

                if ("setVolume".equals(action)) {
                    soapActionName = "SetVolume";
                    innerXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>" + escapeXml(argVal) + "</DesiredVolume>";
                } else if ("setMute".equals(action)) {
                    soapActionName = "SetMute";
                    innerXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>" + ("1".equals(argVal) ? "1" : "0") + "</DesiredMute>";
                } else if ("dlnaPlay".equals(action)) {
                    path = "/smp_19_";
                    urn = "urn:schemas-upnp-org:service:AVTransport:1";
                    soapActionName = "SetAVTransportURI";
                    innerXml = "<InstanceID>0</InstanceID><CurrentURI>" + escapeXml(argVal) + "</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>";
                } else {
                    soapActionName = "GetVolume";
                    innerXml = "<InstanceID>0</InstanceID><Channel>Master</Channel>";
                }

                String envelope =
                    "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                    "<s:Body><u:" + soapActionName + " xmlns:u=\"" + urn + "\">" + innerXml + "</u:" + soapActionName + "></s:Body></s:Envelope>";

                int status = sendSoap(tvIp, 7676, path, urn, soapActionName, envelope);
                if (status == 200 && "dlnaPlay".equals(action)) {
                    String playEnv =
                        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body><u:Play xmlns:u=\"" + urn + "\"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>";
                    status = sendSoap(tvIp, 7676, path, urn, "Play", playEnv);
                }
                String msg = Base64.encodeToString(
                    ("{\"ok\":" + (status >= 200 && status < 300) + ",\"status\":" + status + "}").getBytes(StandardCharsets.UTF_8),
                    Base64.NO_WRAP
                );
                notifyJs("window.onAndroidHttpResult && window.onAndroidHttpResult('" + reqId + "'," + status + ",'" + msg + "');");
            });
        }

        private int sendSoap(String tvIp, int port, String path, String urn, String action, String body) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://" + tvIp + ":" + port + path);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(4500);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                conn.setRequestProperty("SOAPACTION", "\"" + urn + "#" + action + "\"");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
                return conn.getResponseCode();
            } catch (Exception e) {
                return 0;
            } finally {
                if (conn != null) { conn.disconnect(); }
            }
        }
    }
}
