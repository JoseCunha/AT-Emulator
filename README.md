[![DOI](https://zenodo.org/badge/DOI/10.5281/zenodo.14497827.svg)](https://doi.org/10.5281/zenodo.14497827)
[![SWH](https://archive.softwareheritage.org/badge/swh:1:dir:5c71cdfd2943f2f871f92241a3b4ab9b0a1197dc/)](https://archive.softwareheritage.org/swh:1:dir:5c71cdfd2943f2f871f92241a3b4ab9b0a1197dc;origin=https://github.com/celersms/AT-Emulator)

# AT-Emulator

The AT Emulator can emulate a communication device, like a modem. The AT interface can be accessed through the console, a TCP or telnet connection or a virtual COM port.

This is the public source code written in Java. Feel free to modify and use it for any commercial and non-commercial purposes. Feel free to share and redistribute this software as long as you give credit to [Victor Celer](https://www.celersms.com/org/vceler.htm).

A precompiled package and some usage examples can be found [here](https://www.celersms.com/at-emulator.htm).

## Graphical interface

The project now ships with a lightweight Swing interface that hides the AT commands required to send SMS messages.

```
$ javac src/com/celer/emul/ATGui.java src/com/celer/emul/AT.java
$ java -cp src com.celer.emul.ATGui
```

Type the destination number, compose a message and press **Enviar SMS**. The console at the bottom shows both the commands sent to the emulator and the responses returned, which is useful when learning how the AT command set behaves.

## Building with Maven

The repository now includes a Maven build that understands the existing `src` layout. The most common tasks are:

```bash
# Compile the sources (outputs to target/classes)
mvn compile

# Launch the Swing GUI directly from the compiled classes
mvn exec:java

# Produce an executable JAR with com.celer.emul.AT as the entry point
mvn package

# Run the packaged emulator from the generated JAR
java -jar target/at-emulator-1.0.2.jar
```

The Maven workflow automatically sets the manifest to launch the console emulator, defaults `mvn exec:java` to the Swing GUI, and embeds the project version in the packaged artifact. Feel free to continue using the manual `javac` commands if you prefer not to rely on Maven.

## Web bridge (Serial ⇄ Emulator) and web UI

This project includes a small HTTP-controlled bridge that forwards bytes between a serial port (e.g. a USB-to-serial adapter on Windows such as `COM19`) and the emulator's TCP port (default `localhost:2001`). It also ships a tiny web UI (served at `/`) to start/stop the bridge, send AT commands and view recent logs.

Build the project and run the bridge (defaults shown):

```powershell
mvn -DskipTests package
java -cp target/classes;target/at-emulator-1.0.2.jar com.celer.emul.SerialBridgeServer
```

JVM system properties (optional) — set these with `-D` to override defaults:

- `serial.port` (default: `COM19`) — serial device to open
- `serial.baud` (default: `115200`) — serial baud rate
- `socket.host` (default: `localhost`) — emulator host
- `socket.port` (default: `2001`) — emulator TCP port
- `http.port` (default: `8080`) — HTTP control/UI port
- `http.api.key` (optional) — if set, endpoints require an `X-Api-Key` header with this value

Example with custom port and API key:

```powershell
java -Dserial.port=COM19 -Dserial.baud=115200 -Dsocket.host=localhost -Dsocket.port=2001 -Dhttp.port=8080 -Dhttp.api.key=secret -cp target/classes;target/at-emulator-1.0.2.jar com.celer.emul.SerialBridgeServer
```

Open the UI at: http://localhost:8080/  (or change `http.port` as needed).

HTTP control endpoints (for scripts or curl)

- `GET /start` — open the serial port and begin connecting/forwarding
- `GET /stop` — stop forwarding and close ports
- `GET /status` — returns `running` or `stopped`
- `GET /send?cmd=AT` or `POST /send` (body) — write an AT command to the serial port (CR+LF appended)
- `GET /logs` — return recent in-memory logs (used by the UI)

If you enabled `http.api.key`, pass the header in requests:

```powershell
curl -H "X-Api-Key: secret" http://localhost:8080/start
curl -H "X-Api-Key: secret" "http://localhost:8080/send?cmd=AT"
```

Security notes

- The HTTP control server binds to the loopback interface by default (localhost) to reduce exposure. For production use, consider additional authentication, HTTPS/TLS, or running behind a reverse proxy.
- The `http.api.key` is a lightweight protection mechanism; for stronger security integrate proper auth and TLS.

Troubleshooting

- If the serial port cannot be opened, ensure the device is present and not used by another process. On Windows use Device Manager or `mode` to inspect COM ports.
- The connector will attempt to reconnect to the emulator socket with exponential backoff if the remote end is not available.

