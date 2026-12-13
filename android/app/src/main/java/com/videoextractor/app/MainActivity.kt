package com.videoextractor.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.videoextractor.app.ui.ExtractorViewModel
import com.videoextractor.app.ui.MainScreen
import com.videoextractor.app.ui.VideoExtractorTheme

class MainActivity : ComponentActivity() {
    private val viewModel: ExtractorViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            if (!DebugA11yFixtureIntent.apply(intent, viewModel)) {
                BenchmarkFixtureIntent.extract(intent)?.let { fixture ->
                    viewModel.loadBenchmarkFixture(fixture)
                } ?: handleShareIntent(intent)
            }
        }
        setContent {
            VideoExtractorTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!DebugA11yFixtureIntent.apply(intent, viewModel)) {
            BenchmarkFixtureIntent.extract(intent)?.let { fixture ->
                viewModel.loadBenchmarkFixture(fixture)
            } ?: handleShareIntent(intent)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND &&
            intent.type?.startsWith("text/plain", ignoreCase = true) == true
        ) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            intent.action = null
            if (!shared.isNullOrBlank()) {
                viewModel.onSharedTextReceived(shared)
            }
        }
    }
}
