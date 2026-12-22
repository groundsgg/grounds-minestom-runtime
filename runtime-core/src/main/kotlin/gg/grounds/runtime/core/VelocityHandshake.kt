package gg.grounds.runtime.core

import net.minestom.server.MinecraftServer
import net.minestom.server.listener.preplay.HandshakeListener
import net.minestom.server.network.ConnectionState
import net.minestom.server.network.packet.client.handshake.ClientHandshakePacket

internal fun installVelocityHandshakeSupport() {
    MinecraftServer.getPacketListenerManager().setListener(
        ConnectionState.HANDSHAKE,
        ClientHandshakePacket::class.java,
    ) { packet, connection ->
        HandshakeListener.listener(
            backendHandshake(packet, MinecraftServer.PROTOCOL_VERSION),
            connection,
        )
    }
}

// Velocity authenticates the client using its actual protocol. Only adapt the backend
// handshake for this version pair. Grounds does not expose the vanilla game-rule editor,
// whose packet encoding changed in 26.4.1.
internal fun backendHandshake(
    packet: ClientHandshakePacket,
    serverProtocol: Int,
): ClientHandshakePacket {
    if (
        serverProtocol != 779 ||
            packet.protocolVersion != 778 ||
            packet.intent == ClientHandshakePacket.Intent.STATUS
    )
        return packet
    return ClientHandshakePacket(
        serverProtocol,
        packet.serverAddress,
        packet.serverPort,
        packet.intent,
    )
}
