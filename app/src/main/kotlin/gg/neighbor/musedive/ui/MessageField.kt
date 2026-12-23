// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import gg.neighbor.musedive.R
import gg.neighbor.musedive.core.link.TextTurn
import gg.neighbor.musedive.ui.theme.Key
import gg.neighbor.musedive.ui.theme.Space

/** A task for Muse in writing, for when speaking is no option. [ready]: the link is up, so it can be sent now. */
@Composable
internal fun MessageField(draft: String, onDraft: (String) -> Unit, ready: Boolean, send: () -> Unit) {
    val focus = LocalFocusManager.current
    val tooLong = draft.length > TextTurn.MAX_LENGTH
    val sendable = ready && TextTurn.problem(draft) == null
    val submit = {
        if (sendable) {
            // Closes the keyboard too: Muse is about to use the screen.
            focus.clearFocus()
            send()
        }
    }
    Row(Modifier.fillMaxWidth().padding(bottom = Space.l),
        horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = draft,
            onValueChange = onDraft,
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.write_label)) },
            supportingText = if (tooLong) ({ Text("${draft.length} / ${TextTurn.MAX_LENGTH}") }) else null,
            isError = tooLong,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            maxLines = 4,
        )
        Key(stringResource(R.string.home_send), submit, enabled = sendable)
    }
}
