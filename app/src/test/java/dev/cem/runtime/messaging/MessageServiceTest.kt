package dev.cem.runtime.messaging

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageServiceTest {
    private val partition = UUID.randomUUID()
    private val revoked = mutableSetOf<ExecutionScope>()
    private var clock = 0L
    private val service = MessageService({ clock }, { it !in revoked })
    private val revision = InstallationRef(ExtensionInstallation("fixture", "local"), 1)

    @Test fun broadcastsToSameInstallationAndProfileButAcceptsOnlyFirstResponse() {
        val origin = peer("origin")
        val first = peer("first")
        val second = peer("second")
        val foreign = peer("foreign", installation = revision.copy(generation = 2))
        val isolated = peer("isolated", profile = ProfileKey("second-profile"))
        listOf(first, second, foreign, isolated).forEach { service.listen(it, true) }
        val request = (service.send(origin, "{\"number\":1.5}") as MessageService.Send.Queued).request
        assertFalse(service.respond(foreign, request, "4"))
        assertFalse(service.respond(first, request, "4"))
        val incoming = service.drain(first).single() as MessageService.Delivery.Message
        assertEquals("origin", incoming.sender.frameId)
        assertEquals("{\"number\":1.5}", incoming.json)
        assertTrue(service.respond(first, request, "4"))
        assertEquals(request, (service.drain(second).single() as MessageService.Delivery.Message).request)
        assertFalse(service.respond(second, request, "5"))
        assertTrue(service.drain(foreign).isEmpty())
        assertTrue(service.drain(isolated).isEmpty())
        assertEquals(MessageService.Delivery.Response(request, "4", null), service.drain(origin).single())
    }

    @Test fun revokedReceiverAndTimedOutMessagesCannotRespond() {
        val origin = peer("origin")
        val receiver = peer("receiver")
        service.listen(receiver, true)
        val request = (service.send(origin, "null") as MessageService.Send.Queued).request
        service.drain(receiver)
        revoked.add(receiver.scope)
        assertFalse(service.respond(receiver, request, "true"))
        assertEquals(MessageService.Delivery.Response(request, null, "MESSAGE_CHANNEL_CLOSED"), service.drain(origin).single())

        val late = peer("late")
        service.listen(late, true)
        val timed = (service.send(origin, "[]") as MessageService.Send.Queued).request
        clock += 30_000
        assertTrue(service.drain(late).isEmpty())
        assertEquals(MessageService.Delivery.Response(timed, null, "MESSAGE_TIMEOUT"), service.drain(origin).single())
    }

    @Test fun malformedMessagesAndFullQueuesFailExplicitly() {
        val origin = peer("origin")
        assertEquals(MessageService.Send.Rejected("INVALID_MESSAGE"), service.send(origin, "{\"k\":1,\"k\":2}"))
        assertEquals(MessageService.Send.Rejected("NO_RECEIVING_END"), service.send(origin, "false"))
        val receiver = peer("receiver")
        service.listen(receiver, true)
        repeat(32) { assertTrue(service.send(origin, "false") is MessageService.Send.Queued) }
        assertEquals(MessageService.Send.Rejected("MESSAGE_LIMIT"), service.send(origin, "false"))
        service.revoke(revision)
        assertEquals(MessageService.Send.Rejected("INVALID_CONTEXT"), service.send(origin, "false"))
        assertTrue(service.drain(receiver).isEmpty())
    }

    @Test fun portsRouteOnlyBetweenLivePeersAndDisconnectOnRevocation() {
        val origin = peer("origin")
        val target = peer("target")
        val outsider = peer("outsider", ProfileKey("foreign-profile"))
        service.listenForPorts(target, true)
        service.listenForPorts(outsider, true)
        assertEquals(null, service.openPort(origin, outsider, "unsafe"))
        val port = checkNotNull(service.openPort(origin, target, "test"))
        assertTrue(service.post(origin, port, "1"))
        assertFalse(service.post(outsider, port, "2"))
        val received = service.drain(target)
        assertEquals("test", (received.first() as MessageService.Delivery.Connected).name)
        assertEquals(MessageService.Delivery.PortMessage(port, "1"), received.last())
        assertTrue(service.post(target, port, "3"))
        revoked.add(target.scope)
        assertEquals(listOf(MessageService.Delivery.Disconnected(port)), service.drain(origin))
        assertFalse(service.post(origin, port, "4"))
    }

    @Test fun reservesAQueueSlotForPortDisconnect() {
        val origin = peer("origin")
        val target = peer("target")
        service.listenForPorts(target, true)
        val port = checkNotNull(service.openPort(origin, target, ""))
        repeat(30) { assertTrue(service.post(origin, port, "true")) }
        assertFalse(service.post(origin, port, "true"))
        assertTrue(service.disconnect(origin, port))
        val deliveries = service.drain(target)
        assertEquals(32, deliveries.size)
        assertEquals(MessageService.Delivery.Disconnected(port), deliveries.last())
    }

    private fun peer(
        frame: String,
        profile: ProfileKey = ProfileKey("regular"),
        installation: InstallationRef = revision,
    ): MessageService.Endpoint = checkNotNull(service.attach(
        ExecutionScope(TransportSessionId("session"), profile, FrameKey(frame), DocumentKey("$frame-document"), installation),
        partition,
    ))
}
