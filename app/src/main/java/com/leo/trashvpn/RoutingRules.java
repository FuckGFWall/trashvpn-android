package com.leo.trashvpn;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntConsumer;

/** Only data is read from GitHub; paths, order, types and routing actions are local constants. */
final class RoutingRules {
    static final String SOURCE="https://raw.githubusercontent.com/FuckGFWall/trashvpn-rules/rules/";
    static final String CONTENTS_API="https://api.github.com/repos/FuckGFWall/trashvpn-rules/contents/";
    static final int MAX_MANIFEST=256*1024, MAX_PROVIDER=1024*1024, MAX_BUNDLE=3*1024*1024;
    private static final int ZSTD_MAGIC=0x28b52ffd;
    static final String ACTIVE_DIR="routing-active";

    record Provider(String name,String path,String behavior) {
        String file() { return name+".mrs"; }
    }
    record Asset(int size,String sha256) {
        Asset {
            if (size<4 || size>MAX_PROVIDER || !digest(sha256)) throw new IllegalArgumentException("Invalid provider metadata");
        }
        boolean matches(byte[] data) {
            if (data.length!=size || (((data[0]&255)<<24)|((data[1]&255)<<16)|((data[2]&255)<<8)|(data[3]&255))!=ZSTD_MAGIC)
                return false;
            try {
                byte[] digest=MessageDigest.getInstance("SHA-256").digest(data);
                for(int i=0;i<digest.length;i++)
                    if ((digest[i]&255)!=Integer.parseInt(sha256.substring(2*i,2*i+2),16)) return false;
                return true;
            } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        }
    }
    record Manifest(String revision,List<Asset> assets) {
        Manifest {
            assets=Collections.unmodifiableList(new ArrayList<>(assets));
            if (!digest(revision) || assets.size()!=5 || assets.stream().mapToInt(Asset::size).sum()>MAX_BUNDLE)
                throw new IllegalArgumentException("Invalid rules manifest");
        }
        int size() { return assets.stream().mapToInt(Asset::size).sum(); }
    }

    private static boolean digest(String text) { return text!=null && text.matches("[0-9a-f]{64}"); }
    static List<Provider> providers(RoutingPolicy.Country country) {
        return Arrays.asList(new Provider("tvpn-vpn-domain","common/vpn-domain.mrs","domain"),
                new Provider("tvpn-lan-domain","common/lan-domain.mrs","domain"),
                new Provider("tvpn-lan-ip","common/lan-ip.mrs","ipcidr"),
                new Provider("tvpn-local-domain",country.code+"/local-domain.mrs","domain"),
                new Provider("tvpn-local-ip",country.code+"/local-ip.mrs","ipcidr"));
    }

    static Manifest parse(byte[] json,RoutingPolicy.Country country) throws IOException {
        if (json.length>MAX_MANIFEST) throw new IOException("Rules manifest too large");
        try {
            JSONObject document=new JSONObject(new String(json,StandardCharsets.UTF_8));
            if (integer(document,"schema_version")!=1) throw new JSONException("Unsupported manifest schema");
            JSONArray order=document.getJSONObject("countries").getJSONObject(country.code).getJSONArray("providers");
            JSONObject products=document.getJSONObject("providers");
            List<Provider> expected=providers(country);
            if(order.length()!=expected.size()) throw new JSONException("Incomplete routing rules");
            List<Asset> assets=new ArrayList<>();
            for(int i=0;i<expected.size();i++) {
                Provider p=expected.get(i);
                if(!p.path.equals(order.get(i))) throw new JSONException("Unexpected provider path or order");
                JSONObject m=products.getJSONObject(p.path);
                if(!p.behavior.equals(m.get("behavior")) || !"mrs".equals(m.get("format")))
                    throw new JSONException("Unexpected rule type");
                assets.add(new Asset(integer(m,"bytes"),m.getString("sha256")));
            }
            return new Manifest(document.getString("revision"),assets);
        } catch (JSONException | IllegalArgumentException e) {
            throw new IOException("Invalid routing rules manifest",e);
        }
    }
    private static int integer(JSONObject json,String key) throws JSONException {
        Object number=json.get(key);
        if (!(number instanceof Integer)) throw new JSONException("Invalid integer: "+key);
        return (Integer)number;
    }

    interface Fetch { byte[] get(String path,int limit,IntConsumer bytes) throws IOException; }
    interface Progress { void bytes(int done,int total); }
    record Download(Manifest manifest,List<byte[]> files) {} // null files means already current
    static Download download(RoutingPolicy.Country country,Manifest cached,Fetch get,Progress progress) throws IOException {
        for (int attempt=0;;attempt++) {
            progress.bytes(0,0); // Checking (including after a branch update race).
            Manifest remote=parse(get.get("manifest.json",MAX_MANIFEST,ignored->{}),country);
            if (cached!=null && cached.revision.equals(remote.revision)) {
                if(!cached.equals(remote)) throw new IOException("Rule metadata changed without new revision");
                return new Download(remote,null);
            }
            try {
                List<byte[]> files=new ArrayList<>();
                List<Provider> providers=providers(country);
                int total=remote.size(), completed=0;
                progress.bytes(0,total);
                for (int i=0;i<providers.size();i++) {
                    Asset spec=remote.assets.get(i);
                    int base=completed;
                    byte[] data=get.get(providers.get(i).path,spec.size,n->progress.bytes(base+n,total));
                    if(!spec.matches(data)) throw new Inconsistent();
                    files.add(data);
                    completed+=data.length;
                }
                return new Download(remote,Collections.unmodifiableList(files));
            } catch(Inconsistent mixedRevision) {
                if(attempt!=0) throw mixedRevision;
            }
        }
    }
    static final class Inconsistent extends IOException {
        Inconsistent() { super("Rule files do not match the manifest"); }
    }

    static byte[] read(InputStream in,int limit,IntConsumer progress) throws IOException {
        ByteArrayOutputStream data=new ByteArrayOutputStream(Math.min(limit,8192));
        byte[] buffer=new byte[8192];
        for(int n;(n=in.read(buffer))!=-1;) {
            if (n>limit-data.size()) throw new Inconsistent();
            data.write(buffer,0,n);
            progress.accept(data.size());
        }
        return data.toByteArray();
    }

    /** Captured traffic only. Loopback per-node Trace listeners are explicitly pinned elsewhere. */
    static void appendYaml(StringBuilder yaml,boolean routeTun,RoutingPolicy.Country country,IpFamily family) {
        yaml.append("rules:\n");
        if (routeTun && country!=null) {
            // Keep verification and downloads on the selected WARP path even if future country lists overlap.
            rule(yaml,"DOMAIN,www.cloudflare.com",WarpProfile.PROXY,false);
            rule(yaml,"DOMAIN,raw.githubusercontent.com",WarpProfile.PROXY,false);
            rule(yaml,"DOMAIN,api.github.com",WarpProfile.PROXY,false);
            rule(yaml,(family==IpFamily.V4?"IP-CIDR,1.1.1.1/32":"IP-CIDR6,"+family.resolver+"/128"),WarpProfile.PROXY,true);
            List<Provider> providers=providers(country);
            for(int i=0;i<providers.size();i++) {
                Provider p=providers.get(i);
                rule(yaml,"RULE-SET,"+p.name,i==0?WarpProfile.PROXY:"DIRECT",p.behavior.equals("ipcidr"));
            }
            rule(yaml,"MATCH",WarpProfile.PROXY,false);
            yaml.append("rule-providers:\n");
            for (Provider p:providers) yaml.append("  ").append(p.name).append(":\n    type: file\n    behavior: ")
                    .append(p.behavior).append("\n    format: mrs\n    path: ./").append(ACTIVE_DIR).append('/')
                    .append(p.file()).append('\n');
        } else rule(yaml,"MATCH",routeTun?WarpProfile.PROXY:"REJECT",false);
    }
    private static void rule(StringBuilder yaml,String match,String target,boolean noResolve) {
        yaml.append("  - ").append(match).append(',').append(target).append(noResolve?",no-resolve\n":"\n");
    }
}
