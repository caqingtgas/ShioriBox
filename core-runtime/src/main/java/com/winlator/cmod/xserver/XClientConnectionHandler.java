package com.winlator.cmod.xserver;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.ConnectionHandler;
import com.winlator.cmod.xserver.extensions.PresentExtension;

public class XClientConnectionHandler implements ConnectionHandler {
    private final XServer xServer;
    private int clientCounter = 0;

    public XClientConnectionHandler(XServer xServer) {
        this.xServer = xServer;
    }

    @Override
    public void handleNewConnection(Client client) {
        client.createIOStreams();
        client.setTag(new XClient(xServer, client.getInputStream(), client.getOutputStream(), client));
        XServerTelemetry.log("X11", "New client connected #" + (++clientCounter) + " fd=" + client.clientSocket.fd);
    }

    @Override
    public void handleConnectionShutdown(Client client) {
        XServerTelemetry.log("X11", "Client disconnected fd=" + client.clientSocket.fd);
        XClient xClient = (XClient)client.getTag();
        xClient.disconnectEvents();
        PresentExtension present = xServer.getExtension(PresentExtension.MAJOR_OPCODE);
        if (present != null) present.removeClient(xClient);
        xClient.freeResources();
    }
}