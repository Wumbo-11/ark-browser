package dev.vis.ark.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import dev.vis.ark.MainActivity
import dev.vis.ark.R
import dev.vis.ark.data.Prefs

/** Home-screen search bar: tap to search in Ark, or the mask for a private tab. */
class SearchWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val v = RemoteViews(ctx.packageName, R.layout.widget_search)
        v.setOnClickPendingIntent(R.id.widget_search_root, open(ctx, "dev.vis.ark.NEW_TAB", 1))
        v.setOnClickPendingIntent(R.id.widget_private, open(ctx, "dev.vis.ark.NEW_PRIVATE", 2))
        mgr.updateAppWidget(ids, v)
    }

    private fun open(ctx: Context, action: String, code: Int) = PendingIntent.getActivity(
        ctx, code, Intent(ctx, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** Home-screen grid of pinned sites. Refreshed whenever a pin is added or removed. */
class PinsWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        Prefs.init(ctx)
        for (id in ids) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_pins)
            v.setRemoteAdapter(R.id.widget_pins_grid, Intent(ctx, PinsWidgetService::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).also { it.data = Uri.parse(it.toUri(Intent.URI_INTENT_SCHEME)) })
            v.setEmptyView(R.id.widget_pins_grid, R.id.widget_pins_empty)
            val template = PendingIntent.getActivity(
                ctx, 3, Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            v.setPendingIntentTemplate(R.id.widget_pins_grid, template)
            mgr.updateAppWidget(id, v)
        }
        mgr.notifyAppWidgetViewDataChanged(ids, R.id.widget_pins_grid)
    }

    companion object {
        /** Called when the pins change. */
        fun refresh(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = runCatching { mgr.getAppWidgetIds(ComponentName(ctx, PinsWidget::class.java)) }.getOrNull() ?: return
            if (ids.isNotEmpty()) mgr.notifyAppWidgetViewDataChanged(ids, R.id.widget_pins_grid)
        }
    }
}

class PinsWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = object : RemoteViewsFactory {
        private var pins: List<dev.vis.ark.data.Pin> = emptyList()
        override fun onCreate() { Prefs.init(applicationContext) }
        override fun onDataSetChanged() { pins = Prefs.pinsSnapshot(applicationContext) }
        override fun onDestroy() {}
        override fun getCount() = pins.size
        override fun getViewAt(position: Int): RemoteViews {
            val p = pins.getOrNull(position) ?: return RemoteViews(packageName, R.layout.widget_pin_item)
            val host = runCatching { Uri.parse(p.url).host?.removePrefix("www.") }.getOrNull().orEmpty()
            val v = RemoteViews(packageName, R.layout.widget_pin_item)
            v.setTextViewText(R.id.widget_pin_letter, (p.title.ifBlank { host }.firstOrNull { it.isLetterOrDigit() } ?: '•').uppercase())
            v.setTextViewText(R.id.widget_pin_title, p.title.ifBlank { host })
            v.setOnClickFillInIntent(R.id.widget_pin, Intent().setData(Uri.parse(p.url)))
            return v
        }
        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount() = 1
        override fun getItemId(position: Int) = position.toLong()
        override fun hasStableIds() = false
    }
}
