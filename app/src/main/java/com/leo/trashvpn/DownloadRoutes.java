package com.leo.trashvpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import java.io.IOException;
import java.net.Proxy;
import java.net.URL;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import javax.net.ssl.HttpsURLConnection;

/** Transport shared by the GitHub release check and Rules download. Never creates a system TUN. */
final class DownloadRoutes<N> {
    // Serialize background downloads so their loopback listeners never contend for the native core.
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final AtomicLong PROXY_EPOCH=new AtomicLong();
    private static final int FIRST_BUDGET=15_000, PROXY_BUDGET=14_000, NODE_BUDGET=7_000;

    record Link<N>(N network,boolean vpn) { }
    interface Links<N> {
        Link<N> active();
        Cached openCached() throws IOException, InterruptedException;
    }
    interface Cached extends AutoCloseable {
        Proxy proxy();
        int size();
        String name();
        void select(int index) throws IOException;
        @Override void close();
    }
    interface Guard { void check() throws IOException; }
    interface Fetch<N,T> { T via(Attempt<N> attempt) throws IOException; }
    record Attempt<N>(N network,Proxy proxy,String name,long until,Guard guard) {
        void check() throws IOException { guard.check(); }
    }

    private final Links<N> links;
    private final LongSupplier now, proxyEpoch;

    DownloadRoutes(Links<N> links,LongSupplier now,LongSupplier proxyEpoch) {
        this.links=links; this.now=now; this.proxyEpoch=proxyEpoch;
    }
    static DownloadRoutes<Network> system(Context context) {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        return new DownloadRoutes<>(new Links<>() {
            @Override public Link<Network> active() {
                Network network=cm.getActiveNetwork();
                NetworkCapabilities caps=network==null?null:cm.getNetworkCapabilities(network);
                if(caps==null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null;
                return new Link<>(network,caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            }
            @Override public Cached openCached() throws IOException, InterruptedException {
                return RoutingRuleProxy.open(context);
            }
        },SystemClock::elapsedRealtime,PROXY_EPOCH::get);
    }
    static void submit(Runnable work) { IO.execute(work); }
    static void yieldProxy() { PROXY_EPOCH.incrementAndGet(); }

    <T> T transfer(long until,BooleanSupplier cancelled,N requiredVpn,Consumer<N> vpnUsed,
                   Runnable proxying,Fetch<N,T> primary,Fetch<N,T> alternateSource) throws IOException {
        check(until,cancelled);
        long epoch=proxyEpoch.getAsLong();
        Link<N> initial=active();
        if(requiredVpn!=null && (!initial.vpn || !requiredVpn.equals(initial.network)))
            throw new IOException("VPN route is no longer active");
        if(initial.vpn) return vpn(initial,until,cancelled,vpnUsed,primary,alternateSource);

        IOException failed;
        try {
            return via(initial,Proxy.NO_PROXY,"DIRECT",limit(until,FIRST_BUDGET),cancelled,same(initial),primary);
        } catch(IOException e) { failed=e; }
        check(until,cancelled);
        Link<N> current=active();
        if(current.vpn) return vpn(current,until,cancelled,vpnUsed,primary,alternateSource);

        long proxyUntil=limit(until,PROXY_BUDGET);
        BooleanSupplier proxyAllowed=()->{
            Link<N> link=links.active();
            return proxyEpoch.getAsLong()==epoch && link!=null && !link.vpn;
        };
        if(proxyAllowed.getAsBoolean()) {
            proxying.run();
            try(Cached cached=links.openCached()) {
                if(cached!=null) for(int i=0;i<cached.size() && proxyAllowed.getAsBoolean();i++) {
                    try {
                        check(proxyUntil,cancelled);
                        long attemptUntil=limit(proxyUntil,NODE_BUDGET);
                        if(i>0) cached.select(i);
                        return via(null,cached.proxy(),cached.name(),attemptUntil,cancelled,proxyAllowed,primary);
                    } catch(IOException e) { failed.addSuppressed(e); }
                }
            } catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Cached download interrupted",e);
            } catch(IOException e) { failed.addSuppressed(e); }
        }

        check(until,cancelled);
        current=active();
        if(current.vpn) return vpn(current,until,cancelled,vpnUsed,primary,alternateSource);
        if(alternateSource==null) throw failed;
        // Rules has a separate mirror (GitHub Contents API); releases already uses the API.
        try {
            return via(current,Proxy.NO_PROXY,"DIRECT_API",until,cancelled,same(current),alternateSource);
        } catch(IOException e) {
            check(until,cancelled);
            current=active();
            if(current.vpn) return vpn(current,until,cancelled,vpnUsed,primary,alternateSource);
            e.addSuppressed(failed);
            throw e;
        }
    }

    private <T> T vpn(Link<N> vpn,long until,BooleanSupplier cancelled,Consumer<N> used,
                      Fetch<N,T> primary,Fetch<N,T> alternate) throws IOException {
        used.accept(vpn.network);
        BooleanSupplier bound=same(vpn);
        try {
            return via(vpn,Proxy.NO_PROXY,"SYSTEM_VPN",limit(until,FIRST_BUDGET),cancelled,bound,primary);
        } catch(IOException e) {
            if(alternate==null) throw e;
            return via(vpn,Proxy.NO_PROXY,"SYSTEM_VPN_API",until,cancelled,bound,alternate);
        }
    }
    private <T> T via(Link<N> link,Proxy proxy,String name,long until,BooleanSupplier cancelled,
                      BooleanSupplier allowed,Fetch<N,T> fetch) throws IOException {
        Attempt<N> attempt=new Attempt<>(link==null?null:link.network,proxy,name,until,()->{
            check(until,cancelled);
            if(!allowed.getAsBoolean()) throw new IOException("Download route changed");
        });
        attempt.check();
        T result=fetch.via(attempt);
        attempt.check();
        return result;
    }
    private Link<N> active() throws IOException {
        Link<N> link=links.active();
        if(link==null) throw new IOException("No network for download");
        return link;
    }
    private BooleanSupplier same(Link<N> expected) { return ()->Objects.equals(expected,links.active()); }
    private long limit(long until,int budget) { return Math.min(until,now.getAsLong()+budget); }
    private void check(long until,BooleanSupplier cancelled) throws IOException {
        if(cancelled.getAsBoolean() || now.getAsLong()>=until)
            throw new IOException("Download cancelled or timed out");
    }

    static HttpsURLConnection open(Attempt<Network> attempt,URL url,int timeout) throws IOException {
        attempt.check();
        Network network=attempt.network;
        HttpsURLConnection connection=(HttpsURLConnection)(network==null
                ?url.openConnection(attempt.proxy):network.openConnection(url,attempt.proxy));
        int remaining=(int)Math.max(1,Math.min(timeout,attempt.until-SystemClock.elapsedRealtime()));
        connection.setConnectTimeout(remaining);
        connection.setReadTimeout(remaining);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent","TrashVPN-Android");
        return connection;
    }
}
