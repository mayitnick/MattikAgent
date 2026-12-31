package org.vaylorm.mattikagent.rcon;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class RconResponseTest {
    record Packet(int id,int type,String text) {}
    static Packet read(DataInputStream in)throws IOException{
        int len=Integer.reverseBytes(in.readInt());
        byte[] bytes=in.readNBytes(len);
        ByteBuffer b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int id=b.getInt(),type=b.getInt();
        return new Packet(id,type,new String(bytes,8,len-10,StandardCharsets.UTF_8));
    }
    static void send(DataOutputStream out,int id,int type,String text)throws IOException{
        byte[] b=text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(Integer.reverseBytes(b.length+10));out.writeInt(Integer.reverseBytes(id));
        out.writeInt(Integer.reverseBytes(type));out.write(b);out.writeByte(0);out.writeByte(0);out.flush();
    }
    @Test void aggregatesMultipartAndCorrelatesDelimiterWithoutSecondCommand()throws Exception{
        try(ServerSocket server=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){
            CompletableFuture<Void> worker=CompletableFuture.runAsync(()->{
                try(Socket client=server.accept()){
                    var in=new DataInputStream(client.getInputStream());var out=new DataOutputStream(client.getOutputStream());
                    Packet auth=read(in);send(out,auth.id,2,"");
                    Packet cmd=read(in);assertEquals(2,cmd.type);send(out,cmd.id,0,"first ");
                    send(out,cmd.id,0,"second");
                    Packet delimiter=read(in);assertEquals(0,delimiter.type);assertNotEquals(cmd.id,delimiter.id);
                    send(out,delimiter.id,0,"Unknown request 0");
                }catch(Exception e){throw new CompletionException(e);}
            });
            try(RconClient client=new RconClient("127.0.0.1",server.getLocalPort(),"dummy")){
                assertEquals("first second",client.sendCommand("test"));
            }
            worker.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void mismatchedPacketIsNeverTreatedAsCompleteOutput()throws Exception{
        try(ServerSocket server=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){
            CompletableFuture<Void> worker=CompletableFuture.runAsync(()->{
                try(Socket client=server.accept()){
                    var in=new DataInputStream(client.getInputStream());var out=new DataOutputStream(client.getOutputStream());
                    Packet auth=read(in);send(out,auth.id,2,"");
                    Packet cmd=read(in);send(out,cmd.id,0,"partial");
                    Packet marker=read(in);send(out,marker.id+1,0,"unrelated");
                }catch(Exception e){throw new CompletionException(e);}
            });
            try(RconClient client=new RconClient("127.0.0.1",server.getLocalPort(),"dummy")){
                String output=client.sendCommand("test");
                assertTrue(output.contains("partial"));assertTrue(output.contains("truncated"));assertFalse(output.contains("unrelated"));
                assertFalse(client.isConnected());
            }
            worker.get(5,TimeUnit.SECONDS);
        }
    }
}
