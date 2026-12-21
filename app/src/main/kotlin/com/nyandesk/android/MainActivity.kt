package com.nyandesk.android

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.nyandesk.android.core.WindowsKeyCodes
import com.nyandesk.android.network.SessionPhase
import com.nyandesk.android.ui.HomeScreen
import com.nyandesk.android.ui.MainViewModel
import com.nyandesk.android.ui.RemoteSessionScreen
import com.nyandesk.android.ui.theme.NyanDeskTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NyanDeskTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val inSession by viewModel.inSessionScreen.collectAsState()
                    if (inSession) {
                        RemoteSessionScreen(viewModel = viewModel)
                    } else {
                        HomeScreen(viewModel = viewModel)
                    }
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (viewModel.inSessionScreen.value &&
            viewModel.sessionState.value.phase == SessionPhase.Connected &&
            !viewModel.localDialogOpen
        ) {
            if (event.keyCode != KeyEvent.KEYCODE_BACK &&
                event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
                event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
            ) {
                val mapped = WindowsKeyCodes.mapAndroidKeyCode(event.keyCode)
                if (mapped != null) {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            viewModel.session.sendKey(mapped.vk, isDown = true, isExtended = mapped.isExtended)
                            return true
                        }
                        KeyEvent.ACTION_UP -> {
                            viewModel.session.sendKey(mapped.vk, isDown = false, isExtended = mapped.isExtended)
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
