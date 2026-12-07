package com.leo.trashvpn;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import javax.net.ssl.HttpsURLConnection;

/** One in-process downloader shared by the settings UI, the VPN, and the scheduled job. */
final class RoutingRuleUpdates {
    static final long INTERVAL=TimeUnit.DAYS.toMillis(1);
    private static final long RETRY_COOLDOWN=TimeUnit.MINUTES.toMillis(15);
    private static final int TIMEOUT=5000, TRANSFER_BUDGET=45_000;
    static boolean suspendedForInstrumentation; // main thread
    private static RoutingRuleUpdates instance;

    enum Phase { IDLE, QUEUED, CHECK, PROXY, DOWNLOAD, SAVE, FAILED }
    record State(Phase phase,int percent) {
        boolean busy() { return phase!=Phase.IDLE && phase!=Phase.FAILED; }
    }
    private static final State IDLE=new State(Phase.IDLE,0), FAILED=new State(Phase.FAILED,0);
    private static final class Flight {
        final AtomicBoolean cancelled=new AtomicBoolean();
        final Set<Runnable> jobs=new LinkedHashSet<>(); // main thread
        final boolean startedOnVpnEvent;
        boolean interactive;
        Flight(boolean startedOnVpnEvent) { this.startedOnVpnEvent=startedOnVpnEvent; }
    }

    private final Context app;
    private final DownloadRoutes<Network> routes;
    final RoutingRuleStore store;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final EnumMap<RoutingPolicy.Country,Flight> flights=new EnumMap<>(RoutingPolicy.Country.class);
    private final EnumMap<RoutingPolicy.Country,State> states=new EnumMap<>(RoutingPolicy.Country.class);
    private final EnumMap<RoutingPolicy.Country,Long> retryAfter=new EnumMap<>(RoutingPolicy.Country.class);
    private final Set<Runnable> observers=new LinkedHashSet<>();
    private Network verifiedVpn;
    private boolean prunedOnStartup;

    private RoutingRuleUpdates(Context context) {
        app=context.getApplicationContext();
        routes=DownloadRoutes.system(app);
        store=new RoutingRuleStore(app);
    }
    static synchronized RoutingRuleUpdates get(Context context) {
        if(instance==null) instance=new RoutingRuleUpdates(context);
        return instance;
    }
    static void vpnChanged(Context context,Network verified) { get(context).onVpnNetwork(verified); }
    static void yieldProxy() { DownloadRoutes.yieldProxy(); }
    static void cacheReady(Context context) {
        RoutingRuleUpdates updater=get(context);
        if(updater.state(updater.selected()).phase()==Phase.FAILED)
            updater.request(updater.selected(),false,null,true);
    }

    void observe(Runnable observer) { observers.add(observer); }
    void unobserve(Runnable observer) { observers.remove(observer); }
    State state(RoutingPolicy.Country country) { return states.getOrDefault(country,IDLE); }
    private RoutingPolicy.Country selected() { return RoutingPolicy.load(app).country(); }
    void foreground() {
        if (!suspendedForInstrumentation) RoutingUpdateJob.schedule(app);
        request(selected(),false,null,false);
    }
    void countryChanged(RoutingPolicy.Country chosen) {
        if(suspendedForInstrumentation) return;
        for(RoutingPolicy.Country country:RoutingPolicy.Country.values()) if(country!=chosen) {
            Flight obsolete=flights.remove(country);
            if(obsolete!=null) {
                obsolete.cancelled.set(true);
                for(Runnable job:obsolete.jobs) job.run();
            }
            states.remove(country);
            retryAfter.remove(country);
        }
        // The preference was updated before this callback. The store serializes pruning with commits.
        store.pruneUnselected();
        request(chosen,true,null,false);
    }
    void update(RoutingPolicy.Country country) { request(country,true,null,false); }
    boolean periodic(Runnable finished) { return request(selected(),false,finished,false); }
    void detach(Runnable finished) {
        for (Flight flight:flights.values()) {
            if(flight.jobs.remove(finished) && flight.jobs.isEmpty() && !flight.interactive) flight.cancelled.set(true);
        }
    }

    private void onVpnNetwork(Network network) {
        if(Objects.equals(network,verifiedVpn)) return;
        verifiedVpn=network;
        if(network!=null) request(selected(),false,null,true);
    }
    private boolean request(RoutingPolicy.Country country,boolean force,Runnable job,boolean newNetwork) {
        if(suspendedForInstrumentation || country!=selected()) return false;
        if(!prunedOnStartup) {
            prunedOnStartup=true;
            DownloadRoutes.submit(()->{
                store.pruneUnselected(); // Includes unselected caches left by older app versions.
                MihomoSession.clearMaterializedIfIdle(app);
            });
        }
        Flight flight=flights.get(country);
        if(flight==null || flight.cancelled.get()) {
            long now=System.currentTimeMillis();
            long checked=store.checkedAt(country);
            if(!force && checked==0 && store.hasBuiltIn(country)) {
                store.deferFirstBuiltInCheck(country,now);
                return false;
            }
            long age=now-checked;
            if (!force && ((age>=0 && age<(job==null?INTERVAL:INTERVAL/2))
                    || (!newNetwork && SystemClock.elapsedRealtime()<retryAfter.getOrDefault(country,0L)))) return false;
            Flight next=new Flight(newNetwork);
            flights.put(country,next);
            flight=next;
            state(country,new State(Phase.QUEUED,0));
            DownloadRoutes.submit(()->download(country,next));
        }
        if(job!=null) flight.jobs.add(job);
        else flight.interactive=true;
        return true;
    }

    private void download(RoutingPolicy.Country country,Flight flight) {
        Network[] vpnUsed={null};
        boolean success=false, changed=false;
        try {
            long until=SystemClock.elapsedRealtime()+TRANSFER_BUDGET;
            RoutingRuleStore.Bundle old=store.current(country);
            RoutingRules.Manifest cached=old==null?null:old.manifest();
            int[] last={-1};
            RoutingRules.Progress reporting=(done,total)->{
                int percent=total==0?-1:Math.min(100,done*100/total);
                if(percent==last[0] && total!=0) return;
                last[0]=percent;
                progress(country,flight,new State(total==0?Phase.CHECK:Phase.DOWNLOAD,Math.max(0,percent)));
            };
            RoutingRules.Download download=routes.transfer(until,flight.cancelled::get,null,
                    used->vpnUsed[0]=used,()->progress(country,flight,new State(Phase.PROXY,0)),
                    attempt->via(country,cached,attempt,false,reporting),
                    attempt->via(country,cached,attempt,true,reporting));
            if(flight.cancelled.get()) throw new IOException("Rule download cancelled");
            if(download.files()!=null) progress(country,flight,new State(Phase.SAVE,100));
            changed=store.acceptDownload(country,download,System.currentTimeMillis(),flight.cancelled::get);
            success=true;
        } catch(IOException | RuntimeException e) {
            if(!flight.cancelled.get()) Log.w("TrashVPN","Routing update "+country.code+" failed: "+e.getMessage());
        } finally {
            boolean ok=success, installed=changed;
            main.post(()->completed(country,flight,vpnUsed[0],ok,installed));
        }
    }

    private RoutingRules.Download via(RoutingPolicy.Country country,RoutingRules.Manifest cached,
                                     DownloadRoutes.Attempt<Network> attempt,boolean api,RoutingRules.Progress progress)
            throws IOException {
        var download=RoutingRules.download(country,cached,
                (path,limit,bytes)->fetch(attempt,api,path,limit,bytes),progress);
        Log.i("TrashVPN","Rules source "+country.code+" "+attempt.name()+(download.files()==null?" unchanged":" downloaded"));
        return download;
    }

    private void progress(RoutingPolicy.Country country,Flight flight,State value) {
        main.post(()->{ if(flights.get(country)==flight && !flight.cancelled.get()) state(country,value); });
    }
    private void completed(RoutingPolicy.Country country,Flight flight,Network used,boolean ok,boolean changed) {
        if(flights.get(country)!=flight) return;
        flights.remove(country);
        if (!ok && !flight.cancelled.get()) retryAfter.put(country,SystemClock.elapsedRealtime()+RETRY_COOLDOWN);
        else retryAfter.remove(country);
        state(country,ok || flight.cancelled.get()?IDLE:FAILED);
        for(Runnable job:flight.jobs) job.run();
        if(changed && country==selected()) WarpVpnService.routingChanged();
        // A direct fetch may have failed while our VPN was still being established. Give it one fresh route.
        if(!ok && !flight.cancelled.get() && !flight.startedOnVpnEvent && country==selected()
                && verifiedVpn!=null && !verifiedVpn.equals(used))
            request(country,false,null,true);
    }
    void nativeRejected(RoutingRuleStore.Bundle bundle) {
        store.reject(bundle);
        main.post(()->{
            if(bundle.country()==selected() && !state(bundle.country()).busy()) state(bundle.country(),FAILED);
        });
    }
    private void state(RoutingPolicy.Country country,State value) {
        states.put(country,value);
        if(country==selected()) for(Runnable observer:observers.toArray(new Runnable[0])) observer.run();
    }

    private static byte[] fetch(DownloadRoutes.Attempt<Network> attempt,boolean api,String path,int limit,
                                IntConsumer progress) throws IOException {
        URL url=new URL(api?RoutingRules.CONTENTS_API+path+"?ref=rules":RoutingRules.SOURCE+path);
        HttpsURLConnection connection=DownloadRoutes.open(attempt,url,TIMEOUT);
        try {
            connection.setRequestProperty("Cache-Control","no-cache");
            connection.setRequestProperty("Accept-Encoding","identity");
            if(api) connection.setRequestProperty("Accept","application/vnd.github.raw+json");
            int status=connection.getResponseCode();
            if(status==404 && !path.equals("manifest.json")) throw new RoutingRules.Inconsistent();
            if(status!=200) throw new IOException("Rule source HTTP "+status);
            if(connection.getContentLengthLong()>limit) throw new RoutingRules.Inconsistent();
            try(InputStream input=connection.getInputStream(); InputStream checked=new java.io.FilterInputStream(input) {
                @Override public int read(byte[] bytes,int off,int length) throws IOException {
                    attempt.check();
                    return super.read(bytes,off,length);
                }
            }) {
                return RoutingRules.read(checked,limit,progress);
            }
        } finally { connection.disconnect(); }
    }
}
