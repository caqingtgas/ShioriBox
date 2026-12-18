package com.winlator.cmod.sysvshm;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.ConnectionHandler;

public class SysVSHMConnectionHandler implements ConnectionHandler {
    private final SysVSharedMemory sysVSharedMemory;

    public SysVSHMConnectionHandler(SysVSharedMemory sysVSharedMemory) {
        this.sysVSharedMemory = sysVSharedMemory;
    }

    @Override
    public void handleNewConnection(Client client) {
        client.createIOStreams();
        client.setTag(sysVSharedMemory);
        XServerTelemetry.log("SysVSHM", "Client connected fd=" + client.clientSocket.fd);
    }

    @Override
    public void handleConnectionShutdown(Client client) {
        XServerTelemetry.log("SysVSHM", "Client disconnected fd=" + client.clientSocket.fd);
    }
}
