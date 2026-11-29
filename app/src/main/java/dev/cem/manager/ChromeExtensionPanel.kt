package dev.cem.manager

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** A platform dialog hosted in the current Chrome Activity, with no Compose or WebView. */
@Suppress("UseSwitchCompatOrMaterialCode")
internal object ChromeExtensionPanel {
    // Accessed only on the Chrome UI thread; neither key nor value keeps an Activity alive.
    private val opened = WeakHashMap<Activity, WeakReference<AlertDialog>>()

    // The host Context intentionally cannot resolve module resource IDs; labels use its locale.
    @SuppressLint("SetTextI18n")
    fun show(activity: Activity, client: ChromeManagerClient) {
        check(android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
        if (activity.isFinishing || activity.isDestroyed || opened[activity]?.get()?.isShowing == true) return
        val zh = activity.resources.configuration.locales[0]?.language == "zh"
        fun label(chinese: String, english: String) = if (zh) chinese else english
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
        fun text(value: String, size: Float) = TextView(activity).apply { text = value; textSize = size }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(10), dp(24), dp(12))
        }
        val state = text(label("正在连接 CEM…", "Connecting to CEM…"), 14f)
        val rowsView = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(state)
        content.addView(rowsView)
        val scroll = ScrollView(activity).apply { addView(content) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(label("扩展程序", "Extensions"))
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(label("安装", "Install"), null)
            .setPositiveButton(label("管理", "Manage"), null)
            .create()
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityDestroyed(ended: Activity) {
                if (ended === activity) dialog.dismiss()
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }
        dialog.setOnDismissListener {
            opened.remove(activity)
            activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
            scope.cancel()
        }
        dialog.show()
        opened[activity] = WeakReference(dialog)
        activity.application.registerActivityLifecycleCallbacks(lifecycle)

        fun open(install: Boolean) {
            if (client.openManager(activity, install)) dialog.dismiss()
            else state.text = label("无法打开 CEM，请从系统启动器打开。", "Couldn't open CEM. Open it from the launcher.")
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { open(true) }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { open(false) }

        var updating = false
        var toggles = emptyList<Switch>()
        fun render(rows: List<HostRow>) {
            rowsView.removeAllViews()
            state.text = if (rows.isEmpty()) {
                label("未安装扩展。当前宿主不支持运行扩展。", "No extensions installed. This host cannot run extensions.")
            } else label(
                "当前宿主不支持运行扩展，无法判断此页面的匹配状态。",
                "This host cannot run extensions or determine matches for this page.",
            )
            toggles = rows.map { row ->
                val item = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                }
                row.icon?.let { icon ->
                    item.addView(ImageView(activity).apply {
                        setImageBitmap(icon)
                        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
                }
                item.addView(text(row.name, 16f).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(null, Typeface.NORMAL)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val toggle = Switch(activity).apply {
                    contentDescription = row.name
                    isChecked = row.enabled
                    isEnabled = !updating
                    minWidth = dp(48)
                    minHeight = dp(48)
                }
                item.addView(toggle)
                rowsView.addView(item)
                toggle.setOnClickListener {
                    if (updating) return@setOnClickListener
                    val desired = toggle.isChecked
                    toggle.isChecked = row.enabled // publish only a confirmed owner state
                    updating = true
                    toggles.forEach { it.isEnabled = false }
                    scope.launch {
                        try {
                            client.setEnabled(row, desired)
                            render(client.list())
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            state.text = label("未能同步 CEM 状态：", "Couldn't sync with CEM: ") + managerErrorCode(error)
                        } finally {
                            updating = false
                            toggles.forEach { it.isEnabled = true }
                        }
                    }
                }
                toggle
            }
        }
        scope.launch {
            client.changes.collect {
                try {
                    render(client.list())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    rowsView.removeAllViews()
                    toggles = emptyList()
                    state.text = label(
                        "未连接 CEM。可从系统启动器打开 CEM 管理扩展。",
                        "CEM is not connected. Use the launcher to manage extensions.",
                    ) + " (${managerErrorCode(error)})"
                }
            }
        }
    }
}
