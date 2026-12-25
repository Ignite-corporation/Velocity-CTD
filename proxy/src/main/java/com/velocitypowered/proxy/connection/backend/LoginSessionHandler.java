/*
 * Copyright (C) 2018-2023 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.connection.backend;

import com.velocitypowered.api.event.player.CookieRequestEvent;
import com.velocitypowered.api.event.player.ServerLoginPluginMessageEvent;
import com.velocitypowered.api.event.player.configuration.PlayerEnteredConfigurationEvent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.player.ClientWorldSwitches;
import com.velocitypowered.api.proxy.server.PlayerInfoForwarding;
import com.velocitypowered.proxy.VelocityServer;
import com.velocitypowered.proxy.config.VelocityConfiguration;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.connection.PlayerDataForwarding;
import com.velocitypowered.proxy.connection.client.ClientPlaySessionHandler;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults.Impl;
import com.velocitypowered.proxy.network.Connections;
import com.velocitypowered.proxy.network.netty.VelocityReadTimeoutHandler;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.packet.ClientboundApplyOptionsPacket;
import com.velocitypowered.proxy.protocol.packet.ClientboundCookieRequestPacket;
import com.velocitypowered.proxy.protocol.packet.ClientboundStoreCookiePacket;
import com.velocitypowered.proxy.protocol.packet.ConnectionOptions;
import com.velocitypowered.proxy.protocol.packet.DisconnectPacket;
import com.velocitypowered.proxy.protocol.packet.EncryptionRequestPacket;
import com.velocitypowered.proxy.protocol.packet.LoginAcknowledgedPacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.LoginPluginResponsePacket;
import com.velocitypowered.proxy.protocol.packet.ServerLoginSuccessPacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundOptionsAppliedPacket;
import com.velocitypowered.proxy.protocol.packet.SetCompressionPacket;
import com.velocitypowered.proxy.server.VelocityRegisteredServer;
import com.velocitypowered.proxy.util.except.QuietRuntimeException;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Handles a player trying to log into the proxy.
 */
public class LoginSessionHandler implements MinecraftSessionHandler {

  private static final Logger LOGGER = LogManager.getLogger(LoginSessionHandler.class);

  /**
   * Login-phase channel the backend companion plugin uses to ask for the client's entity ID, so a
   * world-preserving switch can reuse it. See {@code keep-client-world-on-switch}.
   */
  private static final String SEAMLESS_CHANNEL = "velocityctd:seamless";

  /**
   * Payload format version, so the plugin can refuse a proxy it does not understand.
   */
  private static final byte SEAMLESS_FORMAT_VERSION = 1;

  private static final Component MODERN_IP_FORWARDING_FAILURE =
      Component.translatable("velocity.error.modern-forwarding-failed");

  private final VelocityServer server;
  private final VelocityServerConnection serverConn;
  private final CompletableFuture<Impl> resultFuture;
  private boolean informationForwarded;
  private int pendingCompressionThreshold = -1; // 26.4+

  LoginSessionHandler(VelocityServer server, VelocityServerConnection serverConn,
      CompletableFuture<Impl> resultFuture) {
    this.server = server;
    this.serverConn = serverConn;
    this.resultFuture = resultFuture;
  }

  @Override
  public boolean handle(EncryptionRequestPacket packet) {
    throw new IllegalStateException("Backend server is online-mode!");
  }

  @Override
  public boolean handle(LoginPluginMessagePacket packet) {
    MinecraftConnection mc = serverConn.ensureConnected();
    VelocityConfiguration configuration = server.getConfiguration();

    PlayerInfoForwarding forwardingMode = serverConn.getServer().getPlayerInfoForwardingMode();

    if (forwardingMode == PlayerInfoForwarding.MODERN
        && packet.getChannel().equals(PlayerDataForwarding.CHANNEL)) {

      int requestedForwardingVersion = PlayerDataForwarding.MODERN_DEFAULT;
      // Check version
      if (packet.content().readableBytes() == 1) {
        requestedForwardingVersion = packet.content().readByte();
      }
      ConnectedPlayer player = serverConn.getPlayer();
      ByteBuf forwardingData = PlayerDataForwarding.createForwardingData(
          configuration.getForwardingSecret(),
          serverConn.getPlayerRemoteAddressAsString(),
          player.getProtocolVersion(),
          player.getGameProfile(),
          player.getIdentifiedKey(),
          requestedForwardingVersion);

      LoginPluginResponsePacket response = new LoginPluginResponsePacket(
              packet.getId(), true, forwardingData);
      mc.write(response);
      informationForwarded = true;
    } else if (packet.getChannel().equals(SEAMLESS_CHANNEL)) {
      mc.write(new LoginPluginResponsePacket(packet.getId(), true, seamlessHandshake()));
    } else {
      // Don't understand, fire event if we have subscribers
      if (!this.server.getEventManager().hasSubscribers(ServerLoginPluginMessageEvent.class)) {
        mc.write(new LoginPluginResponsePacket(packet.getId(), false, Unpooled.EMPTY_BUFFER));
        return true;
      }

      final byte[] contents = ByteBufUtil.getBytes(packet.content());
      final MinecraftChannelIdentifier identifier = MinecraftChannelIdentifier
          .from(packet.getChannel());
      this.server.getEventManager().fire(new ServerLoginPluginMessageEvent(serverConn, identifier,
              contents, packet.getId()))
          .thenAcceptAsync(event -> {
            if (event.getResult().isAllowed()) {
              mc.write(new LoginPluginResponsePacket(packet.getId(), true, Unpooled
                  .wrappedBuffer(event.getResult().getResponse())));
            } else {
              mc.write(new LoginPluginResponsePacket(packet.getId(), false, Unpooled.EMPTY_BUFFER));
            }
          }, mc.eventLoop());
    }
    return true;
  }

  @Override
  public boolean handle(DisconnectPacket packet) {
    resultFuture.complete(ConnectionRequestResults.forDisconnect(packet, serverConn.getServer()));
    serverConn.disconnect();
    return true;
  }

  @Override
  public boolean handle(SetCompressionPacket packet) {
    MinecraftConnection smc = serverConn.ensureConnected();
    if (smc.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_26_4)) {
      // Only announces the threshold; LoginSuccess says whether to switch it on.
      pendingCompressionThreshold = packet.getThreshold();
    } else {
      smc.setCompressionThreshold(packet.getThreshold());
    }
    return true;
  }

  @Override
  public boolean handle(ClientboundApplyOptionsPacket packet) {
    if (ConnectionOptions.isEncryption(packet.getOptions())) {
      throw new IllegalStateException("Backend server is online-mode!");
    }

    MinecraftConnection smc = serverConn.ensureConnected();
    smc.write(ServerboundOptionsAppliedPacket.INSTANCE);
    if (ConnectionOptions.isCompression(packet.getOptions())) {
      if (pendingCompressionThreshold < 0) {
        throw new QuietRuntimeException("Backend server asked for compression in ApplyOptions"
            + " without sending a compression threshold first");
      }
      smc.setCompressionThreshold(pendingCompressionThreshold);
    }
    return true;
  }

  @Override
  public boolean handle(ServerLoginSuccessPacket packet) {
    PlayerInfoForwarding forwardingMode = serverConn.getServer().getPlayerInfoForwardingMode();

    if (forwardingMode == PlayerInfoForwarding.MODERN && !informationForwarded) {
      resultFuture.complete(ConnectionRequestResults.forDisconnect(MODERN_IP_FORWARDING_FAILURE, serverConn.getServer()));
      serverConn.disconnect();
      return true;
    }

    // The player has been logged on to the backend server, but we're not done yet. There could be
    // other problems that could arise before we get a JoinGame packet from the server.

    // Move into the PLAY phase.
    MinecraftConnection smc = serverConn.ensureConnected();

    // The backend has logged in, which is all the short login-timeout bounds. Configuration can
    // leave the backend silent for longer while the player catches up (known packs, a resource
    // pack hold), so the regular read-timeout applies from here on (issue GemstoneGG#938).
    if (smc.getChannel().pipeline().context(Connections.READ_TIMEOUT) != null) {
      smc.getChannel().pipeline().replace(Connections.READ_TIMEOUT, Connections.READ_TIMEOUT,
          new VelocityReadTimeoutHandler(server.getConfiguration().getReadTimeout(),
              TimeUnit.MILLISECONDS));
    }
    if (smc.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_1_20_2)) {
      smc.setActiveSessionHandler(StateRegistry.PLAY, new TransitionSessionHandler(server, serverConn, resultFuture));
    } else {
      smc.write(new LoginAcknowledgedPacket());
      if (smc.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_26_4)
          && ConnectionOptions.isCompression(packet.getOptions())) {
        if (pendingCompressionThreshold < 0) {
          throw new QuietRuntimeException("Backend server asked for compression in LoginSuccess"
              + " without sending a compression threshold first");
        }
        // LoginAcknowledged has been encoded uncompressed above (we are on the event loop); the
        // server only replies once it has received it, so both directions switch over here.
        smc.setCompressionThreshold(pendingCompressionThreshold);
      }
      smc.setActiveSessionHandler(StateRegistry.CONFIG, new ConfigSessionHandler(server, serverConn, resultFuture));
      ConnectedPlayer player = serverConn.getPlayer();
      if (player.getClientSettingsPacket() != null) {
        smc.write(player.getClientSettingsPacket());
      }
      if (player.getConnection().getActiveSessionHandler() instanceof ClientPlaySessionHandler clientPlaySessionHandler) {
        // With "remove-reconfig" the client is left in play for the whole switch: this is the one
        // place that would otherwise push it back into configuration, and the "Reconfiguring..."
        // screen it shows. The backend still runs its own configuration phase; ConfigSessionHandler
        // answers it on the client's behalf. Only when the client already holds the registries and
        // tags this server sends, though, since it would decode this server with the ones it has.
        if (!server.getConfiguration().isRemoveReconfig()
            || !clientHoldsRegistriesOf(player, serverConn.getServer())) {
          smc.setAutoReading(false);
          clientPlaySessionHandler.doSwitch().thenRunAsync(() -> smc.setAutoReading(true), smc.eventLoop());
        }
      } else {
        // Initial login - the player is already in configuration state.
        server.getEventManager().fireAndForget(new PlayerEnteredConfigurationEvent(player, serverConn));
      }
    }

    return true;
  }

  @Override
  public boolean handle(ClientboundStoreCookiePacket packet) {
    throw new IllegalStateException("Can only store cookie in CONFIGURATION or PLAY protocol");
  }

  @Override
  public boolean handle(ClientboundCookieRequestPacket packet) {
    server.getEventManager().fire(new CookieRequestEvent(serverConn.getPlayer(), packet.getKey()))
        .thenAcceptAsync(event -> {
          if (event.getResult().isAllowed()) {
            final Key resultedKey = event.getResult().getKey() == null
                ? event.getOriginalKey() : event.getResult().getKey();

            serverConn.getPlayer().getConnection().write(new ClientboundCookieRequestPacket(resultedKey));
          }
        }, serverConn.ensureConnected().eventLoop());

    return true;
  }

  @Override
  public void exception(Throwable throwable) {
    resultFuture.completeExceptionally(throwable);
  }

  @Override
  public void disconnected() {
    PlayerInfoForwarding forwardingMode = serverConn.getServer().getPlayerInfoForwardingMode();

    if (forwardingMode == PlayerInfoForwarding.LEGACY) {
      resultFuture.completeExceptionally(new QuietRuntimeException("""
              The connection to the remote server was unexpectedly closed.
              This is usually because the remote server does not have \
              BungeeCord IP forwarding correctly enabled.
              See https://docs.papermc.io/velocity/player-information-forwarding for instructions \
              on how to configure player info forwarding correctly."""));
    } else {
      resultFuture.completeExceptionally(
          new QuietRuntimeException("The connection to the remote server was unexpectedly closed.")
      );
    }
  }

  /**
   * Returns whether the client already holds exactly the registries and tags {@code target} sent
   * the last time the proxy saw it configure a client of this version. A server not seen yet since
   * the proxy started does not count; switching there through the configuration state is what
   * records it.
   *
   * @param player the switching player
   * @param target the destination
   * @return {@code true} if the client can stay in play for this switch
   */
  static boolean clientHoldsRegistriesOf(ConnectedPlayer player, VelocityRegisteredServer target) {
    final String held = player.getClientRegistryFingerprint();
    return held != null && held.equals(target.getRegistryFingerprint(player.getProtocolVersion()));
  }

  /**
   * Tells the backend companion plugin which entity ID this player's client already holds, so
   * the backend can reuse it instead of issuing a fresh one.
   *
   * <p>The backend cannot work this out for itself -- the ID was assigned by whichever server the
   * player joined first -- and it has to know before it builds the join game packet, which is why
   * this rides the login phase rather than an ordinary plugin message.</p>
   *
   * <p>The ID is the player's for the whole session, allocated out of a range no backend issues
   * from, and is asked for on the first join too. A backend that gave out one of its own would
   * sooner or later hand a player an ID it had already given to a hologram or a dropped item, and
   * a server refuses to add an entity whose ID is taken -- the player would not enter the world.</p>
   *
   * <p>A zero entity ID means "join the player normally": the feature is off. The backend treats
   * that as no instruction, and the proxy's own check then falls back to a normal switch.</p>
   *
   * @return the response payload: a format byte followed by the entity ID
   */
  private ByteBuf seamlessHandshake() {
    final ConnectedPlayer player = serverConn.getPlayer();
    // Only servers that share a map with another have any use for it: those are the only switches
    // that keep the client's world. Everywhere else the backend issues its own ID as it always did,
    // which keeps this out of the way of servers that gain nothing from it.
    final int entityId = server.getConfiguration().isKeepClientWorldOnSwitch()
        && server.getConfiguration().getSharedMapGroups()
            .isGrouped(serverConn.getServerInfo().getName())
        ? ClientWorldSwitches.networkEntityId(player.getUniqueId())
        : 0;

    if (entityId > 0) {
      // One line per switch is noise once this works; it is here for when it stops working.
      LOGGER.debug("Asking {} to join {} as entity {}", serverConn.getServerInfo().getName(),
          player.getUsername(), entityId);
    }

    final ByteBuf response = Unpooled.buffer(5);
    response.writeByte(SEAMLESS_FORMAT_VERSION);
    ProtocolUtils.writeVarInt(response, entityId);
    return response;
  }
}
