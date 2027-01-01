package dev.n2k02.updateprobe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.os.Bundle;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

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
    private Activity startMain() {
        Intent i = new Intent(Intent.ACTION_MAIN).setClassName(pkg, pkg+".MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return startActivitySync(i);
    }
    private void finishMain(Activity a) { runOnMainSync(a::finish); waitForIdleSync(); }
    @Override public void onStart() {
        super.onStart();
        Bundle result = new Bundle();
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

            // Production dispatch into a real non-exported service. Media is
            // the synthetic document selected by the preceding release fixture.
            List<UriPermission> permissions = context.getContentResolver().getPersistedUriPermissions();
            require(!permissions.isEmpty(),"Synthetic document permission missing from release fixture");
            String uri = permissions.get(0).getUri().toString();
            Intent service = new Intent();
            if (pkg.equals("com.movietogether.app")) {
                service.setClassName(pkg,pkg+".watch.HostService").setAction("com.movietogether.app.START_HOST")
                    .putExtra("movieUri",uri).putExtra("movieTitle","Synthetic update probe");
            } else {
                ArrayList<String> uris = new ArrayList<>(), mimes = new ArrayList<>(), titles = new ArrayList<>();
                uris.add(uri); mimes.add("video/mp4"); titles.add("Synthetic update probe");
                service.setClassName(pkg,pkg+".CastService").setAction("com.pixelcast.CAST")
                    .putStringArrayListExtra("uris",uris).putStringArrayListExtra("mimes",mimes)
                    .putStringArrayListExtra("titles",titles)
                    .putExtra("controlUrl","http://127.0.0.1:9/control").putExtra("tvName","Synthetic unavailable TV");
            }
            require((Boolean)dispatch.invoke(gate,active,service,true),"Real service dispatch failed");
            // manualIdle excludes the Activity ticket, proving pending work is
            // independently admitted before the asynchronous service starts.
            require(!(Boolean)manualIdle.invoke(gate) && lease() == null,"Pending service start had an idle race");
            SystemClock.sleep(3000);
            finishMain(active);
            SystemClock.sleep(600);
            require(!idleNow() && !(Boolean)manualIdle.invoke(gate) && lease() == null,"Actual service/room admission did not block install");
            context.stopService(service);
            waitIdle();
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
        }
    }
}
