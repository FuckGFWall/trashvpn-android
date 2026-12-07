package com.leo.trashvpn;

import org.junit.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

public class ChainProbeTest {
    private static final DesktopSelection.Policy LOW=DesktopSelection.Policy.forLevel(ScanIntensity.LOW);
    private static final String ENDPOINT="162.159.192.1:2408";

    private static final class Checks implements ChainProbe.Check {
        long clock, seenPayloadAt;
        int echoCalls,payloadCalls,confirmedTimeout;
        long trace=400;
        boolean payload=true;
        DesktopSelection.Quality quality=new DesktopSelection.Quality(4,5,200);
        @Override public long trace(int ms) { clock+=Math.min(trace==0?ms:trace,ms); return trace; }
        @Override public DesktopSelection.Quality echoes(int count,long deadline) {
            echoCalls++; clock+=Math.min(deadline-clock,600); return quality;
        }
        @Override public boolean payload(int ms) {
            payloadCalls++; seenPayloadAt=clock; confirmedTimeout=ms; clock+=Math.min(200,ms); return payload;
        }
        NodeSelection.Score verify(long deadline,AtomicBoolean cancel) throws Exception {
            return ChainProbe.verify(ENDPOINT,LOW,7000,deadline,cancel,()->clock,ms->clock+=ms,this,123);
        }
    }

    @Test public void fullPayloadMustStartTwoSecondsAfterTraceOnTheSamePath() throws Exception {
        Checks check=new Checks();
        NodeSelection.Score s=check.verify(22_000,new AtomicBoolean());
        assertNotNull(s);
        assertEquals(400,s.ms);
        assertEquals(200,s.desktop.rttMs());
        assertEquals(2_400,check.seenPayloadAt);
        assertEquals(12_000,check.confirmedTimeout);
        assertEquals(1,check.echoCalls);
    }

    @Test public void aTraceAloneOrAnIncompletePayloadCannotQualify() throws Exception {
        Checks notWarp=new Checks();
        notWarp.trace=0;
        assertNull(notWarp.verify(22_000,new AtomicBoolean()));
        assertEquals(0,notWarp.echoCalls);
        Checks torn=new Checks();
        torn.payload=false;
        assertNull(torn.verify(22_000,new AtomicBoolean()));
        assertEquals(1,torn.payloadCalls);
    }

    @Test public void noUdpIsAUsableFallbackOnlyWithVerifiedPayload() throws Exception {
        Checks check=new Checks();
        check.quality=new DesktopSelection.Quality(0,5,0);
        NodeSelection.Score s=check.verify(22_000,new AtomicBoolean());
        assertNotNull(s);
        assertFalse(LOW.good(s.desktop));
        assertEquals(1,check.payloadCalls);
    }

    @Test public void deadlineAndCancellationNeverAcceptClippedWork() throws Exception {
        Checks pause=new Checks();
        assertThrows(SelectionVerification.BudgetReached.class,()->pause.verify(2_300,new AtomicBoolean()));
        assertEquals(0,pause.payloadCalls);
        Checks payload=new Checks();
        assertThrows(SelectionVerification.BudgetReached.class,()->payload.verify(2_500,new AtomicBoolean()));
        assertEquals(100,payload.confirmedTimeout);
        Checks cancelled=new Checks();
        assertThrows(InterruptedException.class,()->cancelled.verify(22_000,new AtomicBoolean(true)));
        assertEquals(0,cancelled.clock);
    }

    @Test public void payloadChecksStatusAndBodyNotJustHeaders() throws IOException {
        assertTrue(ChainProbe.readPayload(http("200 OK","Content-Length: 4\r\n","1234"),4));
        assertTrue(ChainProbe.readPayload(http("200 OK","","1234"),4));
        assertFalse(ChainProbe.readPayload(http("200 OK","Content-Length: 4\r\n","123"),4));
        assertFalse(ChainProbe.readPayload(http("206 Partial Content","Content-Length: 4\r\n","1234"),4));
        assertFalse(ChainProbe.readPayload(http("200 OK","Content-Length: 9\r\n","1234"),4));
        assertFalse(ChainProbe.readPayload(http("200 OK","Content-Encoding: gzip\r\n","1234"),4));
    }

    @Test public void rejectsDnsWithoutTheExpectedQuestionAndResponseFlags() {
        byte[] query=ChainProbe.query(65534);
        assertEquals(-1,ChainProbe.responseId(query,query.length));
        byte[] reply=Arrays.copyOf(query,query.length+16);
        reply[2]=(byte)0x81; reply[3]=(byte)0x80; reply[7]=1;
        assertEquals(65534,ChainProbe.responseId(reply,reply.length));
        reply[12]=4;
        assertEquals(-1,ChainProbe.responseId(reply,reply.length));
        reply[12]=5; reply[3]=(byte)0x83;
        assertEquals(-1,ChainProbe.responseId(reply,reply.length));
    }

    private static InputStream http(String status,String headers,String body) {
        return new ByteArrayInputStream(("HTTP/1.1 "+status+"\r\n"+headers+"\r\n"+body).getBytes(StandardCharsets.US_ASCII));
    }
}
