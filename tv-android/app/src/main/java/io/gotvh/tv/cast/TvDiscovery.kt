package io.gotvh.tv.cast

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/** The TV's side of discovery: answer phones while the app is open. */
class TvAdvertiser(private val context: Context) {
    private var beacon: TvBeacon? = null

    fun start(port: Int) {
        stop()
        val name = Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL
        beacon = TvBeacon(name, port).also { it.start() }
    }

    fun stop() {
        beacon?.stop()
        beacon = null
    }
}

/** The phone's side: look for TVs while the picker is open. [onChange] is called on the main thread. */
class TvBrowser(onChange: (List<Tv>) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val search = TvSearch({ tvs -> main.post { onChange(tvs) } })

    fun start() = search.start()

    fun stop() = search.stop()
}
