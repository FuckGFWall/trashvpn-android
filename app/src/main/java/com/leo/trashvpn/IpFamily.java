package com.leo.trashvpn;

/** Selects both the WARP gateway family and the traffic family of the Android tunnel. */
enum IpFamily {
    V4("IPv4","","198.18.0.1",30,"198.18.0.2","0.0.0.0","1.1.1.1","www.cloudflare.com"),
    V6("IPv6",".v6","fd66:7472:6173:6800::1",126,"fd66:7472:6173:6800::2","::",
            "2606:4700:4700::1111","one.one.one.one");

    final String label, keySuffix, tunAddress, tunDns, wildcard, resolver, traceHost;
    final int tunPrefix;

    IpFamily(String label,String suffix,String tunAddress,int tunPrefix,String tunDns,String wildcard,
             String resolver,String traceHost) {
        this.label=label; keySuffix=suffix; this.tunAddress=tunAddress; this.tunPrefix=tunPrefix;
        this.tunDns=tunDns; this.wildcard=wildcard; this.resolver=resolver; this.traceHost=traceHost;
    }

    static IpFamily parse(String value) { return V6.name().equals(value)?V6:V4; }
    boolean supported(WarpProfile.Protocol protocol) { return this==V4 || protocol!=WarpProfile.Protocol.WWARP; }
    String tunCidr() { return tunAddress+"/"+tunPrefix; }
    String allCidr() { return wildcard+"/0"; }
    String uriHost(String address) { return this==V6?"["+address+"]":address; }
    String traceTarget() { return uriHost(this==V6?resolver:traceHost)+":443"; }
}
