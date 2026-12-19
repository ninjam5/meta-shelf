package dev.questshelf

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import dev.questshelf.ui.AppRoot
import dev.questshelf.ui.LocalContainer
import dev.questshelf.ui.QuestShelfTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as QuestShelfApp).container
        setContent {
            QuestShelfTheme {
                CompositionLocalProvider(LocalContainer provides container) {
                    AppRoot()
                }
            }
        }
    }
}
