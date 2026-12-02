package com.donut.app.feature.profile

import com.donut.app.core.auth.AuthSession
import com.donut.app.core.data.model.Court
import com.donut.app.core.data.repository.CourtsRepository
import com.donut.app.core.network.toUserMessage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Preferred Courts tab of the profile: the list, and the dialog to add a court. Shares the profile's state
 * @param uiState the profile's state, which this updates
 * @param scope the profile view model's scope, so requests stop with it
 * @param ioDispatcher where requests run
 * @param repository the court routes
 */
class ProfileCourts(
    private val uiState: MutableStateFlow<ProfileUiState>,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val repository: CourtsRepository,
) {
    fun fetchPreferredCourts(session: AuthSession) {
        scope.launch(ioDispatcher) {
            uiState.update { it.copy(isLoadingPreferredCourts = true) }
            val result = repository.getPreferredCourts(session)
            result.onSuccess { courts ->
                uiState.update {
                    it.copy(
                        preferredCourts = courts,
                        isLoadingPreferredCourts = false,
                    )
                }
            }.onFailure { error ->
                uiState.update {
                    it.copy(
                        isLoadingPreferredCourts = false,
                        errorMessage = error.toUserMessage(),
                    )
                }
            }
        }
    }

    fun fetchAllCourts(session: AuthSession) {
        scope.launch(ioDispatcher) {
            uiState.update { it.copy(isLoadingAllCourts = true) }
            val result = repository.getCourts(session)
            result.onSuccess { courts ->
                uiState.update {
                    it.copy(
                        allCourts = courts,
                        isLoadingAllCourts = false,
                    )
                }
            }.onFailure {
                uiState.update { it.copy(isLoadingAllCourts = false) }
            }
        }
    }

    fun openAddPreferredCourtDialog(session: AuthSession) {
        uiState.update { it.copy(showAddCourtDialog = true) }
        fetchAllCourts(session)
    }

    fun closeAddPreferredCourtDialog() {
        uiState.update { it.copy(showAddCourtDialog = false) }
    }

    fun addPreferredCourt(session: AuthSession, court: Court) {
        scope.launch(ioDispatcher) {
            uiState.update { it.copy(isActionInProgress = true, errorMessage = null) }
            val result = repository.addPreferredCourt(session, court.id)
            result.onSuccess {
                uiState.update {
                    it.copy(
                        isActionInProgress = false,
                        showAddCourtDialog = false,
                        successMessage = "Preferred court added",
                    )
                }
                fetchPreferredCourts(session)
            }.onFailure { error ->
                uiState.update {
                    it.copy(
                        isActionInProgress = false,
                        errorMessage = error.toUserMessage(),
                    )
                }
            }
        }
    }

    fun deletePreferredCourt(session: AuthSession, courtId: Int) {
        scope.launch(ioDispatcher) {
            uiState.update { it.copy(isActionInProgress = true, errorMessage = null) }
            val result = repository.removePreferredCourt(session, courtId)
            result.onSuccess {
                uiState.update {
                    it.copy(
                        isActionInProgress = false,
                        successMessage = "Preferred court removed",
                    )
                }
                fetchPreferredCourts(session)
            }.onFailure { error ->
                uiState.update {
                    it.copy(
                        isActionInProgress = false,
                        errorMessage = error.toUserMessage(),
                    )
                }
            }
        }
    }
}
