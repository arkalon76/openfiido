package org.openfiido.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openfiido.android.data.ThemeMode
import org.openfiido.android.ui.AppRoot
import org.openfiido.android.ui.OpenFiidoTheme

class MainActivity : ComponentActivity() {
    private val vm: BikeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val theme by vm.theme.collectAsStateWithLifecycle()
            val light = when (theme) {
                ThemeMode.SYSTEM -> !isSystemInDarkTheme()
                ThemeMode.DARK -> false
                ThemeMode.HIGH_CONTRAST_LIGHT -> true
            }
            OpenFiidoTheme(sunlight = light) { AppRoot(vm) }
        }
    }
}
