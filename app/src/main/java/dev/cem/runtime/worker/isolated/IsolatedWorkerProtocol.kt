package dev.cem.runtime.worker.isolated

internal object IsolatedWorkerProtocol {
    const val ACTION = "dev.cem.action.ISOLATED_QUICKJS_WORKER"

    const val START = 1
    const val DELIVER = 2
    const val TERMINATE = 3
    const val API_RESULT = 4

    const val STARTED = 101
    const val START_FAILED = 102
    const val EVENT_SETTLED = 103
    const val EXITED = 104
    const val API_REQUEST = 105

    const val KEY_SESSION = "session"
    const val KEY_SOURCE = "source"
    const val KEY_EXTENSION_ID = "extensionId"
    const val KEY_INSTALLATION_ID = "installationId"
    const val KEY_GENERATION = "generation"
    const val KEY_PROFILE = "profile"
    const val KEY_INCOGNITO = "incognito"
    const val KEY_ENTRY_POINT = "entryPoint"
    const val KEY_EVENT_ID = "eventId"
    const val KEY_EVENT_NAME = "eventName"
    const val KEY_EVENT_PAYLOAD = "eventPayload"
    const val KEY_OUTCOME = "outcome"
    const val KEY_REASON = "reason"
    const val KEY_API_SURFACE = "apiSurface"
    const val KEY_API_REQUEST_ID = "apiRequestId"
    const val KEY_API_REQUEST = "apiRequest"
    const val KEY_API_REPLY = "apiReply"
    const val KEY_TIMING_DIAGNOSTICS = "timingDiagnostics"

    const val MAX_REASON_CHARS = 512
}
