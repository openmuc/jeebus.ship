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

import org.openmuc.jeebus.ship.api.ShipConnectionInterface;
import org.openmuc.jeebus.ship.api.ShipService;
import org.openmuc.jeebus.ship.message.connectionclose.ConnectionCloseReasonType;
import org.openmuc.jeebus.ship.shipconnection.ShipConnectionImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.openmuc.jeebus.ship.util.ShipUtilities.beautify;

public class ShipPeer {
    private static final Logger LOG = LoggerFactory.getLogger(
        MethodHandles.lookup().lookupClass()
    );

    private final String ski;
    private final Set<ShipService> services = ConcurrentHashMap.newKeySet();
    private final AtomicReference<ShipConnectionImpl> activeConnection
        = new AtomicReference<>();
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicInteger failedConnectionAttempts = new AtomicInteger(0);
    private final AtomicReference<ScheduledFuture<?>> reconnectSchedule
        = new AtomicReference<>();

    public ShipPeer(String ski) {
        this.ski = ski;
    }

    public ShipPeer addService(ShipService service) {
        services.add(service);
        return this;
    }

    public void removeService(ShipService service) {
        services.remove(service);
    }

    /**
     * Registers a connection as the active one for this peer. If another connection
     * is already active, the connection that already reached the connection data
     * exchange wins. Otherwise, the new connection is accepted once it is fully
     * established.
     *
     * @param newConnection
     *     the connection to register
     */
    public void setActiveConnection(ShipConnectionImpl newConnection) {
        String newSocket = beautify(newConnection.getRemoteAddress());
        if (newConnection.isClosing()) {
            LOG.info(
                "Ignoring {} connection {} to {} as it is closing.",
                newConnection.getRole(),
                newSocket,
                ski
            );
            return;
        }

        ShipConnectionImpl replaced;
        synchronized (this) {
            ShipConnectionImpl current = activeConnection.get();
            boolean currentUsable = current != null && !current.isClosing();
            if (currentUsable && newConnection.getCde() == null) {
                replaced = current;
            }
            else {
                replaced = null;
                accept(newConnection);
            }
        }

        if (replaced == null) {
            LOG.info(
                "{} connection {} accepted for {}",
                newConnection.getRole(),
                newSocket,
                ski
            );
        }
        else {
            LOG.warn(
                "Multiple active connections to {} detected:\n\t{}\n\t{}",
                ski,
                beautify(replaced.getRemoteAddress()),
                newSocket
            );

            if (!newConnection.getConnectionFuture().isDone()) {
                newConnection
                    .getConnectionFuture()
                    .handle((connection, throwable) -> {
                        if (throwable == null
                            && connection instanceof ShipConnectionImpl
                        ) {
                            setActiveConnection((ShipConnectionImpl) connection);
                        }
                        return Function.identity();
                    });
            }
        }
    }

    private void accept(ShipConnectionImpl newConnection) {
        activeConnection.set(newConnection);
        connecting.set(false);
        failedConnectionAttempts.set(0);
    }

    public boolean isConnected() {
        ShipConnectionImpl connection = activeConnection.get();
        return connection != null && !connection.isClosing();
    }

    public void closeConnection() {
        ShipConnectionImpl connection = activeConnection.getAndSet(null);
        if (connection != null && !connection.isClosing()) {
            connection.initiateConnectionClose(
                100,
                ConnectionCloseReasonType.REMOVED_CONNECTION
            );
        }
    }

    /**
     * Drops the given connection if it still is the active one. Used when a
     * connection is torn down, so that a connection which replaced it in the
     * meantime is not dropped as well.
     *
     * @param connection
     *     the connection that was torn down
     */
    public void clearActiveConnection(ShipConnectionInterface connection) {
        ShipConnectionImpl current = activeConnection.get();
        if (current == connection) {
            activeConnection.compareAndSet(current, null);
        }
    }

    /**
     * @return a snapshot of all known socket addresses, IPv4 addresses first
     */
    public List<InetSocketAddress> getOrderedSockets() {
        return this.services.stream()
            .map(ShipService::getSocketAddresses)
            .flatMap(Collection::stream)
            .distinct()
            // Try Inet4Addresses first
            .sorted((left, right) -> Boolean.compare(
                right.getAddress() instanceof Inet4Address,
                left.getAddress() instanceof Inet4Address
            ))
            .collect(Collectors.toList());
    }

    public boolean isConnecting() {
        return connecting.get();
    }

    /**
     * @return {@code true} if this call started the connection attempt, i.e. no
     * other attempt was running
     */
    public boolean tryStartConnecting() {
        return connecting.compareAndSet(false, true);
    }

    public void stopConnecting() {
        connecting.set(false);
    }

    /**
     * @return {@code true} if this peer is neither connected nor connecting and has
     * no known service left, i.e. it can be forgotten
     */
    public boolean isObsolete() {
        return services.isEmpty() && !isConnected() && !isConnecting();
    }

    public String getSki() {
        return ski;
    }

    public String getPath() {
        // noinspection OptionalGetWithoutIsPresent: cannot be null
        return services
            .stream()
            .findFirst()
            .map(ShipService::getPath)
            .get();
    }

    public String getId() {
        return services.stream()
            .findFirst()
            .map(ShipService::getShipId)
            .orElse(null);
    }

    public void increaseFailedConnectionAttempts() {
        failedConnectionAttempts.incrementAndGet();
    }

    public int getFailedConnectionAttempts() {
        return failedConnectionAttempts.get();
    }

    public void setReconnectSchedule(ScheduledFuture<?> schedule) {
        ScheduledFuture<?> previous = reconnectSchedule.getAndSet(schedule);
        if (previous != null && previous != schedule) {
            // If it's already connecting, cancelling the schedule could lead to
            // corrupted states.
            previous.cancel(false);
        }
    }

    public void cancelReconnect() {
        setReconnectSchedule(null);
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        ShipPeer shipPeer = (ShipPeer) o;
        return getSki().equals(shipPeer.getSki());
    }

    @Override
    public int hashCode() {
        return getSki().hashCode();
    }

}
