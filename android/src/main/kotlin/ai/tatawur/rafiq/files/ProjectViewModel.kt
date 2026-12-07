package ai.tatawur.rafiq.files

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow

/** The project screen's state holder: [ProjectModel] in the screen's scope. */
class ProjectViewModel(
    files: ProjectFiles,
    sessionId: String,
    changedPath: String?,
    background: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    /** The model itself. The screen calls its functions directly. */
    val model = ProjectModel(files, sessionId, viewModelScope, background, changedPath)

    val state: StateFlow<ProjectState> = model.state

    init {
        model.start()
    }
}
