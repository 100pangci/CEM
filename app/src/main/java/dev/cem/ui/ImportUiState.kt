package dev.cem.ui

import dev.cem.manager.ImportPreview

internal sealed interface ImportUiState {
    data object Idle : ImportUiState

    data class Preparing(
        val serial: Long,
        val isDirectory: Boolean,
        val updateId: String?,
    ) : ImportUiState

    data class Ready(
        val preview: ImportPreview,
        val selectedGrants: Set<String>,
        val isDirectory: Boolean,
    ) : ImportUiState {
        val isUpdate: Boolean get() = preview.updateId != null
    }

    data class Submitting(
        val preview: ImportPreview,
        val selectedGrants: Set<String>,
        val isDirectory: Boolean,
    ) : ImportUiState {
        val isUpdate: Boolean get() = preview.updateId != null
    }

    data class Failed(
        val code: String,
        val isDirectory: Boolean,
        val updateId: String?,
    ) : ImportUiState
}

internal sealed interface UiEvent {
    data class Message(val text: String) : UiEvent
    data object ShowExtensions : UiEvent
}
