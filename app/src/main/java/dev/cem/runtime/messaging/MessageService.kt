package dev.cem.runtime.messaging

import dev.cem.contract.ExecutionScope
import dev.cem.contract.InstallationRef
import dev.cem.contract.JsonScanResult
import dev.cem.contract.StrictJsonPreScan
import java.util.UUID
import kotlinx.serialization.json.Json

/** Internal transport implementation; a browser bridge must never deserialize an Endpoint from JS. */
internal class MessageService(
    private val nowMillis: () -> Long,
    private val isAuthorized: (ExecutionScope) -> Boolean,
) {
    class Endpoint internal constructor(internal val scope: ExecutionScope, internal val profilePartition: UUID)
    // Value handles avoid a separate token table that could outlive detached peers. Entrypoints
    // still require membership of the original delivery or link; a token alone grants nothing.
    data class Request internal constructor(val token: String = UUID.randomUUID().toString())
    data class Port internal constructor(val token: String = UUID.randomUUID().toString())

    data class Sender(val extensionId: String, val frameId: String, val documentId: String)

    sealed interface Delivery {
        data class Message(val request: Request, val sender: Sender, val json: String) : Delivery
        data class Response(val request: Request, val json: String?, val error: String?) : Delivery
        data class Connected(val port: Port, val name: String, val sender: Sender) : Delivery
        data class PortMessage(val port: Port, val json: String) : Delivery
        data class Disconnected(val port: Port) : Delivery
    }

    sealed interface Send {
        data class Queued(val request: Request) : Send
        data class Rejected(val code: String) : Send
    }

    private data class Envelope(val delivery: Delivery, val origin: Endpoint? = null)

    private data class Link(val origin: Endpoint, val receiver: Endpoint) {
        fun other(endpoint: Endpoint): Endpoint? = when (endpoint) {
            origin -> receiver
            receiver -> origin
            else -> null
        }
    }

    private class Inbox {
        var listening = false
        var acceptingPorts = false
        val messages = ArrayDeque<Envelope>()
    }

    private class Pending(
        val origin: Endpoint,
        val expires: Long,
        val waiting: MutableSet<Endpoint>,
        val delivered: MutableSet<Endpoint> = mutableSetOf(),
    )

    private val peers = linkedMapOf<Endpoint, Inbox>()
    private val pending = linkedMapOf<Request, Pending>()
    private val links = linkedMapOf<Port, Link>()

    @Synchronized
    fun attach(scope: ExecutionScope, profilePartition: UUID): Endpoint? {
        sweep()
        if (scope.profile.incognito || peers.size >= MAX_PEERS || !isAuthorized(scope)) return null
        return Endpoint(scope, profilePartition).also { peers[it] = Inbox() }
    }

    @Synchronized
    fun listen(endpoint: Endpoint, enabled: Boolean): Boolean {
        sweep()
        val inbox = peers[endpoint] ?: return false
        inbox.listening = enabled
        return true
    }

    @Synchronized
    fun send(origin: Endpoint, json: String): Send {
        sweep()
        val source = peers[origin] ?: return Send.Rejected("INVALID_CONTEXT")
        if (!validPayload(json)) return Send.Rejected("INVALID_MESSAGE")
        if (pending.size >= MAX_PENDING || availableSlots(origin, source) <= 0) return Send.Rejected("MESSAGE_LIMIT")
        val recipients = peers.entries.filter { (target, inbox) -> inbox.listening && sameRealm(origin, target) }
        if (recipients.isEmpty()) return Send.Rejected("NO_RECEIVING_END")
        // Enqueue all recipients or none. A reply slot is reserved for every pending request.
        if (recipients.size > MAX_FANOUT || recipients.any { availableSlots(it.key, it.value) <= 0 }) {
            return Send.Rejected("MESSAGE_LIMIT")
        }
        val request = Request()
        val message = Envelope(Delivery.Message(request, sender(origin), json), origin)
        for ((_, inbox) in recipients) inbox.messages.addLast(message)
        val expires = nowMillis().coerceAtMost(Long.MAX_VALUE - RESPONSE_TIMEOUT_MS) + RESPONSE_TIMEOUT_MS
        pending[request] = Pending(origin, expires, recipients.mapTo(linkedSetOf()) { it.key })
        return Send.Queued(request)
    }

    @Synchronized
    fun listenForPorts(endpoint: Endpoint, enabled: Boolean): Boolean {
        sweep()
        val inbox = peers[endpoint] ?: return false
        inbox.acceptingPorts = enabled
        return true
    }

    /** Opens a point-to-point link between trusted contexts selected by the caller. */
    @Synchronized
    fun openPort(origin: Endpoint, target: Endpoint, name: String): Port? {
        sweep()
        val source = peers[origin] ?: return null
        val receiver = peers[target]?.takeIf { it.acceptingPorts } ?: return null
        if (!sameRealm(origin, target) || name.length > MAX_PORT_NAME || links.size >= MAX_PORTS) return null
        // Reserve one disconnect slot on each end and a connect event on the receiver.
        if (availableSlots(origin, source) < 1 || availableSlots(target, receiver) < 2) return null
        return Port().also { port ->
            links[port] = Link(origin, target)
            receiver.messages.addLast(Envelope(Delivery.Connected(port, name, sender(origin))))
        }
    }

    @Synchronized
    fun post(endpoint: Endpoint, port: Port, json: String): Boolean {
        sweep()
        val receiver = links[port]?.other(endpoint) ?: return false
        val inbox = peers[receiver] ?: return false
        if (!validPayload(json) || availableSlots(receiver, inbox) <= 0) return false
        inbox.messages.addLast(Envelope(Delivery.PortMessage(port, json)))
        return true
    }

    @Synchronized
    fun disconnect(endpoint: Endpoint, port: Port): Boolean {
        sweep()
        val receiver = links[port]?.other(endpoint) ?: return false
        links.remove(port)
        peers[receiver]?.messages?.addLast(Envelope(Delivery.Disconnected(port)))
        return true
    }

    /** A receiver can respond only to a request that this transport actually delivered to it. */
    @Synchronized
    fun respond(receiver: Endpoint, request: Request, json: String): Boolean {
        sweep()
        val call = pending[request] ?: return false
        if (receiver !in call.delivered || !validPayload(json)) return false
        finish(request, call, json, null)
        return true
    }

    @Synchronized
    fun noResponse(receiver: Endpoint, request: Request): Boolean {
        sweep()
        val call = pending[request] ?: return false
        if (!call.delivered.remove(receiver)) return false
        call.waiting.remove(receiver)
        if (call.waiting.isEmpty()) finish(request, call, null, "MESSAGE_CHANNEL_CLOSED")
        return true
    }

    /** The host pulls deliveries; the service never executes caller callbacks while routing. */
    @Synchronized
    fun drain(endpoint: Endpoint): List<Delivery> {
        sweep()
        val inbox = peers[endpoint] ?: return emptyList()
        return buildList {
            while (inbox.messages.isNotEmpty()) {
                val envelope = inbox.messages.removeFirst()
                if (envelope.origin != null && envelope.origin !in peers) continue
                val message = envelope.delivery
                if (message is Delivery.Message) pending[message.request]?.delivered?.add(endpoint)
                add(message)
            }
        }
    }

    @Synchronized
    fun detach(endpoint: Endpoint) { remove(endpoint) }

    @Synchronized
    fun revoke(installation: InstallationRef) {
        peers.keys.filter { it.scope.installation == installation }.forEach(::remove)
    }

    private fun sweep() {
        peers.keys.filterNot { isAuthorized(it.scope) }.forEach(::remove)
        val now = nowMillis()
        pending.entries.filter { now >= it.value.expires }.forEach { (request, call) ->
            finish(request, call, null, "MESSAGE_TIMEOUT")
        }
    }

    private fun remove(endpoint: Endpoint) {
        if (peers.remove(endpoint) == null) return
        for ((request, call) in pending.toList()) {
            if (call.origin === endpoint) finish(request, call, null, null)
            else if (call.waiting.remove(endpoint)) {
                call.delivered.remove(endpoint)
                if (call.waiting.isEmpty()) finish(request, call, null, "MESSAGE_CHANNEL_CLOSED")
            }
        }
        for ((port, link) in links.toList()) {
            val survivor = link.other(endpoint) ?: continue
            links.remove(port)
            val inbox = peers[survivor] ?: continue
            val hadUndeliveredConnect = inbox.messages.any { (it.delivery as? Delivery.Connected)?.port === port }
            inbox.messages.removeAll {
                when (val delivery = it.delivery) {
                    is Delivery.Connected -> delivery.port === port
                    is Delivery.PortMessage -> delivery.port === port
                    else -> false
                }
            }
            if (!hadUndeliveredConnect) inbox.messages.addLast(Envelope(Delivery.Disconnected(port)))
        }
    }

    private fun finish(request: Request, call: Pending, json: String?, error: String?) {
        pending.remove(request)
        if (json == null) {
            for (target in call.waiting) {
                peers[target]?.messages?.removeAll { (it.delivery as? Delivery.Message)?.request == request }
            }
        }
        peers[call.origin]?.messages?.addLast(Envelope(Delivery.Response(request, json, error)))
    }

    private fun availableSlots(endpoint: Endpoint, inbox: Inbox): Int =
        MAX_MAILBOX - inbox.messages.size - pending.values.count { it.origin === endpoint } -
            links.values.count { it.other(endpoint) != null }

    private fun sameRealm(origin: Endpoint, target: Endpoint): Boolean = target !== origin &&
        origin.profilePartition == target.profilePartition && origin.scope.profile == target.scope.profile &&
        origin.scope.session == target.scope.session && origin.scope.installation == target.scope.installation

    private fun sender(endpoint: Endpoint): Sender = endpoint.scope.let { scope ->
        Sender(scope.installation.installation.extensionId, scope.frame.value, scope.document.value)
    }

    private fun validPayload(text: String): Boolean = text.length <= MAX_PAYLOAD_CHARS &&
        StrictJsonPreScan.scan(text, 32) == JsonScanResult.Ok && try {
            Json.parseToJsonElement(text)
            true
        } catch (_: IllegalArgumentException) { false }

    private companion object {
        const val MAX_PEERS = 128
        const val MAX_FANOUT = 24
        const val MAX_MAILBOX = 32
        const val MAX_PENDING = 64
        const val MAX_PORTS = 64
        const val MAX_PORT_NAME = 256
        const val MAX_PAYLOAD_CHARS = 16_384
        const val RESPONSE_TIMEOUT_MS = 30_000L
    }
}
