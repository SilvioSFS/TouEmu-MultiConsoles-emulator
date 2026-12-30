// SPDX-License-Identifier: MIT
package org.emu.ui;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

final class NetplayTransport implements AutoCloseable {
    private static final int QUEUE_CAPACITY = 32;
    private static final int CONNECT_TIMEOUT = 7_000;
    private static final int IO_TIMEOUT = 15_000;

    /** Owns the sockets while the lobby is opening so the Swing action can cancel immediately. */
    static final class Attempt implements AutoCloseable {
        private ServerSocket listener;
        private Socket socket;
        private volatile int listeningPort;
        private boolean cancelled;

        NetplayTransport connect(String address, int port, NetplayProtocol.Hello hello) throws IOException {
            Socket peer;
            if (hello.host()) {
                try (ServerSocket server = new ServerSocket()) {
                    synchronized (this) {
                        requireActive();
                        listener = server;
                    }
                    server.bind(address.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(address, port), 1);
                    listeningPort = server.getLocalPort();
                    peer = server.accept();
                    synchronized (this) {
                        socket = peer;
                    }
                }
                synchronized (this) {
                    listener = null;
                    socket = peer;
                }
            } else {
                peer = new Socket();
                synchronized (this) {
                    socket = peer;
                }
            }

            boolean handedOff = false;
            try {
                synchronized (this) {
                    requireActive();
                }
                if (!hello.host()) {
                    peer.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT);
                }
                peer.setTcpNoDelay(true);
                peer.setSoTimeout(IO_TIMEOUT);
                var in = new DataInputStream(new BufferedInputStream(peer.getInputStream()));
                var out = new DataOutputStream(new BufferedOutputStream(peer.getOutputStream()));
                NetplayProtocol.writeHello(out, hello);
                out.flush();
                int delay = NetplayProtocol.negotiate(hello, NetplayProtocol.readHello(in));
                synchronized (this) {
                    requireActive();
                    var transport = new NetplayTransport(peer, in, out, hello.host(), delay);
                    socket = null;
                    handedOff = true;
                    return transport;
                }
            } catch (SocketTimeoutException e) {
                throw new IOException("Tempo esgotado ao abrir a sala de netplay.", e);
            } finally {
                if (!handedOff) {
                    closeQuietly(peer);
                }
            }
        }

        synchronized boolean cancelled() {
            return cancelled;
        }

        int listeningPort() {
            return listeningPort;
        }

        private void requireActive() throws IOException {
            if (cancelled) {
                throw new IOException("A abertura da sala foi cancelada.");
            }
        }

        @Override
        public synchronized void close() {
            cancelled = true;
            closeQuietly(listener);
            closeQuietly(socket);
        }
    }

    private final Socket socket;
    private final boolean host;
    private final int delay;
    private final BlockingQueue<NetplayProtocol.Frame> outgoing = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final BlockingQueue<NetplayProtocol.Frame> incoming = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Thread reader;
    private final Thread writer;
    private volatile boolean closed;
    private volatile String error;

    private NetplayTransport(Socket socket, DataInputStream in, DataOutputStream out, boolean host, int delay) {
        this.socket = socket;
        this.host = host;
        this.delay = delay;
        reader = daemon("TouEmu netplay recepção", () -> receive(in));
        writer = daemon("TouEmu netplay envio", () -> send(out));
        reader.start();
        writer.start();
    }

    private static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    boolean host() {
        return host;
    }

    int delay() {
        return delay;
    }

    String peer() {
        return socket.getInetAddress().getHostAddress();
    }

    void checkConnection() {
        if (error != null) {
            throw new IllegalStateException(error);
        }
        if (closed) {
            throw new IllegalStateException("A sala de netplay foi encerrada.");
        }
    }

    void enqueue(NetplayProtocol.Frame frame) {
        checkConnection();
        if (!outgoing.offer(frame)) {
            fail("A conexão de netplay não conseguiu enviar os quadros a tempo.");
            checkConnection();
        }
    }

    NetplayProtocol.Frame poll() {
        checkConnection();
        return incoming.poll();
    }

    private void receive(DataInputStream input) {
        try {
            for (int number = 0; !closed; ++number) {
                incoming.put(NetplayProtocol.readFrame(input, number));
            }
        } catch (SocketTimeoutException e) {
            fail("O outro jogador parou de enviar quadros.");
        } catch (EOFException e) {
            fail("O outro jogador saiu da sala.");
        } catch (IOException e) {
            fail("Falha na recepção do netplay. " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void send(DataOutputStream output) {
        try {
            while (!closed) {
                NetplayProtocol.writeFrame(output, outgoing.take());
                output.flush();
            }
        } catch (IOException e) {
            fail("A conexão de netplay foi interrompida durante o envio.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized void fail(String message) {
        if (!closed) {
            error = message;
            close();
        }
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            closeQuietly(socket);
            reader.interrupt();
            writer.interrupt();
        }
    }

    private static void closeQuietly(Closeable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (IOException ignored) {
                // The room is already being closed.
            }
        }
    }
}
