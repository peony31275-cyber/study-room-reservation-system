package com.studyroom.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A TCP proxy on a local port in front of a server, for outage tests: the application connects to
 * the proxy, and the test cuts the line, stalls it or restores it, without touching the server.
 * Each connection is two daemon threads copying bytes, one each way.
 *
 * <ul>
 *   <li>{@link #cut()}: like a server that went away. Every open connection is closed, and every new
 *       one is closed as soon as it's accepted, until {@link #restore()}.</li>
 *   <li>{@link #stall()}: like a server that hangs. Connections stay open and new ones are accepted,
 *       but no byte is passed on, either way, until {@link #restore()}, when the bytes held back are
 *       delivered late.</li>
 * </ul>
 */
public final class TcpProxy implements AutoCloseable {

    private enum Mode { FORWARD, CUT, STALL }

    private final ServerSocket server;
    private final String targetHost;
    private final int targetPort;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Object modeChange = new Object();
    private volatile Mode mode = Mode.FORWARD;

    private TcpProxy(String targetHost, int targetPort) throws IOException {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().name("tcp-proxy-" + server.getLocalPort()).start(this::accept);
    }

    /** Listens on a free port of the loopback interface, forwarding to the server. */
    public static TcpProxy start(String targetHost, int targetPort) {
        try {
            return new TcpProxy(targetHost, targetPort);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public int port() {
        return server.getLocalPort();
    }

    /** Closes every connection, and every new one at once, until {@link #restore()}. */
    public void cut() {
        synchronized (modeChange) {
            mode = Mode.CUT;
            modeChange.notifyAll();
        }
        open.forEach(TcpProxy::closeQuietly);
    }

    /** Holds every byte back, both ways, until {@link #restore()}. */
    public void stall() {
        synchronized (modeChange) {
            mode = Mode.STALL;
        }
    }

    /** Forwards again. Connections cut stay closed; the client opens new ones. */
    public void restore() {
        synchronized (modeChange) {
            mode = Mode.FORWARD;
            modeChange.notifyAll();
        }
    }

    @Override
    public void close() {
        cut();
        closeQuietly(server);
    }

    private void accept() {
        while (!server.isClosed()) {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException closed) {
                return;
            }
            if (mode == Mode.CUT) {
                closeQuietly(client);
                continue;
            }
            try {
                Socket upstream = new Socket(targetHost, targetPort);
                open.add(client);
                open.add(upstream);
                pump(client, upstream);
                pump(upstream, client);
            } catch (IOException unreachable) {
                closeQuietly(client);
            }
        }
    }

    private void pump(Socket from, Socket to) {
        Thread.ofPlatform().daemon().name("tcp-proxy-pump").start(() -> {
            byte[] buffer = new byte[8192];
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (!awaitForwarding()) {
                        return;
                    }
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException closed) {
                // Closed by either side, or cut.
            } finally {
                closeQuietly(from);
                closeQuietly(to);
                open.remove(from);
                open.remove(to);
            }
        });
    }

    /** Waits while stalled; {@code false} once cut. */
    private boolean awaitForwarding() {
        synchronized (modeChange) {
            while (mode == Mode.STALL) {
                try {
                    modeChange.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return mode == Mode.FORWARD;
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Already closed.
        }
    }
}
