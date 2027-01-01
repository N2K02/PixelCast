package dev.n2k02.updateprobe;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.os.Bundle;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Actual installed minified target app, no Shizuku grant or real media. */
public final class UpdateProbe extends Instrumentation {
    private Object gate;
    private Method idle, reserve, reserved, dispatch, manualIdle;
    private Context context;
    private String pkg;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    private void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private boolean idleNow() throws Exception { return (Boolean)idle.invoke(gate); }
    private AutoCloseable lease() throws Exception { return (AutoCloseable)reserve.invoke(gate); }
    private void waitIdle() throws Exception {
        long end = SystemClock.elapsedRealtime() + 45000;
        while (!idleNow() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100);
        require(idleNow(), "Activity/service/worker teardown never reached idle");
    }
    /** One second of silence, valid local PCM WAV, not a private/user media file. */
    private File makeFixture() throws Exception {
        File file = File.createTempFile("update-admission-", ".wav", context.getCacheDir());
        int bytes = 16000;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36+bytes);
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        header.putShort((short)1).putShort((short)1).putInt(8000).putInt(16000);
        header.putShort((short)2).putShort((short)16);
        header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header.array());
            out.write(new byte[bytes]);
        }
        return file;
    }
    @SuppressWarnings("deprecation")
    private boolean serviceOwned(String name) {
        ActivityManager manager = (ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (service.service.getPackageName().equals(pkg) &&
                service.service.getClassName().equals(name) && service.foreground) return true;
        }
        return false;
    }
    private Activity startMain() {
        Intent i = new Intent(Intent.ACTION_MAIN).setClassName(pkg, pkg+".MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return startActivitySync(i);
    }
    private void finishMain(Activity a) { runOnMainSync(a::finish); waitForIdleSync(); }
    @Override public void onStart() {
        super.onStart();
        Bundle result = new Bundle();
        File fixture = null;
        try {
            context = getTargetContext(); pkg = context.getPackageName();
            Class<?> cls = context.getClassLoader().loadClass(pkg+".SessionAdmission");
            gate = cls.getField("INSTANCE").get(null);
            idle = cls.getMethod("idleNow");
            reserve = cls.getMethod("reserveIdle");
            reserved = cls.getMethod("reservedIdle",AutoCloseable.class);
            dispatch = cls.getMethod("dispatch",Context.class,Intent.class,boolean.class);
            manualIdle = cls.getMethod("manualIdle");
            ProviderInfo[] providers = context.getPackageManager().getPackageInfo(pkg,PackageManager.GET_PROVIDERS).providers;
            int shizuku = 0;
            if (providers != null) for (ProviderInfo p : providers) if (p.name.equals("rikka.shizuku.ShizukuProvider")) shizuku++;
            require(shizuku == 1,"Exactly one Shizuku provider expected");
            waitIdle();
            AutoCloseable first = lease();
            require(first != null && (Boolean)reserved.invoke(gate,first),"Idle app could not reserve");
            require(cls.getMethod("beginUi").invoke(gate) == null,"UI admission won during final install lease");
            Intent denied = new Intent().setClassName(pkg,pkg.equals("com.movietogether.app") ? pkg+".watch.HostService" : pkg+".CastService");
            require(!(Boolean)dispatch.invoke(gate,context,denied,true),"Service dispatch won during final install lease");
            require((Boolean)reserved.invoke(gate,first),"Denied start invalidated idle reservation");
            first.close();

            android.content.SharedPreferences fixturePrefs = context.getSharedPreferences(
                pkg.equals("com.movietogether.app") ? "room_preferences" : "pixelcast", Context.MODE_PRIVATE);
            boolean hadAuto = fixturePrefs.contains("autoSubtitles"), oldAuto = fixturePrefs.getBoolean("autoSubtitles",false);
            fixturePrefs.edit().putBoolean("autoSubtitles",false).commit();
            Activity active = startMain();
            SystemClock.sleep(1000);
            require(!idleNow() && lease() == null,"Actual Activity did not block automatic install");
            // Let initial discovery/language work finish, but leave the actual
            // Activity visible for Android's foreground-service start rules.
            long workEnd = SystemClock.elapsedRealtime()+45000;
            while (!(Boolean)manualIdle.invoke(gate) && SystemClock.elapsedRealtime()<workEnd) SystemClock.sleep(100);
            require((Boolean)manualIdle.invoke(gate),"Initial work did not settle");

            // Production dispatch into a real non-exported service. A new
            // private-cache WAV avoids temporary SAF grants across process restarts.
            fixture = makeFixture();
            Uri readableUri = Uri.fromFile(fixture);
            // Same public ContentResolver path as the real servers, ordinary
            // app-owned file; no shell grant or permission workaround.
            try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(readableUri,"r")) {
                require(afd != null,"Synthetic file could not be opened by the app resolver");
                long length = afd.getLength() >= 0 ? afd.getLength() : afd.getParcelFileDescriptor().getStatSize();
                require(length == 16044,"Synthetic file has wrong length");
            }
            String uri = readableUri.toString();
            Intent service = new Intent();
            if (pkg.equals("com.movietogether.app")) {
                service.setClassName(pkg,pkg+".watch.HostService").setAction("com.movietogether.app.START_HOST")
                    .putExtra("movieUri",uri).putExtra("movieTitle","Synthetic update probe");
            } else {
                ArrayList<String> uris = new ArrayList<>(), mimes = new ArrayList<>(), titles = new ArrayList<>();
                uris.add(uri); mimes.add("audio/wav"); titles.add("Synthetic update probe");
                service.setClassName(pkg,pkg+".CastService").setAction("com.pixelcast.CAST")
                    .putStringArrayListExtra("uris",uris).putStringArrayListExtra("mimes",mimes)
                    .putStringArrayListExtra("titles",titles)
                    .putExtra("controlUrl","http://127.0.0.1:9/control").putExtra("tvName","Synthetic unavailable TV");
            }
            require((Boolean)dispatch.invoke(gate,active,service,true),"Real service dispatch failed");
            // manualIdle excludes the Activity ticket, proving pending work is
            // independently admitted before the asynchronous service starts.
            require(!(Boolean)manualIdle.invoke(gate) && lease() == null,"Pending service start had an idle race");
            String serviceName = service.getComponent().getClassName();
            long serviceEnd = SystemClock.elapsedRealtime()+10000;
            while (!serviceOwned(serviceName) && SystemClock.elapsedRealtime()<serviceEnd) SystemClock.sleep(100);
            require(serviceOwned(serviceName),"Actual app-owned service did not enter foreground");
            finishMain(active);
            SystemClock.sleep(600);
            require(!idleNow() && !(Boolean)manualIdle.invoke(gate) && lease() == null,"Actual service/room admission did not block install");
            context.stopService(service);
            waitIdle();
            long stopEnd = SystemClock.elapsedRealtime()+10000;
            while (serviceOwned(serviceName) && SystemClock.elapsedRealtime()<stopEnd) SystemClock.sleep(100);
            require(!serviceOwned(serviceName),"Actual foreground session survived teardown");
            AutoCloseable last = lease();
            require(last != null && (Boolean)reserved.invoke(gate,last),"Installer could not reserve after real teardown");
            last.close();
            require(idleNow(),"Lease cleanup did not return to idle");
            android.content.SharedPreferences.Editor restore = fixturePrefs.edit();
            if (hadAuto) restore.putBoolean("autoSubtitles",oldAuto); else restore.remove("autoSubtitles");
            restore.commit();
            result.putString("stream","Verified production automatic-update admission: actual UI, pending service, active service, teardown, idle reservation; exactly one Shizuku provider");
            finish(Activity.RESULT_OK,result);
        } catch (Throwable failure) {
            result.putString("stream","Update admission probe failed: "+failure);
            finish(Activity.RESULT_CANCELED,result);
        } finally {
            if (fixture != null) fixture.delete();
        }
    }
}
