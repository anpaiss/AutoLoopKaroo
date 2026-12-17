package com.example.autoloopkaroo

import android.content.Context
import com.example.autoloopkaroo.data.scrollConfigFlow
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.internal.Emitter
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.DataPoint
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.StreamState
import io.hammerhead.karooext.models.UpdateGraphicConfig
import io.hammerhead.karooext.models.ViewConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.anpaiss.karoopanels.Align
import com.anpaiss.karoopanels.NumberFont
import com.anpaiss.karoopanels.PanelLayout
import com.anpaiss.karoopanels.PanelModel
import com.anpaiss.karoopanels.PanelNight
import com.anpaiss.karoopanels.PanelView

/**
 * The old "AUTO" status field. It shows the same switch as the Switches field, so it is drawn
 * exactly like it (the panels' look: green ON / red OFF) instead
 * of a second style; kept because removing it would leave an empty cell on existing pages
 * (Andrea, 11/11/2026).
 */
class AutoScrollDataType(
    extension: String,
    private val appContext: Context
) : DataTypeImpl(extension, "auto_scroll_status") {

    override fun startStream(emitter: Emitter<StreamState>) {
        val job = CoroutineScope(Dispatchers.IO).launch {
            // only the on/off: saving the dwells or the sounds must not redraw the field (Gemini 6.B.2)
            appContext.scrollConfigFlow().map { it.isEnabled }.distinctUntilChanged().collect { on ->
                val value: Double = if (on) 1.0 else 0.0
                emitter.onNext(
                    StreamState.Streaming(
                        DataPoint(
                            dataTypeId,
                            mapOf<String, Double>(DataType.Field.SINGLE to value),
                            null
                        )
                    )
                )
            }
        }
        emitter.setCancellable { job.cancel() }
    }

    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        val job = CoroutineScope(Dispatchers.Main).launch {
            emitter.onNext(UpdateGraphicConfig(showHeader = false))
            kotlinx.coroutines.flow.combine(appContext.scrollConfigFlow().map { it.isEnabled }.distinctUntilChanged(),
                PanelNight.of(context, config.preview)) { on, night -> on to night }.distinctUntilChanged().collect { (on, night) ->
                // the Switches field's panel (karoopanels, Andrea 17/12/2026): ON green, OFF red
                val (w, h) = config.viewSize
                val m = PanelModel(w = w, h = h, wants = PanelLayout.Wants(side = false, bar = false, graph = false),
                    title = "AUTO LOOP", text = if (on) "ON" else "OFF", template = "OFF", align = Align.CENTER,
                    font = NumberFont.CONDENSED, digitH = 0f, textZone = if (on) 3 else 5, missing = false, side = emptyList(),
                    bar = null, graph = null, edge = if (on) 3 else 5, split = null, night = night)
                emitter.updateView(PanelView.field(context, m.copy(digitH = PanelView.digitHeight(context, m)), band = false))
            }
        }
        emitter.setCancellable { job.cancel() }
    }
}
