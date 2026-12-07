package com.leo.trashvpn;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class WarpProfile {
    static final String PROXY = "PHASE1-WARP";
    static final String DNS = IpFamily.V4.tunDns;

    enum Protocol {
        AWG("8.35.211.66:880", "8.35.211.128:854", "8.35.211.113:854", "8.35.211.25:859"),
        WG("8.39.214.93:854", "8.39.214.182:854", "8.39.214.178:859", "8.39.125.29:854"),
        MASQUE("162.159.199.2:8443", "162.159.199.2:8095"),
        WWARP();

        final List<String> endpoints;

        Protocol(String... endpoints) { this.endpoints = Collections.unmodifiableList(Arrays.asList(endpoints)); }
        List<String> seeds(IpFamily family) { return family==IpFamily.V4?endpoints:Ipv6Candidates.seeds(this); }
    }

    static String render(Protocol protocol, String endpoint, TunnelIdentity identity) {
        return render(protocol,endpoint,identity,NetworkSettings.defaults());
    }

    static String render(Protocol protocol,String endpoint,TunnelIdentity identity,NetworkSettings settings) {
        return baseYaml(settings)+"rules:\n  - MATCH,"+PROXY+"\nproxies:\n"
                + proxyYaml(protocol,endpoint,PROXY,identity,settings);
    }

    static String baseYaml(NetworkSettings settings) {
        return String.format(Locale.ROOT,"""
                mode: rule
                ipv6: %b
                log-level: silent
                allow-lan: false
                find-process-mode: off
                geo-auto-update: false
                profile:
                  store-selected: false
                  store-fake-ip: false
                %s
                """,settings.family==IpFamily.V6,dnsBlock(settings).trim());
    }

    static String proxyYaml(Protocol protocol,String endpoint,String name,TunnelIdentity identity,NetworkSettings settings) {
        return proxyYaml(protocol,endpoint,name,identity,settings,settings.probeSeconds);
    }

    static String proxyYaml(Protocol protocol,String endpoint,String name,TunnelIdentity identity,NetworkSettings settings,int handshakeSeconds) {
        if (protocol==Protocol.WWARP || !NodeSelection.allowed(protocol,settings.family,endpoint))
            throw new IllegalArgumentException("Invalid standalone WARP endpoint");
        return outboundYaml(protocol,endpoint,name,identity,settings.outboundResolver(),handshakeSeconds,
                settings.family==IpFamily.V6?settings.effectiveMtu(0):0,null);
    }

    static String chainHopYaml(Protocol protocol,String endpoint,String name,TunnelIdentity identity,String dns,int mtu,String dialer) {
        if (!WarpChain.wireGuard(protocol) || !DesktopSelection.allowed(endpoint) || mtu<=0
                || (dialer!=null && !validName(dialer))) throw new IllegalArgumentException("Invalid WARP chain hop");
        return outboundYaml(protocol,endpoint,name,identity,dns,0,mtu,dialer);
    }

    private static boolean validName(String name) { return name.matches("[A-Za-z0-9_.-]{1,64}"); }

    private static String outboundYaml(Protocol protocol,String endpoint,String name,TunnelIdentity identity,
                                       String dns,int handshakeSeconds,int mtu,String dialer) {
        if (!validName(name)) throw new IllegalArgumentException("Invalid node name");
        IpEndpoint peer=IpEndpoint.parse(endpoint);
        IpFamily family=peer.family();
        String ip=peer.host();
        String common = """
                  - name: %s
                    udp: true
                """;
        common=String.format(Locale.ROOT,common,name);
        common+=family==IpFamily.V6?"    ipv6: '"+identity.address(family)+"'\n    ip-version: ipv6\n"
                :"    ip: "+identity.address(family)+"\n";
        // Mihomo accepts an IPv6 literal as a DNS server without a port.
        if (dns!=null) common+="    remote-dns-resolve: true\n    dns: ['"+dns+"']\n";
        if (mtu>0) common+="    mtu: "+mtu+"\n";
        if (dialer!=null) common+="    dialer-proxy: "+dialer+"\n";
        if (protocol == Protocol.MASQUE) {
            return common + String.format(Locale.ROOT, """
                    type: masque
                    server: %s
                    port: %d
                    sni: consumer-masque.cloudflareclient.com
                    private-key: '%s'
                    public-key: '%s'
                    congestion-controller: bbr
                    ip-stack:
                      mode: gvisor
                    handshake-timeout: %d
                """, ip, peer.port(), identity.privateKey, identity.peerKey, handshakeSeconds);
        }
        String wg = common + String.format(Locale.ROOT, """
                    type: wireguard
                    private-key: '%s'
                    peers:
                      - server: %s
                        port: %d
                        public-key: '%s'
                        allowed-ips: ['%s']
                        persistent-keepalive: 25
                """, identity.privateKey, ip, peer.port(), identity.peerKey, family.allCidr()) + identity.reservedYaml();
        if (protocol == Protocol.WG) return wg;
        return wg + """
                    amnezia-wg-option:
                      jc: 6
                      jmin: 10
                      jmax: 50
                      s1: 0
                      s2: 0
                      h1: 1
                      h2: 2
                      h3: 3
                      h4: 4
                      i1: '<r 2><b 0x858000010001000000000669636c6f756403636f6d0000010001c00c000100010000105a00044d583737>'
                """;
    }

    static String dnsBlock(NetworkSettings settings) {
        if (!settings.protectedDns()) return "dns:\n  enable: false\n";
        if (settings.family==IpFamily.V6) return String.format(Locale.ROOT,"""
                dns:
                  enable: true
                  ipv6: true
                  enhanced-mode: redir-host
                  default-nameserver: ['2606:4700:4700::1111']
                  proxy-server-nameserver: ['2606:4700:4700::1111']
                  nameserver: ['%s']
                """,settings.upstream());
        return String.format(Locale.ROOT, """
                dns:
                  enable: true
                  ipv6: false
                  enhanced-mode: fake-ip
                  fake-ip-range: 198.19.0.1/16
                  default-nameserver: ['1.1.1.1']
                  proxy-server-nameserver: ['1.1.1.1']
                  nameserver: ['%s']
                """,settings.upstream());
    }
}
