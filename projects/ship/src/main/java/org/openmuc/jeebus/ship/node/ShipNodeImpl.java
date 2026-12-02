/********************************************************************************
 * Copyright (c) 2026 Fraunhofer ISE
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0
 ********************************************************************************/

package org.openmuc.jeebus.ship.node;

import io.netty.handler.ssl.SslContext;
import org.openmuc.jeebus.ship.api.ConnectionHandler;
import org.openmuc.jeebus.ship.api.ShipConfig;
import org.openmuc.jeebus.ship.api.ShipConnectionInfoSnapshot;
import org.openmuc.jeebus.ship.api.ShipConnectionInfoSnapshot.ConnectionTypeEnum;
import org.openmuc.jeebus.ship.api.ShipConnectionInterface;
import org.openmuc.jeebus.ship.api.cert.CertificateStoreException;
import org.openmuc.jeebus.ship.api.cert.ShipAuthenticationException;
import org.openmuc.jeebus.ship.node.service.ServiceRegistry;
import org.openmuc.jeebus.ship.node.websocket.WebSocketHandler;
import org.openmuc.jeebus.ship.node.websocket.client.ShipClient;
import org.openmuc.jeebus.ship.node.websocket.client.ShipClientHandler;
import org.openmuc.jeebus.ship.node.websocket.server.ShipServer;
import org.openmuc.jeebus.ship.shipconnection.ShipConnection;
import org.openmuc.jeebus.ship.shipconnection.ShipConnectionImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.openmuc.jeebus.ship.api.AutoConnectPolicy.NONE;
import static org.openmuc.jeebus.ship.api.ShipConnectionInfoSnapshot.ConnectionTypeEnum.CLIENT_CONNECTION_TO_PEER;
import static org.openmuc.jeebus.ship.api.ShipConnectionInfoSnapshot.ConnectionTypeEnum.PEER_CONNECTED_TO_SERVER;
import static org.openmuc.jeebus.ship.node.ShipNodeParameters.USER_VERIFIED_TRUST_LEVEL;
import static org.openmuc.jeebus.ship.util.ShipUtilities.beautify;

public class ShipNodeImpl implements AutoCloseable {

    protected static final Logger log = LoggerFactory.getLogger(ShipNodeImpl.class);

    private final Optional<ShipServer> server;

    private final List<ShipClient> clients
        = Collections.synchronizedList(new ArrayList<>());

    private final Set<String> currentRemoteSkis = new ConcurrentSkipListSet<>();

    private final ShipConfig nodeConfig;

    private final KeyManagement keyManagement;

    private final NetworkInterfaceScanner networkInterfaceScanner;

    private boolean autoAccept;

    private Future<?> autoAcceptTimeout;

    private final SslContextFactory sslContextFactory;

    private final ServiceRegistry serviceRegistry;

    private final ConnectionHandler connHandler;

    /**
     * sets up a SHIP node
     *
     * @param nodeConfig
     *     SHIP node configuration parameters
     * @param connHandler
     *     connection handler to handle all interactions with SHIP peer
     */
    public ShipNodeImpl(
        ShipConfig nodeConfig,
        ConnectionHandler connHandler
    ) {
        this.nodeConfig = nodeConfig;

        try {
            this.keyManagement = new KeyManagement(
                nodeConfig.getCertificateStorage(),
                nodeConfig.getCertificateDistinguishedName(),
                nodeConfig.getId(),
                nodeConfig.getCertificateValidity()
            );

            log.info(
                "Key Management initialized. SKI of this node is {}",
                keyManagement.getOwnSki()
            );
        }
        catch (CertificateStoreException e) {
            log.error("Exception while loading or creating key store: ", e);
            throw new RuntimeException(e);
            // if we don't exit here, there would be an NPE later anyway
            // best to fail-fast
        }

        nodeConfig.getTrustedSkis()
            .forEach(ski -> keyManagement.addTrustedSki(
                ski,
                USER_VERIFIED_TRUST_LEVEL
            ));

        if (nodeConfig.getAutoConnectPolicy() == NONE) {
            this.connHandler = connHandler;
        }
        else {
            this.connHandler = new AutoConnector(
                nodeConfig,
                this,
                connHandler
            );
        }

        // disable TLS client initiated renegotiation as per SHIP specification,
        // server initiated renegotiation is not supported by netty as of version 4.1
        System.setProperty("jdk.tls.rejectClientInitiatedRenegotiation", "true");

        sslContextFactory = new SslContextFactory();

        // Even if we do not start a server to announce via mDNS,
        // we might still want to listen in.
        serviceRegistry = new ServiceRegistry(
            nodeConfig,
            this.connHandler
        );

        if (nodeConfig.getServerEnabled()) {
            this.server = Optional.of(createServer(
                nodeConfig.getServerBindAddresses(),
                nodeConfig.getWssPath(),
                nodeConfig.isKeepAlive()
            ));

            serviceRegistry.initiateTxt(
                getOwnSki()
            );

            if (nodeConfig.getAutoAcceptEnabled()) {
                enableAutoAcceptMode();
            }
        }
        else {
            this.server = Optional.empty();
        }

        networkInterfaceScanner = new NetworkInterfaceScanner(
            serviceRegistry,
            this,
            nodeConfig
        );
    }

    public Set<WebSocketHandler> getAllWebSocketHandlers() {
        return Stream.concat(
            server.stream()
                .map(ShipServer::getHandlers)
                .flatMap(Collection::stream),
            clients.stream()
                .map(ShipClient::getHandler)
        ).collect(Collectors.toSet());
    }

    /**
     * Opens a connection to the given socket. If a connection with the given SHIP
     * node already exists, that {@link ShipConnectionInterface} is returned
     * immediately in a completed Future. The reason for this behavior is that we
     * want to avoid double connections, as they are always messy and unreliable to
     * handle.
     *
     * @param socket
     *     the address to connect to
     * @param path
     *     the WSS path to use
     * @param expectedShipId
     *     the expected SHIP ID of the peer, may be {@code null}
     * @param expectedSki
     *     the expected SKI of the peer, may be {@code null}
     * @return a future holding the established connection
     */
    public CompletableFuture<ShipConnectionInterface> openConnection(
        InetSocketAddress socket,
        String path,
        String expectedShipId,
        String expectedSki
    ) {
        if (expectedSki != null && !keyManagement.trusts(expectedSki)) {
            log.debug("Opening a connection to a device that is not trusted yet.");
        }

        return getExistingConnection(socket, expectedSki)
            .map(connection -> {
                log.info(
                    "Reusing existing connection to {} ({})",
                    expectedShipId,
                    beautify(socket)
                );
                return CompletableFuture.completedFuture(connection.getApiShipConnection());
            })
            .orElseGet(() -> CompletableFuture.supplyAsync(() -> createClient(
                    socket,
                    path,
                    expectedShipId,
                    expectedSki
                ))
                .thenCompose(ShipClient::start)
                .thenApply(ShipClientHandler::getShipConnection)
                .thenCompose(ShipConnection::start));
    }

    private Optional<ShipConnectionImpl> getExistingConnection(
        InetSocketAddress socket,
        String ski
    ) {
        return getAllWebSocketHandlers()
            .stream()
            .filter(Objects::nonNull)
            .filter(handler ->
                Objects.equals(
                    Optional
                        .ofNullable(handler.getShipConnection())
                        .map(ShipConnectionImpl::getRemoteSki)
                        // invalid SKI so we never compare null to null
                        .orElse("invalid"),
                    ski
                ) || Objects.equals(handler.getRemoteSocketAddress(), socket)
            )
            .map(WebSocketHandler::getShipConnection)
            .filter(Objects::nonNull)
            .filter(Predicate.not(ShipConnectionImpl::isClosing))
            .findFirst();
    }

    public ShipClient createClient(
        InetSocketAddress address,
        String path,
        String expectedId,
        String expectedSki
    ) {
        try {
            SslContext clientCtx = sslContextFactory.generateClientSslContext(
                keyManagement.getCert()
            );
            ShipNodeContext nodeCtx = new ShipNodeContext(
                this.keyManagement,
                nodeConfig.getId(),
                expectedId,
                expectedSki
            );
            nodeCtx.setConnHandler(connHandler);
            ShipClient client = new ShipClient(
                clientCtx,
                address,
                path,
                nodeCtx,
                this
            );
            clients.add(client);
            return client;
        }
        catch (SSLException | URISyntaxException e) {
            log.error("Exception while creating a SHIP client: ", e);
        }
        return null;
    }

    public ShipServer createServer(
        Set<InetSocketAddress> bindAddresses,
        String wssPath,
        boolean keepAlive
    ) {
        try {
            SslContext sslCtx = sslContextFactory.generateServerSslContext(
                keyManagement.getCert()
            );
            ShipNodeContext nodeCtx = new ShipNodeContext(
                this.keyManagement,
                nodeConfig.getId()
            );
            nodeCtx.setConnHandler(connHandler);
            return new ShipServer(
                sslCtx,
                bindAddresses,
                wssPath,
                nodeCtx,
                this,
                keepAlive
            );
        }
        catch (InterruptedException e) {
            log.error("Exception while creating a SHIP client: ", e);
            Thread.currentThread().interrupt();
        }
        catch (SSLException e) {
            log.error("Exception while creating a SHIP client: ", e);
        }
        return null;
    }

    /**
     * enables the auto accept mode
     */
    public synchronized void enableAutoAcceptMode() {
        if (autoAcceptTimeout == null) {
            serviceRegistry.setRegisterFlag(true);

            log.info(
                "SHIP node starting auto accept mode, it will last for {} seconds",
                ShipNodeParameters.AUTO_ACCEPT_WINDOW
            );
            autoAccept = true;
            ScheduledExecutorService es
                = Executors.newSingleThreadScheduledExecutor();
            autoAcceptTimeout = es.schedule((Runnable) this::consumeAutoAccept,
                ShipNodeParameters.AUTO_ACCEPT_WINDOW,
                TimeUnit.SECONDS
            );
            es.shutdown();
        }
        else {
            log.warn("SHIP node is already in auto accept mode");
        }
    }

    /**
     * synchronized method to check if auto accept mode is running. Cancels the
     * timeout if it is and sets auto accept to false.
     *
     * @return {@code true} if SHIP node was in auto accept mode, else returns
     * {@code false}
     */
    public synchronized boolean consumeAutoAccept() {
        if (autoAccept) {
            autoAccept = false;
            autoAcceptTimeout.cancel(true);
            autoAcceptTimeout = null;
            serviceRegistry.setRegisterFlag(false);
            return true;
        }
        return false;
    }

    public void stopServer() {
        this.server.ifPresent(ShipServer::stop);
    }

    public void stopAllClients() {
        // clone the list first to avoid ConcurrentModificationException
        List<ShipClient> clients = new ArrayList<>(this.clients);
        clients
            .stream()
            .filter(Objects::nonNull)
            .peek(this::removeClient)
            .forEach(ShipClient::stop);
    }

    public void stopNetworkInterfaceScanner() {
        this.networkInterfaceScanner.close();
    }

    public ServiceRegistry getServiceRegistry() {
        return serviceRegistry;
    }

    public Optional<ShipServer> getServer() {
        return server;
    }

    public boolean removeClient(ShipClient client) {
        removeCurrentRemoteSki(client.getHandler().getPeerSki());
        return clients.remove(client);
    }

    public KeyManagement getKeyManagement() {
        return keyManagement;
    }

    public void setConnHandler(ConnectionHandler connHandler) {
        if (this.connHandler instanceof AutoConnector) {
            ((AutoConnector) this.connHandler).setUserHandler(connHandler);
        }
        else {
            server.ifPresent(server -> server.setConnHandler(connHandler));

            // Create a copy of the clients list to avoid holding the synchronized
            // list lock during iteration
            List<ShipClient> clientsCopy = new ArrayList<>(clients);
            for (ShipClient client : clientsCopy) {
                client.setConnHandler(connHandler);
            }

            serviceRegistry.setConnHandler(connHandler);
        }
    }

    /**
     * @param peerSki the SKI to add
     * @return {@link Set#add(Object)}
     */
    public boolean addCurrentRemoteSki(String peerSki) {
        return currentRemoteSkis.add(peerSki);
    }

    public void removeCurrentRemoteSki(String peerSki) {
        currentRemoteSkis.remove(peerSki);
    }

    public String getOwnSki() {
        return keyManagement.getOwnSki();
    }

    public List<ShipConnectionInfoSnapshot> getConnectionInfos() {
        return Stream.concat(
            this.server.stream()
                .flatMap(s -> s.getHandlers().stream())
                .map(h -> this.createConnectionInfoSnapshot(
                    h,
                    PEER_CONNECTED_TO_SERVER
                )),

            this.clients.stream()
                .map(ShipClient::getHandler)
                .map(h -> this.createConnectionInfoSnapshot(
                    h,
                    CLIENT_CONNECTION_TO_PEER
                ))
        ).filter(Objects::nonNull).collect(Collectors.toList());
    }

    private ShipConnectionInfoSnapshot createConnectionInfoSnapshot(
        WebSocketHandler handler,
        ConnectionTypeEnum connectionType
    ) {
        if (!handler.isChannelInitialized()) {
            return null;
        }

        boolean isFullyEstablished = handler.getShipConnection() != null
            && handler.getShipConnection().getCde() != null;

        String ski;
        try {
            ski = handler.getPeerSki();
        }
        catch (ShipAuthenticationException e) {
            // This exception here means that the SKI is not available yet - most likely the tls handshake is not finished yet.
            return null;
        }

        return new ShipConnectionInfoSnapshot(
            connectionType,
            ski,
            handler.getRemoteSocketAddress(),
            handler.getTrustLevel(),
            isFullyEstablished,
            handler.getConnectionStartDate()
        );
    }

    public void trust(String ski) {
        if (KeyManagement.isValidSki(ski)) {
            getKeyManagement().addTrustedSki(ski, USER_VERIFIED_TRUST_LEVEL);

            getAllWebSocketHandlers()
                .stream()
                .filter(handler -> Objects.equals(handler.getPeerSki(), ski))
                .map(WebSocketHandler::getShipConnection)
                .filter(Objects::nonNull)
                .forEach(ShipConnectionImpl::trustCommPartner);
        }
    }

    public boolean distrust(String ski) {
        boolean wasPresent = getKeyManagement().removeTrustedSki(ski);
        if (wasPresent) {
            getAllWebSocketHandlers()
                .stream()
                .filter(handler -> Objects.equals(handler.getPeerSki(), ski))
                .map(WebSocketHandler::getShipConnection)
                .filter(Objects::nonNull)
                .forEach(ShipConnectionImpl::prepareCDEShutdown);
        }
        return wasPresent;
    }

    @Override
    public void close() {
        if (this.connHandler instanceof AutoConnector) {
            ((AutoConnector) this.connHandler).close();
        }
        stopNetworkInterfaceScanner();
        stopServer();
        stopAllClients();
        getServiceRegistry().close();
    }
}
