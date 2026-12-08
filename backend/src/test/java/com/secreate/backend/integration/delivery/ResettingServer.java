package com.secreate.backend.integration.delivery;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TCP-заглушка, читающая запрос и закрывающая соединение без ответа: клиент
 * получает обрыв после отправки — классификация LOST_RESPONSE.
 */
public final class ResettingServer implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final Thread acceptLoop;
    private final AtomicInteger handled = new AtomicInteger();

    private ResettingServer(ServerSocket serverSocket) {
        this.serverSocket = serverSocket;
        this.acceptLoop = new Thread(this::serveUntilClosed, "resetting-server");
        this.acceptLoop.setDaemon(true);
    }

    public static ResettingServer start() {
        try {
            ResettingServer server = new ResettingServer(new ServerSocket(0));
            server.acceptLoop.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось запустить TCP-заглушку", e);
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + serverSocket.getLocalPort();
    }

    public int handledConnections() {
        return handled.get();
    }

    private void serveUntilClosed() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                handled.incrementAndGet();
                socket.getInputStream().read(new byte[4096]);
                socket.close();
            } catch (IOException e) {
                return;
            }
        }
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
    }
}
