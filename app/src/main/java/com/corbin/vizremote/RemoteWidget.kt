package com.corbin.vizremote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.RemoteViews
import android.widget.Toast

/**
 * The home screen widget: six keys, no app to open.
 *
 * Everything here is RemoteViews, which only knows the basic view set, so none
 * of the app's drawn controls can appear -- no ring, no rocker, no haptics on
 * press. What is left is the handful of keys worth having on a home screen:
 * the ones you press while already looking at the TV rather than at the phone.
 *
 * It holds no state of its own and declares no update period. The only thing
 * that can change is which TV it points at, and the app says when that happens.
 */
class RemoteWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { mgr.updateAppWidget(it, build(ctx)) }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        // Every other broadcast the provider gets, APPWIDGET_UPDATE included,
        // carries no key and falls out here.
        val name = intent.getStringExtra(EXTRA_KEY) ?: return
        val tv = currentTv(ctx) ?: return toast(ctx, "Set the app up first")

        // A receiver is dead the moment onReceive returns, and this has to
        // outlive it: goAsync() buys about ten seconds, and one key press on a
        // LAN wants a tenth of that.
        val done = goAsync()
        Thread {
            try {
                tv.remote().key(name)
            } catch (e: Exception) {
                Log.e("VizRemote", "widget key $name failed", e)
                // The widget has no footer to report into, so this is the only
                // way the failure reaches anyone.
                Handler(Looper.getMainLooper()).post { toast(ctx, "Can't reach ${tv.label}") }
            } finally {
                done.finish()
            }
        }.start()
    }

    private fun toast(ctx: Context, m: String) =
        Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()

    private fun build(ctx: Context) =
        RemoteViews(ctx.packageName, R.layout.widget_remote).apply {
            val tv = currentTv(ctx)
            setTextViewText(R.id.widget_title, tv?.label ?: "Tap to set up a TV")
            setOnClickPendingIntent(
                R.id.widget_title,
                PendingIntent.getActivity(
                    ctx, 0, Intent(ctx, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            KEYS_ON_WIDGET.forEach { (id, key) -> setOnClickPendingIntent(id, press(ctx, key)) }
        }

    /**
     * One PendingIntent per key.
     *
     * The data Uri is what keeps them apart. Two PendingIntents differing only
     * in their extras are the *same* PendingIntent as far as the system is
     * concerned, so without it every button would send whichever key was
     * registered last.
     */
    private fun press(ctx: Context, key: String): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0,
        Intent(ctx, RemoteWidget::class.java)
            .setData(Uri.parse("vizremote://key/$key"))
            .putExtra(EXTRA_KEY, key),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    companion object {
        private const val EXTRA_KEY = "key"

        /** Both brands have all six; a Roku treats play and pause as one toggle. */
        private val KEYS_ON_WIDGET = listOf(
            R.id.key_vol_down to "VOL_DOWN",
            R.id.key_vol_up to "VOL_UP",
            R.id.key_mute to "MUTE_TOGGLE",
            R.id.key_pause to "PAUSE",
            R.id.key_play to "PLAY",
            R.id.key_power to "POW_TOGGLE",
        )

        /** Redraws every placed widget, after the app switches or renames a TV. */
        fun refresh(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, RemoteWidget::class.java))
            if (ids.isNotEmpty()) RemoteWidget().onUpdate(ctx, mgr, ids)
        }
    }
}
