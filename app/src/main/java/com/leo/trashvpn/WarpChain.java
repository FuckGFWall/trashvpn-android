package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import com.leo.trashvpn.WarpProfile.Protocol;

/** WARP-in-WARP always uses two independent WG-family devices and an IPv4 carrier. */
final class WarpChain {
    static final String OUTER="warp-chain-outer", INNER="warp-chain-inner";
    static final String CARRIER="warp-carrier";
    private static final String PREFS="warp-chain-carriers-v1";
    private static final int OVERHEAD=60;

    static boolean wireGuard(Protocol p) { return p==Protocol.WG || p==Protocol.AWG; }
    static int innerMtu(int carrierMtu) { return carrierMtu-OVERHEAD; }

    record Hops(Protocol outer,Protocol inner) {
        Hops {
            if (!wireGuard(outer) || !wireGuard(inner)) throw new IllegalArgumentException("Invalid WARP chain protocols");
        }
        static Hops load(Context c) {
            SharedPreferences prefs=c.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
            return new Hops(parse(prefs.getString(OUTER,null)),parse(prefs.getString(INNER,null)));
        }
        private static Protocol parse(String value) { return "AWG".equals(value)?Protocol.AWG:Protocol.WG; }
        String key() { return outer.name()+"."+inner.name(); }
    }

    record Scope(Hops hops,String carrier) {
        Scope {
            if (hops==null || !DesktopSelection.allowed(carrier)) throw new IllegalArgumentException("Invalid WARP carrier");
        }
        String key() { return hops.key()+"."+carrier; }
    }

    record Identities(TunnelIdentity outer,TunnelIdentity inner) {
        Identities {
            if (outer==null || inner==null || outer.privateKey.equals(inner.privateKey))
                throw new IllegalArgumentException("The WARP hops require separate devices");
        }
        static Identities load(Context c) throws Exception {
            return new Identities(WarpRegistration.identity(c,WarpRegistration.Device.OUTER),
                    WarpRegistration.identity(c,WarpRegistration.Device.WIREGUARD));
        }
    }

    record Path(Scope scope,Identities identities) {
        Path {
            if (scope==null || identities==null) throw new IllegalArgumentException("Incomplete WARP chain");
        }
        String carrierYaml(int mtu) {
            // No outer DNS. Its only production destination is the numeric inner peer.
            return WarpProfile.chainHopYaml(scope.hops.outer,scope.carrier,CARRIER,identities.outer,null,mtu,null);
        }
        String innerYaml(String endpoint,String name,NetworkSettings settings,int mtu) {
            return WarpProfile.chainHopYaml(scope.hops.inner,endpoint,name,identities.inner,
                    settings.outboundResolver(),innerMtu(mtu),CARRIER);
        }
    }

    static Scope active(Context c,Hops hops,ScanIntensity l) { return scopedRead(c,"active",hops,l); }
    static Scope active(Context c,ScanIntensity l) { return active(c,Hops.load(c),l); }
    static Scope pending(Context c,Hops hops,ScanIntensity l) { return scopedRead(c,"pending",hops,l); }
    private static Scope scopedRead(Context c,String type,Hops hops,ScanIntensity l) {
        String endpoint=store(c).getString(type+"."+hops.key()+"."+l.name(),null);
        return DesktopSelection.allowed(endpoint)?new Scope(hops,endpoint):null;
    }
    static void pending(Context c,Hops hops,ScanIntensity level,Scope scope) throws java.io.IOException {
        remember(c,"pending",hops,level,scope);
    }
    static void activate(Context c,ScanIntensity level,Scope scope) throws java.io.IOException {
        remember(c,"active",scope.hops,level,scope);
    }
    private static void remember(Context c,String type,Hops hops,ScanIntensity l,Scope scope) throws java.io.IOException {
        if (scope!=null && !hops.equals(scope.hops)) throw new IllegalArgumentException("Invalid chain scope");
        if (!store(c).edit().putString(type+"."+hops.key()+"."+l.name(),scope==null?null:scope.carrier).commit())
            throw new java.io.IOException("Could not save WARP carrier");
    }
    private static SharedPreferences store(Context c) { return c.getSharedPreferences(PREFS,Context.MODE_PRIVATE); }
}
