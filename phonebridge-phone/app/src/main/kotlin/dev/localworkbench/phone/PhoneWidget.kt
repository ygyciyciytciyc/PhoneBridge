package dev.localworkbench.phone

import androidx.core.net.toUri

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.view.View
import android.widget.RemoteViews

class PhoneWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context, manager, ids)
    companion object {
        fun pin(a: MainActivity) {
            val manager = AppWidgetManager.getInstance(a)
            if (!manager.isRequestPinAppWidgetSupported || !manager.requestPinAppWidget(ComponentName(a,PhoneWidget::class.java),null,null))
                a.notice = "Use your launcher's widget picker to add PhoneBridge Phone"
        }
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, PhoneWidget::class.java))
            if (ids.isNotEmpty()) render(context, manager, ids)
        }
        private fun render(c: Context, manager: AppWidgetManager, ids: IntArray) {
            val e = (c.applicationContext as PhoneApp).calls.current()
            val views = RemoteViews(c.packageName, R.layout.phone_widget)
            views.setTextViewText(R.id.widget_title, e?.let { phaseLabel(it.state) } ?: "PhoneBridge Phone")
            val open = PendingIntent.getActivity(c, 0, Intent(c, if(e==null) MainActivity::class.java else CallActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_title, open)
            for ((button, action) in listOf(R.id.widget_answer to "answer", R.id.widget_decline to "decline")) {
                views.setViewVisibility(button, if (e?.incoming==true) View.VISIBLE else View.GONE)
                if (e?.incoming==true) views.setOnClickPendingIntent(button, PendingIntent.getBroadcast(c, 0, Intent(c,CallAction::class.java)
                    .setAction(action).setData(("phonebridgephone://call/" + e.id).toUri()),PendingIntent.FLAG_IMMUTABLE))
            }
            manager.updateAppWidget(ids, views)
        }
    }
}
