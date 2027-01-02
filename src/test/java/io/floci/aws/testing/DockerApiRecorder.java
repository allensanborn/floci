package io.floci.aws.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A Docker host that records the request line of every call made to it, for a test that checks which
 * Docker calls Floci makes. Pointing {@code floci.docker.docker-host} at {@link #dockerHost()} sends
 * every Docker API call of the application here. Each is answered {@code 404 Not Found}: an answer,
 * so the caller neither retries it nor turns Docker off, and finds nothing.
 */
public final class DockerApiRecorder implements AutoCloseable {

    private static final byte[] NOT_FOUND = ("HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\n"
            + "Content-Length: 2\r\nConnection: close\r\n\r\n{}").getBytes(StandardCharsets.US_ASCII);

    private final ServerSocket server;
    private final List<String> requests = new CopyOnWriteArrayList<>();

    public DockerApiRecorder() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("docker-api-recorder").start(this::acceptLoop);
    }

    /** The {@code tcp://} Docker host this recorder listens on. */
    public String dockerHost() {
        return "tcp://127.0.0.1:" + server.getLocalPort();
    }

    /** The request lines received so far ({@code GET /containers/json?... HTTP/1.1}), in order. */
    public List<String> requests() {
        return List.copyOf(requests);
    }

    /**
     * {@code requests} but Floci's inspection of its own container, {@code ownContainerId} when it runs in one: its
     * DNS server makes it for its address, whatever the services.
     */
    public static List<String> serviceCalls(List<String> requests, Optional<String> ownContainerId) {
        return requests.stream()
                .filter(request -> ownContainerId.isEmpty()
                        || !request.startsWith("GET /containers/" + ownContainerId.get() + "/json "))
                .toList();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String requestLine = reader.readLine();
                requests.add(requestLine == null ? "(connection without a request)" : requestLine);
                String header = requestLine;
                while (header != null && !header.isEmpty()) {
                    header = reader.readLine();
                }
                socket.getOutputStream().write(NOT_FOUND);
                socket.getOutputStream().flush();
            } catch (IOException e) {
                if (server.isClosed()) {
                    return;
                }
                requests.add("(connection failed: " + e.getMessage() + ")");
            }
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
