package com.leo.trashvpn;

import org.junit.Test;
import java.util.*;
import static com.leo.trashvpn.WarpProfile.Protocol.*;
import static org.junit.Assert.*;

public class WarpChainTest {
    private static final String CARRIER="162.159.192.1:2408", EXIT="162.159.195.1:878", NEXT="8.39.214.93:854";

    static TunnelIdentity identity(int keyByte) {
        byte[] key=new byte[32];
        key[0]=(byte)keyByte;
        String b64=Base64.getEncoder().encodeToString(key);
        return new TunnelIdentity(false,b64,b64,"172.16.0.2","AQID");
    }

    @Test public void bothHopsUseDistinctKeysAndOnlyTheInnerIsSelectable() {
        for (WarpProfile.Protocol outer:Arrays.asList(WG,AWG)) for (WarpProfile.Protocol inner:Arrays.asList(WG,AWG)) {
            WarpChain.Scope scope=new WarpChain.Scope(new WarpChain.Hops(outer,inner),CARRIER);
            WarpChain.Identities ids=new WarpChain.Identities(identity(10),identity(20));
            WarpChain.Path path=new WarpChain.Path(scope,ids);
            HotRoute routes=new HotRoute(Arrays.asList(EXIT,NEXT),Arrays.asList(15100,15101));
            String yaml=routes.profile(WWARP,null,path,NetworkSettings.defaults(),1280,true);
            int entry=yaml.indexOf("  - name: warp-carrier\n");
            int exit=yaml.indexOf("  - name: warp-0\n",entry);
            String carrier=yaml.substring(entry,exit);
            String innerNodes=yaml.substring(exit);
            assertTrue(carrier.contains(ids.outer().privateKey));
            assertTrue(carrier.contains("mtu: 1280"));
            assertFalse(carrier.contains("dns:") || carrier.contains("dialer-proxy:"));
            assertEquals(outer==AWG,carrier.contains("amnezia-wg-option:"));
            assertTrue(innerNodes.contains(ids.inner().privateKey));
            assertTrue(innerNodes.contains("mtu: 1220\n    dialer-proxy: warp-carrier"));
            assertEquals(inner==AWG,innerNodes.contains("amnezia-wg-option:"));
            assertTrue(yaml.contains("    proxies: [warp-0, warp-1]"));
            assertFalse(yaml.contains("DIRECT"));
            assertFalse(yaml.contains("\n    proxy: warp-carrier\n"));
            assertEquals(3,yaml.split("ip: 172.16.0.2",-1).length-1);
        }
    }

    @Test public void nestedProbeHasOneCarrierPerBatchAndFixedTcpAndUdpDestinations() {
        WarpChain.Path path=new WarpChain.Path(new WarpChain.Scope(new WarpChain.Hops(AWG,WG),CARRIER),
                new WarpChain.Identities(identity(1),identity(2)));
        String profile=ChainProbe.profile(WG,null,path,Arrays.asList(EXIT,NEXT),
                Arrays.asList(new ChainProbe.Ports(15200,15201),new ChainProbe.Ports(15202,15203)),NetworkSettings.defaults(),1280);
        assertEquals(2,profile.split("dialer-proxy: warp-carrier",-1).length-1);
        assertEquals(1,profile.split("name: warp-carrier",-1).length-1);
        assertTrue(profile.contains("target: speed.cloudflare.com:443\n    proxy: probe-hop-0"));
        assertTrue(profile.contains("network: [udp]\n    target: 1.1.1.1:53\n    proxy: probe-hop-0"));
        assertTrue(profile.contains("rules: ['MATCH,REJECT']"));
        assertFalse(profile.contains("tun:"));
    }

    @Test public void rejectsSingleKeyAndNonWireGuardHopsAndDoesNotOfferUnverifiedSeeds() {
        assertThrows(IllegalArgumentException.class,()->new WarpChain.Identities(identity(1),identity(1)));
        assertThrows(IllegalArgumentException.class,()->new WarpChain.Hops(MASQUE,WG));
        assertThrows(IllegalArgumentException.class,()->new WarpChain.Scope(new WarpChain.Hops(WG,AWG),"162.159.199.2:443"));
        assertThrows(IllegalArgumentException.class,()->WarpProfile.render(WWARP,EXIT,identity(1)));
        assertTrue(HotRoute.visibleEndpoints(WWARP,null,Collections.emptyList()).isEmpty());
        assertArrayEquals(new WarpRegistration.Device[]{WarpRegistration.Device.WIREGUARD,WarpRegistration.Device.OUTER},
                WarpRegistration.devices(WWARP));
    }

    @Test public void exportKeepsTheCarrierAndTheInnerNodesTogether() {
        WarpChain.Path path=new WarpChain.Path(new WarpChain.Scope(new WarpChain.Hops(WG,AWG),CARRIER),
                new WarpChain.Identities(identity(1),identity(2)));
        NodeSelection.Score inner=NodeSelection.Score.desktop(EXIT,42,new DesktopSelection.Quality(5,5,18),1);
        String text=NodeExport.renderChain(path,Arrays.asList(inner,inner),NetworkSettings.defaults());
        assertEquals(1,text.split("name: warp-carrier",-1).length-1);
        assertEquals(1,text.split("name: TrashVPN-GOOL-01",-1).length-1);
        assertTrue(text.contains("dialer-proxy: warp-carrier"));
        assertEquals("",NodeExport.renderChain(path,Collections.emptyList(),NetworkSettings.defaults()));
    }

    @Test public void desktopPlanIncludesKnownPortsAndBoundedRandomCrossSubnetWaves() {
        String hint="8.35.211.66:8886";
        for (ScanIntensity l:ScanIntensity.values()) {
            List<String> a=DesktopSelection.candidates(Arrays.asList(hint,hint,"127.0.0.1:2408"),new Random(9),l);
            List<String> b=DesktopSelection.candidates(Collections.singletonList(hint),new Random(10),l);
            assertEquals(a,DesktopSelection.candidates(Collections.singletonList(hint),new Random(9),l));
            assertNotEquals(a,b);
            assertEquals(l.poolSize(),a.size());
            assertEquals(hint,a.get(0));
            assertEquals(a.size(),new HashSet<>(a).size());
            assertTrue(a.stream().allMatch(DesktopSelection::allowed));
            assertTrue(a.stream().map(s->s.substring(0,s.lastIndexOf('.'))).distinct().count()>8);
        }
        assertFalse(NodeSelection.allowed(WG,hint));
        assertTrue(NodeSelection.allowed(WWARP,hint));
        assertFalse(DesktopSelection.allowed("162.159.192.0:2408"));
        assertFalse(DesktopSelection.allowed("162.159.192.255:2408"));
        assertFalse(DesktopSelection.allowed("162.159.192.1:443"));
        assertFalse(DesktopSelection.allowed("[2606:4700:d0::1]:2408"));
    }

    @Test public void sortAndTierThresholdsUseLossThenRttAndKeepUnmeasuredFallbackLast() {
        DesktopSelection.Quality full=new DesktopSelection.Quality(5,5,550);
        DesktopSelection.Quality oneLost=new DesktopSelection.Quality(4,5,20);
        DesktopSelection.Quality fallback=new DesktopSelection.Quality(0,5,0);
        assertTrue(full.compareTo(oneLost)<0);
        assertTrue(oneLost.compareTo(fallback)<0);
        assertTrue(DesktopSelection.Policy.forLevel(ScanIntensity.LOW).good(oneLost));
        assertFalse(DesktopSelection.Policy.forLevel(ScanIntensity.MEDIUM).good(oneLost));
        assertFalse(DesktopSelection.Policy.forLevel(ScanIntensity.HIGH).good(full));
        assertFalse(DesktopSelection.Policy.forLevel(ScanIntensity.HIGH).good(fallback));
        assertThrows(IllegalArgumentException.class,()->new DesktopSelection.Quality(0,5,80));
        assertArrayEquals(new int[]{22,38,58},Arrays.stream(ScanIntensity.values())
                .mapToInt(l->DesktopSelection.Policy.forLevel(l).seconds()).toArray());
    }
}
