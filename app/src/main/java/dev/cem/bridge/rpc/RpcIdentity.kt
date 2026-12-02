package dev.cem.bridge.rpc

/**
 * Compatibility aliases while RPC consumers move to the shared CEM contract package.
 * New runtime, install and manifest code must import `dev.cem.contract` directly.
 */
typealias LeaseId = dev.cem.contract.LeaseId
typealias TransportSessionId = dev.cem.contract.TransportSessionId
typealias FrameKey = dev.cem.contract.FrameKey
typealias DocumentKey = dev.cem.contract.DocumentKey
typealias ProfileKey = dev.cem.contract.ProfileKey
typealias ExtensionInstallation = dev.cem.contract.ExtensionInstallation
typealias LeaseBinding = dev.cem.contract.LeaseBinding
typealias World = dev.cem.contract.World
typealias HostIngress = dev.cem.contract.HostIngress
typealias LeaseHandle = dev.cem.contract.LeaseHandle
