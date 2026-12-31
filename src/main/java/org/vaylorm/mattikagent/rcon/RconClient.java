package org.vaylorm.mattikagent.rcon;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Высокопроизводительный легковесный RCON-клиент для взаимодействия с сервером Minecraft.
 * Реализует Source RCON протокол по TCP.
 */
public class RconClient implements AutoCloseable {

    public static final int TYPE_AUTH = 3;
    public static final int TYPE_COMMAND = 2;
    public static final int TYPE_RESPONSE = 0;
    public static final int TYPE_AUTH_RESPONSE = 2;

    private final String host;
    private final int port;
    private final String password;
    private final AtomicInteger requestIdCounter = new AtomicInteger(100);

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private boolean authenticated = false;

    public RconClient(String host, int port, String password) {
        this.host = (host == null || host.isBlank()) ? "127.0.0.1" : host;
        this.port = port > 0 ? port : 25575;
        this.password = password != null ? password : "";
    }

    /**
     * Пытается автоматически создать RconClient из server.properties.
     * Возвращает null, если RCON выключен или пароль не задан.
     */
    public static RconClient fromServerProperties(File serverPropsFile) {
        if (serverPropsFile == null || !serverPropsFile.exists() || !serverPropsFile.isFile()) {
            return null;
        }

        Properties props = new Properties();
        try (InputStream is = new FileInputStream(serverPropsFile)) {
            props.load(is);
        } catch (Exception ignored) {
            return null;
        }

        boolean enabled = Boolean.parseBoolean(props.getProperty("enable-rcon", "false"));
        if (!enabled) {
            return null;
        }

        String password = props.getProperty("rcon.password", "").trim();
        if (password.isEmpty()) {
            return null;
        }

        int port = 25575;
        try {
            port = Integer.parseInt(props.getProperty("rcon.port", "25575").trim());
        } catch (Exception ignored) {}

        String ip = props.getProperty("server-ip", "127.0.0.1").trim();
        if (ip.isEmpty() || ip.equals("0.0.0.0")) {
            ip = "127.0.0.1";
        }

        return new RconClient(ip, port, password);
    }

    /**
     * Подключается и авторизуется на сервере RCON.
     */
    public synchronized void connect() throws IOException {
        if (socket != null && !socket.isClosed() && socket.isConnected() && authenticated) {
            return;
        }

        close();

        socket = new Socket();
        socket.setSoTimeout(5000);
        socket.connect(new InetSocketAddress(host, port), 4000);
        in = new BufferedInputStream(socket.getInputStream());
        out = new BufferedOutputStream(socket.getOutputStream());

        // Аутентификация
        int authReqId = requestIdCounter.incrementAndGet();
        sendPacket(authReqId, TYPE_AUTH, password);

        Packet response = readPacket();
        if (response.requestId == -1 || response.requestId != authReqId) {
            close();
            throw new IOException("RCON: Неверный пароль или сервер отклонил авторизацию.");
        }

        this.authenticated = true;
    }

    /**
     * Выполняет консольную команду на сервере Minecraft и возвращает текстовый вывод.
     */
    public synchronized String sendCommand(String command) throws IOException {
        if (command == null || command.isBlank()) {
            return "";
        }

        // Авто-переподключение при обрыве
        if (!isConnected()) {
            connect();
        }

        int cmdReqId = requestIdCounter.incrementAndGet();
        StringBuilder collected=new StringBuilder();
        boolean received=false;
        try {
            sendPacket(cmdReqId, TYPE_COMMAND, command.trim());
            Packet response=readPacket();
            if(response.requestId!=cmdReqId || response.type!=TYPE_RESPONSE)
                throw new IOException("RCON: response correlation mismatch");
            received=true;
            collected.append(response.payload);
            // Vanilla/Paper Minecraft handles unknown request types by returning one
            // response with that request ID, without running a console command.
            // Send it *after* the first reply to avoid TCP coalescing with the command.
            int markerId=requestIdCounter.incrementAndGet();
            sendPacket(markerId,TYPE_RESPONSE,"");
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            int parts=1;
            while(parts++<256 && collected.length()<256*1024) {
                long millis=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                if(millis<=0)break;
                socket.setSoTimeout((int)Math.max(1,millis));
                response=readPacket();
                if(response.requestId==markerId && response.type==TYPE_RESPONSE) {
                    if(!response.payload.equals("Unknown request 0"))throw new IOException("RCON: unexpected response delimiter");
                    socket.setSoTimeout(5000);
                    return cleanMinecraftFormatting(collected.toString());
                }
                if(response.requestId!=cmdReqId || response.type!=TYPE_RESPONSE)
                    throw new IOException("RCON: unexpected response packet ID or type");
                collected.append(response.payload);
            }
            close();
            return cleanMinecraftFormatting(collected.toString())+"\n[command sender output truncated: RCON response limit]";
        } catch(IOException e) {
            close(); // no stale packet may be consumed as the next response
            if(!received)throw e; // command outcome unknown, do not replay
            return cleanMinecraftFormatting(collected.toString())+"\n[command sender output truncated: RCON response incomplete]";
        }
    }

    public synchronized boolean isConnected() {
        return socket != null && !socket.isClosed() && socket.isConnected() && authenticated;
    }

    private void sendPacket(int requestId, int type, String payload) throws IOException {
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        int length = 4 + 4 + payloadBytes.length + 2; // requestId (4) + type (4) + payload + 2 null bytes

        ByteBuffer buffer = ByteBuffer.allocate(length + 4);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(length);
        buffer.putInt(requestId);
        buffer.putInt(type);
        buffer.put(payloadBytes);
        buffer.put((byte) 0);
        buffer.put((byte) 0);

        out.write(buffer.array());
        out.flush();
    }

    private Packet readPacket() throws IOException {
        byte[] lengthHeader = new byte[4];
        readFully(lengthHeader);

        int length = ByteBuffer.wrap(lengthHeader).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (length < 10 || length > 1024 * 1024) {
            throw new IOException("RCON: Некорректная длина входящего пакета: " + length);
        }

        byte[] body = new byte[length];
        readFully(body);

        ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        int reqId = buf.getInt();
        int type = buf.getInt();

        int payloadLength = length - 10;
        String payload = "";
        if (payloadLength > 0) {
            byte[] payloadBytes = new byte[payloadLength];
            buf.get(payloadBytes);
            payload = new String(payloadBytes, StandardCharsets.UTF_8);
        }

        return new Packet(reqId, type, payload);
    }

    private void readFully(byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read == -1) {
                throw new EOFException("RCON: Соединение неожиданно закрыто сервером.");
            }
            offset += read;
        }
    }

    private String cleanMinecraftFormatting(String text) {
        if (text == null) return "";
        // Удаляем классические цветовые коды §x / &x
        return text.replaceAll("(?i)[§&][0-9a-fk-or]", "").trim();
    }

    @Override
    public synchronized void close() {
        authenticated = false;
        try {
            if (in != null) in.close();
        } catch (Exception ignored) {}
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {}
        try {
            if (socket != null && !socket.isClosed()) socket.close();
        } catch (Exception ignored) {}
        socket = null;
        in = null;
        out = null;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    private record Packet(int requestId, int type, String payload) {}
}
