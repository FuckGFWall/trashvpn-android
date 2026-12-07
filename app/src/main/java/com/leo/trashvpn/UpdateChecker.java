package com.leo.trashvpn;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** Main-thread check state and a bounded, off-thread request to the public release API. */
final class UpdateChecker {
    static final String DOWNLOAD="https://itmanager.top/download.html";
    private static final String API="https://"+RoutingRuleProxy.API_HOST+"/repos/FuckGFWall/trashvpn-android/releases/latest";
    private static final long CHECK_INTERVAL=TimeUnit.HOURS.toMillis(4);
    private static final int TRANSFER_BUDGET=30_000;
    static boolean suspendedForInstrumentation; // main thread
    private static UpdateChecker instance;
    private final Context app;
    private final DownloadRoutes<Network> routes;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final UpdateCycle<Network> cycle=new UpdateCycle<>();
    private final Set<Runnable> observers=new LinkedHashSet<>();
    private long nextCheck;
    private String latest;
    enum Phase {
        IDLE, CHECKING, PROXY, CURRENT, AVAILABLE, FAILED;
        boolean busy() { return this==CHECKING || this==PROXY; }
    }
    private Phase phase=Phase.IDLE;

    private UpdateChecker(Context context) {
        app=context.getApplicationContext();
        routes=DownloadRoutes.system(app);
    }

    static UpdateChecker get(Context context) {
        if(instance==null) instance=new UpdateChecker(context);
        return instance;
    }
    static void vpnChanged(Network verifiedTunnel) {
        if(instance!=null) {
            instance.cycle.network(verifiedTunnel);
            instance.retry();
        }
    }
    void observe(Runnable observer) { observers.add(observer); }
    void unobserve(Runnable observer) { observers.remove(observer); }
    String availableTag() { return latest; }
    Phase phase() { return phase; }

    void onForeground(Network verifiedTunnel) {
        cycle.network(verifiedTunnel);
        if(SystemClock.elapsedRealtime()>=nextCheck && begin()) return;
        retry();
    }
    void checkNow() { begin(); }
    private boolean begin() {
        if(suspendedForInstrumentation || !cycle.begin()) return false;
        nextCheck=SystemClock.elapsedRealtime()+CHECK_INTERVAL;
        request(null);
        return true;
    }

    private boolean retry() {
        if(suspendedForInstrumentation) return false;
        Network tunnel=cycle.nextVpn();
        if(tunnel==null) return false;
        request(tunnel);
        return true;
    }

    private void request(Network requiredVpn) {
        setPhase(Phase.CHECKING);
        DownloadRoutes.submit(()->{
            Network[] vpnUsed={null};
            try {
                String installed=installedVersion();
                String tag=routes.transfer(SystemClock.elapsedRealtime()+TRANSFER_BUDGET,()->false,requiredVpn,
                        used->vpnUsed[0]=used,()->main.post(()->setPhase(Phase.PROXY)),attempt->{
                            String newer=ReleaseVersion.newerTag(installed,fetch(attempt));
                            Log.i("TrashVPN","Release check "+attempt.name()+" succeeded");
                            return newer;
                        },null);
                main.post(()->finished(true,tag,vpnUsed[0]));
            } catch(IOException | RuntimeException e) {
                Log.d("TrashVPN","Release check failed: "+e.getClass().getSimpleName());
                main.post(()->finished(false,null,vpnUsed[0]));
            }
        });
    }

    private void finished(boolean success,String tag,Network usedVpn) {
        cycle.completed(success,usedVpn);
        if(success) {
            latest=tag;
            setPhase(tag==null?Phase.CURRENT:Phase.AVAILABLE);
        } else if(!retry()) {
            // A failed retry must not hide an already-discovered release.
            setPhase(Phase.FAILED);
        }
    }

    private void setPhase(Phase value) {
        phase=value;
        for(Runnable observer:observers.toArray(new Runnable[0])) observer.run();
    }

    private String installedVersion() throws IOException {
        try { return app.getPackageManager().getPackageInfo(app.getPackageName(),0).versionName; }
        catch(PackageManager.NameNotFoundException e) { throw new IOException("Version unavailable",e); }
    }

    private static String fetch(DownloadRoutes.Attempt<Network> attempt) throws IOException {
        HttpsURLConnection connection=DownloadRoutes.open(attempt,new URL(API),6000);
        try {
            connection.setRequestProperty("Accept","application/vnd.github+json");
            if(connection.getResponseCode()!=200) throw new IOException("GitHub release unavailable");
            try(InputStream in=new FilterInputStream(connection.getInputStream()) {
                @Override public int read(byte[] bytes,int off,int count) throws IOException {
                    attempt.check();
                    return super.read(bytes,off,count);
                }
            }) {
                return new String(KeyStoreFile.readBounded(in,256*1024),StandardCharsets.UTF_8);
            }
        } finally { connection.disconnect(); }
    }
}
