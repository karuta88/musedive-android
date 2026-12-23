package gg.neighbor.musedive.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.Finish
import gg.neighbor.musedive.R
import gg.neighbor.musedive.avatar.MuseAvatar
import gg.neighbor.musedive.avatar.museAccent
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.talk.TalkTrigger
import gg.neighbor.musedive.ui.home.*
import gg.neighbor.musedive.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.getAndUpdate

@Composable
fun HomeScreen(setup: SetupState, onDetails: () -> Unit, onSetup: () -> Unit, onPair: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val link by app.status.link.collectAsState()
    val phase by app.status.talk.collectAsState()
    val banner by app.status.banner.collectAsState()
    val working by app.status.working.collectAsState()
    val policy by app.prefs.policy.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val remaining = listOf(setup.microphone, setup.notifications, setup.battery).count { !it }
    val inputs = HomeInputs(setup.essentials, remaining, link, phase, policy.paused, running, working, setup.microphone)
    val home = HomeModel.of(inputs)
    LaunchedEffect(banner) {
        val shown = banner ?: return@LaunchedEffect
        delay(3000)
        app.status.banner.compareAndSet(shown, null)
    }
    val resident by app.prefs.showAvatar.collectAsState()
    val heard by app.status.heard.collectAsState()
    val reply by app.status.reply.collectAsState()
    var draft by rememberSaveable { mutableStateOf("") }
    val unsent by app.status.unsent.collectAsState()
    LaunchedEffect(unsent) {
        val back = app.status.unsent.getAndUpdate { null } ?: return@LaunchedEffect
        draft = if (draft.isEmpty()) back else back + "\n" + draft
    }
    HomePanel(home, banner, { app.status.banner.value = null }, onDetails, resident = resident,
        quit = { MuseLinkService.quit(context) }, toggle = { app.prefs.setAvatar(!resident) }, transcript = listOf(heard, reply).filter { it.isNotBlank() }.joinToString("\n"),
        message = {
            if (inputs.writable) MessageField(draft, { draft = it }, ready = link == AppStatus.Link.Ready) {
                if (MuseLinkService.instance?.talk?.sendTyped(draft) == true) draft = ""
            }
        },
        press = {
        when (home.primary) {
            Primary.TALK, Primary.SEND -> TalkTrigger.press(context)
            Primary.STOP -> context.startService(Intent(context, MuseLinkService::class.java).setAction(MuseLinkService.ACTION_STOP_WORK))
            Primary.RESUME -> app.prefs.setPaused(false)
            Primary.START -> MuseLinkService.start(context, withMicrophone = setup.microphone)
            Primary.PAIR -> onPair()
            Primary.SETUP -> onSetup()
        }
    })
}

@Composable
internal fun HomePanel(home: HomeModel, banner: Finish?, dismiss: () -> Unit, details: () -> Unit, press: () -> Unit,
    resident: Boolean = true, toggle: () -> Unit = {}, transcript: String = "", quit: () -> Unit = {},
    message: @Composable () -> Unit = {},
) {
    val waiting = home.primary == Primary.TALK && !home.talking
    val palette = LocalPalette.current
    val ink = palette.ink
    val label = stringResource(home.primary.label)
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val typing by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val accent = museAccent(home.look) ?: if (home.problem) Signal.stop else Signal.done
    Box(Modifier.fillMaxSize().background(palette.paper), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxSize().padding(horizontal = Space.side, vertical = Space.l),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("musedive for android", Modifier.weight(1f), style = MuseType.mono, color = ink)
                Key(stringResource(R.string.home_details), details)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val side = minOf(360.dp, maxWidth - 32.dp, (maxHeight - 160.dp).coerceAtLeast(112.dp))
                Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(Space.l))
                    DisplayPanel(Modifier.fillMaxWidth(), press.takeIf { home.primary == Primary.TALK || home.primary == Primary.SEND }, label) {
                        if (museAccent(home.look) != null) MuseAvatar(home.look, Modifier.padding(top = Space.l).size(side))
                        else Spacer(Modifier.height(Space.xl))
                        DisplayStrip(home.look, accent, "muse", Modifier.padding(Space.l))
                    }
                    Text(stringResource(home.phase), Modifier.fillMaxWidth().padding(vertical = Space.l)
                        .semantics { liveRegion = LiveRegionMode.Polite }, color = ink,
                        style = MuseType.phase, textAlign = TextAlign.Start)
                    if (transcript.isNotEmpty()) Text(transcript, Modifier.fillMaxWidth().padding(bottom = Space.l),
                        style = MuseType.mono, color = ink)
                    androidx.compose.material3.HorizontalDivider(color = ink.copy(alpha = .18f))
                    Row(Modifier.fillMaxWidth().padding(vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Key(onClick = toggle, modifier = Modifier.weight(1f)) {
                            Lamp(Signal.done, resident)
                            Spacer(Modifier.width(Space.s))
                            Text(stringResource(if (resident) R.string.avatar_hide else R.string.avatar_show),
                                color = ink, style = MuseType.keySmall)
                        }
                        if (waiting) Key(label, press)
                    }
                }
            }
            message()
            // With the keyboard open there is little room, and this key would end the link right under "Send".
            if (!(typing && waiting)) Key(if (waiting) stringResource(R.string.action_stop) else label,
                if (waiting) quit else press, Modifier.fillMaxWidth().heightIn(min = 72.dp),
                fill = if (waiting || home.primary == Primary.STOP) Signal.stop else Signal.hero, style = MuseType.phase)
        }
        if (banner != null) {
            Row(Modifier.widthIn(max = 480.dp).fillMaxWidth().background(palette.surface)
                .clickable(onClickLabel = stringResource(R.string.home_banner_close), onClick = dismiss)
                .semantics { liveRegion = LiveRegionMode.Polite }.padding(Space.l),
                horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                Lamp(if (banner.ok) Signal.done else Signal.stop, true)
                Column(Modifier.weight(1f)) {
                    Text(banner.title, style = MuseType.phase)
                    Text(banner.body, style = MuseType.mono, maxLines = 3)
                }
                Text(stringResource(R.string.home_banner_close), style = MuseType.keySmall)
            }
        }
    }
}
