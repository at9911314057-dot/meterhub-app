package com.meterhub.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.JavascriptInterface;
import android.app.DownloadManager;
import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * MeterHub Android shell.
 *
 * It shows the MeterHub website in a WebView (so the whole UI is identical to the browser)
 * and adds a native USB-serial bridge for the optical probe. The web page talks to it through
 * the "MeterHubUsb" JavaScript object; the native side pushes incoming bytes back with
 * window.__mhUsbRx(hex) and status with window.__mhUsbEvent(name). All DLMS logic stays on
 * the server, exactly as in the browser; this app only pipes raw bytes to and from the cable.
 */
public class MainActivity extends Activity {

    private static final String TAG = "MeterHub";
    private static final String ACTION_USB_PERMISSION = "com.meterhub.app.USB_PERMISSION";

    private WebView webView;

    // USB serial state. Touched from the binder thread (JS calls), the main thread (receiver)
    // and the IO thread (reads), so guard with the monitor and volatiles.
    private volatile UsbSerialPort port;
    private volatile SerialInputOutputManager io;
    private volatile UsbSerialDriver pendingDriver;
    private volatile int pendingBaud = 9600;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new UsbBridge(), "MeterHubUsb");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return false; // keep every navigation inside the app
            }
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    Toast.makeText(MainActivity.this,
                            "Cannot reach MeterHub. Check the phone's internet, then pull down to retry.",
                            Toast.LENGTH_LONG).show();
                }
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                // Persist the login cookie to disk so it survives the app being closed.
                CookieManager.getInstance().flush();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "web: " + m.message() + " @" + m.lineNumber());
                return true;
            }
        });

        // Let CSV / PDF exports from the UI download through the system DownloadManager.
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String ua, String disp, String mime, long len) {
                try {
                    DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                    r.setMimeType(mime);
                    r.allowScanningByMediaScanner();
                    r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    String name = URLUtilGuess(url, disp, mime);
                    r.setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, name);
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    if (dm != null) dm.enqueue(r);
                    Toast.makeText(MainActivity.this, "Downloading " + name, Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });

        // USB permission result + unplug notifications.
        IntentFilter f = new IntentFilter(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, f);
        }

        webView.loadUrl(getString(R.string.server_url));
    }

    private static String URLUtilGuess(String url, String disp, String mime) {
        try {
            String n = android.webkit.URLUtil.guessFileName(url, disp, mime);
            return (n == null || n.isEmpty()) ? ("meterhub-" + System.currentTimeMillis()) : n;
        } catch (Exception e) {
            return "meterhub-" + System.currentTimeMillis();
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();   // keep the login across app restarts
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(usbReceiver); } catch (Exception ignore) {}
        closeQuiet();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // ---- JS -> native bridge ------------------------------------------------

    class UsbBridge {

        @JavascriptInterface
        public String hello() {
            return "mhusb1";
        }

        @JavascriptInterface
        public String appVersion() {
            return BuildConfig.VERSION_NAME;
        }

        @JavascriptInterface
        public String list() {
            JSONArray arr = new JSONArray();
            try {
                UsbManager m = (UsbManager) getSystemService(Context.USB_SERVICE);
                List<UsbSerialDriver> ds = UsbSerialProber.getDefaultProber().findAllDrivers(m);
                for (UsbSerialDriver d : ds) {
                    UsbDevice dev = d.getDevice();
                    JSONObject o = new JSONObject();
                    o.put("name", d.getClass().getSimpleName().replace("SerialDriver", ""));
                    o.put("vid", dev.getVendorId());
                    o.put("pid", dev.getProductId());
                    arr.put(o);
                }
            } catch (Exception e) {
                Log.e(TAG, "list", e);
            }
            return arr.toString();
        }

        /** Returns "ok" (opened), "perm" (asked for permission; wait for __mhUsbEvent),
         *  "none" (no cable), or "err:<msg>". */
        @JavascriptInterface
        public String open(int baud) {
            try {
                UsbManager m = (UsbManager) getSystemService(Context.USB_SERVICE);
                List<UsbSerialDriver> ds = UsbSerialProber.getDefaultProber().findAllDrivers(m);
                if (ds.isEmpty()) return "none";
                UsbSerialDriver d = ds.get(0);
                if (!m.hasPermission(d.getDevice())) {
                    pendingDriver = d;
                    pendingBaud = baud;
                    requestPermission(m, d.getDevice());
                    return "perm";
                }
                return doOpen(d, baud);
            } catch (Exception e) {
                return "err:" + safe(e.getMessage());
            }
        }

        @JavascriptInterface
        public String setBaud(int baud) {
            try {
                UsbSerialPort p = port;
                if (p == null) return "err:not open";
                p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                return "ok";
            } catch (Exception e) {
                return "err:" + safe(e.getMessage());
            }
        }

        @JavascriptInterface
        public String write(String hexStr) {
            try {
                UsbSerialPort p = port;
                if (p == null) return "err:not open";
                byte[] b = hexToBytes(hexStr);
                p.write(b, 2000);
                return "ok";
            } catch (Exception e) {
                return "err:" + safe(e.getMessage());
            }
        }

        @JavascriptInterface
        public String close() {
            closeQuiet();
            return "ok";
        }
    }

    private void requestPermission(UsbManager m, UsbDevice dev) {
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, intent, flags);
        m.requestPermission(dev, pi);
    }

    private synchronized String doOpen(UsbSerialDriver d, int baud) {
        closeQuiet();
        try {
            UsbManager m = (UsbManager) getSystemService(Context.USB_SERVICE);
            UsbDeviceConnection conn = m.openDevice(d.getDevice());
            if (conn == null) return "err:could not open the device (permission refused or cable busy)";
            UsbSerialPort p = d.getPorts().get(0);
            p.open(conn);
            p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try { p.setDTR(true); p.setRTS(true); } catch (Exception ignore) {}
            port = p;
            io = new SerialInputOutputManager(p, ioListener);
            io.start();
            return "ok";
        } catch (Exception e) {
            closeQuiet();
            return "err:" + safe(e.getMessage());
        }
    }

    private synchronized void closeQuiet() {
        SerialInputOutputManager m = io;
        io = null;
        if (m != null) { try { m.stop(); } catch (Exception ignore) {} }
        UsbSerialPort p = port;
        port = null;
        if (p != null) { try { p.close(); } catch (Exception ignore) {} }
    }

    private final SerialInputOutputManager.Listener ioListener = new SerialInputOutputManager.Listener() {
        @Override
        public void onNewData(final byte[] data) {
            if (data == null || data.length == 0) return;
            final String h = bytesToHex(data);
            runOnUiThread(new Runnable() {
                public void run() {
                    if (webView != null)
                        webView.evaluateJavascript("window.__mhUsbRx&&window.__mhUsbRx('" + h + "')", null);
                }
            });
        }
        @Override
        public void onRunError(Exception e) {
            final String msg = safe(e == null ? "read error" : e.getMessage());
            runOnUiThread(new Runnable() {
                public void run() {
                    if (webView != null)
                        webView.evaluateJavascript("window.__mhUsbEvent&&window.__mhUsbEvent('err:" + msg + "')", null);
                }
            });
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbSerialDriver d = pendingDriver;
                pendingDriver = null;
                if (granted && d != null) {
                    String r = doOpen(d, pendingBaud);
                    final String ev = "ok".equals(r) ? "opened" : ("err:" + safe(r.startsWith("err:") ? r.substring(4) : r));
                    fireEvent(ev);
                } else {
                    fireEvent("perm_denied");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (port != null) {
                    closeQuiet();
                    fireEvent("closed");
                }
            }
        }
    };

    private void fireEvent(final String ev) {
        runOnUiThread(new Runnable() {
            public void run() {
                if (webView != null)
                    webView.evaluateJavascript("window.__mhUsbEvent&&window.__mhUsbEvent('" + ev + "')", null);
            }
        });
    }

    // ---- helpers ------------------------------------------------------------

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String bytesToHex(byte[] b) {
        char[] c = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            c[i * 2] = HEX[v >>> 4];
            c[i * 2 + 1] = HEX[v & 0x0f];
        }
        return new String(c);
    }

    private static byte[] hexToBytes(String s) {
        if (s == null) return new byte[0];
        s = s.trim();
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++)
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    /** Keep only characters that are safe inside a single-quoted JS string. */
    private static String safe(String s) {
        if (s == null) return "error";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length() && out.length() < 160; i++) {
            char c = s.charAt(i);
            if (c == '\'' || c == '\\' || c == '\n' || c == '\r') c = ' ';
            out.append(c);
        }
        return out.toString();
    }
}
