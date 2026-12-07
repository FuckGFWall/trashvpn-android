package com.leo.trashvpn;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

/** Registration state survives Activity recreation; private response material never enters the UI. */
final class EnrollmentTask {
    enum Action { CONNECT, SCAN, RESCAN }
    static EnrollmentTask current;
    static Runnable observer;
    final Action action;
    final String endpoint;
    final WarpProfile.Protocol protocol;
    final ScanIntensity level;
    final IpFamily family;
    WarpRegistration.Step step=WarpRegistration.Step.DEVICE;
    int title=R.string.registration_prepare;
    int layer;
    UiText error;
    boolean done;

    EnrollmentTask(Action action, String endpoint, WarpProfile.Protocol protocol, ScanIntensity level) {
        this(action,endpoint,protocol,level,IpFamily.V4);
    }
    EnrollmentTask(Action action,String endpoint,WarpProfile.Protocol protocol,ScanIntensity level,IpFamily family) {
        this.action=action; this.endpoint=endpoint; this.protocol=protocol; this.level=level;
        this.family=family;
    }
    private static void notifyUi() { if(observer!=null) observer.run(); }
    static void start(Context context,EnrollmentTask task) {
        if(current!=null && !current.done) return;
        current=task;
        Context app=context.getApplicationContext();
        Handler main=new Handler(Looper.getMainLooper());
        new Thread(()->{
            UiText problem=null;
            try {
                NetworkSettings.requireRoute(app,task.family);
                boolean ipv6=task.family==IpFamily.V6;
                WarpRegistration.Device[] slots=ipv6?new WarpRegistration.Device[]{WarpRegistration.ipv6Device(app,task.protocol)}
                        :WarpRegistration.devices(task.protocol);
                for (WarpRegistration.Device device:slots) {
                    if (ipv6?WarpRegistration.available(app,task.protocol,task.family):WarpRegistration.available(app,device))
                        continue;
                    int layer=task.protocol!=WarpProfile.Protocol.WWARP?0:device==WarpRegistration.Device.OUTER
                            ?R.string.warp_chain_register_outer:R.string.warp_chain_register_inner;
                    TunnelIdentity id=WarpRegistration.register(app,device,(step,title)->main.post(()->{
                        task.step=step; task.title=title; task.layer=layer; notifyUi();
                    }));
                    if (ipv6 && !id.hasIpv6()) throw new WarpRegistration.MissingIpv6();
                }
            } catch (NetworkSettings.NoIpv6Route e) {
                problem=new UiText(R.string.ipv6_network_required);
            } catch (WarpRegistration.MissingIpv6 e) {
                problem=new UiText(R.string.ipv6_identity_missing);
            } catch(WarpRegistration.StatusError e) {
                problem=new UiText(e.status==429?R.string.registration_rate:R.string.registration_http,e.status);
            } catch(javax.net.ssl.SSLException e) {
                problem=new UiText(R.string.registration_tls);
            } catch(java.net.SocketTimeoutException e) {
                problem=new UiText(R.string.registration_timed_out);
            } catch(Exception e) {
                problem=new UiText(R.string.registration_retry);
            }
            final UiText error=problem;
            main.post(()->{
                task.error=error; task.done=true; notifyUi();
            });
        },"warp-registration").start();
        notifyUi();
    }
}
