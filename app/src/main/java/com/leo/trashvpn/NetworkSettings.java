package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import java.io.IOException;
import java.net.Inet6Address;

/** One validated snapshot per foreground scan or VPN connection. */
final class NetworkSettings {
    static final String PREFS="selection-settings";
    static final int DEFAULT_PROBE_SECONDS=7;
    static final String DEFAULT_DNS="1.1.1.1";
    static final String TIMEOUT="probe-seconds", MTU="mtu", DNS="dns", PROTECT="dns-protect", NO_DNS="no-dns";
    static final String FAMILY="address-family";
    static final String AUTO_CONNECT="auto-connect-after-selection";

    final int probeSeconds, mtu;
    final String customDns;
    final boolean protect, noDns;
    final IpFamily family;

    NetworkSettings(int probeSeconds,int mtu,String dns,boolean protect,boolean noDns) {
        this(probeSeconds,mtu,dns,protect,noDns,IpFamily.V4);
    }
    NetworkSettings(int probeSeconds,int mtu,String dns,boolean protect,boolean noDns,IpFamily family) {
        this.probeSeconds=timeout(String.valueOf(probeSeconds));
        this.mtu=mtu(String.valueOf(mtu));
        this.customDns=dns(dns,family);
        this.family=family;
        this.protect=protect; this.noDns=noDns;
    }
    static NetworkSettings defaults() { return new NetworkSettings(DEFAULT_PROBE_SECONDS,0,"",true,false); }
    static NetworkSettings load(Context c) {
        return load(c,IpFamily.V4);
    }
    static String dnsKey(IpFamily family) { return DNS+family.keySuffix; }
    static NetworkSettings load(Context c,IpFamily family) {
        SharedPreferences p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        return new NetworkSettings(p.getInt(TIMEOUT,DEFAULT_PROBE_SECONDS),p.getInt(MTU,0),
                p.getString(dnsKey(family),""),p.getBoolean(PROTECT,true),p.getBoolean(NO_DNS,false),family);
    }
    private static int integer(String value,String error) {
        try { return Integer.parseInt(value.trim()); }
        catch(NumberFormatException e) { throw new IllegalArgumentException(error); }
    }
    static int timeout(String value) {
        String error="Probe timeout out of range";
        int n=integer(value,error);
        if(n<1||n>60) throw new IllegalArgumentException(error);
        return n;
    }
    static int mtu(String value) {
        String error="MTU out of range";
        int n=integer(value,error);
        if(n!=0&&(n<576||n>9000)) throw new IllegalArgumentException(error);
        return n;
    }
    static String dns(String value) {
        return dns(value,IpFamily.V4);
    }
    static String dns(String value,IpFamily family) {
        String trimmed=value.trim();
        if(trimmed.isEmpty()) return "";
        StringBuilder ascii=new StringBuilder(trimmed.length());
        for(int i=0;i<trimmed.length();i++) {
            char c=trimmed.charAt(i);
            int digit=Character.digit(c,10);
            ascii.append(digit<0?c:(char)('0'+digit));
        }
        String ip=ascii.toString();
        if (family==IpFamily.V4) return TunnelIdentity.ipv4(ip);
        Inet6Address address=(Inet6Address)IpEndpoint.inet6(ip);
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isMulticastAddress() || address.isIPv4CompatibleAddress())
            throw new IllegalArgumentException("Unusable IPv6 DNS");
        return IpEndpoint.ipv6(ip);
    }

    int effectiveMtu(int underlyingMtu) {
        int effective=mtu!=0?mtu:underlyingMtu>0?Math.max(576,Math.min(1280,underlyingMtu-80)):1280;
        return family==IpFamily.V6?Math.max(1280,effective):effective;
    }
    static int linkMtu(Context context) {
        if (Build.VERSION.SDK_INT<29) return 0;
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        Network network=cm.getActiveNetwork();
        LinkProperties link=network==null?null:cm.getLinkProperties(network);
        return link==null?0:link.getMtu();
    }
    static final class NoIpv6Route extends IOException {}

    static void requireRoute(Context context,IpFamily family) throws NoIpv6Route {
        if (family==IpFamily.V6 && !hasIpv6Route(context)) throw new NoIpv6Route();
    }

    static boolean hasIpv6Route(Context context) {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        Network network=cm.getActiveNetwork();
        if (network==null) return false;
        NetworkCapabilities cap=cm.getNetworkCapabilities(network);
        LinkProperties link=cm.getLinkProperties(network);
        if (link==null || (cap!=null && cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return false;
        // A link-local address alone cannot dial Cloudflare. Accept routed global unicast or ULA
        // (routers can use NAT66), without treating an IPv4-only or stale route as IPv6.
        return link.getRoutes().stream().anyMatch(r->r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet6Address)
                && link.getLinkAddresses().stream().anyMatch(l->l.getAddress() instanceof Inet6Address
                && !l.getAddress().isLinkLocalAddress() && !l.getAddress().isLoopbackAddress());
    }
    int probeMillis() { return probeSeconds*1000; }
    boolean protectedDns() { return !noDns&&protect; }
    String resolver() { return customDns.isEmpty()?family.resolver:customDns; }
    String advertisedDns() { return noDns?null:protectedDns()?family.tunDns:resolver(); }
    String dnsHijack() { return protectedDns()?family.wildcard:""; }
    String outboundResolver() { return noDns?family.resolver:resolver(); }
    String upstream() {
        return (family.resolver.equals(resolver()) ? "https://"+family.uriHost(family.resolver)+"/dns-query"
                : family==IpFamily.V6?"udp://"+family.uriHost(resolver())+":53":resolver())
                +"#"+WarpProfile.PROXY;
    }
}
