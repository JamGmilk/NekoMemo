package mirujam.nekomemo.ui.component

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mirujam.nekomemo.R
import mirujam.nekomemo.ui.shared.ExportState

@Composable
fun ExportLauncher(
    exportState: ExportState,
    onExportError: (String) -> Unit,
    onClearExportState: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember { context.applicationContext }
    val errorTemplate = stringResource(R.string.library_delete_error)
    var capturedExportJson by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        val json = capturedExportJson
        capturedExportJson = null

        if (uri == null || json == null) {
            onClearExportState()
            return@rememberLauncherForActivityResult
        }

        coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    appContext.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw java.io.IOException("Cannot open output stream")
                }
            } catch (e: Exception) {
                onExportError(errorTemplate.format(e.message ?: "Unknown error"))
            } finally {
                onClearExportState()
            }
        }
    }

    LaunchedEffect(exportState) {
        if (exportState.isReady) {
            capturedExportJson = exportState.json
            exportLauncher.launch(exportState.fileName)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onClearExportState()
        }
    }
}
