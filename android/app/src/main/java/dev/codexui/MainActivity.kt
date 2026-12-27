package dev.codexui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.codexui.ui.CodexApp
import dev.codexui.ui.CodexUiTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CodexUiTheme {
                CodexApp()
            }
        }
    }
}
