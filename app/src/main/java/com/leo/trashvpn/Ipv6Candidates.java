package com.leo.trashvpn;

import java.util.*;
import static com.leo.trashvpn.WarpProfile.Protocol;

/** Windows' consumer IPv6 ranges. Only real H3 gateways are probed, not their entire /48s. */
final class Ipv6Candidates {
    private static final int[] WG_NETS={0xd0,0xd1};
    private static final int[] FIRST={2408,854,880,500,1701,859,4500,864};
    private static final int[] H3_PORTS={443,8443,8095,4443,500,4500,1701};
    private static final List<String> WG_GATEWAYS=Arrays.asList("2606:4700:d0::a29f:c001","2606:4700:d1::a29f:c301");
    private static final List<String> H3_GATEWAYS=Arrays.asList("2606:4700:103::2","2606:4700:104::2",
            "2606:4700:103::1","2606:4700:104::1");
    private static final List<String> WG_SEEDS=Collections.unmodifiableList(Arrays.asList(
            pair(WG_GATEWAYS.get(0),2408),pair(WG_GATEWAYS.get(1),2408),
            pair(WG_GATEWAYS.get(0),854),pair(WG_GATEWAYS.get(1),854)));
    private static final List<String> H3_SEEDS=Collections.unmodifiableList(Arrays.asList(
            pair(H3_GATEWAYS.get(0),443),pair(H3_GATEWAYS.get(1),443),
            pair(H3_GATEWAYS.get(2),443),pair(H3_GATEWAYS.get(3),443)));

    static boolean allowed(Protocol protocol,IpEndpoint endpoint) {
        if (endpoint.family()!=IpFamily.V6 || protocol==Protocol.WWARP) return false;
        if (protocol==Protocol.MASQUE) {
            if (!H3_GATEWAYS.contains(endpoint.host())) return false;
            for (int port:H3_PORTS) if (port==endpoint.port()) return true;
            return false;
        }
        return (endpoint.host().startsWith("2606:4700:d0:") || endpoint.host().startsWith("2606:4700:d1:"))
                && DesktopSelection.knownPort(endpoint.port());
    }

    static List<String> seeds(Protocol protocol) {
        if (protocol==Protocol.WWARP) return Collections.emptyList();
        return protocol==Protocol.MASQUE?H3_SEEDS:WG_SEEDS;
    }

    static int limit(Protocol protocol,ScanIntensity level) {
        return protocol==Protocol.MASQUE?new int[]{12,20,28}[level.ordinal()]:level.poolSize();
    }

    static List<String> plan(Protocol protocol,ScanIntensity level,List<String> history,Random random,int requested) {
        if (protocol==Protocol.WWARP) throw new IllegalArgumentException("WARP-in-WARP does not support IPv6");
        int cap=Math.min(requested,limit(protocol,level));
        Set<String> result=new LinkedHashSet<>();
        int preferred=0;
        for (String ep:history) {
            if (result.size()>=Math.min(level.goal,cap)) break;
            if (NodeSelection.allowed(protocol,IpFamily.V6,ep) && result.add(ep) && preferred==0)
                preferred=IpEndpoint.parse(ep).port();
        }

        if (protocol==Protocol.MASQUE) {
            // Move ports diagonally across the four known gateways in both prefixes.
            for (String seed:H3_SEEDS) if (result.size()<cap) result.add(seed);
            for (int wave=0;wave<H3_PORTS.length && result.size()<cap;wave++)
                for (int i=0;i<H3_GATEWAYS.size() && result.size()<cap;i++)
                    add(result,H3_GATEWAYS.get(i),H3_PORTS[(i+wave)%H3_PORTS.length],cap);
            return new ArrayList<>(result);
        }

        for (String seed:WG_SEEDS) if (result.size()<cap) result.add(seed);
        List<String> sampled=new ArrayList<>();
        int perSubnet=DesktopSelection.Policy.forLevel(level).addressesPerSubnet();
        for (int i=0;i<perSubnet;i++) for (int prefix:WG_NETS) {
            String ip;
            do {
                int[] address={0x2606,0x4700,prefix,0,random.nextInt(65536),random.nextInt(65536),
                        random.nextInt(65536),random.nextInt(65536)};
                ip=IpEndpoint.format(address);
            } while (sampled.contains(ip) || WG_GATEWAYS.contains(ip));
            sampled.add(ip);
        }
        // Known gateways and new /48 samples both get a chance in early waves.
        for (int i=0;i<Math.max(sampled.size(),FIRST.length);i++) {
            int port=FIRST[i%FIRST.length];
            add(result,WG_GATEWAYS.get(i%WG_GATEWAYS.size()),port,cap);
            if (i<sampled.size()) add(result,sampled.get(i),preferred!=0 && i<2?preferred:port,cap);
        }
        List<String> ips=new ArrayList<>(WG_GATEWAYS);
        ips.addAll(sampled);
        List<Integer> ports=DesktopSelection.shuffledPorts(random);
        // No exhaustive /48 scan: cap the actual address/port pairs and diversify the tail.
        for (int wave=0;wave<ports.size() && result.size()<cap;wave++)
            for (int i=0;i<ips.size() && result.size()<cap;i++)
                add(result,ips.get(i),ports.get((wave+i)%ports.size()),cap);
        return new ArrayList<>(result);
    }

    private static String pair(String ip,int port) { return "["+ip+"]:"+port; }
    private static void add(Set<String> result,String ip,int port,int cap) {
        if (result.size()<cap) result.add(pair(ip,port));
    }
}
