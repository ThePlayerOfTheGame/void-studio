"""Exercise the actual Java TCP/queue implementation without Android or a running Studio."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'studio/src/main/java/player/studiodroid/input/NativeTouchClient.java'
HARNESS = r'''
package player.studiodroid.input;
import java.net.*;
import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

public class NativeTouchTest {
 static void check(boolean condition,String message) { if(!condition) throw new AssertionError(message); }
 static void until(BooleanSupplier condition) throws Exception {
  long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
  while(!condition.getAsBoolean()) { if(System.nanoTime()>end) throw new AssertionError("timed out"); Thread.sleep(2); }
 }
 static class Peer implements AutoCloseable {
  final ServerSocket listener=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
  final List<byte[]> frames=Collections.synchronizedList(new ArrayList<>());
  volatile Socket accepted; volatile boolean stop, hold;
  volatile int connections; volatile String error="";
  Peer() throws Exception {
   Thread t=new Thread(()-> {
    while(!stop) {
     try(Socket s=listener.accept()) {
      accepted=s; s.setTcpNoDelay(true); connections++;
      DataInputStream in=new DataInputStream(s.getInputStream());
      byte[] hello=new byte[68]; in.readFully(hello);
      check(new String(hello,0,4,"US-ASCII").equals("SDT1"),"handshake magic");
      check(new String(hello,4,64,"US-ASCII").equals("a".repeat(64)),"nonce");
      s.getOutputStream().write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(NativeTouchClient.MAGIC).putInt(0).array());
      while(!stop) {
       byte[] frame=new byte[280]; in.readFully(frame); frames.add(frame);
       while(hold&&!stop) Thread.sleep(1);
       s.getOutputStream().write(Arrays.copyOf(frame,8));
      }
     } catch(EOFException|SocketException expected) { }
       catch(Exception failure) { error=failure.toString(); }
    }
   }); t.setDaemon(true); t.start();
  }
  int mask(byte[] f) { return ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN).getInt(12); }
  float x(byte[] f) { return ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN).getFloat(24); }
  boolean saw(int mask) { synchronized(frames) { return frames.stream().anyMatch(f->mask(f)==mask); } }
  public void close() throws Exception { stop=true; hold=false; if(accepted!=null) accepted.close(); listener.close(); }
 }
 static float[] points(float x) { float[] p=new float[64]; p[0]=x;p[1]=20;p[62]=70;p[63]=80; return p; }
 public static void main(String[] args) throws Exception {
  if(args[0].equals("wire")) {
   byte[] f=new NativeTouchClient.Frame(9,(1<<31)|1,640,960,points(12)).encode(7);
   check(f.length==280,"size"); ByteBuffer b=ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN);
   check(b.getInt()==NativeTouchClient.MAGIC && b.getInt()==7 && b.getInt()==9,"header");
   check(b.getInt()==((1<<31)|1),"ID31"); check(b.getFloat()==640 && b.getFloat()==960,"space");
   check(b.getFloat()==12 && b.getFloat()==20,"coordinates"); return;
  }
  try(Peer peer=new Peer()) {
   NativeTouchClient c=new NativeTouchClient(peer.listener.getLocalPort());
   c.configure(true,"a".repeat(64)); until(c::ready);
   until(()->!peer.frames.isEmpty());
   check(c.beginGesture(640,960),"begin");
   if(args[0].equals("tap")) {
    check(c.submit(1,640,960,points(10)),"down");
    c.submit(0,640,960,points(10));
    until(()->peer.saw(1)); until(()->peer.mask(peer.frames.get(peer.frames.size()-1))==0);
   } else if(args[0].equals("motion")) {
    peer.hold=true;
    c.submit(1,640,960,points(10));
    for(int i=11;i<100;i++) c.submit(1,640,960,points(i));
    c.submit((1<<31)|1,640,960,points(100));
    c.submit(1<<31,640,960,points(100)); c.submit(0,640,960,points(100));
    peer.hold=false;
    until(()->peer.saw((1<<31)|1) && peer.saw(1<<31));
    until(()->peer.mask(peer.frames.get(peer.frames.size()-1))==0);
    synchronized(peer.frames) {
     byte[] first=peer.frames.stream().filter(f->peer.mask(f)==1).findFirst().get();
     check(peer.x(first)==10,"motion replaced original DOWN hit-test position");
    }
   } else if(args[0].equals("cancel")) {
    c.submit(1,640,960,points(10)); until(()->peer.saw(1));
    c.cancel(); check(!c.submit(1,640,960,points(11)),"cancel resurrected contact");
    until(()->peer.mask(peer.frames.get(peer.frames.size()-1))==0);
   } else if(args[0].equals("reconnect")) {
    c.submit(1,640,960,points(10)); until(()->peer.saw(1));
    int old=peer.connections; peer.accepted.close();
    until(()->peer.connections>old && c.ready());
    check(!c.submit(1,640,960,points(11)),"reconnect resurrected held finger");
    check(c.beginGesture(640,960),"fresh gesture");
    check(c.submit(1,640,960,points(30)),"fresh down"); c.cancel();
   } else if(args[0].equals("overflow")) {
    peer.hold=true;
    boolean rejected=false;
    for(int i=0;i<200;i++) if(!c.submit((i&1)==0?1:3,640,960,points(10))) rejected=true;
    peer.hold=false;
    check(rejected,"unbounded transition backlog");
    check(!c.submit(1,640,960,points(11)),"overflow resurrected contacts");
   } else if(args[0].equals("invalid")) {
    check(!c.submit(1,Float.NaN,960,points(10)),"NaN size");
    float[] p=points(10);p[1]=Float.POSITIVE_INFINITY;
    check(!c.submit(1,640,960,p),"infinite coordinate");
    check(!c.submit(1,640,960,points(-1)),"negative coordinate");
   } else if(args[0].equals("disable")) {
    c.submit(1,640,960,points(10)); until(()->peer.saw(1));
    c.configure(false,""); check(!c.ready(),"disabled client ready");
    check(!c.submit(1,640,960,points(11)),"disabled submitted contact");
   } else throw new AssertionError(args[0]);
   check(peer.error.isEmpty(),peer.error); c.configure(false,"");
  }
 }
}
'''


class NativeTouchClientTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        home = os.environ.get('JAVA_HOME')
        javac = str(Path(home) / 'bin/javac') if home else shutil.which('javac')
        cls.java = str(Path(home) / 'bin/java') if home else shutil.which('java')
        if not javac or not cls.java:
            raise unittest.SkipTest('JDK required')
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        harness = Path(cls.directory.name) / 'NativeTouchTest.java'
        harness.write_text(HARNESS)
        subprocess.run([javac, '-d', cls.directory.name, str(SOURCE), str(harness)],
                       check=True, capture_output=True, timeout=30)

    def run_case(self, case):
        result = subprocess.run([self.java, '-cp', self.directory.name, 'player.studiodroid.input.NativeTouchTest', case],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_wire_format_and_id_31(self): self.run_case('wire')
    def test_fast_tap_keeps_both_edges(self): self.run_case('tap')
    def test_motion_coalesces_without_losing_down_or_independent_lifts(self): self.run_case('motion')
    def test_cancel_requires_a_fresh_gesture(self): self.run_case('cancel')
    def test_reconnect_cannot_resurrect_held_fingers(self): self.run_case('reconnect')
    def test_transition_backlog_disconnects_instead_of_stalling(self): self.run_case('overflow')
    def test_non_finite_and_invalid_coordinates_are_rejected(self): self.run_case('invalid')
    def test_disable_closes_the_connection(self): self.run_case('disable')
