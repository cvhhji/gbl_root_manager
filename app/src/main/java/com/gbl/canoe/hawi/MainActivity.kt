package com.gbl.canoe.hawi

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import com.gbl.canoe.hawi.core.AppViewModel
import com.gbl.canoe.hawi.core.AppLanguage
import com.gbl.canoe.hawi.ui.AppScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        vm.start()
        setContent {
            val state by vm.ui.collectAsState()
            val staged by vm.staged.collectAsState()

            val picker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()) { uri ->

                state.requestFile?.let { vm.onFilePicked(it.kind, uri) }
            }

            LaunchedEffect(state.requestFile) {
                state.requestFile?.let { picker.launch(arrayOf(it.mime)) }
            }

            val logExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> vm.exportLogs(uri) }
            LaunchedEffect(state.exportLog) { if (state.exportLog) logExport.launch("GBL-Manager-log.txt") }
            val configuration = LocalConfiguration.current
            val localizedContext = remember(state.language, configuration) {
                AppLanguage.context(this@MainActivity, state.language)
            }
            CompositionLocalProvider(LocalContext provides localizedContext,
                LocalConfiguration provides localizedContext.resources.configuration) {
                AppScreen(state = state, staged = staged, vm = vm, onExit = { vm.endSession(); finishAndRemoveTask() })
            }
        }
    }
}
