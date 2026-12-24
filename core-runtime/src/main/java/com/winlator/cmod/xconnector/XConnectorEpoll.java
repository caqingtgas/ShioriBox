package com.winlator.cmod.xconnector;

import android.util.Log;

import androidx.annotation.Keep;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class XConnectorEpoll implements Runnable {
    private final ConnectionHandler connectionHandler;
    private final RequestHandler requestHandler;
    private final int epollFd;
    private final int serverFd;
    private final int shutdownFd;
    private final int wakeupFd;
    private volatile Thread epollThread;
    private final Object wakeupLock = new Object();
    private boolean descriptorsClosed;
    // Only the single-threaded epoll loop touches pausedClients. Producers only enqueue actions.
    private final Map<Client, Runnable> pausedClients = new HashMap<>();
    private final Map<Client, Boolean> pendingClientActions = new LinkedHashMap<>();
    private volatile boolean running = false;
    private static final long JOIN_TIMEOUT_MS = 1500L;
    private boolean multithreadedClients = false;
    private boolean canReceiveAncillaryMessages = false;
    private int initialInputBufferCapacity = 4096;
    private int initialOutputBufferCapacity = 4096;
    private final Map<Integer, Client> connectedClients = new ConcurrentHashMap<>();

    static {
        System.loadLibrary("winlator");
    }

    public XConnectorEpoll(UnixSocketConfig socketConfig, ConnectionHandler connectionHandler, RequestHandler requestHandler) {
        this.connectionHandler = connectionHandler;
        this.requestHandler = requestHandler;

        serverFd = createAFUnixSocket(socketConfig.path);
        if (serverFd < 0) {
            throw new RuntimeException("Failed to create an AF_UNIX socket.");
        }

        epollFd = createEpollFd();
        if (epollFd < 0) {
            closeFd(serverFd);
            throw new RuntimeException("Failed to create epoll fd.");
        }

        if (!addFdToEpoll(epollFd, serverFd)) {
            closeFd(serverFd);
            closeFd(epollFd);
            throw new RuntimeException("Failed to add server fd to epoll.");
        }

        shutdownFd = createEventFd();
        if (shutdownFd < 0 || !addFdToEpoll(epollFd, shutdownFd)) {
            closeFd(serverFd);
            closeFd(shutdownFd);
            closeFd(epollFd);
            throw new RuntimeException("Failed to add shutdown fd to epoll.");
        }

        wakeupFd = createEventFd();
        if (wakeupFd < 0 || !addFdToEpoll(epollFd, wakeupFd)) {
            closeFd(serverFd);
            closeFd(shutdownFd);
            if (wakeupFd >= 0) closeFd(wakeupFd);
            closeFd(epollFd);
            throw new RuntimeException("Failed to add client wakeup fd to epoll.");
        }

        epollThread = new Thread(this);
    }

    public synchronized void start() {
        if (running || epollThread == null) return;
        running = true;
        epollThread.start();
    }

    public synchronized boolean stop() {
        Thread thread = epollThread;
        if (thread == null) return true;
        running = false;
        if (thread.getState() == Thread.State.NEW) {
            shutdown();
            epollThread = null;
            return true;
        }
        synchronized (wakeupLock) {
            if (!descriptorsClosed) signalEventFd(shutdownFd);
        }
        return awaitStop(JOIN_TIMEOUT_MS);
    }

    public synchronized boolean awaitStop(long timeoutMs) {
        Thread thread = epollThread;
        if (thread == null) return true;
        if (Thread.currentThread() == thread || thread.getState() == Thread.State.NEW) return false;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (thread.isAlive()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                thread.interrupt();
                return false;
            }
            try {
                thread.join(remaining);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !thread.isAlive();
            }
        }
        epollThread = null;
        return true;
    }

    @Override
    public void run() {
        try {
            while (running && doEpollIndefinitely(epollFd, serverFd, !multithreadedClients)) {
                processClientActions();
            }
        } finally {
            running = false;
            shutdown();
        }
    }

    @Keep
    private void handleNewConnection(int fd) {
        if (!running) {
            if (!multithreadedClients) removeFdFromEpoll(epollFd, fd);
            closeFd(fd);
            return;
        }
        final Client client = new Client(this, new ClientSocket(fd));
        client.connected = true;
        connectedClients.put(fd, client);
        if (multithreadedClients) {
            client.shutdownFd = createEventFd();
            if (client.shutdownFd < 0) {
                connectedClients.remove(fd);
                closeFd(fd);
                return;
            }
            client.pollThread = new Thread(() -> {
                connectionHandler.handleNewConnection(client);
                while (client.connected && waitForSocketRead(client.clientSocket.fd, client.shutdownFd));
            });
            client.pollThread.start();
        }
        else connectionHandler.handleNewConnection(client);
    }

    @Keep
    private void handleExistingConnection(int fd) {
        if (fd == wakeupFd) {
            drainEventFd(wakeupFd);
            return;
        }
        if (fd == shutdownFd || !running) return;
        Client client = connectedClients.get(fd);
        if (client == null || !client.connected || (!multithreadedClients && pausedClients.containsKey(client))) return;

        XInputStream inputStream = client.getInputStream();
        try {
            if (inputStream != null) {
                if (inputStream.readMoreData(canReceiveAncillaryMessages) > 0) drainBufferedRequests(client);
                else killConnection(client);
            }
            else requestHandler.handleRequest(client);
        }
        catch (IOException e) {
            killConnection(client);
        }
    }

    private void drainBufferedRequests(Client client) throws IOException {
        XInputStream input = client.getInputStream();
        if (input == null) return;
        int activePosition = input.getActivePosition();
        while (running && client.connected && (multithreadedClients || !pausedClients.containsKey(client)) &&
                requestHandler.handleRequest(client)) {
            activePosition = input.getActivePosition();
        }
        // A partial request must be replayed from its start after the next socket read.
        input.setActivePosition(activePosition);
    }

    // Called as part of handling a fully buffered request on the epoll thread.
    public boolean pauseClient(Client client, Runnable onDisconnect) {
        if (multithreadedClients || Thread.currentThread() != epollThread || !running ||
                !client.connected || pausedClients.containsKey(client)) return false;
        removeFdFromEpoll(epollFd, client.clientSocket.fd);
        pausedClients.put(client, onDisconnect);
        return true;
    }

    public void resumeClient(Client client) {
        queueClientAction(client, false);
    }

    private void queueClientAction(Client client, boolean disconnect) {
        synchronized (wakeupLock) {
            if (!running || descriptorsClosed || !client.connected) return;
            if (disconnect || !pendingClientActions.containsKey(client)) {
                pendingClientActions.put(client, disconnect);
            }
            signalEventFd(wakeupFd);
        }
    }

    private void processClientActions() {
        Map<Client, Boolean> actions;
        synchronized (wakeupLock) {
            if (pendingClientActions.isEmpty()) return;
            actions = new LinkedHashMap<>(pendingClientActions);
            pendingClientActions.clear();
        }
        for (Map.Entry<Client, Boolean> action : actions.entrySet()) {
            if (!running) return;
            Client client = action.getKey();
            if (!client.connected || connectedClients.get(client.clientSocket.fd) != client) continue;
            if (action.getValue()) {
                disconnectClient(client);
            }
            else if (pausedClients.remove(client) != null) {
                try {
                    // There may be complete requests behind AwaitFence with no more socket input.
                    drainBufferedRequests(client);
                    if (running && client.connected && !pausedClients.containsKey(client) &&
                            !addFdToEpoll(epollFd, client.clientSocket.fd)) disconnectClient(client);
                }
                catch (IOException e) {
                    disconnectClient(client);
                }
            }
        }
    }

    public Client getClient(int fd) {
        return connectedClients.get(fd);
    }

    public void killConnection(Client client) {
        if (!multithreadedClients && Thread.currentThread() != epollThread) {
            queueClientAction(client, true);
            return;
        }
        disconnectClient(client);
    }

    public void killConnectionAsync(Client client) {
        if (!multithreadedClients) {
            queueClientAction(client, true);
            return;
        }
        disconnectClient(client);
    }

    private void disconnectClient(Client client) {
        synchronized (client) {
            if (!client.connected) return;
            client.connected = false;
        }
        final int fd = client.clientSocket.fd;
        try {
            if (!multithreadedClients) {
                synchronized (wakeupLock) {
                    pendingClientActions.remove(client);
                }
                Runnable onDisconnect = pausedClients.remove(client);
                if (onDisconnect != null) onDisconnect.run();
            }
            connectionHandler.handleConnectionShutdown(client);
        }
        catch (RuntimeException e) {
            Log.e("XConnectorEpoll", "Client shutdown callback failed", e);
        }
        finally {
            if (multithreadedClients) {
                Thread pollThread = client.pollThread;
                if (pollThread != null && Thread.currentThread() != pollThread) {
                    client.requestShutdown();

                    long deadline = System.currentTimeMillis() + JOIN_TIMEOUT_MS;
                    while (pollThread.isAlive()) {
                        long remaining = deadline - System.currentTimeMillis();
                        if (remaining <= 0) {
                            pollThread.interrupt();
                            break;
                        }
                        try {
                            pollThread.join(remaining);
                        }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    client.pollThread = null;
                }
                if (client.shutdownFd >= 0) {
                    closeFd(client.shutdownFd);
                    client.shutdownFd = -1;
                }
            }
            else removeFdFromEpoll(epollFd, fd);
            client.clientSocket.closeAncillaryFds();
            connectedClients.remove(fd, client);
            closeFd(fd);
        }
    }

    private void shutdown() {
        for (Client client : connectedClients.values()) {
            disconnectClient(client);
        }

        synchronized (wakeupLock) {
            pendingClientActions.clear();
            descriptorsClosed = true;
            closeFd(serverFd);
            closeFd(shutdownFd);
            closeFd(wakeupFd);
            closeFd(epollFd);
        }
    }

    public int getInitialInputBufferCapacity() {
        return initialInputBufferCapacity;
    }

    public void setInitialInputBufferCapacity(int initialInputBufferCapacity) {
        this.initialInputBufferCapacity = initialInputBufferCapacity;
    }

    public int getInitialOutputBufferCapacity() {
        return initialOutputBufferCapacity;
    }

    public void setInitialOutputBufferCapacity(int initialOutputBufferCapacity) {
        this.initialOutputBufferCapacity = initialOutputBufferCapacity;
    }

    public boolean isMultithreadedClients() {
        return multithreadedClients;
    }

    public void setMultithreadedClients(boolean multithreadedClients) {
        this.multithreadedClients = multithreadedClients;
    }

    public boolean isCanReceiveAncillaryMessages() {
        return canReceiveAncillaryMessages;
    }

    public void setCanReceiveAncillaryMessages(boolean canReceiveAncillaryMessages) {
        this.canReceiveAncillaryMessages = canReceiveAncillaryMessages;
    }

    static native void signalEventFd(int fd);

    private static native void drainEventFd(int fd);

    public static native void closeFd(int fd);

    private native int createEpollFd();

    private native int createEventFd();

    private native boolean doEpollIndefinitely(int epollFd, int serverFd, boolean addClientToEpoll);

    private native boolean addFdToEpoll(int epollFd, int fd);

    private native void removeFdFromEpoll(int epollFd, int fd);

    private native boolean waitForSocketRead(int clientFd, int shutdownFd);

    private native int createAFUnixSocket(String path);
}