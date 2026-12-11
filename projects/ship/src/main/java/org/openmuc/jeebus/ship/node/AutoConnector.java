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

import org.openmuc.jeebus.ship.api.*;
import org.openmuc.jeebus.ship.api.ShipConfig;
import org.openmuc.jeebus.ship.shipconnection.ShipConnectionImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.openmuc.jeebus.ship.api.AutoConnectPolicy.ALL;
import static org.openmuc.jeebus.ship.api.AutoConnectPolicy.TRUSTED;
import static org.openmuc.jeebus.ship.node.ReconnectBackoff.delay;
import static org.openmuc.jeebus.ship.util.ShipUtilities.beautify;

/**
 * Establishes and re-establishes connections to discovered SHIP peers on its own.
 * <p>
 * All callbacks of this class may be invoked from arbitrary threads: the mDNS
 * listener, the Netty event loop and the internal scheduler. The peer state is
 * therefore kept in {@link ShipPeer}, which is safe for concurrent use, and every
 * state transition that must not happen twice is guarded by an atomic operation.
 */
public class AutoConnector
    implements ConnectionHandler, AutoCloseable, TrustListener {

    private static final Logger LOG = LoggerFactory.getLogger(MethodHandles
        .lookup()
        .lookupClass());

    private final Map<String, ShipPeer> knownPeers = new ConcurrentHashMap<>();
    private final KeyManagement trustStore;
    private final ShipNodeImpl node;

    private final ScheduledExecutorService connectionExecutor
        = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ship-auto-connector");
        thread.setDaemon(true);
        return thread;
    });
    private final ShipConfig config;

    private volatile ConnectionHandler userHandler;

    public AutoConnector(
        ShipConfig config,
        ShipNodeImpl node,
        ConnectionHandler userHandler
    ) {
        this.config = config;
        this.trustStore = node.getKeyManagement();
        trustStore.setTrustListener(this);
        this.node = node;
        this.userHandler = userHandler;
    }

    @Override
    public void onMessageReceived(
        byte[] fullMsg,
        byte[] payload,
        ShipConnectionInterface shipConn
    ) {
        if (userHandler != null) {
            userHandler.onMessageReceived(fullMsg, payload, shipConn);
        }
    }

    @Override
    public void serviceAdded(ShipService service) {
        String peerSki = service.getSki();
        LOG.info(
            "Peer SKI from mDNS: {}; trusted: {}",
            peerSki,
            trustStore.trusts(peerSki)
        );
        if (userHandler != null) {
            userHandler.serviceAdded(service);
        }


        ShipPeer peer = knownPeers
            .computeIfAbsent(peerSki, ShipPeer::new)
            .addService(service);

        if (shouldConnectTo(peer)) {
            scheduleReconnect(peerSki, config.getReconnectInitialDelay());
        }
    }

    private void scheduleReconnect(String ski, Duration initialDelay) {
        ShipPeer peer = knownPeers.get(ski);
        if (peer == null) {
            return;
        }

        Duration reconnectDelay = delay(
            peer.getFailedConnectionAttempts(),
            initialDelay,
            config.getReconnectMaxDelay(),
            config.getReconnectBackoffFactor(),
            ShipNodeParameters.RECONNECT_JITTER,
            ThreadLocalRandom.current()
        );
        try {
            peer.setReconnectSchedule(connectionExecutor.schedule(
                () -> connect(ski),
                reconnectDelay.toMillis(),
                MILLISECONDS
            ));
        }
        catch (RejectedExecutionException e) {
            // The connector is shutting down, so there is nothing left to do.
            LOG.debug("Not scheduling a connection to {} because we are shutting down.", ski);
            return;
        }
        LOG.info(
            "Scheduled connection attempt number {} to {} in {}",
            peer.getFailedConnectionAttempts(),
            ski,
            reconnectDelay
        );
    }

    private void connect(String peerSki) {
        ShipPeer peer = knownPeers.get(peerSki);
        if (!shouldConnectTo(peer) || !peer.tryStartConnecting()) {
            LOG.info(
                "Not (re)connecting to {} because {}.",
                peerSki,
                getRefusalReason(peer)
            );
        }
        else {
            try {
                connectToFirstAvailable(
                    peer.getOrderedSockets(),
                    peer.getPath(),
                    peer.getId(),
                    peerSki
                ).whenComplete((connection, error) -> handleFinalFuture(
                    connection,
                    error,
                    peerSki
                ));
            }
            catch (RuntimeException e) {
                // The peer may advertise broken TXT records, e.g. a missing SHIP ID.
                // Without this the peer would stay in the connecting state forever.
                LOG.warn("Could not start a connection attempt to {}.", peerSki, e);
                scheduleReconnect(peerSki, config.getReconnectInitialDelay());
            }
        }
    }

    private String getRefusalReason(ShipPeer peer) {
        if (peer == null) {
            return "we do not know any mDNS Service for that SKI";
        }
        else {
            if (peer.isConnected()) {
                return "we are already connected to them";
            }
            if (peer.isConnecting()) {
                return "there already is an ongoing connection attempt";
            }
            if (!trustStore.trusts(peer.getSki())) {
                return "we do not trust them";
            }
        }
        return "the auto connect policy does not allow it";
    }

    private boolean shouldConnectTo(ShipPeer peer) {
        return peer == null
            || !peer.isConnected()
            && !peer.isConnecting()
            && (config.getAutoConnectPolicy() == ALL
            || config.getAutoConnectPolicy() == TRUSTED
            && trustStore.trusts(peer.getSki()));
    }

    /**
     * Tries the given sockets in order and returns the first connection that could
     * be established. If all attempts fail, the future completes exceptionally with
     * the error of the last attempt.
     *
     * @param sockets
     *     the sockets to try, in order
     * @param path
     *     the WSS path to use
     * @param expectedShipId
     *     the expected SHIP ID of the peer, may be {@code null}
     * @param expectedSki
     *     the expected SKI of the peer
     * @return a future holding the established connection
     */
    private CompletableFuture<ShipConnectionInterface> connectToFirstAvailable(
        List<InetSocketAddress> sockets,
        String path,
        String expectedShipId,
        String expectedSki
    ) {
        CompletableFuture<ShipConnectionInterface> attempt
            = CompletableFuture.failedFuture(new IllegalArgumentException(
            "There were no (more) sockets for "+expectedSki));

        for (InetSocketAddress socket : sockets) {
            attempt = attempt
                .handle((connection, throwable) -> connection != null ?
                    CompletableFuture.completedFuture(connection) :
                    tryConnect(socket, path, expectedShipId, expectedSki))
                .thenCompose(Function.identity());
        }
        return attempt;
    }

    private CompletableFuture<ShipConnectionInterface> tryConnect(
        InetSocketAddress socket,
        String path,
        String expectedShipId,
        String expectedSki
    ) {
        return node
            .openConnection(socket, path, expectedShipId, expectedSki)
            .whenComplete((connection, throwable) -> {
                if (throwable != null) {
                    LOG.debug(
                        "Could not connect to {} on {}:",
                        expectedSki,
                        beautify(socket),
                        throwable
                    );
                }
            });
    }

    private void handleFinalFuture(
        ShipConnectionInterface connection,
        Throwable error,
        String ski
    ) {
        ShipPeer peer = knownPeers.get(ski);
        if (peer != null) {
            if (error == null && connection instanceof ShipConnectionImpl) {
                peer.setActiveConnection((ShipConnectionImpl) connection);
            }
            if (!peer.isConnected()) {

                peer.stopConnecting();
                peer.increaseFailedConnectionAttempts();

                if (error != null) {
                    LOG.warn(
                        "None of the sockets to {} yielded a successful connection: {}",
                        ski,
                        error.getMessage() != null ?
                            error.getMessage() :
                            error.getClass().getName()
                    );
                }
                if (peer.isObsolete()) {
                    this.knownPeers.remove(ski, peer);
                }
                else {
                    this.scheduleReconnect(
                        ski,
                        this.config.getReconnectInitialDelay()
                    );
                }
            }
        }
    }

    @Override
    public void serviceRemoved(ShipService service) {
        try {
            knownPeers.computeIfPresent(
                service.getSki(), (key, peer) -> {
                    peer.removeService(service);
                    if (peer.isObsolete()) {
                        peer.cancelReconnect();
                        return null;
                    }
                    return peer;
                }
            );
        }
        catch (IllegalStateException e) {
            // ShipService hashes over its TXT records, so a broken service cannot
            // even be looked up. There is nothing to clean up in that case.
            LOG.warn(
                "Could not remove mDNS service {}: {}",
                service.getInstance(),
                e.getMessage()
            );
        }

        if (userHandler != null) {
            userHandler.serviceRemoved(service);
        }
    }

    @Override
    public void onDisconnect(
        DisconnectReason reason,
        ShipConnectionInterface shipConn
    ) {
        if (shipConn != null) {

            String ski = shipConn.getRemoteSki();

            if (ski != null) {
                ShipPeer peer = knownPeers.get(ski);
                if (peer != null) {
                    peer.clearActiveConnection(shipConn);
                    if (peer.isObsolete()) {
                        knownPeers.remove(ski, peer);
                    }
                    else {
                        scheduleReconnectAfterDisconnect(reason, ski);
                    }
                }
            }
        }

        if (userHandler != null) {
            userHandler.onDisconnect(reason, shipConn);
        }
    }

    private void scheduleReconnectAfterDisconnect(
        DisconnectReason reason,
        String ski
    ) {
        switch (reason) {
            // In all of these cases we don't want to reconnect right away
            case REGULAR_END:
            case REMOTE_CLOSED:
                // Double connection handling may lead to no surviving connection
            case DOUBLE_CONNECTION:
                scheduleReconnect(ski, config.getReconnectDelayAfterRegularClose());
                break;
            case ERROR:
                scheduleReconnect(ski, config.getReconnectInitialDelay());
                break;
        }
    }

    @Override
    public void onConnect(ShipConnectionInterface newConnection) {
        handleNewConnection(newConnection);

        if (userHandler != null) {
            userHandler.onConnect(newConnection);
        }
    }

    private void handleNewConnection(ShipConnectionInterface newConnection) {
        String peerSki = newConnection.getRemoteSki();

        if (peerSki != null && newConnection instanceof ShipConnectionImpl) {
            knownPeers
                .computeIfAbsent(peerSki, ShipPeer::new)
                .setActiveConnection((ShipConnectionImpl) newConnection);
        }
    }

    @Override
    public void clientConnected(ShipConnectionInterface connection) {
        handleNewConnection(connection);

        if (userHandler != null) {
            userHandler.clientConnected(connection);
        }
    }

    @Override
    public void trustAdded(String ski) {
        scheduleReconnect(ski, config.getReconnectInitialDelay());
    }

    @Override
    public void trustRemoved(String ski) {
        ShipPeer peer = knownPeers.get(ski);
        if (peer != null) {
            peer.cancelReconnect();
            peer.closeConnection();
            peer.stopConnecting();
        }
    }

    public void setUserHandler(ConnectionHandler userHandler) {
        this.userHandler = userHandler;
    }

    @Override
    public void close() {
        knownPeers.values().forEach(ShipPeer::cancelReconnect);
        knownPeers.clear();
        trustStore.setTrustListener(null);
        connectionExecutor.shutdownNow();
    }
}
