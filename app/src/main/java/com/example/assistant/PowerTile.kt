package com.example.assistant

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Плитка «Режим Frend» в шторке: нажатие переключает Экономный → Обычный → Максимум. */
class PowerTile : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        val levels = PowerMode.levels
        val next = levels[(levels.indexOf(PowerMode.chosen(this)) + 1) % levels.size]
        PowerMode.set(this, next)
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val chosen = PowerMode.chosen(this)
        val eff = PowerMode.current(this)
        t.label = "Frend: ${Modes.powerShort(chosen)}"
        t.state = if (chosen == PowerMode.ECO) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) t.subtitle = if (eff != chosen) "сейчас ${Modes.powerShort(eff).lowercase()}" else "режим питания"
        t.updateTile()
    }
}
