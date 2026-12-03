package com.example.imessagelocal

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.imessagelocal.ui.AppRoot
import com.example.imessagelocal.ui.AppViewModel
import com.example.imessagelocal.ui.IMessageTheme

class MainActivity : ComponentActivity() {
    private var activeViewModel: AppViewModel? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val vm = activeViewModel
            if (vm != null && (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
                vm.adjustFontScale(if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.05f else -0.05f)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: AppViewModel = viewModel()
            LaunchedEffect(intent) {
                intent.getLongExtra("conversation_id", -1L).takeIf { it > 0L }?.let { vm.open(it) }
            }
            activeViewModel = vm
            val settings = vm.settings
            val dark = when (settings.darkMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            IMessageTheme(darkTheme = dark, fontScale = settings.fontScale, accentTheme = settings.accentTheme, language = settings.language) {
                AppRoot(vm)
            }
        }
    }
}
