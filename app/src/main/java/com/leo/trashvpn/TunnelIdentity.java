package com.leo.trashvpn;

import java.util.Base64;

/** Only tunnel parameters cross the boundary into Mihomo; never a registration token. */
final class TunnelIdentity {
    final String privateKey, peerKey, address, ipv6Address, clientId;

    TunnelIdentity(boolean masque, String privateKey, String peerKey, String address, String clientId) {
        this(masque,privateKey,peerKey,address,"",clientId);
    }
    TunnelIdentity(boolean masque,String privateKey,String peerKey,String address,String ipv6,String clientId) {
        this.privateKey = WarpCredentials.requireBase64(privateKey, masque ? 48 : 32, masque ? 256 : 32);
        this.peerKey = WarpCredentials.requireBase64(peerKey, masque ? 65 : 32, masque ? 256 : 32);
        this.address = ipv4(address);
        this.ipv6Address=ipv6.isEmpty()?"":globalIpv6(ipv6);
        this.clientId = clientId.isEmpty() || masque ? "" : WarpCredentials.requireBase64(clientId, 3, 3);
    }
    boolean hasIpv6() { return !ipv6Address.isEmpty(); }
    String address(IpFamily family) {
        if (family==IpFamily.V4) return address;
        if (!hasIpv6()) throw new IllegalArgumentException("No assigned WARP IPv6 address");
        return ipv6Address;
    }

    static String globalIpv6(String value) {
        if (!IpEndpoint.globallyRouted(value)) throw new IllegalArgumentException("Invalid WARP IPv6 address");
        return IpEndpoint.ipv6(value);
    }

    static String ipv4(String input) {
        String[] parts = input.split("\\.", -1);
        if (parts.length != 4) throw new IllegalArgumentException("Invalid IPv4");
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255)
                throw new IllegalArgumentException("Invalid IPv4");
        }
        return input;
    }

    String reservedYaml() {
        if (clientId.isEmpty()) return "";
        byte[] b = Base64.getDecoder().decode(clientId);
        return "        reserved: [" + (b[0]&255) + ", " + (b[1]&255) + ", " + (b[2]&255) + "]\n";
    }

}
