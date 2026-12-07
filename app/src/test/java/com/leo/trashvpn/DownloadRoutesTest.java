package com.leo.trashvpn;

import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class DownloadRoutesTest {
    private static final Proxy LOOPBACK=new Proxy(Proxy.Type.HTTP,new InetSocketAddress("127.0.0.1",8123));
    private static final class Fixture implements DownloadRoutes.Links<String> {
        final List<String> calls=new ArrayList<>();
        final DownloadRoutes<String> routes=new DownloadRoutes<>(this,()->0,()->epoch());
        DownloadRoutes.Link<String> link=new DownloadRoutes.Link<>("wifi",false);
        boolean hasCache=true;
        long generation;
        long epoch() { return generation; }
        void connectVpn() { link=new DownloadRoutes.Link<>("active-vpn",true); }

        @Override public DownloadRoutes.Link<String> active() { return link; }
        @Override public DownloadRoutes.Cached openCached() {
            calls.add("open-cache");
            if(!hasCache) return null;
            return new DownloadRoutes.Cached() {
                @Override public Proxy proxy() { return LOOPBACK; }
                @Override public int size() { return 2; }
                @Override public String name() { return "CACHED_NO_TUN"; }
                @Override public void select(int index) { calls.add("node-"+index); }
                @Override public void close() { calls.add("close-cache"); }
            };
        }
        <T> T transfer(DownloadRoutes.Fetch<String,T> primary,DownloadRoutes.Fetch<String,T> alternate)
                throws IOException {
            return routes.transfer(30_000,()->false,null,n->calls.add("vpn:"+n),()->calls.add("try-cache"),
                    attempt->record(primary,attempt),alternate==null?null:attempt->record(alternate,attempt));
        }
        private <T> T record(DownloadRoutes.Fetch<String,T> fetch,DownloadRoutes.Attempt<String> attempt)
                throws IOException {
            calls.add(attempt.name());
            return fetch.via(attempt);
        }
    }

    @Test public void anActiveVpnIsTheOnlyRouteEvenOnFailure() {
        Fixture f=new Fixture();
        f.connectVpn();
        assertThrows(IOException.class,()->f.transfer(a->{
            assertEquals("active-vpn",a.network());
            assertSame(Proxy.NO_PROXY,a.proxy());
            throw new IOException("unreachable");
        },null));
        assertEquals(List.of("vpn:active-vpn","SYSTEM_VPN"),f.calls);
    }

    @Test public void directSuccessNeedsNoProxyEvenWhenResultIsNull() throws IOException {
        Fixture f=new Fixture();
        assertNull(f.transfer(a->{
            assertEquals("wifi",a.network());
            assertSame(Proxy.NO_PROXY,a.proxy());
            return null; // no newer release
        },null));
        assertEquals(List.of("DIRECT"),f.calls);
    }

    @Test public void directFailureTriesCachedNodesAndClosesTheLoopbackListener() throws IOException {
        Fixture f=new Fixture();
        assertEquals("v2.0.0",f.transfer(a->{
            if(a.network()!=null) throw new IOException("direct failed");
            assertSame(LOOPBACK,a.proxy());
            if(!f.calls.contains("node-1")) throw new IOException("first node failed");
            return "v2.0.0";
        },null));
        assertEquals(List.of("DIRECT","try-cache","open-cache","CACHED_NO_TUN","node-1","CACHED_NO_TUN","close-cache"),f.calls);
    }

    @Test public void vpnAppearingMidRequestReplacesTheCachedPath() throws IOException {
        Fixture f=new Fixture();
        assertEquals("active-vpn",f.transfer(a->{
            if(a.proxy()==LOOPBACK) { f.connectVpn(); return "discarded"; }
            if(!a.name().equals("SYSTEM_VPN")) throw new IOException("direct failed");
            return a.network();
        },null));
        assertEquals(List.of("DIRECT","try-cache","open-cache","CACHED_NO_TUN","close-cache","vpn:active-vpn","SYSTEM_VPN"),f.calls);
    }

    @Test public void aScanOrVpnStartCanPreemptTheTemporaryProxy() {
        Fixture f=new Fixture();
        assertThrows(IOException.class,()->f.transfer(a->{
            f.generation++;
            throw new IOException("direct failed");
        },null));
        assertEquals(List.of("DIRECT"),f.calls);
    }

    @Test public void rulesMirrorIsStillAvailableButReleasesDoNotRetryTheSameDirectUrl() throws IOException {
        Fixture f=new Fixture();
        f.hasCache=false;
        assertThrows(IOException.class,()->f.transfer(a->{ throw new IOException("release failed"); },null));
        assertEquals(List.of("DIRECT","try-cache","open-cache"),f.calls);

        f.calls.clear();
        assertEquals("rules",f.transfer(a->{ throw new IOException("raw rules failed"); },a->"rules"));
        assertEquals(List.of("DIRECT","try-cache","open-cache","DIRECT_API"),f.calls);

        f.calls.clear();
        f.connectVpn();
        assertEquals("rules",f.transfer(a->{ throw new IOException("raw rules failed"); },a->"rules"));
        assertEquals(List.of("vpn:active-vpn","SYSTEM_VPN","SYSTEM_VPN_API"),f.calls);
    }
}
