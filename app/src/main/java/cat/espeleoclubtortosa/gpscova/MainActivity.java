package cat.espeleoclubtortosa.gpscova;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {

    WebView wv;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(0xFF0B1117);
        getWindow().setNavigationBarColor(0xFF0B1117);

        wv = new WebView(this);
        wv.setBackgroundColor(0xFF0B1117);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        wv.setWebViewClient(new WebViewClient());
        wv.addJavascriptInterface(new Bridge(this), "GPS");
        wv.loadUrl("file:///android_asset/www/index.html");
        setContentView(wv);
    }

    void js(final String code) {
        runOnUiThread(new Runnable() { @Override public void run() {
            if (wv != null) wv.evaluateJavascript(code, null);
        }});
    }

    @Override protected void onResume() {
        super.onResume();
        js("window.onResumeApp && onResumeApp()");
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        js("window.onResumeApp && onResumeApp()");
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        // No tanquem l'app: la gravació continua igualment, però així no es perd la pantalla.
        moveTaskToBack(true);
    }

    @Override protected void onDestroy() {
        if (wv != null) { wv.removeJavascriptInterface("GPS"); wv.destroy(); wv = null; }
        super.onDestroy();
    }
}
