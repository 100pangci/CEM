package dev.cem.manager

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.cem.runtime.install.InstallException
import dev.cem.runtime.install.crx.ChromeWebStore
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** User consent in a Chrome Activity. The manager owns the downloaded package and its preview. */
internal object ChromeStoreInstallDialog {
    @SuppressLint("SetTextI18n")
    fun show(
        activity: Activity,
        client: ChromeManagerClient,
        scope: CoroutineScope,
        initialId: String?,
        onInstalled: (String) -> Unit,
    ): AlertDialog {
        val chinese = activity.resources.configuration.locales[0]?.language == "zh"
        fun label(zh: String, en: String) = if (chinese) zh else en
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        fun text(value: String, bold: Boolean = false) = TextView(activity).apply {
            text = value
            textSize = 14f
            setPadding(0, dp(4), 0, dp(4))
            if (bold) setTypeface(null, Typeface.BOLD)
        }
        val reference = EditText(activity).apply {
            hint = label("官方商店链接或扩展 ID", "Official store link or extension ID")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(1024))
            setText(initialId.orEmpty())
        }
        val status = text(label("安装前可查看扩展信息和权限。", "Review extension details and permissions before installing."))
        val previewBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(reference)
        content.addView(status)
        content.addView(previewBody)
        val fetchLabel = label("获取并预览", "Fetch and preview")
        val dialog = AlertDialog.Builder(activity)
            .setTitle(label("从 Chrome 应用商店安装", "Install from Chrome Web Store"))
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(fetchLabel, null)
            .create()

        var request: String? = null
        var task: Job? = null
        var preview: HostStorePreview? = null
        val grants = mutableSetOf<String>()
        dialog.setOnDismissListener {
            task?.cancel()
            request?.let(client::discardStore)
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.show()
        val action = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)

        fun renderPreview(details: HostStorePreview) {
            fun section(title: String, items: List<String>) {
                if (items.isEmpty()) return
                previewBody.addView(text(title, bold = true))
                previewBody.addView(text(items.joinToString("\n")))
            }
            preview = details
            reference.visibility = View.GONE
            status.text = label("来源为 Chrome 应用商店，发布签名已验证。", "Chrome Web Store publisher signature verified.")
            previewBody.addView(text(details.name, bold = true))
            previewBody.addView(text("${details.version} · MV${details.manifestVersion}\n${details.extensionId}"))
            details.description?.takeIf(String::isNotBlank)?.let {
                previewBody.addView(text(label("扩展自述", "Extension description"), bold = true))
                previewBody.addView(text(it).apply {
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            section(label("匹配的网站", "Matching sites"), details.matches)
            section(label("排除的网站", "Excluded sites"), details.excludeMatches)
            section(label("脚本运行时机", "Script timing"), details.timings)
            section(label("声明的网站权限（不代表已授权）", "Declared site access (not granted)"), details.declaredHosts)
            section(label("当前不可授予的权限", "Permissions not available for grant"), details.unavailablePermissions)
            section(label("可选权限（仅展示）", "Optional permissions (shown only)"), details.optionalPermissions)
            section(label("尚不可用的清单功能", "Manifest features not yet available"), details.compatibilityGaps)
            previewBody.addView(text(label("可授予的权限", "Permissions available for grant"), bold = true))
            if (details.permissions.isEmpty()) {
                previewBody.addView(text(label("无额外权限", "No additional permissions")))
            }
            details.permissions.forEach { permission ->
                previewBody.addView(CheckBox(activity).apply {
                    text = permission
                    setOnCheckedChangeListener { _, selected ->
                        if (selected) grants.add(permission) else grants.remove(permission)
                    }
                })
            }
            previewBody.addView(text(label(
                "扩展将保存到 CEM，安装后默认停用。当前 Chrome 宿主不支持执行扩展。",
                "CEM saves the extension disabled. This Chrome host cannot currently run extensions.",
            )))
            previewBody.visibility = View.VISIBLE
            action.text = label("确认安装", "Confirm installation")
        }

        fun showError(error: Exception) {
            request?.let(client::discardStore)
            request = null
            preview = null
            grants.clear()
            previewBody.removeAllViews()
            previewBody.visibility = View.GONE
            reference.visibility = View.VISIBLE
            val code = managerErrorCode(error)
            status.text = when (code) {
                "STORE_DNS" -> label("CEM 无法解析 Chrome 应用商店的分发域名。检查 CEM 的网络和 DNS 后再试（STORE_DNS）。", "CEM could not resolve the Chrome Web Store distribution host. Check CEM’s network and DNS, then try again (STORE_DNS).")
                "STORE_TIMEOUT" -> label("连接商店或下载超时。检查 CEM 的网络后再试（STORE_TIMEOUT）。", "The store request or download timed out. Check CEM’s network and try again (STORE_TIMEOUT).")
                "STORE_TLS" -> label("未能与商店建立或维持安全连接（STORE_TLS）。", "The secure connection to the store failed (STORE_TLS).")
                "STORE_NETWORK" -> label("未能从应用商店获取数据。检查 CEM 的网络后再试（STORE_NETWORK）。", "CEM could not retrieve data from the store. Check its network and try again (STORE_NETWORK).")
                "STORE_UNAVAILABLE" -> label("商店未返回可验证的安装包（STORE_UNAVAILABLE）。", "The store did not return a verifiable package (STORE_UNAVAILABLE).")
                "STORE_NO_UPDATE" -> label("商店未提供适用的安装包（STORE_NO_UPDATE）。", "The store did not offer a compatible package (STORE_NO_UPDATE).")
                "ALREADY_INSTALLED" -> label("这个扩展已安装。", "This extension is already installed.")
                else -> label("安装未完成（$code）。", "Installation did not complete ($code).")
            }
            action.text = fetchLabel
        }

        action.setOnClickListener {
            val details = preview
            if (details != null) {
                val id = checkNotNull(request)
                val selected = grants.toSet()
                action.isEnabled = false
                cancel.isEnabled = false
                dialog.setCancelable(false)
                for (index in 0 until previewBody.childCount) previewBody.getChildAt(index).isEnabled = false
                task = scope.launch {
                    try {
                        client.confirmStore(id, selected)
                        request = null
                        onInstalled(details.name)
                        dialog.dismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        showError(error)
                    } finally {
                        dialog.setCancelable(true)
                        cancel.isEnabled = true
                        action.isEnabled = true
                    }
                }
                return@setOnClickListener
            }

            val extensionId = try {
                ChromeWebStore.parseReference(reference.text.toString())
            } catch (_: InstallException) {
                reference.error = label("请输入有效的官方商店链接或扩展 ID。", "Enter a valid official store link or extension ID.")
                return@setOnClickListener
            }
            val id = UUID.randomUUID().toString()
            request = id
            reference.error = null
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(reference.windowToken, 0)
            reference.isEnabled = false
            action.isEnabled = false
            status.text = label("正在下载并验证签名…", "Downloading and verifying the signature…")
            task = scope.launch {
                try {
                    renderPreview(client.fetchStorePreview(id, extensionId))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    showError(error)
                } finally {
                    reference.isEnabled = true
                    action.isEnabled = true
                }
            }
        }
        return dialog
    }
}
