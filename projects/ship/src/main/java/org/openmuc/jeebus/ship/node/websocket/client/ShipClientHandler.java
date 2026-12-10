/********************************************************************************
 * Copyright (c) 2026 Fraunhofer ISE
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0
 ********************************************************************************/

package org.openmuc.jeebus.ship.node.websocket.client;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.util.ReferenceCountUtil;
import org.openmuc.jeebus.ship.node.ShipNodeContext;
import org.openmuc.jeebus.ship.node.ShipNodeImpl;
import org.openmuc.jeebus.ship.node.websocket.WebSocketHandler;
import org.openmuc.jeebus.ship.shipconnection.ShipConnectionImpl;

import java.net.InetSocketAddress;

import static org.openmuc.jeebus.ship.shipconnection.ShipConnectionImpl.Role.CLIENT;
import static org.openmuc.jeebus.ship.util.ShipUtilities.beautify;

public class ShipClientHandler extends WebSocketHandler {

    private final WebSocketClientHandshaker handshaker;
    private final StopClientListener stopListener;
    private final InetSocketAddress remoteSocket;
    private ChannelPromise handshakeFuture;

    public ShipClientHandler(
        WebSocketClientHandshaker handshaker,
        ShipNodeContext nodeContext,
        ShipNodeImpl node,
        StopClientListener stopListener,
        InetSocketAddress remoteSocket
    ) {
        super(nodeContext, node);
        this.handshaker = handshaker;
        this.stopListener = stopListener;
        this.remoteSocket = remoteSocket;
    }

    public ChannelFuture handshakeFuture() {
        return handshakeFuture;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        handshakeFuture = ctx.newPromise();
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        handshaker.handshake(ctx.channel());

        String localSocket = beautify(ctx.channel().localAddress());
        log.info("client opened on local socket {}", localSocket);
        nodeContext.setLogPrefix("SHIP client");

        this.channel = ctx.channel();
    }

    @Override
    public synchronized void channelRead0(ChannelHandlerContext ctx, Object msg) {
        Channel channel = ctx.channel();

        if (isClosed()) {
            ReferenceCountUtil.release(msg);
            return;
        }

        if (!handshaker.isHandshakeComplete()) {
            try {
                handshaker.finishHandshake(channel, (FullHttpResponse) msg);

                String peerSki = getPeerSki();

                if (!areWeClosingDoubleConnection(peerSki)) {

                    log.info(
                        "{} ({}) connected to remote server ({})",
                        nodeContext.getLogPrefix(),
                        beautify(channel.localAddress()),
                        beautify(channel.remoteAddress())
                    );
                    nodeContext.setLogPrefix(nodeContext.getLogPrefix()
                        +" to "+beautify(channel.remoteAddress())
                    );
                    handshakeFuture.setSuccess();

                    int trustLevel = getTrustLevel();

                    log.info(
                        "Trust level of device with SKI {} is {}.",
                        peerSki,
                        trustLevel
                    );

                    this.connection = new ShipConnectionImpl(
                        CLIENT,
                        trustLevel,
                        nodeContext,
                        this
                    );

                    getWssHandshakeFuture().complete(super.getShipConnection());
                }
            }
            catch (WebSocketHandshakeException e) {
                log.error("{} failed to connect", nodeContext.getLogPrefix());
                handshakeFuture.setFailure(e);
                close();
            }
        }

        if (msg instanceof WebSocketFrame) {
            WebSocketFrame frame = (WebSocketFrame) msg;
            if (isPingPongFrame(frame)) {
                handlePingPongFrame(frame);
            }
            else if (frame instanceof CloseWebSocketFrame) {
                handleCloseFrame((CloseWebSocketFrame) frame);
            }
            else {
                byte[] bytes = handleWebSocketFrame(frame);

                if (bytes == null) {
                    log.warn(
                        "{} received empty/invalid Message. Closing connection.",
                        nodeContext.getLogPrefix()
                    );
                    close();
                }
                else {
                    messageBuffer.writeBytes(bytes);

                    if (frame.isFinalFragment()) {
                        bytes = messageBuffer.toByteArray();
                        messageBuffer.reset();

                        super.getShipConnection().onMessage(bytes);
                    }
                }
            }
        }
    }

    @Override
    public InetSocketAddress getRemoteSocketAddress() {
        return super.getRemoteSocketAddress() != null ?
            super.getRemoteSocketAddress() :
            this.remoteSocket;
    }

    @Override
    protected void onClosed() {
        stopListener.stop();
    }

    @Override
    protected void cancelFutures(Throwable exception) {
        if (!handshakeFuture.isDone()) {
            handshakeFuture.setFailure(exception);
        }
        super.cancelFutures(exception);
    }
}
