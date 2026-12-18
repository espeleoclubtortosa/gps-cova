package cat.espeleoclubtortosa.gpscova;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class MainActivity extends Activity {

    WebView wv;
    String pickKind = null;
    static final int REQ_PICK = 7;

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
        wv.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u == null || !"dades.gpscova".equals(u.getHost())) return null;
                return serveData(u.getPath());
            }
        });
        wv.addJavascriptInterface(new Bridge(this), "GPS");
        wv.loadUrl("file:///android_asset/www/index.html");
        setContentView(wv);
    }

    void js(final String code) {
        runOnUiThread(new Runnable() { @Override public void run() {
            if (wv != null) wv.evaluateJavascript(code, null);
        }});
    }

    void pickFile(String kind) {
        pickKind = kind;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            js("window.onPicked && onPicked(" + q(kind) + ",false," + q("No s'ha pogut obrir el selector") + ")");
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK) return;
        final String kind = pickKind;
        pickKind = null;
        if (kind == null) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            js("window.onPicked && onPicked(" + q(kind) + ",false,'')");
            return;
        }
        final Uri u = data.getData();
        new Thread(new Runnable() { @Override public void run() {
            String err = null;
            try {
                File dir = new File(getFilesDir(), "import");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File tmp = new File(dir, kind + ".tmp");
                long total = 0;
                try (InputStream in = getContentResolver().openInputStream(u);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new Exception("no es pot llegir");
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        total += r;
                        if (total > 300L * 1024 * 1024) throw new Exception("fitxer massa gran");
                        out.write(buf, 0, r);
                    }
                }
                if ("dades".equals(kind)) {
                    try { installData(tmp); } finally { //noinspection ResultOfMethodCallIgnored
                        tmp.delete(); }
                } else {
                    File dst = new File(dir, kind + ".json");
                    //noinspection ResultOfMethodCallIgnored
                    dst.delete();
                    if (!tmp.renameTo(dst)) throw new Exception("no s'ha pogut desar");
                }
            } catch (Exception e) {
                err = e.getMessage() == null ? "error" : e.getMessage();
            }
            js("window.onPicked && onPicked(" + q(kind) + "," + (err == null) + "," + q(err == null ? "" : err) + ")");
        }}).start();
    }

    /** Serveix les tessel·les de la topo importada (https://dades.gpscova/tiles/...) des de files/dades. */
    WebResourceResponse serveData(String path) {
        Map<String, String> hdr = new HashMap<>();
        hdr.put("Access-Control-Allow-Origin", "*");
        hdr.put("Cache-Control", "max-age=86400");
        try {
            if (path == null || path.contains("..") || !path.matches("/[A-Za-z0-9_./-]{1,200}")) throw new Exception("ruta");
            File f = new File(new File(getFilesDir(), "dades"), path.substring(1));
            if (!f.isFile()) throw new Exception("no hi és");
            String mime = path.endsWith(".png") ? "image/png" : path.endsWith(".webp") ? "image/webp"
                    : (path.endsWith(".jpg") || path.endsWith(".jpeg")) ? "image/jpeg" : "application/octet-stream";
            return new WebResourceResponse(mime, null, 200, "OK", hdr, new BufferedInputStream(new FileInputStream(f)));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", hdr, null);
        }
    }

    static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteRec(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** Descomprimeix el paquet de dades de la cova a files/dades (substitueix l'anterior). */
    void installData(File zip) throws Exception {
        File base = getFilesDir();
        File tmp = new File(base, "dades.new");
        deleteRec(tmp);
        //noinspection ResultOfMethodCallIgnored
        tmp.mkdirs();
        String root = tmp.getCanonicalPath() + File.separator;
        int n = 0;
        try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                if (e.isDirectory() || name.startsWith("__MACOSX") || name.contains("/._") || name.startsWith("._") || name.endsWith(".DS_Store")) continue;
                File out = new File(tmp, name);
                if (!out.getCanonicalPath().startsWith(root)) throw new Exception("fitxer no vàlid dins el zip");
                //noinspection ResultOfMethodCallIgnored
                out.getParentFile().mkdirs();
                try (OutputStream os = new FileOutputStream(out)) {
                    int r;
                    while ((r = zin.read(buf)) > 0) os.write(buf, 0, r);
                }
                n++;
            }
        }
        // si el zip té una carpeta arrel (p. ex. dades_vallina_gpscova/), la fem servir
        File pol = new File(tmp, "poligonal.json");
        File src = tmp;
        if (!pol.isFile()) {
            File[] ch = tmp.listFiles();
            if (ch != null && ch.length == 1 && ch[0].isDirectory() && new File(ch[0], "poligonal.json").isFile()) src = ch[0];
            else { deleteRec(tmp); throw new Exception("el paquet no té poligonal.json (" + n + " fitxers)"); }
        }
        File dst = new File(base, "dades");
        deleteRec(dst);
        if (!src.renameTo(dst)) { deleteRec(tmp); throw new Exception("no s'ha pogut desar"); }
        deleteRec(tmp);
    }

    static String q(String s) {
        return "'" + (s == null ? "" : s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")) + "'";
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
