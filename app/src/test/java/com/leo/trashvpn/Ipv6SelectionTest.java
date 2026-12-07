package com.leo.trashvpn;

import org.json.JSONObject;
import org.junit.Test;
import java.time.Instant;
import java.util.*;
import static com.leo.trashvpn.IpFamily.*;
import static com.leo.trashvpn.WarpProfile.Protocol.*;
import static org.junit.Assert.*;

public class Ipv6SelectionTest {
    private static final String WG6="[2606:4700:d0::a29f:c001]:2408", WARP_ADDRESS="2606:4700:110::1234";
    private static final String WG4="8.35.211.66:880";

    @Test public void parsesAndCanonicalizesIpv6WithoutHostnameOrV4Mapping() {
        IpEndpoint parsed=IpEndpoint.parse("[2606:4700:00D0:0:0:0:A29F:C001]:2408");
        assertEquals(WG6,parsed.toString());
        assertEquals("2606:4700:d0::a29f:c001",parsed.host());
        assertEquals(2408,parsed.port());
        assertEquals(V6,parsed.family());
        assertEquals("2001::1:0:0:2:3",IpEndpoint.ipv6("2001:0:0:1:0:0:2:3"));
        for (String bad:Arrays.asList("::ffff:a29f:c001","::ffff:162.159.192.1","::1%wlan0","2606:::1",
                "2606:4700::1::2","2606:4700:1:2:3:4:5",":2606:4700:1:2:3:4:5:6","2606:4700::1/64"))
            assertThrows(bad,IllegalArgumentException.class,()->IpEndpoint.ipv6(bad));
        for (String bad:Arrays.asList("2606:4700:d0::1:2408","[2606:4700:d0::1]:02408","[2606:4700:d0::1]:65536",
                "[2606:4700:d0::1]:443\n","example.com:2408","[162.159.192.1]:2408"))
            assertThrows(bad,IllegalArgumentException.class,()->IpEndpoint.parse(bad));
    }

    @Test public void scopesGatewaysPortsAndHistoryByFamilyAndProtocol() {
        assertTrue(NodeSelection.allowed(AWG,V6,WG6));
        assertTrue(NodeSelection.allowed(WG,V6,"[2606:4700:d1:27::9]:878"));
        assertFalse(NodeSelection.allowed(WG,V6,"[2606:4700:d3::1]:2408"));
        assertFalse(NodeSelection.allowed(WG,V6,"[2606:4700:00D0::1]:2408")); // Noncanonical aliases cannot duplicate a row.
        assertFalse(NodeSelection.allowed(MASQUE,V6,WG6));
        assertFalse(NodeSelection.allowed(WG,V6,WG4));
        assertFalse(NodeSelection.allowed(WG,V4,WG6));
        assertFalse(NodeSelection.allowed(WWARP,V6,WG6));
        assertTrue(NodeSelection.allowed(MASQUE,V6,"[2606:4700:104::2]:8095"));
        assertFalse(NodeSelection.allowed(MASQUE,V6,"[2606:4700:104::42]:8095"));
        assertFalse(NodeSelection.allowed(MASQUE,V6,"[2606:4700:104::2]:2408"));
    }

    @Test public void wireGuardUsesBoundedWindowsPoolsAndGivesBothSubnetsEarlyWork() {
        String hint="[2606:4700:d1::abc:1234]:878";
        List<String> history=Arrays.asList(WG4,hint,hint,"[2001:db8::1]:2408");
        for (ScanIntensity tier:ScanIntensity.values()) {
            List<String> a=NodeSelection.candidates(WG,V6,history,new Random(42),tier,tier.poolSize());
            List<String> b=NodeSelection.candidates(AWG,V6,history,new Random(17),tier,tier.poolSize());
            assertEquals(tier.poolSize(),a.size());
            assertEquals(hint,a.get(0));
            assertEquals(a.size(),new HashSet<>(a).size());
            assertTrue(a.stream().allMatch(s->NodeSelection.allowed(WG,V6,s)));
            assertNotEquals(a,b);
            List<String> early=a.subList(0,tier.workers()*2);
            assertTrue(early.stream().anyMatch(s->s.startsWith("[2606:4700:d0:") && !WG.seeds(V6).contains(s)));
            assertTrue(early.stream().anyMatch(s->s.startsWith("[2606:4700:d1:") && !WG.seeds(V6).contains(s)));
        }
    }

    @Test public void masqueOnlyTestsKnownH3GatewaysAndAllSevenPortsInHighTier() {
        String hint="[2606:4700:104::1]:8443";
        List<String> history=Arrays.asList(hint,hint,WG6,"[2606:4700:104::5]:443");
        for (ScanIntensity tier:ScanIntensity.values()) {
            List<String> a=NodeSelection.candidates(MASQUE,V6,history,new Random(3),tier,tier.poolSize());
            assertEquals(new int[]{12,20,28}[tier.ordinal()],a.size());
            assertEquals(hint,a.get(0));
            assertEquals(a.size(),new HashSet<>(a).size());
            assertEquals(4,a.stream().map(s->IpEndpoint.parse(s).host()).distinct().count());
            assertTrue(a.stream().allMatch(s->NodeSelection.allowed(MASQUE,V6,s)));
            for (String seed:MASQUE.seeds(V6)) assertTrue(a.subList(0,5).contains(seed));
            if (tier==ScanIntensity.HIGH) assertEquals(7,a.stream().map(s->IpEndpoint.parse(s).port()).distinct().count());
        }
    }

    @Test public void ipv6ProfileUsesAssignedAddressAndLiteralProbeButNoIpv4Exit() {
        NetworkSettings settings=new NetworkSettings(7,900,"",true,false,V6);
        TunnelIdentity id=identity(false,WARP_ADDRESS);
        String base=WarpProfile.render(AWG,WG6,id,settings);
        assertTrue(base.contains("\nipv6: true\n"));
        assertTrue(base.contains("    ipv6: '"+WARP_ADDRESS+"'"));
        assertTrue(base.contains("ip-version: ipv6"));
        assertTrue(base.contains("allowed-ips: ['::/0']"));
        assertTrue(base.contains("amnezia-wg-option:"));
        assertFalse(base.contains("172.16.0.2"));
        assertFalse(base.contains("0.0.0.0/0"));
        assertTrue(base.contains("mtu: 1280"));
        assertTrue(base.contains("https://[2606:4700:4700::1111]/dns-query#"+WarpProfile.PROXY));
        String wave=ProbeWave.profile(WG,id,Collections.singletonList(WG6),Collections.singletonList(23415),settings);
        assertTrue(wave.contains("target: '[2606:4700:4700::1111]:443'"));
        assertTrue(wave.contains("MATCH,REJECT"));
        assertFalse(wave.contains("DIRECT"));
        assertThrows(IllegalArgumentException.class,()->WarpProfile.render(AWG,WG6,identity(false,""),settings));
        assertThrows(IllegalArgumentException.class,()->WarpProfile.render(WG,WG4,id,settings));
        assertEquals("fd66:7472:6173:6800::1/126",V6.tunCidr());
        assertEquals("::",settings.dnsHijack());
        assertEquals(V6.tunDns,settings.advertisedDns());
        NetworkSettings custom=new NetworkSettings(7,0,"2606:4700:4700:0::1001",true,false,V6);
        assertEquals("udp://[2606:4700:4700::1001]:53#"+WarpProfile.PROXY,custom.upstream());
        NetworkSettings without=new NetworkSettings(7,0,"2606:4700:4700::1001",true,true,V6);
        assertNull(without.advertisedDns());
        assertEquals("",without.dnsHijack());
        assertEquals(V6.resolver,without.outboundResolver());
        assertThrows(IllegalArgumentException.class,()->NetworkSettings.dns("1.1.1.1",V6));
        assertThrows(IllegalArgumentException.class,()->NetworkSettings.dns("fe80::1",V6));
    }

    @Test public void warpMarkerMustBeAccompaniedByAnUnambiguousIpv6Exit() {
        assertEquals(TraceResult.ON,WarpProbe.Result.fromTrace("warp=on\nip=2606:4700::9\n",1,V6).marker);
        assertEquals(TraceResult.PLUS,WarpProbe.Result.fromTrace("ip=2606:4700::9\r\nwarp=plus\r\n",1,V6).marker);
        assertEquals(TraceResult.NOT_WARP,WarpProbe.Result.fromTrace("warp=off\nip=2606:4700::9\n",1,V6).marker);
        for (String bad:Arrays.asList("warp=on\n","warp=on\nip=1.0.0.1\n","warp=on\nip=fe80::1\n",
                "warp=on\nip=2606:4700::9\nip=2606:4700::8\n"))
            assertFalse(WarpProbe.Result.fromTrace(bad,1,V6).marker.verified());
    }

    @Test public void registrationRetainsCloudflareAssignedIpv6ForBothIdentityTypesAndLegacyRemainsV4() throws Exception {
        for (boolean masque:new boolean[]{false,true}) {
            WarpPhaseTwoTest.Journal j=new WarpPhaseTwoTest.Journal();
            TunnelIdentity id=WarpRegistration.provision(masque,j,Instant.EPOCH,(method,suffix,bearer,request)->{
                boolean post="POST".equals(method);
                JSONObject reply=WarpPhaseTwoTest.response(!post && masque?91:32);
                if (!post && !masque) return new JSONObject();
                reply.getJSONObject("config").getJSONObject("interface").getJSONObject("addresses")
                        .put("v6","2606:4700:0110:0::1234/128");
                return post?reply.put("id","synthetic-id").put("token","synthetic-bearer"):reply;
            });
            assertEquals(WARP_ADDRESS,id.address(V6));
            assertEquals("172.16.0.77",id.address(V4));
            assertFalse(j.read().has("token"));
            assertEquals(WARP_ADDRESS,WarpRegistration.ready(j.read(),masque).address(V6));
        }
        TunnelIdentity legacy=identity(false,"");
        assertFalse(legacy.hasIpv6());
        assertEquals("172.16.0.2",legacy.address(V4));
        assertThrows(IllegalArgumentException.class,()->legacy.address(V6));
    }

    @Test public void realV6RowsHaveCorrectExportAddresses() throws Exception {
        TunnelIdentity id=identity(false,WARP_ADDRESS);
        NetworkSettings net=new NetworkSettings(7,0,"",true,false,V6);
        List<NodeSelection.Score> cached=Arrays.asList(new NodeSelection.Score(WG4,2,3,10,1),
                NodeSelection.Score.measured(WG6,new long[]{70,210,90},1));
        String v2=NodeExport.render(WG,cached,NodeExport.Format.V2RAYN,id,net);
        assertTrue(v2.contains("@"+WG6+"?"));
        assertTrue(v2.contains("address=2606%3A4700%3A110%3A%3A1234%2F128"));
        assertFalse(v2.contains(WG4));
        JSONObject e=new JSONObject(NodeExport.render(WG,cached,NodeExport.Format.SING_BOX,id,net))
                .getJSONArray("endpoints").getJSONObject(0);
        assertEquals(WARP_ADDRESS+"/128",e.getJSONArray("address").getString(0));
        JSONObject peer=e.getJSONArray("peers").getJSONObject(0);
        assertEquals("2606:4700:d0::a29f:c001",peer.getString("address"));
        assertEquals("::/0",peer.getJSONArray("allowed_ips").getString(0));
        assertEquals(Collections.emptyList(),HotRoute.visibleEndpoints(WG,V6,WG6,Collections.emptyList()));
    }

    private static TunnelIdentity identity(boolean masque,String ipv6) {
        byte[] key=new byte[masque?91:32];
        Arrays.fill(key,(byte)9);
        String b64=Base64.getEncoder().encodeToString(key);
        return new TunnelIdentity(masque,b64,b64,"172.16.0.2",ipv6,"AQID");
    }
}
