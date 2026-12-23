// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.theme.LocalPalette
import gg.neighbor.musedive.ui.theme.MuseDiveTheme

/** The app's one activity: setup until the essentials are done, then home, details and pairing. */
class MainActivity : ComponentActivity() {
    /** Bumped on every resume, so screens re-read the live setup state after a trip to Settings. */
    private val resumes = mutableIntStateOf(0)

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MuseDiveTheme {
                Box(Modifier.fillMaxSize().background(LocalPalette.current.paper).safeDrawingPadding()) {
                    Root(resumes.intValue)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        museDive.status.appInFront.value = true
    }

    override fun onPause() {
        museDive.status.appInFront.value = false
        super.onPause()
    }
}

enum class Screen { SETUP, HOME, DETAILS, PAIRING }

@Composable
private fun Root(resumes: Int) {
    val context = LocalContext.current
    val holder = rememberSaveableStateHolder()
    val paired by context.museDive.pairing.paired.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    val setup = remember(resumes, refresh) { SetupState.read(context) }.copy(paired = paired)
    var screen by rememberSaveable { mutableStateOf(if (setup.essentials) Screen.HOME else Screen.SETUP) }
    var returnTo by rememberSaveable { mutableStateOf(Screen.HOME) }
    BackHandler(enabled = screen == Screen.DETAILS || screen == Screen.PAIRING) {
        screen = if (screen == Screen.PAIRING) returnTo else Screen.HOME
    }
    val openPair = {
        returnTo = screen
        screen = Screen.PAIRING
    }
    when (screen) {
        Screen.SETUP -> holder.SaveableStateProvider("guide") {
            Onboarding(resumes, onPair = openPair, onDone = {
                holder.removeState("guide")
                refresh++
                screen = Screen.HOME
            })
        }
        // Kept while the owner looks at Details, so words typed but not sent are still there.
        Screen.HOME -> holder.SaveableStateProvider("home") {
            HomeScreen(setup, onDetails = { screen = Screen.DETAILS },
                onSetup = { screen = Screen.SETUP }, onPair = openPair)
        }
        Screen.DETAILS -> DetailsScreen(setup, onBack = { screen = Screen.HOME },
            onPair = openPair, onSetup = { screen = Screen.SETUP })
        Screen.PAIRING -> PairingScreen(onBack = { screen = returnTo })
    }
}
