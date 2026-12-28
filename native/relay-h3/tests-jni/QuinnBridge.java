package com.aether.core.network.transport;
import java.nio.file.*;
import java.util.*;
public class QuinnBridge {
  native int run(long id,String url,String address,byte[][] roots,QuinnBridge callbacks);
  native void stop(long id);
  native boolean write(long id,byte[] data);
  boolean authenticated=false,received=false;
  byte[] root;
  byte[] payload = new byte[] {0,0,0,3,1,2,3};
  boolean active(){return true;}
  byte[] authorize(byte[][] chain) {
    if(chain.length!=1||!Arrays.equals(chain[0],root)) throw new AssertionError();
    authenticated=true;
    return "Bearer fixture".getBytes();
  }
  void symbol() {}
  boolean ready() {
    if(!authenticated) throw new AssertionError();
    return write(1,payload);
  }
  boolean receive(byte[] data){
    if(!Arrays.equals(payload,data)) throw new AssertionError();
    received=true;stop(1);return true;
  }
  public static void main(String[] args)throws Exception {
    System.load(Path.of("libaether_h3.so").toAbsolutePath().toString());
    var probe=new QuinnBridge();
    probe.root=Files.readAllBytes(Path.of("leaf.der"));
    int result=probe.run(1,"https://localhost:14433/v1/relay/stream","127.0.0.1:14433",new byte[][]{probe.root},probe);
    if(!probe.received||result!=0||probe.write(1,probe.payload)) throw new AssertionError("bridge failed "+result+" "+probe.authenticated+" "+probe.received);
    System.out.println("JNI H3 authenticated full duplex, callback stop and post-close rejection passed");
  }
}
