package com.leo.trashvpn;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Numeric literals only: never resolve an endpoint or accept a zone, URI, or mapped IPv4 address. */
record IpEndpoint(String host,int port,IpFamily family) {
    static IpEndpoint parse(String value) {
        if (value==null || value.length()>54) throw invalid();
        int colon=value.lastIndexOf(':');
        if (colon<1) throw invalid();
        String literal=value.substring(0,colon), portText=value.substring(colon+1);
        if (!portText.matches("[1-9][0-9]{0,4}")) throw invalid();
        int port=Integer.parseInt(portText);
        if (port>65535) throw invalid();
        if (literal.startsWith("[") && literal.endsWith("]"))
            return new IpEndpoint(ipv6(literal.substring(1,literal.length()-1)),port,IpFamily.V6);
        return new IpEndpoint(TunnelIdentity.ipv4(literal),port,IpFamily.V4);
    }

    @Override public String toString() {
        return family.uriHost(host)+":"+port;
    }

    static String ipv6(String input) { return format(hextets(input)); }
    static boolean globallyRouted(String host) {
        try { return (hextets(host)[0]&0xe000)==0x2000; }
        catch (IllegalArgumentException e) { return false; }
    }

    static InetAddress inet6(String value) {
        int[] groups=hextets(value);
        byte[] bytes=new byte[16];
        for (int i=0;i<8;i++) { bytes[2*i]=(byte)(groups[i]>>8); bytes[2*i+1]=(byte)groups[i]; }
        try { return InetAddress.getByAddress(bytes); }
        catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
    }

    private static int[] hextets(String input) {
        if (input==null || input.length()>39 || input.indexOf(':')<0) throw invalid();
        int split=input.indexOf("::");
        String[] left=groups(split<0?input:input.substring(0,split));
        String[] right=split<0?new String[0]:groups(input.substring(split+2));
        int total=left.length+right.length;
        if (split<0 ? total!=8 : total>=8) throw invalid();
        int[] result=new int[8];
        for (int i=0;i<left.length;i++) result[i]=hextet(left[i]);
        for (int i=0;i<right.length;i++) result[8-right.length+i]=hextet(right[i]);
        if ((result[0]|result[1]|result[2]|result[3]|result[4])==0 && result[5]==0xffff) throw invalid();
        return result;
    }

    private static String[] groups(String half) { return half.isEmpty()?new String[0]:half.split(":",-1); }
    private static int hextet(String group) {
        if (!group.matches("[0-9a-fA-F]{1,4}")) throw invalid();
        return Integer.parseInt(group,16);
    }

    static String format(int[] groups) {
        int best=-1,length=1;
        for (int i=0;i<8;) {
            if (groups[i]!=0) { i++; continue; }
            int end=i+1;
            while (end<8 && groups[end]==0) end++;
            if (end-i>length) { best=i; length=end-i; }
            i=end;
        }
        StringBuilder out=new StringBuilder();
        for (int i=0;i<8;) {
            if (i==best) { out.append("::"); i+=length; continue; }
            if (out.length()>0 && out.charAt(out.length()-1)!=':') out.append(':');
            out.append(Integer.toHexString(groups[i++]));
        }
        return out.toString();
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid IP endpoint or literal"); }
}
