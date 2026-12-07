package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.AtomicFile;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Keep the selected country's last download and same-country rollback; China also has an immutable APK snapshot. */
final class RoutingRuleStore {
    private static final int MAGIC=0x54565231; // TVR1
    private final File directory;
    private final SharedPreferences meta;
    private final AssetManager assets;
    private final Supplier<RoutingPolicy.Country> selected;
    private volatile Bundle builtIn;
    private volatile boolean builtInRead;

    record Bundle(RoutingPolicy.Country country,RoutingRules.Manifest manifest,List<byte[]> files,long updatedAt) {
        String key() { return country.code+"/"+manifest.revision(); }
        boolean packaged() { return updatedAt==0; }
    }

    RoutingRuleStore(Context context) {
        this(new File(context.getNoBackupFilesDir(),"routing-rules"),
                context.getSharedPreferences("routing-rules-state",Context.MODE_PRIVATE),context.getAssets(),
                ()->RoutingPolicy.load(context).country());
    }
    RoutingRuleStore(File directory,SharedPreferences meta,AssetManager assets,Supplier<RoutingPolicy.Country> selected) {
        this.directory=directory; this.meta=meta; this.assets=assets; this.selected=selected;
    }

    long updatedAt(RoutingPolicy.Country country) { return meta.getLong(country.code+".updated",0); }
    long checkedAt(RoutingPolicy.Country country) { return meta.getLong(country.code+".checked",0); }
    boolean hasBuiltIn(RoutingPolicy.Country country) {
        if(country!=RoutingPolicy.Country.CN || assets==null) return false;
        if(!builtInRead) return true;
        Bundle snapshot=builtIn;
        return snapshot!=null && !rejected(snapshot);
    }
    void deferFirstBuiltInCheck(RoutingPolicy.Country country,long now) {
        meta.edit().putLong(country.code+".checked",now).apply();
    }

    synchronized void pruneUnselected() {
        RoutingPolicy.Country keep=selected.get();
        SharedPreferences.Editor edit=meta.edit();
        for(RoutingPolicy.Country country:RoutingPolicy.Country.values()) if(country!=keep) {
            file(country,false).delete();
            file(country,true).delete();
            edit.remove(country.code+".updated").remove(country.code+".checked").remove(country.code+".rejected");
        }
        edit.apply();
    }

    synchronized Bundle current(RoutingPolicy.Country country) {
        if(country!=selected.get()) return null;
        Bundle latest=read(country,false);
        if(latest!=null && !rejected(latest)) return latest;
        return fallback(country,latest==null?Collections.emptySet():Collections.singleton(latest.key()));
    }

    synchronized Bundle fallback(RoutingPolicy.Country country,Set<String> excluded) {
        if(country!=selected.get()) return null;
        Bundle good=read(country,true);
        if (usable(good,excluded)) return good;
        Bundle snapshot=packaged(country);
        return usable(snapshot,excluded)?snapshot:null;
    }

    synchronized boolean acceptDownload(RoutingPolicy.Country country,RoutingRules.Download download,long now,
                                        BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || country!=selected.get()) throw new IOException("Rule selection changed");
        if (isRejected(country,download.manifest().revision())) throw new IOException("Revision was rejected by Mihomo");
        if (download.files()!=null) {
            write(new Bundle(country,download.manifest(),download.files(),now),false);
            Bundle written=read(country,false);
            if (written==null || !written.manifest.equals(download.manifest()) || written.updatedAt!=now)
                throw new IOException("Could not commit routing rules");
        }
        SharedPreferences.Editor edit=meta.edit().putLong(country.code+".checked",now);
        if (download.files()!=null) edit.putLong(country.code+".updated",now);
        edit.apply();
        return download.files()!=null;
    }

    synchronized void confirmed(Bundle bundle) throws IOException {
        if (bundle.country!=selected.get() || bundle.packaged() || rejected(bundle)) return;
        Bundle good=read(bundle.country,true);
        if (good==null || (!good.key().equals(bundle.key()) && good.updatedAt<=bundle.updatedAt)) write(bundle,true);
    }

    synchronized void reject(Bundle bundle) {
        if (bundle.country!=selected.get()) return;
        if (bundle.packaged()) {
            meta.edit().putString(bundle.country.code+".packaged-rejected",bundle.manifest.revision()).apply();
            return;
        }
        Bundle latest=read(bundle.country,false);
        if (latest!=null && !latest.key().equals(bundle.key())) return; // Straggler, not the downloaded generation.
        Bundle previous=fallback(bundle.country,Collections.singleton(bundle.key()));
        meta.edit().putString(bundle.country.code+".rejected",bundle.manifest.revision())
                .putLong(bundle.country.code+".updated",previous==null?0:previous.updatedAt).apply();
    }

    private boolean rejected(Bundle bundle) { return isRejected(bundle.country,bundle.manifest.revision()); }
    private boolean isRejected(RoutingPolicy.Country country,String revision) {
        return revision.equals(meta.getString(country.code+".rejected",null))
                || revision.equals(meta.getString(country.code+".packaged-rejected",null));
    }
    private boolean usable(Bundle bundle,Set<String> excluded) {
        return bundle!=null && !rejected(bundle) && !excluded.contains(bundle.key());
    }

    private Bundle packaged(RoutingPolicy.Country country) {
        if(country!=RoutingPolicy.Country.CN || assets==null) return null;
        if(!builtInRead) {
            try {
                RoutingRules.Download snapshot=RoutingRules.download(country,null,(path,limit,report)->{
                    try(var input=assets.open("routing-default/"+path)) {
                        return RoutingRules.read(input,limit,report);
                    }
                },(done,total)->{});
                builtIn=new Bundle(country,snapshot.manifest(),snapshot.files(),0);
            } catch(IOException e) {
                Log.w("TrashVPN","Could not verify the packaged China routing snapshot",e);
            } finally { builtInRead=true; }
        }
        return builtIn;
    }
    private AtomicFile file(RoutingPolicy.Country country,boolean good) {
        return new AtomicFile(new File(directory,country.code+(good?".good":".latest")));
    }
    private Bundle read(RoutingPolicy.Country country,boolean good) {
        try (DataInputStream in=new DataInputStream(new BufferedInputStream(file(country,good).openRead()))) {
            if(in.readInt()!=MAGIC || !country.code.equals(in.readUTF())) return null;
            String revision=in.readUTF();
            long date=in.readLong();
            if(date<=0) return null;
            List<RoutingRules.Asset> meta=new ArrayList<>();
            List<byte[]> bins=new ArrayList<>();
            int total=0;
            for(int i=0;i<5;i++) {
                RoutingRules.Asset asset=new RoutingRules.Asset(in.readInt(),in.readUTF());
                total+=asset.size();
                if(total>RoutingRules.MAX_BUNDLE) return null;
                byte[] bytes=new byte[asset.size()];
                in.readFully(bytes);
                if(!asset.matches(bytes)) return null;
                meta.add(asset);
                bins.add(bytes);
            }
            if(in.read()!=-1) return null;
            return new Bundle(country,new RoutingRules.Manifest(revision,meta),bins,date);
        } catch (IOException | IllegalArgumentException e) { return null; }
    }
    private void write(Bundle bundle,boolean good) throws IOException {
        if(!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create routing cache");
        AtomicFile target=file(bundle.country,good);
        FileOutputStream raw=target.startWrite();
        try {
            DataOutputStream out=new DataOutputStream(new BufferedOutputStream(raw));
            out.writeInt(MAGIC);
            out.writeUTF(bundle.country.code);
            out.writeUTF(bundle.manifest.revision());
            out.writeLong(bundle.updatedAt);
            for(int i=0;i<5;i++) {
                RoutingRules.Asset asset=bundle.manifest.assets().get(i);
                out.writeInt(asset.size());
                out.writeUTF(asset.sha256());
                out.write(bundle.files.get(i));
            }
            out.flush();
            target.finishWrite(raw);
        } catch (IOException | RuntimeException e) {
            target.failWrite(raw);
            throw e;
        }
    }
}
