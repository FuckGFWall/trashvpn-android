package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** A short-lived, loopback-only HTTPS CONNECT listener over already verified WARP nodes. No TUN. */
final class RoutingRuleProxy implements DownloadRoutes.Cached {
    static final String RAW_HOST="raw.githubusercontent.com", API_HOST="api.github.com";
    static final int LIMIT=2;
    private final MihomoSession session=new MihomoSession();
    final WarpProfile.Protocol protocol;
    final int size;
    final Proxy http;

    private RoutingRuleProxy(WarpProfile.Protocol protocol,int size,InetAddress loopback,int port) {
        this.protocol=protocol; this.size=size;
        this.http=new Proxy(Proxy.Type.HTTP,new InetSocketAddress(loopback,port));
    }
    static RoutingRuleProxy open(Context context) throws IOException, InterruptedException {
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        WarpProfile.Protocol protocol;
        try { protocol=WarpProfile.Protocol.valueOf(prefs.getString("protocol","AWG")); }
        catch(IllegalArgumentException e) { protocol=WarpProfile.Protocol.AWG; }
        IpFamily preferred=IpFamily.parse(prefs.getString(NetworkSettings.FAMILY,null));
        IpFamily family=preferred.supported(protocol)?preferred:IpFamily.V4;
        ScanIntensity level=ScanIntensity.parse(prefs.getString("intensity",null));
        NetworkSettings.requireRoute(context,family);
        WarpChain.Scope scope=protocol==WarpProfile.Protocol.WWARP?WarpChain.active(context,level):null;
        if(protocol==WarpProfile.Protocol.WWARP && scope==null) return null;
        var scores=new SelectionCache(context,protocol,family,level).load();
        if(scores.isEmpty() && protocol!=WarpProfile.Protocol.WWARP) scores=SelectionCache.loadAll(context,protocol,family);
        if(scores.isEmpty()) return null;
        List<String> nodes=new ArrayList<>();
        String pinned=prefs.getString(scope==null?HotRoute.fixedKey(protocol,family):HotRoute.fixedKey(scope,level),null);
        if(pinned!=null && scores.stream().anyMatch(s->s.endpoint.equals(pinned))) nodes.add(pinned);
        for(var score:scores) {
            if(nodes.size()>=LIMIT) break;
            if(!nodes.contains(score.endpoint)) nodes.add(score.endpoint);
        }
        InetAddress loopback=InetAddress.getByName("127.0.0.1");
        int port;
        try(ServerSocket available=new ServerSocket(0,1,loopback)) { port=available.getLocalPort(); }
        RoutingRuleProxy proxy=new RoutingRuleProxy(protocol,nodes.size(),loopback,port);
        boolean ready=false;
        try {
            NetworkSettings network=NetworkSettings.load(context,family);
            WarpChain.Path chain=scope==null?null:new WarpChain.Path(scope,WarpChain.Identities.load(context));
            var id=scope==null?WarpRegistration.identity(context,protocol,family):null;
            int mtu=network.effectiveMtu(NetworkSettings.linkMtu(context));
            ready=proxy.session.tryConfigure(context,profile(protocol,id,chain,network,mtu,nodes,port));
            return ready?proxy:null;
        } catch(InterruptedException e) { throw e; }
        catch(Exception | LinkageError e) { throw new IOException("Cached rule proxy unavailable",e); }
        finally { if(!ready) proxy.close(); }
    }

    static String profile(WarpProfile.Protocol protocol,TunnelIdentity id,WarpChain.Path chain,NetworkSettings settings,
                          int mtu,List<String> nodes,int port) {
        StringBuilder yaml=new StringBuilder(WarpProfile.baseYaml(settings));
        yaml.append("listeners:\n  - name: rule-download\n    type: http\n    listen: 127.0.0.1\n    port: ")
                .append(port).append('\n');
        yaml.append("rules:\n");
        for(String host:new String[]{RAW_HOST,API_HOST}) yaml.append("  - AND,((DOMAIN,").append(host)
                .append("),(DST-PORT,443)),").append(WarpProfile.PROXY).append('\n');
        yaml.append("  - MATCH,REJECT\nproxy-groups:\n  - name: ").append(WarpProfile.PROXY)
                .append("\n    type: select\n    proxies: [");
        StringJoiner names=new StringJoiner(", ");
        for(int i=0;i<nodes.size();i++) names.add(name(i));
        yaml.append(names).append("]\nproxies:\n");
        if(chain!=null) yaml.append(chain.carrierYaml(mtu));
        for(int i=0;i<nodes.size();i++) yaml.append(chain==null
                ?WarpProfile.proxyYaml(protocol,nodes.get(i),name(i),id,settings,4)
                :chain.innerYaml(nodes.get(i),name(i),settings,mtu));
        return yaml.toString();
    }
    private static String name(int index) { return "rules-"+index; }
    @Override public Proxy proxy() { return http; }
    @Override public int size() { return size; }
    @Override public String name() { return "CACHED_"+protocol+"_NO_TUN"; }
    @Override public void select(int index) throws IOException { next(index); }

    void next(int index) throws IOException {
        try { session.closeConnections(); session.select(name(index)); }
        catch(Exception e) { throw new IOException("Cached route could not be selected",e); }
    }
    @Override public void close() {
        try { session.close(); }
        catch(Exception | LinkageError e) { android.util.Log.w("TrashVPN","Temporary rule proxy shutdown failed"); }
    }
}
