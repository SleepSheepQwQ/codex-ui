package dev.codexui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import dev.codexui.state.CodexViewModel
import dev.codexui.ui.CodexApp
import dev.codexui.ui.CodexUiTheme

class MainActivity : ComponentActivity() {
    private val session by viewModels<CodexViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CodexUiTheme {
                CodexApp(session)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        session.setForeground(true)
    }

    override fun onStop() {
        session.setForeground(false)
        super.onStop()
    }
}
