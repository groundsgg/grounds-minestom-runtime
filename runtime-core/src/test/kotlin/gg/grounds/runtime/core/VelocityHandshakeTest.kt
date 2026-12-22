package gg.grounds.runtime.core

import net.minestom.server.network.packet.client.handshake.ClientHandshakePacket
import net.minestom.server.network.packet.client.handshake.ClientHandshakePacket.Intent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class VelocityHandshakeTest {
    @Test
    fun `only 26_4 logins and transfers to 26_4_1 are adapted`() {
        for (intent in listOf(Intent.LOGIN, Intent.TRANSFER)) {
            val packet = ClientHandshakePacket(778, "stage.grounds.gg?key=value", 30565, intent)
            assertEquals(
                ClientHandshakePacket(779, packet.serverAddress, 30565, intent),
                backendHandshake(packet, 779),
            )
            assertSame(packet, backendHandshake(packet, 780))
        }
    }

    @Test
    fun `status and other client versions retain Minestom handling`() {
        val status = ClientHandshakePacket(778, "localhost", 25565, Intent.STATUS)
        assertSame(status, backendHandshake(status, 779))
        for (protocol in listOf(-1, 777, 779, 780)) {
            val packet = ClientHandshakePacket(protocol, "localhost", 25565, Intent.LOGIN)
            assertSame(packet, backendHandshake(packet, 779))
        }
    }
}
