package dev.cem.ui

import dev.cem.manager.ImportPreview

internal sealed interface ImportUiState {
    data object Idle : ImportUiState

    data class Preparing(
        val serial: Long,
        val isDirectory: Boolean,
        val updateId: String?,
        val storeReference: String?,
    ) : ImportUiState

    data class Ready(
        val preview: ImportPreview,
        val selectedGrants: Set<String>,
        val isDirectory: Boolean,
        val storeReference: String?,
    ) : ImportUiState {
        val isUpdate: Boolean get() = preview.updateId != null
    }

    data class Submitting(
        val preview: ImportPreview,
        val selectedGrants: Set<String>,
        val isDirectory: Boolean,
        val storeReference: String?,
    ) : ImportUiState {
        val isUpdate: Boolean get() = preview.updateId != null
    }

    data class Failed(
        val code: String,
        val isDirectory: Boolean,
        val updateId: String?,
        val storeReference: String?,
    ) : ImportUiState
}

/**
 * Expected "nothing newer" outcomes from a store update. They are presented as
 * an up-to-date result rather than as an import failure.
 */
internal val STORE_UP_TO_DATE_CODES = setOf("VERSION_NOT_NEWER", "STORE_NO_UPDATE")

internal fun isStoreUpToDateCode(code: String?): Boolean =
    code != null && code in STORE_UP_TO_DATE_CODES

internal sealed interface UiEvent {
    data class Message(val text: String) : UiEvent
    data class OpenExtensionPage(val token: String) : UiEvent
    data object ShowExtensions : UiEvent
}
