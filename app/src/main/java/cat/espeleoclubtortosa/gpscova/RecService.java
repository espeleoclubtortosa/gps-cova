package cat.espeleoclubtortosa.gpscova;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Servei en primer pla que grava els sensors amb la pantalla apagada.
 * Format del fitxer (CSV comprimit .csv.gz), una línia per mostra:
 *   A,t,ax,ay,az            acceleròmetre (m/s², amb gravetat)
 *   G,t,gx,gy,gz            giroscopi (rad/s)
 *   M,t,mx,my,mz,acc        magnetòmetre (µT) i precisió 0-3
 *   R,t,x,y,z,w,az,pitch,roll,accDeg,acc   orientació amb brúixola (graus)
 *   Q,t,x,y,z,w,az,pitch,roll              orientació només giroscopi (sense brúixola)
 *   P,t,hPa                 baròmetre
 *   S,t                     passa (detector)
 *   C,t,total               comptador de passes del sistema
 *   B,t,%                   bateria
 *   W,t,epoch_ms            hora real (per sincronitzar)
 *   H,t,h,hm,hg,eix         a cada passa: rumb fusionat, rumb brúixola, rumb giroscopi (continus)
 *   E,t,...                 estimació del motor GPS (t de la passa, x, y, z, confiança %)
 *   K,t,tipus,text          marques: start, end, mark, gap, screen_off, screen_on, axis, buzz
 * t = mil·lisegons des de l'inici de la gravació.
 */
public class RecService extends Service implements SensorEventListener {

    public static final String ACT_START = "cat.espeleoclubtortosa.gpscova.START";
    static final String CH = "rec";
    static final int NID = 1;

    static volatile RecService inst;
    static volatile String lastError = null;

    // ---- estat (el llegeix la UI) ----
    volatile boolean rec = false;
    volatile long t0Wall, t0Ns, lastDur;
    volatile String fileName, label;
    volatile long nA, nG, nM, nR, nQ, nP, nS, nC, nK;
    volatile long stepsDet;
    volatile float stepCnt0 = -1, stepCnt = -1;
    volatile float az = Float.NaN, azAcc = Float.NaN, gaz = Float.NaN, magAcc = -1;
    volatile float p0 = Float.NaN, p = Float.NaN;
    volatile long gaps, maxGapMs, lastA = -1;
    volatile int battery = -1, battery0 = -1;
    volatile int screenOffs;
    long ticks;

    // ---- detector de passes per programari (si el mòbil no en té) ----
    volatile boolean swStep;
    float swSm = 9.81f, swBase = 9.81f;
    boolean swUp;
    long swLast = -1000;

    HandlerThread ht;
    Handler h;
    final Handler main = new Handler(Looper.getMainLooper());
    SensorManager sm;
    PowerManager.WakeLock wl;
    Writer w;
    File file;
    BroadcastReceiver scr;
    final float[] rm = new float[9];
    final float[] ori = new float[3];

    // ---- rumb continu per al GPS ----
    final float[] rmM = new float[9];
    final float[] rmG = new float[9];
    boolean haveM, haveG, axisInit, fOk;
    int axis = 1;            // 1 = eix Y del mòbil, 2 = eix Z
    float offM, offG, fOff;  // correcció de continuïtat en canviar d'eix i diferència brúixola-giroscopi
    volatile float hFused = Float.NaN, hMagC = Float.NaN, hGyroC = Float.NaN;
    final ArrayList<double[]> steps = new ArrayList<>();   // [t, h, hm, hg]

    // ---- avisos (vibració + so) ----
    volatile int remindSteps;
    volatile long remindMs;
    volatile int confStepIdx, buzzStepIdx;
    volatile long confT, buzzT;

    @Override public void onCreate() {
        super.onCreate();
        inst = this;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && ACT_START.equals(i.getAction()) && !rec) {
            startRec(i.getStringExtra("label"));
        } else if (!rec) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    // ================= inici =================
    void startRec(String lbl) {
        lastError = null;
        label = lbl == null ? "" : lbl.trim();
        createChannel();
        try {
            Notification n = buildNotif("Iniciant…");
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            } else {
                startForeground(NID, n);
            }
        } catch (Exception e) {
            lastError = "No s'ha pogut iniciar el servei: " + e.getMessage();
            stopSelf();
            return;
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gpscova:rec");
        wl.acquire(12L * 60 * 60 * 1000); // com a màxim 12 h

        ht = new HandlerThread("gpscova-sensors", Process.THREAD_PRIORITY_DISPLAY);
        ht.start();
        h = new Handler(ht.getLooper());

        nA = nG = nM = nR = nQ = nP = nS = nC = nK = 0;
        stepsDet = 0; stepCnt0 = -1; stepCnt = -1;
        az = Float.NaN; azAcc = Float.NaN; gaz = Float.NaN; magAcc = -1;
        p0 = Float.NaN; p = Float.NaN;
        gaps = 0; maxGapMs = 0; lastA = -1;
        battery = -1; battery0 = -1; screenOffs = 0; ticks = 0; lastDur = 0;
        haveM = haveG = axisInit = fOk = false; axis = 1; offM = offG = fOff = 0;
        hFused = hMagC = hGyroC = Float.NaN;
        synchronized (steps) { steps.clear(); }
        remindSteps = 0; remindMs = 0; confStepIdx = 0; buzzStepIdx = 0; confT = 0; buzzT = 0;

        t0Wall = System.currentTimeMillis();
        t0Ns = SystemClock.elapsedRealtimeNanos();

        File dir = new File(getFilesDir(), "recs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        fileName = "gpscova_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(t0Wall)) + ".csv.gz";
        file = new File(dir, fileName);
        try {
            w = new BufferedWriter(new OutputStreamWriter(
                    new GZIPOutputStream(new FileOutputStream(file), 65536, true),
                    StandardCharsets.UTF_8), 65536);
        } catch (IOException e) {
            lastError = "No s'ha pogut crear el fitxer: " + e.getMessage();
            cleanupAndStop();
            return;
        }

        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);

        ln("# gps-cova v1");
        ln("# inici," + new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(new Date(t0Wall)) + "," + t0Wall);
        ln("# lloc," + clean(label));
        ln("# mobil," + clean(Build.MANUFACTURER + " " + Build.MODEL) + ",android " + Build.VERSION.RELEASE + ",sdk " + Build.VERSION.SDK_INT);
        ln("# app," + versionName(this));

        reg(Sensor.TYPE_ACCELEROMETER, 20000, "A");
        reg(Sensor.TYPE_GYROSCOPE, 20000, "G");
        reg(Sensor.TYPE_MAGNETIC_FIELD, 40000, "M");
        reg(Sensor.TYPE_ROTATION_VECTOR, 40000, "R");
        reg(Sensor.TYPE_GAME_ROTATION_VECTOR, 40000, "Q");
        reg(Sensor.TYPE_PRESSURE, 200000, "P");
        reg(Sensor.TYPE_STEP_DETECTOR, SensorManager.SENSOR_DELAY_NORMAL, "S");
        swStep = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) == null;
        swSm = 9.81f; swBase = 9.81f; swUp = false; swLast = -1000;
        if (swStep) ln("# passes,programari (el mòbil no té detector de passes)");
        reg(Sensor.TYPE_STEP_COUNTER, SensorManager.SENSOR_DELAY_NORMAL, "C");

        ln("K,0,start," + clean(label));
        ln("W,0," + t0Wall);

        scr = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent in) {
                final boolean off = Intent.ACTION_SCREEN_OFF.equals(in.getAction());
                if (off) screenOffs++;
                if (h != null) h.post(new Runnable() { @Override public void run() {
                    ln("K," + now() + "," + (off ? "screen_off" : "screen_on") + ",");
                }});
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(scr, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(scr, f);

        rec = true;
        h.postDelayed(tick, 1000);
    }

    void reg(int type, int periodUs, String code) {
        Sensor s = sm.getDefaultSensor(type);
        if (s == null) { ln("# sensor," + code + ",NO"); return; }
        ln("# sensor," + code + "," + clean(s.getName()) + "," + clean(s.getVendor())
                + ",res " + s.getResolution() + ",max " + s.getMaximumRange()
                + ",minDelay " + s.getMinDelay() + ",wakeup " + s.isWakeUpSensor());
        sm.registerListener(this, s, periodUs, 0, h);
    }

    // ================= mostres (fil "gpscova-sensors") =================
    @Override public void onSensorChanged(SensorEvent e) {
        if (!rec || w == null) return;
        long t = (e.timestamp - t0Ns) / 1000000L;
        float[] v = e.values;
        switch (e.sensor.getType()) {
            case Sensor.TYPE_ACCELEROMETER: {
                nA++;
                if (lastA >= 0) {
                    long d = t - lastA;
                    if (d > 500) {
                        gaps++;
                        if (d > maxGapMs) maxGapMs = d;
                        ln("K," + t + ",gap," + d);
                    }
                }
                lastA = t;
                ln("A," + t + "," + f4(v[0]) + "," + f4(v[1]) + "," + f4(v[2]));
                if (swStep) {
                    // pic de l'acceleració total per sobre de la mitjana lenta = una passa
                    float m = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
                    swSm += 0.35f * (m - swSm);
                    swBase += 0.02f * (m - swBase);
                    float dl = swSm - swBase;
                    if (!swUp && dl > 1.1f && t - swLast > 320) { swUp = true; swLast = t; onStep(t); }
                    else if (swUp && dl < 0.25f) swUp = false;
                }
                break;
            }
            case Sensor.TYPE_GYROSCOPE:
                nG++;
                ln("G," + t + "," + f4(v[0]) + "," + f4(v[1]) + "," + f4(v[2]));
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                nM++;
                magAcc = e.accuracy;
                ln("M," + t + "," + f2(v[0]) + "," + f2(v[1]) + "," + f2(v[2]) + "," + e.accuracy);
                break;
            case Sensor.TYPE_ROTATION_VECTOR: {
                nR++;
                orient(v);
                az = deg360(ori[0]);
                System.arraycopy(rm, 0, rmM, 0, 9);
                haveM = true;
                updateHeading();
                azAcc = v.length > 4 && v[4] >= 0 ? (float) Math.toDegrees(v[4]) : Float.NaN;
                ln("R," + t + "," + f4(v[0]) + "," + f4(v[1]) + "," + f4(v[2]) + "," + (v.length > 3 ? f4(v[3]) : "")
                        + "," + f1(az) + "," + f1(deg(ori[1])) + "," + f1(deg(ori[2]))
                        + "," + (Float.isNaN(azAcc) ? "" : f1(azAcc)) + "," + e.accuracy);
                break;
            }
            case Sensor.TYPE_GAME_ROTATION_VECTOR: {
                nQ++;
                orient(v);
                gaz = deg360(ori[0]);
                System.arraycopy(rm, 0, rmG, 0, 9);
                haveG = true;
                ln("Q," + t + "," + f4(v[0]) + "," + f4(v[1]) + "," + f4(v[2]) + "," + (v.length > 3 ? f4(v[3]) : "")
                        + "," + f1(gaz) + "," + f1(deg(ori[1])) + "," + f1(deg(ori[2])));
                break;
            }
            case Sensor.TYPE_PRESSURE:
                nP++;
                p = v[0];
                if (Float.isNaN(p0)) p0 = v[0];
                ln("P," + t + "," + f3(v[0]));
                break;
            case Sensor.TYPE_STEP_DETECTOR:
                onStep(t);
                break;
            case Sensor.TYPE_STEP_COUNTER:
                nC++;
                stepCnt = v[0];
                if (stepCnt0 < 0) stepCnt0 = v[0];
                ln("C," + t + "," + (long) v[0]);
                break;
            default:
                break;
        }
    }

    void onStep(long t) {
        nS++;
        stepsDet++;
        ln("S," + t + (swStep ? ",sw" : ""));
        synchronized (steps) { steps.add(new double[]{t, hFused, hMagC, hGyroC}); }
        ln("H," + t + "," + f1(hFused) + "," + f1(hMagC) + "," + f1(hGyroC) + "," + axis);
        checkRemind();
    }

    @Override public void onAccuracyChanged(Sensor s, int accuracy) {
        if (!rec || w == null) return;
        ln("K," + now() + ",accuracy," + s.getType() + " " + accuracy);
    }

    void orient(float[] v) {
        float[] q = v.length > 4 ? new float[]{v[0], v[1], v[2], v[3]} : v;
        SensorManager.getRotationMatrixFromVector(rm, q);
        SensorManager.getOrientation(rm, ori);
    }

    // ================= cada segon (fil "gpscova-sensors") =================
    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!rec) return;
            ticks++;
            long t = now();
            if (ticks % 60 == 1) {
                readBattery();
                ln("B," + t + "," + battery);
                ln("W," + t + "," + System.currentTimeMillis());
            }
            if (ticks % 5 == 0) flushW();
            checkRemind();
            if (ticks % 10 == 0) {
                final String txt = fmtDur(t) + " · " + stepsShown() + " passes"
                        + (gaps > 0 ? " · talls: " + gaps : "");
                main.post(new Runnable() { @Override public void run() { notifyText(txt); } });
            }
            Handler hh = h;
            if (rec && hh != null) hh.postDelayed(this, 1000);
        }
    };

    // ================= rumb continu =================
    void updateHeading() {
        float yh = (float) Math.hypot(rmM[1], rmM[4]);
        float zh = (float) Math.hypot(rmM[2], rmM[5]);
        if (!axisInit) { axis = yh >= zh ? 1 : 2; axisInit = true; }
        int want = axis;
        if (axis == 1 && yh < 0.35f && zh > 0.6f) want = 2;
        else if (axis == 2 && zh < 0.35f && yh > 0.6f) want = 1;
        if (want != axis) {
            // el rumb ha de ser continu encara que canviï l'eix de referència
            offM = norm360(yawAxis(rmM, axis) + offM - yawAxis(rmM, want));
            if (haveG) offG = norm360(yawAxis(rmG, axis) + offG - yawAxis(rmG, want));
            axis = want;
            ln("K," + now() + ",axis," + axis);
        }
        float hm = norm360(yawAxis(rmM, axis) + offM);
        hMagC = hm;
        if (haveG) {
            float hg = norm360(yawAxis(rmG, axis) + offG);
            hGyroC = hg;
            float d = adiff(hm, hg);
            if (!fOk) { fOff = d; fOk = true; }
            else fOff = adiff(fOff + 0.0005f * adiff(d, fOff), 0f);
            hFused = norm360(hg + fOff);
        } else {
            hFused = hm;
        }
    }

    /** Rumb (graus, 0 = nord, sentit horari) de l'eix Y (1) o Z (2) del mòbil. */
    static float yawAxis(float[] r, int ax) {
        double e = ax == 1 ? r[1] : r[2];
        double n = ax == 1 ? r[4] : r[5];
        return (float) Math.toDegrees(Math.atan2(e, n));
    }

    static float norm360(float a) { a = a % 360f; return a < 0 ? a + 360f : a; }

    static float adiff(float a, float b) { return ((a - b) % 360f + 540f) % 360f - 180f; }

    // ================= avisos =================
    void checkRemind() {
        if (!rec) return;
        int n;
        synchronized (steps) { n = steps.size(); }
        long t = now();
        boolean due = false;
        if (remindSteps > 0 && n - confStepIdx >= remindSteps && n - buzzStepIdx >= Math.max(20, remindSteps / 2)) due = true;
        if (remindMs > 0 && t - confT >= remindMs && t - buzzT >= 3 * 60000L) due = true;
        if (due) {
            buzzStepIdx = n;
            buzzT = t;
            ln("K," + t + ",buzz,");
            main.post(new Runnable() { @Override public void run() { buzz(); } });
        }
    }

    void buzz() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 500, 250, 500, 250, 500}, -1));
        } catch (Exception ignored) { }
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_ALARM, 90);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 1200);
            main.postDelayed(new Runnable() { @Override public void run() { tg.release(); } }, 2000);
        } catch (Exception ignored) { }
    }

    // ================= GPS: passes, avisos i estimacions (des de la UI) =================
    public String stepsJson(int from) {
        StringBuilder sb = new StringBuilder(256);
        synchronized (steps) {
            int n = steps.size();
            if (from < 0) from = 0;
            sb.append("{\"n\":").append(n).append(",\"s\":[");
            for (int i = from; i < n; i++) {
                double[] s = steps.get(i);
                if (i > from) sb.append(',');
                sb.append('[').append((long) s[0]);
                for (int k = 1; k < 4; k++) {
                    sb.append(',');
                    if (Double.isNaN(s[k])) sb.append("null"); else sb.append(Math.round(s[k] * 10) / 10.0);
                }
                sb.append(']');
            }
            sb.append("]}");
        }
        return sb.toString();
    }

    public void setRemind(int st, int minutes) {
        remindSteps = Math.max(0, st);
        remindMs = Math.max(0, minutes) * 60000L;
    }

    public void confirmed() {
        synchronized (steps) { confStepIdx = steps.size(); }
        confT = now();
        buzzStepIdx = confStepIdx;
        buzzT = confT;
    }

    public void est(final String csv) {
        if (!rec || h == null || csv == null) return;
        final String c = csv.replaceAll("[^0-9.,\\-]", "");
        h.post(new Runnable() { @Override public void run() { ln("E," + c); } });
    }

    public void testBuzz() { main.post(new Runnable() { @Override public void run() { buzz(); } }); }

    // ================= marques i aturada (des de la UI) =================
    public void mark(final String text) {
        if (!rec || h == null) return;
        h.post(new Runnable() { @Override public void run() {
            nK++;
            ln("K," + now() + ",mark," + clean(text));
            flushW();
        }});
    }

    public void requestStop() {
        if (!rec) { cleanupAndStop(); return; }
        lastDur = now();
        rec = false;
        final Handler hh = h;
        hh.post(new Runnable() { @Override public void run() {
            try { sm.unregisterListener(RecService.this); } catch (Exception ignored) { }
            readBattery();
            long t = now();
            lnForce("B," + t + "," + battery);
            lnForce("K," + t + ",end,");
            closeW();
            main.post(new Runnable() { @Override public void run() { cleanupAndStop(); } });
        }});
    }

    void cleanupAndStop() {
        rec = false;
        if (sm != null) { try { sm.unregisterListener(this); } catch (Exception ignored) { } }
        if (scr != null) { try { unregisterReceiver(scr); } catch (Exception ignored) { } scr = null; }
        if (wl != null && wl.isHeld()) { try { wl.release(); } catch (Exception ignored) { } }
        wl = null;
        if (ht != null) { ht.quitSafely(); ht = null; }
        h = null;
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Exception ignored) { }
        stopSelf();
    }

    @Override public void onDestroy() {
        if (rec) {
            // L'han aturat sense passar per requestStop: tanquem el fitxer igualment.
            rec = false;
            if (sm != null) { try { sm.unregisterListener(this); } catch (Exception ignored) { } }
            lnForce("K," + now() + ",killed,");
            closeW();
        }
        if (scr != null) { try { unregisterReceiver(scr); } catch (Exception ignored) { } scr = null; }
        if (wl != null && wl.isHeld()) { try { wl.release(); } catch (Exception ignored) { } }
        if (ht != null) { ht.quitSafely(); ht = null; }
        if (inst == this) inst = null;
        super.onDestroy();
    }

    // ================= estat en JSON per a la UI =================
    public String statusJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("rec", rec);
            o.put("file", fileName == null ? "" : fileName);
            o.put("label", label == null ? "" : label);
            o.put("dur", rec ? now() : lastDur);
            o.put("nA", nA); o.put("nG", nG); o.put("nM", nM); o.put("nR", nR); o.put("nQ", nQ);
            o.put("nP", nP); o.put("nS", nS); o.put("nC", nC); o.put("nK", nK);
            o.put("stepsDet", stepsDet);
            o.put("swStep", swStep);
            o.put("stepsCnt", stepCnt >= 0 && stepCnt0 >= 0 ? (long) (stepCnt - stepCnt0) : -1);
            putF(o, "az", az);
            putF(o, "azAcc", azAcc);
            putF(o, "gaz", gaz);
            putF(o, "h", hFused);
            o.put("axis", axis);
            o.put("magAcc", (int) magAcc);
            putF(o, "p", p);
            if (!Float.isNaN(p) && !Float.isNaN(p0)) {
                putF(o, "dz", SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, p)
                        - SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, p0));
            }
            o.put("gaps", gaps);
            o.put("maxGap", maxGapMs);
            o.put("bat0", battery0);
            o.put("bat", battery);
            o.put("screenOffs", screenOffs);
            o.put("bytes", file != null && file.exists() ? file.length() : 0);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    static void putF(JSONObject o, String k, float v) throws JSONException {
        if (!Float.isNaN(v) && !Float.isInfinite(v)) o.put(k, (double) Math.round(v * 100f) / 100.0);
    }

    // ================= utilitats =================
    static String versionName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    long now() { return (SystemClock.elapsedRealtimeNanos() - t0Ns) / 1000000L; }

    long stepsShown() {
        if (stepCnt >= 0 && stepCnt0 >= 0) return (long) (stepCnt - stepCnt0);
        return stepsDet;
    }

    void readBattery() {
        try {
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (lv >= 0 && sc > 0) {
                    battery = Math.round(lv * 100f / sc);
                    if (battery0 < 0) battery0 = battery;
                }
            }
        } catch (Exception ignored) { }
    }

    void ln(String s) { lnForce(s); }

    void lnForce(String s) {
        Writer ww = w;
        if (ww == null) return;
        try { ww.write(s); ww.write('\n'); } catch (IOException e) { lastError = "Error d'escriptura: " + e.getMessage(); }
    }

    void flushW() {
        Writer ww = w;
        if (ww == null) return;
        try { ww.flush(); } catch (IOException e) { lastError = "Error d'escriptura: " + e.getMessage(); }
    }

    void closeW() {
        Writer ww = w;
        w = null;
        if (ww == null) return;
        try { ww.close(); } catch (IOException e) { lastError = "Error en tancar el fitxer: " + e.getMessage(); }
    }

    static String clean(String s) {
        if (s == null) return "";
        return s.replace(',', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    static float deg(float rad) { return (float) Math.toDegrees(rad); }
    static float deg360(float rad) { float d = (float) Math.toDegrees(rad); return d < 0 ? d + 360f : d; }
    static String f1(float v) { return Float.toString(Math.round(v * 10f) / 10f); }
    static String f2(float v) { return Float.toString(Math.round(v * 100f) / 100f); }
    static String f3(float v) { return Float.toString(Math.round(v * 1000f) / 1000f); }
    static String f4(float v) { return Float.toString(Math.round(v * 10000f) / 10000f); }

    static String fmtDur(long ms) {
        long s = ms / 1000, m = s / 60, hh = m / 60;
        return hh > 0 ? String.format(Locale.US, "%d:%02d:%02d", hh, m % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", m, s % 60);
    }

    // ================= notificació =================
    void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH) == null) {
            NotificationChannel c = new NotificationChannel(CH, "Gravació", NotificationManager.IMPORTANCE_LOW);
            c.setDescription("Avís fix mentre el GPS Cova grava els sensors");
            c.setShowBadge(false);
            nm.createNotificationChannel(c);
        }
    }

    Notification buildNotif(String text) {
        Intent oi = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, oi,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH)
                .setContentTitle("GPS Cova · gravant")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }

    void notifyText(String text) {
        if (!rec) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NID, buildNotif(text));
        } catch (Exception ignored) { }
    }
}
