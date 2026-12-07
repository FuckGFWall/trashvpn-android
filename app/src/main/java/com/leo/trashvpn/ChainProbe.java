package com.leo.trashvpn;

import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Desktop verification on one exact Mihomo outbound, with bounded UDP and fresh TLS traffic. */
final class ChainProbe {
    static final String HOST="speed.cloudflare.com";
    static final int PAYLOAD_BYTES=128*1024;
    private static final long STABILITY_MS=2_000, ECHO_INTERVAL_MS=150, ECHO_TAIL_MS=1_000;
    private static final String LOOPBACK="127.0.0.1";
    private static final byte[] QUESTION={5,'s','p','e','e','d',10,'c','l','o','u','d','f','l','a','r','e',
            3,'c','o','m',0,0,1,0,1}; // speed.cloudflare.com. A IN

    record Ports(int tcp,int udp) {}
    interface Check {
        long trace(int timeoutMs);
        DesktopSelection.Quality echoes(int count,long deadline) throws InterruptedException;
        boolean payload(int timeoutMs);
    }
    interface Pause { void sleep(long millis) throws InterruptedException; }

    static NodeSelection.Score verify(String endpoint,DesktopSelection.Policy policy,int probeMs,long stageDeadline,
            AtomicBoolean stop,LongSupplier clock,Pause pause,Check path,long now)
            throws InterruptedException,SelectionVerification.BudgetReached {
        running(stop);
        long candidateDeadline=clock.getAsLong()+policy.candidateSeconds()*1000L;
        long deadline=Math.min(stageDeadline,candidateDeadline);
        boolean stageLimited=deadline==stageDeadline;
        int timeout=remaining(clock,deadline,probeMs);
        if (timeout==0) throw new SelectionVerification.BudgetReached();
        long trace=path.trace(timeout);
        running(stop);
        long traceEnded=clock.getAsLong();
        if (trace<=0) {
            if (stageLimited && (timeout<probeMs || traceEnded>=deadline)) throw new SelectionVerification.BudgetReached();
            return null;
        }
        long confirmAt=traceEnded+STABILITY_MS;
        if (confirmAt>=deadline) {
            if (stageLimited) throw new SelectionVerification.BudgetReached();
            return null;
        }
        DesktopSelection.Quality quality=path.echoes(policy.echoes(),deadline);
        long wait;
        while ((wait=confirmAt-clock.getAsLong())>0) {
            running(stop);
            pause.sleep(Math.min(wait,100));
        }
        running(stop);
        timeout=remaining(clock,deadline,12_000);
        boolean confirmed=timeout>0 && path.payload(timeout);
        running(stop);
        if (stageLimited && (clock.getAsLong()>=stageDeadline || (!confirmed && timeout<12_000)))
            throw new SelectionVerification.BudgetReached();
        return confirmed && clock.getAsLong()<deadline?NodeSelection.Score.desktop(endpoint,trace,quality,now):null;
    }

    static Check path(Ports ports,AtomicBoolean stop) {
        return new Check() {
            @Override public long trace(int timeoutMs) {
                try {
                    WarpProbe.Result r=LocalSelection.trace(ports.tcp,HOST,false,timeoutMs,stop);
                    return r.marker.verified()?Math.max(1,r.elapsedMs):0;
                } catch (IOException e) { return 0; }
            }
            @Override public DesktopSelection.Quality echoes(int count,long deadline) throws InterruptedException {
                return burst(ports.udp,count,deadline,stop);
            }
            @Override public boolean payload(int timeoutMs) {
                try {
                    return LocalSelection.withTls(ports.tcp,HOST,timeoutMs,stop,tls->{
                        String get="GET /__down?bytes="+PAYLOAD_BYTES+" HTTP/1.0\r\nHost: "+HOST
                                +"\r\nConnection: close\r\nAccept-Encoding: identity\r\nCache-Control: no-cache\r\n\r\n";
                        tls.getOutputStream().write(get.getBytes(StandardCharsets.US_ASCII));
                        return readPayload(tls.getInputStream(),PAYLOAD_BYTES);
                    });
                } catch (IOException e) { return false; }
            }
        };
    }

    static List<Ports> allocate(int count) throws IOException {
        List<ServerSocket> tcp=new ArrayList<>();
        List<DatagramSocket> udp=new ArrayList<>();
        List<Ports> ports=new ArrayList<>();
        InetAddress local=InetAddress.getByName(LOOPBACK);
        try {
            for (int i=0;i<count;i++) {
                ServerSocket t=new ServerSocket(0,1,local); tcp.add(t);
                DatagramSocket u=new DatagramSocket(0,local); udp.add(u);
                ports.add(new Ports(t.getLocalPort(),u.getLocalPort()));
            }
        } finally {
            for (DatagramSocket u:udp) u.close();
            for (ServerSocket t:tcp) t.close();
        }
        return ports;
    }

    static String profile(WarpProfile.Protocol transport,TunnelIdentity device,WarpChain.Path chain,
                          List<String> endpoints,List<Ports> ports,NetworkSettings settings,int carrierMtu) {
        if (!WarpChain.wireGuard(transport) || endpoints.isEmpty() || endpoints.size()!=ports.size()
                || endpoints.size()>10 || (chain!=null && transport!=chain.scope().hops().inner()))
            throw new IllegalArgumentException("Invalid chain probe batch");
        StringBuilder listeners=new StringBuilder("listeners:\n"), outbounds=new StringBuilder("proxies:\n");
        if (chain!=null) outbounds.append(chain.carrierYaml(carrierMtu));
        for (int i=0;i<endpoints.size();i++) {
            String name="probe-hop-"+i;
            Ports pair=ports.get(i);
            listener(listeners,name,"tcp",pair.tcp,HOST+":443");
            listener(listeners,name,"udp",pair.udp,"1.1.1.1:53");
            outbounds.append(chain==null?WarpProfile.chainHopYaml(transport,endpoints.get(i),name,device,
                    settings.outboundResolver(),carrierMtu,null):chain.innerYaml(endpoints.get(i),name,settings,carrierMtu));
        }
        return "mode: rule\nipv6: false\nallow-lan: false\nlog-level: silent\ngeo-auto-update: false\nfind-process-mode: off\n"
                +"rules: ['MATCH,REJECT']\n"+listeners+outbounds;
    }

    private static void listener(StringBuilder y,String name,String network,int port,String target) {
        y.append("  - name: ").append(name).append('-').append(network)
            .append("\n    type: tunnel\n    listen: ").append(LOOPBACK).append("\n    port: ").append(port)
            .append("\n    network: [").append(network).append("]\n    target: ").append(target)
            .append("\n    proxy: ").append(name).append('\n');
    }

    /** Fixed destination, unique transaction IDs, and a response window for late datagrams. */
    private static DesktopSelection.Quality burst(int port,int count,long deadline,AtomicBoolean stop) throws InterruptedException {
        long[] sentAt=new long[count], replies=new long[count];
        Arrays.fill(sentAt,-1);
        int first=ThreadLocalRandom.current().nextInt(65536);
        try (DatagramSocket socket=new DatagramSocket(0,InetAddress.getByName(LOOPBACK))) {
            socket.connect(InetAddress.getByName(LOOPBACK),port);
            for (int n=0;n<count;n++) {
                running(stop);
                long now=SystemClock.elapsedRealtime();
                if (now>=deadline) break;
                byte[] wire=query((first+n)&0xffff);
                socket.send(new DatagramPacket(wire,wire.length));
                sentAt[n]=now;
                receive(socket,first,sentAt,replies,Math.min(deadline,now+ECHO_INTERVAL_MS),stop);
            }
            if (Arrays.stream(replies).anyMatch(ms->ms==0))
                receive(socket,first,sentAt,replies,Math.min(deadline,SystemClock.elapsedRealtime()+ECHO_TAIL_MS),stop);
        } catch (IOException ignored) { /* UDP unavailable: Trace and payload may still qualify as fallback. */ }
        int got=0;
        long sum=0;
        for (long rtt:replies) if (rtt>0) { got++; sum+=rtt; }
        return new DesktopSelection.Quality(got,count,got==0?0:Math.max(1,Math.round((double)sum/got)));
    }

    private static void receive(DatagramSocket socket,int first,long[] sentAt,long[] replies,long until,AtomicBoolean stop)
            throws IOException,InterruptedException {
        byte[] buf=new byte[512];
        DatagramPacket reply=new DatagramPacket(buf,buf.length);
        for (;;) {
            running(stop);
            int time=remaining(SystemClock::elapsedRealtime,until,100);
            if (time==0) return;
            try {
                socket.setSoTimeout(time);
                reply.setLength(buf.length);
                socket.receive(reply);
                int id=responseId(buf,reply.getLength());
                if (id<0) continue;
                int seq=(id-first)&0xffff;
                if (seq<sentAt.length && sentAt[seq]>=0 && replies[seq]==0)
                    replies[seq]=Math.max(1,SystemClock.elapsedRealtime()-sentAt[seq]);
            } catch (SocketTimeoutException ignored) { }
        }
    }

    static byte[] query(int id) {
        byte[] result=new byte[12+QUESTION.length];
        result[0]=(byte)(id>>8); result[1]=(byte)id;
        result[2]=1; result[5]=1; // recursion desired, one question
        System.arraycopy(QUESTION,0,result,12,QUESTION.length);
        return result;
    }

    static int responseId(byte[] bytes,int length) {
        // DNS response, standard opcode, not truncated, NOERROR, expected question and at least one answer.
        if (length<12+QUESTION.length+12 || length>bytes.length || (bytes[2]&0xfa)!=0x80
                || (bytes[3]&0x0f)!=0 || bytes[4]!=0 || bytes[5]!=1 || (bytes[6]==0 && bytes[7]==0)) return -1;
        for (int i=0;i<QUESTION.length;i++) if (bytes[i+12]!=QUESTION[i]) return -1;
        return ((bytes[0]&255)<<8)|(bytes[1]&255);
    }

    static boolean readPayload(InputStream raw,int want) throws IOException {
        BufferedInputStream in=new BufferedInputStream(raw);
        String status=line(in);
        if (!status.matches("HTTP/1\\.[01] 200(?: .*)?")) return false;
        int length=-1;
        for (int n=0;n<80;n++) {
            String header=line(in);
            if (header.isEmpty()) {
                if (length>=0 && length!=want) return false;
                byte[] buffer=new byte[4096];
                for (int left=want;left>0;) {
                    int read=in.read(buffer,0,Math.min(left,buffer.length));
                    if (read<0) return false;
                    left-=read;
                }
                return true;
            }
            int separator=header.indexOf(':');
            if (separator<=0) return false;
            String name=header.substring(0,separator).toLowerCase(Locale.ROOT);
            String value=header.substring(separator+1).trim();
            // HTTP/1.0 requested; don't count headers, transfer framing, or compressed bytes as the payload.
            if ("transfer-encoding".equals(name) || ("content-encoding".equals(name) && !"identity".equalsIgnoreCase(value)))
                return false;
            if ("content-length".equals(name)) {
                if (length>=0 || !Integer.toString(want).equals(value)) return false;
                length=want;
            }
        }
        return false;
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
        for (int n=0;n<4096;n++) {
            int value=in.read();
            if (value=='\r' && in.read()=='\n') return new String(buffer.toByteArray(),StandardCharsets.US_ASCII);
            if (value<32 || value>126) throw new IOException("Invalid HTTPS header");
            buffer.write(value);
        }
        throw new IOException("Oversize HTTPS header");
    }

    static int remaining(LongSupplier clock,long deadline,int cap) {
        return (int)Math.max(0,Math.min(cap,deadline-clock.getAsLong()));
    }

    static void running(AtomicBoolean stop) throws InterruptedException {
        if (stop.get() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
