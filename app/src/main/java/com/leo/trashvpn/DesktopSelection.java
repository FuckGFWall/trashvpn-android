package com.leo.trashvpn;

import java.util.*;

/** Windows' bounded IPv4 WireGuard selection policy, for the two WARP-in-WARP stages. */
final class DesktopSelection {
    private static final int[] PORTS={
            2408,500,1701,4500,854,859,864,878,880,890,891,894,903,908,928,934,939,942,943,945,
            946,955,968,987,988,1002,1010,1014,1018,1070,1074,1180,1387,1843,2371,2506,3138,
            3476,3581,3854,4177,4198,4233,5279,5956,7103,7152,7156,7281,7559,8319,8742,8854,8886
    };
    private static final List<Integer> FIRST=Arrays.asList(2408,854,880,500,1701,859,4500,864);
    static final int MAX_ECHOES=10;

    record Policy(int addressesPerSubnet,int echoes,int seconds,int candidateSeconds,int goodMs,int lossPercent) {
        static Policy forLevel(ScanIntensity level) {
            return switch(level) {
                case LOW -> new Policy(1,5,22,15,600,20);
                case MEDIUM -> new Policy(3,7,38,19,450,15);
                case HIGH -> new Policy(8,10,58,22,350,10);
            };
        }
        boolean good(Quality q) {
            return q.replies()>0 && q.rttMs()<=goodMs && (q.sent()-q.replies())*100<=lossPercent*q.sent();
        }
    }

    record Quality(int replies,int sent,long rttMs) implements Comparable<Quality> {
        Quality {
            if ((sent!=5 && sent!=7 && sent!=MAX_ECHOES) || replies<0 || replies>sent
                    || rttMs<0 || rttMs>60_000 || (rttMs==0)!=(replies==0))
                throw new IllegalArgumentException("Invalid tunnel measurement");
        }
        @Override public int compareTo(Quality other) {
            // Like Windows: an observed RTT first, then lower packet loss, then lower RTT.
            int observed=Boolean.compare(other.replies>0,replies>0);
            if (observed!=0) return observed;
            int loss=Integer.compare(other.replies*sent,replies*other.sent);
            return loss!=0 ? loss : Long.compare(rttMs,other.rttMs);
        }
    }

    static boolean allowed(String endpoint) { return NodeSelection.allowedWireGuard(endpoint,PORTS,true); }
    static boolean knownPort(int port) {
        for (int candidate:PORTS) if (candidate==port) return true;
        return false;
    }
    static List<Integer> shuffledPorts(Random random) {
        List<Integer> ports=new ArrayList<>();
        for (int port:PORTS) ports.add(port);
        Collections.shuffle(ports,random);
        return ports;
    }

    static List<String> candidates(List<String> history,Random random,ScanIntensity level) {
        Policy policy=Policy.forLevel(level);
        int cap=level.poolSize();
        Set<String> out=new LinkedHashSet<>();
        List<Integer> first=new ArrayList<>(FIRST);
        for (String ep:history) {
            if (!allowed(ep) || !out.add(ep)) continue;
            if (out.size()==1) first.add(0,Integer.parseInt(ep.substring(ep.indexOf(':')+1)));
            if (out.size()==level.goal) break;
        }
        String[] seeds={"162.159.192.1","162.159.195.1"};
        for (int i=0;i<seeds.length;i++) {
            add(out,seeds[i],first.get(i),cap);
            add(out,seeds[i],first.get(i+1),cap);
        }

        // Draw without replacement; walk one address from each subnet before the next round.
        List<String> subnets=NodeSelection.wireGuardSubnets();
        List<String> addresses=new ArrayList<>();
        List<List<Integer>> hosts=new ArrayList<>();
        for (int i=0;i<subnets.size();i++) {
            List<Integer> shuffled=new ArrayList<>();
            for (int h=1;h<255;h++) shuffled.add(h);
            for (int round=0;round<policy.addressesPerSubnet();round++)
                Collections.swap(shuffled,round,round+random.nextInt(shuffled.size()-round));
            hosts.add(shuffled);
        }
        for (int round=0;round<policy.addressesPerSubnet();round++)
            for (int i=0;i<subnets.size();i++) addresses.add(subnets.get(i)+"."+hosts.get(i).get(round));
        for (int i=0;i<Math.min(addresses.size(),level.workers()*2);i++)
            add(out,addresses.get(i),first.get(i%first.size()),cap);
        List<Integer> ports=new ArrayList<>();
        for (int port:PORTS) ports.add(port);
        diagonal(out,addresses,ports,cap/2);
        Collections.shuffle(ports,random);
        diagonal(out,addresses,ports,cap);
        return new ArrayList<>(out);
    }

    private static void diagonal(Set<String> out,List<String> ips,List<Integer> ports,int limit) {
        for (int wave=0;wave<ports.size() && out.size()<limit;wave++)
            for (int i=0;i<ips.size() && out.size()<limit;i++)
                add(out,ips.get(i),ports.get((i+wave)%ports.size()),limit);
    }

    private static void add(Set<String> out,String ip,int port,int limit) {
        if (out.size()<limit) out.add(ip+":"+port);
    }
}
