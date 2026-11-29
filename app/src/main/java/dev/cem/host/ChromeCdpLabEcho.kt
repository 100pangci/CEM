package dev.cem.host

import dev.cem.bridge.rpc.ExtensionInstallation
import dev.cem.bridge.rpc.HostContextTable
import dev.cem.bridge.rpc.HostIngress
import dev.cem.bridge.rpc.LeaseBinding
import dev.cem.bridge.rpc.LeaseGrant
import dev.cem.bridge.rpc.RpcDispatchResult
import dev.cem.bridge.rpc.RpcError
import dev.cem.bridge.rpc.RpcPermissionGate
import dev.cem.bridge.rpc.UntrustedJsPayload
import dev.cem.bridge.rpc.World

/** A disposable authorization table for one side-effect-free lab call, never the installed registry. */
internal fun runAuthorizedLabEcho(binding: LeaseBinding, raw: String): RpcDispatchResult.Echoed? {
    if (!binding.profile.incognito || binding.installation.extensionId != LAB_ECHO_ID) return null
    val table = HostContextTable(maxActiveLeases = 1)
    try {
        if (!table.registerInstallation(binding.installation)) return null
        val grant = table.provision(binding, World.ISOLATED, 5_000) as? LeaseGrant.Granted ?: return null
        val verifier = RpcPermissionGate(table)
        fun ingress(world: World) = HostIngress(grant.lease.leaseId, world, binding.session, binding.frame,
            binding.document, binding.profile, binding.installation)
        val payload = UntrustedJsPayload.fromJson(raw)
        val denied = RpcDispatchResult.Rejected(RpcError.INVALID_CONTEXT)
        if (verifier.dispatch(ingress(World.MAIN), payload) != denied) return null
        val reply = verifier.dispatch(ingress(World.ISOLATED), payload) as? RpcDispatchResult.Echoed ?: return null
        table.revokeDocument(binding.session, binding.frame, binding.document)
        return reply.takeIf { verifier.dispatch(ingress(World.ISOLATED), payload) == denied }
    } finally {
        table.close()
    }
}

internal const val LAB_ECHO_ID = "cem-disposable-lab-echo"
internal fun labEchoInstallation(token: String) = ExtensionInstallation(LAB_ECHO_ID, token)
