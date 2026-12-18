package com.winlator.cmod.alsaserver;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.Client;
import com.winlator.cmod.xconnector.ConnectionHandler;

public class ALSAClientConnectionHandler implements ConnectionHandler {
    @Override
    public void handleNewConnection(Client client) {
        client.createIOStreams();
        client.setTag(new ALSAClient());
        XServerTelemetry.log("ALSA", "Client connected fd=" + client.clientSocket.fd);
    }

    @Override
    public void handleConnectionShutdown(Client client) {
        XServerTelemetry.log("ALSA", "Client disconnected fd=" + client.clientSocket.fd);
        ((ALSAClient)client.getTag()).release();
    }
}
