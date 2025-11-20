package com.celer.emul;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fazecast.jSerialComm.SerialPort;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * Small HTTP-controlled bridge that forwards bytes between a serial port (e.g. COM19)
 * and a TCP socket (default localhost:2001). The HTTP API allows starting/stopping the bridge
 * and sending single AT commands to the serial port.
 */
public class SerialBridgeServer {

    private final String serialPortName;
    private final int baudRate;
    private final String socketHost;
    private final int socketPort;

    private SerialPort serialPort;
    private Socket socket;

    private InputStream serialIn;
    private OutputStream serialOut;
    private InputStream socketIn;
    private OutputStream socketOut;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService forwarders = Executors.newCachedThreadPool();
    // logs kept in memory for UI polling
    private final Deque<String> logs = new ArrayDeque<>();
    private final int LOG_CAP = 500;

    // connector thread for socket with reconnect/backoff
    private Thread connectorThread;
    private final Object socketLock = new Object();
    

    public SerialBridgeServer(String serialPortName, int baudRate, String socketHost, int socketPort) {
        this.serialPortName = serialPortName;
        this.baudRate = baudRate;
        this.socketHost = socketHost;
        this.socketPort = socketPort;
    }

    

    private void log(String s) {
        String line = "[" + java.time.Instant.now().toString() + "] " + s;
        synchronized (logs) {
            logs.addLast(line);
            while (logs.size() > LOG_CAP)
                logs.removeFirst();
        }
        System.out.println(line);
    }

    private String dumpLogs() {
        StringBuilder sb = new StringBuilder();
        synchronized (logs) {
            for (String l : logs) {
                sb.append(l).append('\n');
            }
        }
        return sb.toString();
    }

    private static HttpHandler wrapHandler(String apiKey, HttpHandler inner) {
        return new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                if (apiKey != null) {
                    String provided = exchange.getRequestHeaders().getFirst("X-Api-Key");
                    if (provided == null || !provided.equals(apiKey)) {
                        byte[] b = "unauthorized".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(401, b.length);
                        exchange.getResponseBody().write(b);
                        exchange.close();
                        return;
                    }
                }
                inner.handle(exchange);
            }
        };
    }

    public synchronized String start() {
        if (running.get())
            return "already-running";

        // open serial port first
        try {
            serialPort = SerialPort.getCommPort(serialPortName);
            serialPort.setBaudRate(baudRate);
            serialPort.setNumDataBits(8);
            serialPort.setParity(SerialPort.NO_PARITY);
            serialPort.setNumStopBits(SerialPort.ONE_STOP_BIT);
            serialPort.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 1000, 1000);

            if (!serialPort.openPort()) {
                log("failed to open serial port " + serialPortName);
                closeQuiet();
                return "failed-open-serial";
            }

            serialIn = serialPort.getInputStream();
            serialOut = serialPort.getOutputStream();
        } catch (Exception ex) {
            closeQuiet();
            log("error opening serial: " + ex.getMessage());
            return "error:" + ex.getMessage();
        }

        running.set(true);
        // connector thread will attempt to connect socket and restart forwarders on disconnect
        connectorThread = new Thread(this::connectorLoop, "bridge-connector");
        connectorThread.setDaemon(true);
        connectorThread.start();
        log("bridge started (serial=" + serialPortName + ")");
        return "started";
    }

    public synchronized String stop() {
        if (!running.get())
            return "not-running";
        running.set(false);
        log("stopping bridge");
        // interrupt connector
        if (connectorThread != null) connectorThread.interrupt();
        closeQuiet();
        return "stopped";
    }

    public synchronized boolean isRunning() {
        return running.get();
    }

    public synchronized String sendCommand(String command) {
        if (!running.get())
            return "not-running";
        try {
            byte[] bytes = command.getBytes(StandardCharsets.UTF_8);
            if (serialOut == null) {
                return "error:no-serial-output";
            }
            serialOut.write(bytes);
            serialOut.write('\r');
            serialOut.write('\n');
            serialOut.flush();
            log("sent command to serial: " + command);
            return "ok";
        } catch (IOException ex) {
            return "error:" + ex.getMessage();
        }
    }

    private void connectorLoop() {
        long baseDelay = 1000L; // 1s
        long maxDelay = 30000L; // 30s
        long delay = baseDelay;

        while (running.get()) {
            try {
                log("attempting to connect socket to " + socketHost + ":" + socketPort);
                Socket s = new Socket();
                s.connect(new InetSocketAddress(socketHost, socketPort), 5000);
                synchronized (socketLock) {
                    socket = s;
                    socketIn = socket.getInputStream();
                    socketOut = socket.getOutputStream();
                }
                log("socket connected");

                // start forwarders that will run until socket/serial closes
                forwarders.submit(this::serialToSocketLoop);
                forwarders.submit(this::socketToSerialLoop);

                // reset backoff
                delay = baseDelay;

                // Wait until socket is closed or running becomes false
                while (running.get() && socket != null && !socket.isClosed()) {
                    try { Thread.sleep(500); } catch (InterruptedException ie) { break; }
                }
                log("socket disconnected or stop requested");
                closeSocketOnly();
            } catch (Exception ex) {
                log("socket connect failed: " + ex.getMessage());
                try { Thread.sleep(delay); } catch (InterruptedException ie) { break; }
                delay = Math.min(maxDelay, delay * 2);
            }
        }
        log("connector loop exiting");
    }

    private void closeSocketOnly() {
        try { if (socketIn != null) socketIn.close(); } catch (Exception e) {}
        try { if (socketOut != null) socketOut.close(); } catch (Exception e) {}
        try { if (socket != null && !socket.isClosed()) socket.close(); } catch (Exception e) {}
        socketIn = null; socketOut = null; socket = null;
    }

    private void serialToSocketLoop() {
        byte[] buf = new byte[1024];
        try {
            while (running.get()) {
                int read = serialIn.read(buf);
                if (read < 0)
                    break;
                if (read > 0) {
                    socketOut.write(buf, 0, read);
                    socketOut.flush();
                }
            }
        } catch (IOException e) {
            System.out.println("serial->socket forwarder stopped: " + e.getMessage());
        } finally {
            running.set(false);
            closeQuiet();
        }
    }

    private void socketToSerialLoop() {
        byte[] buf = new byte[1024];
        try {
            while (running.get()) {
                int read = socketIn.read(buf);
                if (read < 0)
                    break;
                if (read > 0) {
                    serialOut.write(buf, 0, read);
                    serialOut.flush();
                }
            }
        } catch (IOException e) {
            System.out.println("socket->serial forwarder stopped: " + e.getMessage());
        } finally {
            running.set(false);
            closeQuiet();
        }
    }

    private void closeQuiet() {
        try { if (serialIn != null) serialIn.close(); } catch (Exception e) {}
        try { if (serialOut != null) serialOut.close(); } catch (Exception e) {}
        try { if (serialPort != null && serialPort.isOpen()) serialPort.closePort(); } catch (Exception e) {}
        serialIn = null; serialOut = null; serialPort = null;
        try { if (socketIn != null) socketIn.close(); } catch (Exception e) {}
        try { if (socketOut != null) socketOut.close(); } catch (Exception e) {}
        try { if (socket != null && !socket.isClosed()) socket.close(); } catch (Exception e) {}
        socketIn = null; socketOut = null; socket = null;
    }

    // ---- quick embedded HTTP server for control ----
    public static void main(String[] args) throws Exception {
        String com = System.getProperty("serial.port", "COM19");
        int baud = Integer.parseInt(System.getProperty("serial.baud", "115200"));
        String host = System.getProperty("socket.host", "localhost");
        int port = Integer.parseInt(System.getProperty("socket.port", "2001"));
        int httpPort = Integer.parseInt(System.getProperty("http.port", "8080"));

        SerialBridgeServer bridge = new SerialBridgeServer(com, baud, host, port);

    // bind to loopback only for safety
    HttpServer http = HttpServer.create(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), httpPort), 0);
    String apiKey = System.getProperty("http.api.key");
        http.createContext("/start", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String resp = bridge.start();
                byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));
        http.createContext("/stop", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String resp = bridge.stop();
                byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));
        http.createContext("/status", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String resp = bridge.isRunning() ? "running" : "stopped";
                byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));
        http.createContext("/send", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String query = exchange.getRequestURI().getQuery();
                String cmd = null;
                if (query != null && query.startsWith("cmd=")) {
                    cmd = query.substring(4);
                    cmd = cmd.replace("%20", " ");
                }
                if (cmd == null) {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    if (body != null && body.length > 0) {
                        cmd = new String(body, StandardCharsets.UTF_8);
                    }
                }
                String resp;
                if (cmd == null || cmd.trim().isEmpty()) {
                    resp = "missing-cmd";
                } else {
                    resp = bridge.sendCommand(cmd.trim());
                }
                byte[] b = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));

        // serve logs for UI polling
        http.createContext("/logs", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                byte[] b = bridge.dumpLogs().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));

        // simple web UI
        http.createContext("/", wrapHandler(apiKey, new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String html = "<!doctype html><html><head><meta charset=\"utf-8\"><title>Serial Bridge</title></head>"
                        + "<body><h2>Serial Bridge</h2>"
                        + "<div><button onclick=\"fetch('/start').then(r=>r.text()).then(a=>alert(a))\">Start</button> "
                        + "<button onclick=\"fetch('/stop').then(r=>r.text()).then(a=>alert(a))\">Stop</button> "
                        + "<button onclick=\"fetch('/status').then(r=>r.text()).then(a=>alert(a))\">Status</button></div>"
                        + "<div style=\"margin-top:10px\"><input id=\"cmd\" size=40 placeholder=\"AT command\"> <button onclick=\"send()\">Send</button></div>"
                        + "<pre id=\"logs\" style=\"height:300px;overflow:auto;border:1px solid #ccc;margin-top:10px;padding:6px\"></pre>"
                        + "<script>function send(){let c=document.getElementById('cmd').value;fetch('/send', {method:'POST', body:c}).then(r=>r.text()).then(a=>alert(a))} setInterval(()=>{fetch('/logs').then(r=>r.text()).then(t=>document.getElementById('logs').textContent=t)},1000);</script>"
                        + "</body></html>";
                byte[] b = html.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, b.length);
                exchange.getResponseBody().write(b);
                exchange.close();
            }
        }));

        http.setExecutor(Executors.newFixedThreadPool(4));
        http.start();

        System.out.println("SerialBridgeServer listening on http://localhost:" + httpPort + " (COM=" + com + ", socket=" + host + ":" + port + ")");
        System.out.println("Use /start /stop /status /send?cmd=AT to control the bridge");
    }
}
