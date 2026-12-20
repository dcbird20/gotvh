package io.gotvh.tv.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.gotvh.tv.AppViewModel
import io.gotvh.tv.cast.Tv
import io.gotvh.tv.cast.TvBrowser
import io.gotvh.tv.ui.Tv as Colors

/** "Play on TV": opens the list of TVs that have GoTVH open. */
@Composable
fun TvButton(vm: AppViewModel) {
    var picking by remember { mutableStateOf(false) }
    TextButton(onClick = { picking = true }) {
        Text(if (vm.onTv != null) "On TV ✓" else "Play on TV", color = if (vm.onTv != null) Colors.accent else Colors.text)
    }
    if (picking) TvPicker(vm, onDone = { picking = false })
}

@Composable
private fun TvPicker(vm: AppViewModel, onDone: () -> Unit) {
    val context = LocalContext.current
    var tvs by remember { mutableStateOf(emptyList<Tv>()) }
    DisposableEffect(Unit) {
        val browser = TvBrowser(context) { tvs = it }
        browser.start()
        onDispose { browser.stop() }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Play on TV") },
        text = {
            Column {
                if (tvs.isEmpty()) Text("Looking for TVs… Open GoTVH on the TV, on the same Wi-Fi as this phone.")
                tvs.forEach { tv ->
                    Text(tv.name, fontSize = 17.sp, modifier = Modifier.fillMaxWidth()
                        .clickable { vm.playOnTv(tv); onDone() }.padding(vertical = 12.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Cancel") } },
        dismissButton = {
            if (vm.onTv != null) TextButton(onClick = { vm.watchHere(); onDone() }) { Text("Watch on this phone") }
        },
    )
}
