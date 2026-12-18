package cat.espeleoclubtortosa.gpscova;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Funcions que la pàgina web (assets/www) pot cridar com a GPS.xxx(). */
public class Bridge {

    final MainActivity a;

    Bridge(MainActivity a) { this.a = a; }

    File recDir() { return new File(a.getFilesDir(), "recs"); }

    boolean granted(String p) {
        return a.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    // ---------- informació del mòbil, sensors i permisos ----------
    @JavascriptInterface public String info() {
        JSONObject o = new JSONObject();
        try {
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("android", Build.VERSION.RELEASE);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("version", RecService.versionName(a));

            SensorManager sm = (SensorManager) a.getSystemService(Context.SENSOR_SERVICE);
            JSONObject ss = new JSONObject();
            int[] types = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD,
                    Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_PRESSURE,
                    Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR};
            String[] keys = {"acc", "gyro", "mag", "rot", "grot", "baro", "stepc", "stepd"};
            for (int i = 0; i < types.length; i++) {
                Sensor s = sm.getDefaultSensor(types[i]);
                ss.put(keys[i], s == null ? "" : (s.getName() + " · " + s.getVendor()));
            }
            o.put("sensors", ss);

            o.put("permAct", Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACTIVITY_RECOGNITION));
            o.put("permNotif", Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS));
            PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
            o.put("battOk", pm.isIgnoringBatteryOptimizations(a.getPackageName()));
            o.put("error", RecService.lastError == null ? "" : RecService.lastError);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    @JavascriptInterface public void askPerms() {
        a.runOnUiThread(new Runnable() { @Override public void run() {
            List<String> p = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION))
                p.add(Manifest.permission.ACTIVITY_RECOGNITION);
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                p.add(Manifest.permission.POST_NOTIFICATIONS);
            if (!p.isEmpty()) a.requestPermissions(p.toArray(new String[0]), 1);
            else a.js("window.onResumeApp && onResumeApp()");
        }});
    }

    @JavascriptInterface public void askBattery() {
        a.runOnUiThread(new Runnable() { @Override public void run() {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
            } catch (Exception e) {
                try { a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (Exception ignored) { }
            }
        }});
    }

    @JavascriptInterface public void appSettings() {
        a.runOnUiThread(new Runnable() { @Override public void run() {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
            } catch (Exception ignored) { }
        }});
    }

    // ---------- gravació ----------
    @JavascriptInterface public String start(String label) {
        RecService s = RecService.inst;
        if (s != null && s.rec) return "ok";
        try {
            Intent i = new Intent(a, RecService.class)
                    .setAction(RecService.ACT_START)
                    .putExtra("label", label == null ? "" : label);
            a.startForegroundService(i);
            return "ok";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    @JavascriptInterface public void stop() {
        RecService s = RecService.inst;
        if (s != null) s.requestStop();
    }

    @JavascriptInterface public void mark(String text) {
        RecService s = RecService.inst;
        if (s != null) s.mark(text == null ? "" : text);
    }

    @JavascriptInterface public String status() {
        RecService s = RecService.inst;
        if (s != null) return s.statusJson();
        return "{\"rec\":false}";
    }

    // ---------- fitxers ----------
    @JavascriptInterface public String list() {
        JSONArray arr = new JSONArray();
        File[] fs = recDir().listFiles();
        if (fs != null) {
            Arrays.sort(fs, (x, y) -> y.getName().compareTo(x.getName()));
            RecService s = RecService.inst;
            String active = (s != null && s.rec) ? s.fileName : null;
            for (File f : fs) {
                if (!f.isFile()) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("size", f.length());
                    o.put("mtime", f.lastModified());
                    o.put("active", f.getName().equals(active));
                    arr.put(o);
                } catch (JSONException ignored) { }
            }
        }
        return arr.toString();
    }

    File safeFile(String name) {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("..")) return null;
        File f = new File(recDir(), name);
        return f.isFile() ? f : null;
    }

    @JavascriptInterface public String share(String name) {
        final File f = safeFile(name);
        if (f == null) return "no existeix";
        try {
            Uri u = FileProvider.getUriForFile(a, a.getPackageName() + ".files", f);
            final Intent i = new Intent(Intent.ACTION_SEND)
                    .setType("application/gzip")
                    .putExtra(Intent.EXTRA_STREAM, u)
                    .putExtra(Intent.EXTRA_SUBJECT, f.getName())
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            a.runOnUiThread(new Runnable() { @Override public void run() {
                a.startActivity(Intent.createChooser(i, "Enviar la gravació"));
            }});
            return "ok";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    @JavascriptInterface public boolean del(String name) {
        File f = safeFile(name);
        if (f == null) return false;
        RecService s = RecService.inst;
        if (s != null && s.rec && f.getName().equals(s.fileName)) return false;
        return f.delete();
    }
}
