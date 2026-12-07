package com.leo.trashvpn;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static com.leo.trashvpn.RoutingPolicy.Country.*;
import static org.junit.Assert.*;

public class RoutingRulesTest {
    private static final byte[] FILE={(byte)0x28,(byte)0xb5,(byte)0x2f,(byte)0xfd,1,2,3,4};
    private static final String REV="a".repeat(64);

    private static JSONObject manifest() throws Exception {
        JSONObject doc=new JSONObject().put("schema_version",1).put("revision",REV);
        JSONObject countries=new JSONObject(), providers=new JSONObject();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(FILE));
        for(var country:RoutingPolicy.Country.values()) {
            JSONArray order=new JSONArray();
            for(var p:RoutingRules.providers(country)) {
                order.put(p.path());
                providers.put(p.path(),new JSONObject().put("behavior",p.behavior()).put("format","mrs")
                        .put("bytes",FILE.length).put("sha256",hash));
            }
            countries.put(country.code,new JSONObject().put("providers",order));
        }
        return doc.put("countries",countries).put("providers",providers);
    }
    private static byte[] json(JSONObject doc) { return doc.toString().getBytes(StandardCharsets.UTF_8); }

    @Test public void latestAssetFetchIsCountryScopedAndUsesOnlyTheManifest() throws Exception {
        byte[] manifest=json(manifest());
        for(var country:RoutingPolicy.Country.values()) {
            List<String> fetched=new ArrayList<>();
            RoutingRules.Fetch fake=(path,limit,report)->{
                fetched.add(path);
                return path.equals("manifest.json")?manifest:FILE;
            };
            var newRules=RoutingRules.download(country,null,fake,(done,total)->{});
            assertEquals(5,newRules.files().size());
            assertEquals(List.of("manifest.json","common/vpn-domain.mrs","common/lan-domain.mrs","common/lan-ip.mrs",
                    country.code+"/local-domain.mrs",country.code+"/local-ip.mrs"),fetched);
            fetched.clear();
            assertNull(RoutingRules.download(country,newRules.manifest(),fake,(done,total)->{}).files());
            assertEquals(List.of("manifest.json"),fetched);
        }
    }

    @Test public void invalidManifestCannotChangePathsBehaviorOrLimits() throws Exception {
        JSONObject path=manifest();
        path.getJSONObject("countries").getJSONObject("cn").getJSONArray("providers").put(4,"../ru/local-ip.mrs");
        assertThrows(IOException.class,()->RoutingRules.parse(json(path),CN));
        JSONObject behavior=manifest();
        behavior.getJSONObject("providers").getJSONObject("ru/local-ip.mrs").put("behavior","classical");
        assertThrows(IOException.class,()->RoutingRules.parse(json(behavior),RU));
        JSONObject size=manifest();
        size.getJSONObject("providers").getJSONObject("ir/local-ip.mrs").put("bytes",RoutingRules.MAX_PROVIDER+1);
        assertThrows(IOException.class,()->RoutingRules.parse(json(size),IR));
        JSONObject schema=manifest().put("schema_version",2);
        assertThrows(IOException.class,()->RoutingRules.parse(json(schema),CN));
        assertThrows(RoutingRules.Inconsistent.class,()->RoutingRules.read(new ByteArrayInputStream(FILE),FILE.length-1,n->{}));
    }

    @Test public void inconsistentFilesRetryTheWholeManifestOnceAndNeverReturnAPartialBundle() throws Exception {
        byte[] manifest=json(manifest());
        int[] manifests={0}, finalPercent={0};
        RoutingRules.Fetch once=(path,limit,progress)->{
            if(path.equals("manifest.json")) { manifests[0]++; return manifest; }
            if(path.equals("ru/local-ip.mrs") && manifests[0]==1) return new byte[FILE.length];
            progress.accept(FILE.length);
            return FILE;
        };
        assertEquals(5,RoutingRules.download(RU,null,once,(done,total)->{
            if(total>0) finalPercent[0]=done*100/total;
        }).files().size());
        assertEquals(2,manifests[0]);
        assertEquals(100,finalPercent[0]);
        manifests[0]=0;
        assertThrows(RoutingRules.Inconsistent.class,()->RoutingRules.download(RU,null,(path,limit,p)->{
            if(path.equals("manifest.json")) { manifests[0]++; return manifest; }
            return new byte[FILE.length];
        },(done,total)->{}));
        assertEquals(2,manifests[0]);
    }

    @Test public void identicalRevisionCannotChangeTheContentAddress() throws Exception {
        var saved=RoutingRules.parse(json(manifest()),CN);
        JSONObject bad=manifest();
        bad.getJSONObject("providers").getJSONObject("cn/local-domain.mrs").put("sha256","0".repeat(64));
        assertThrows(IOException.class,()->RoutingRules.download(CN,saved,(path,limit,p)->{
            assertEquals("manifest.json",path);
            return json(bad);
        },(done,total)->{}));
    }

    @Test public void routerHasFailClosedOrderAndProbesNeverUseSplitRules() {
        StringBuilder yaml=new StringBuilder();
        RoutingRules.appendYaml(yaml,true,RU,IpFamily.V6);
        String proxy=WarpProfile.PROXY;
        assertTrue(yaml.toString().contains("  - RULE-SET,tvpn-vpn-domain,"+proxy+"\n"
                +"  - RULE-SET,tvpn-lan-domain,DIRECT\n  - RULE-SET,tvpn-lan-ip,DIRECT,no-resolve\n"
                +"  - RULE-SET,tvpn-local-domain,DIRECT\n  - RULE-SET,tvpn-local-ip,DIRECT,no-resolve\n"
                +"  - MATCH,"+proxy+"\nrule-providers:\n"));
        assertTrue(yaml.toString().contains("IP-CIDR6,2606:4700:4700::1111/128,"+proxy+",no-resolve"));
        yaml.setLength(0);
        RoutingRules.appendYaml(yaml,true,null,IpFamily.V4);
        assertEquals("rules:\n  - MATCH,"+proxy+"\n",yaml.toString());
        yaml.setLength(0);
        RoutingRules.appendYaml(yaml,false,IR,IpFamily.V4);
        assertEquals("rules:\n  - MATCH,REJECT\n",yaml.toString());
    }

    @Test public void cachedDownloadProfileHasOnlyLoopbackHttpsGithubAndNoDirectFallback() {
        var protocol=WarpProfile.Protocol.WG;
        String key=java.util.Base64.getEncoder().encodeToString(new byte[32]);
        var identity=new TunnelIdentity(false,key,key,"172.16.0.2","");
        String yaml=RoutingRuleProxy.profile(protocol,identity,null,NetworkSettings.defaults(),1280,
                protocol.endpoints.subList(0,2),18443);
        assertTrue(yaml.contains("type: http\n    listen: 127.0.0.1\n    port: 18443"));
        assertTrue(yaml.contains("(DOMAIN,raw.githubusercontent.com),(DST-PORT,443)"));
        assertTrue(yaml.contains("(DOMAIN,api.github.com),(DST-PORT,443)"));
        assertTrue(yaml.contains("MATCH,REJECT"));
        assertTrue(yaml.contains("proxies: [rules-0, rules-1]"));
        assertFalse(yaml.contains("tun:"));
        assertFalse(yaml.contains("DIRECT"));
    }
}
