package app.spherecam.ui.settings.licenses

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.core.licenses.LicenseComponent
import app.spherecam.core.licenses.LicenseIndex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.FileNotFoundException

sealed interface LicenseTextState {
    data object Idle : LicenseTextState
    data object Loading : LicenseTextState
    data class Loaded(val text: String) : LicenseTextState
    data class MissingFile(val fileName: String) : LicenseTextState
    data class Error(val message: String) : LicenseTextState
}

data class LicensesUiState(
    val isLoading: Boolean = true,
    val allComponents: List<LicenseComponent> = emptyList(),
    val filteredComponents: List<LicenseComponent> = emptyList(),
    val searchQuery: String = "",
    val selectedComponent: LicenseComponent? = null,
    val licenseTextState: LicenseTextState = LicenseTextState.Idle,
    val errorMessage: String? = null
)

class LicensesViewModel(
    private val appContext: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }
    private val textCache = mutableMapOf<String, String>()

    private val _uiState = MutableStateFlow(LicensesUiState())
    val uiState: StateFlow<LicensesUiState> = _uiState.asStateFlow()

    init {
        loadIndex()
    }

    fun loadIndex() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val sorted = withContext(ioDispatcher) {
                    val raw = appContext.assets.open(INDEX_ASSET_PATH).bufferedReader().use { it.readText() }
                    val index = json.decodeFromString<LicenseIndex>(raw)
                    index.components.sortedBy { it.name.lowercase() }
                }
                _uiState.update { state ->
                    state.copy(
                        isLoading = false,
                        allComponents = sorted,
                        filteredComponents = filterComponents(sorted, state.searchQuery)
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = t.message ?: "Unable to read licenses index"
                    )
                }
            }
        }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { state ->
            state.copy(
                searchQuery = query,
                filteredComponents = filterComponents(state.allComponents, query)
            )
        }
    }

    fun selectComponent(component: LicenseComponent) {
        _uiState.update {
            it.copy(
                selectedComponent = component,
                licenseTextState = LicenseTextState.Loading
            )
        }
        val cached = textCache[component.textFile]
        if (cached != null) {
            _uiState.update { it.copy(licenseTextState = LicenseTextState.Loaded(cached)) }
            return
        }
        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                try {
                    val assetPath = "$LICENSES_ASSET_DIR/${component.textFile}"
                    val text = appContext.assets.open(assetPath).bufferedReader().use { it.readText() }
                    LicenseTextState.Loaded(text)
                } catch (_: FileNotFoundException) {
                    LicenseTextState.MissingFile(component.textFile)
                } catch (t: Throwable) {
                    LicenseTextState.Error(t.message ?: "Unable to read license file")
                }
            }
            if (result is LicenseTextState.Loaded) {
                textCache[component.textFile] = result.text
            }
            _uiState.update { state ->
                if (state.selectedComponent?.id == component.id) {
                    state.copy(licenseTextState = result)
                } else {
                    state
                }
            }
        }
    }

    fun clearSelection() {
        _uiState.update {
            it.copy(
                selectedComponent = null,
                licenseTextState = LicenseTextState.Idle
            )
        }
    }

    private fun filterComponents(
        items: List<LicenseComponent>,
        query: String
    ): List<LicenseComponent> {
        val needle = query.trim()
        if (needle.isEmpty()) return items
        return items.filter { item ->
            item.name.contains(needle, ignoreCase = true) ||
                item.spdx.contains(needle, ignoreCase = true) ||
                item.usedIn.contains(needle, ignoreCase = true) ||
                item.version.contains(needle, ignoreCase = true)
        }
    }

    class Factory(
        private val appContext: Context,
        private val ioDispatcher: CoroutineDispatcher
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return LicensesViewModel(
                appContext = appContext.applicationContext,
                ioDispatcher = ioDispatcher
            ) as T
        }
    }

    companion object {
        private const val LICENSES_ASSET_DIR = "licenses"
        private const val INDEX_ASSET_PATH = "$LICENSES_ASSET_DIR/index.json"
    }
}
