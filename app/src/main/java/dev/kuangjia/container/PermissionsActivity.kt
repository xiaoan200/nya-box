package dev.kuangjia.container

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton

class PermissionsActivity : ManagerActivity() {
    private val groups = ManagerPermissions.groups(Build.VERSION.SDK_INT)
    private val rows = mutableListOf<Pair<ManagerPermissions.Group, PreferenceViews.Row>>()
    private lateinit var requestAll: MaterialButton
    private lateinit var resultText: TextView
    private lateinit var overlayRow: PreferenceViews.Row
    private var requesting = false
    private var requestOverlayAfterRuntime = false
    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        requesting = false
        refresh()
        resultText.text = if (ManagerPermissions.missing(groups, ::granted).isEmpty()) "常用权限已授权"
            else "申请已结束。未授权的项目可单独申请，或到系统设置中调整。"
        if (requestOverlayAfterRuntime) {
            requestOverlayAfterRuntime = false
            openOverlayPermissionSettings()
        }
    }

    private fun granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        requesting = state?.getBoolean("requesting-permissions") ?: false
        requestOverlayAfterRuntime = state?.getBoolean("request-overlay-after-runtime") ?: false
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ui = PreferenceViews(this)
        val root = ui.column().apply { setBackgroundColor(getColor(R.color.ui_surface)) }
        val scroll = NestedScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(28)) }
        body.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            setBackgroundResource(R.drawable.about_back_background)
            imageTintList = ColorStateList.valueOf(getColor(R.color.ui_onSurfaceVariant))
            contentDescription = "返回上一页"
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
        body.addView(ui.label("权限管理", 38f).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16); bottomMargin = ui.dp(12) })
        body.addView(ui.label("为导入应用使用通知、存储、相机等功能授予权限。", 14f),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(16) })
        requestAll = MaterialButton(this).apply {
            text = "申请常用权限"
            isAllCaps = false
            minHeight = ui.dp(48)
            setOnClickListener { ask(groups) }
        }
        body.addView(requestAll, LinearLayout.LayoutParams(-1, -2))
        resultText = ui.label("点击下方项目也可单独申请。", 14f).apply {
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(resultText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8); bottomMargin = ui.dp(20) })
        groups.forEachIndexed { index, group ->
            val row = ui.row(group.title, group.summary, R.drawable.ic_shield,
                value = ManagerPermissions.status(group, ::granted), action = { ask(listOf(group)) })
            rows += group to row
            body.addView(ui.card(first = index == 0).apply { addView(row.content) })
        }
        overlayRow = ui.row("悬浮窗", "允许导入的应用或模块显示在其他应用上层", R.drawable.ic_shield,
            value = overlayStatus(), action = { openOverlayPermissionSettings() })
        body.addView(ui.card(last = true).apply { addView(overlayRow.content) })
        body.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "打开系统权限设置"
            isAllCaps = false
            minHeight = ui.dp(48)
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16) })
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        setBackContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light
        }
        ViewCompat.requestApplyInsets(root)
        refresh()
        if (state == null) {
            val requestCommon = intent.getBooleanExtra("request-common-permissions", false)
            val requestOverlay = intent.getBooleanExtra("request-overlay-permission", false)
            intent.removeExtra("request-common-permissions")
            intent.removeExtra("request-overlay-permission")
            if (requestCommon || requestOverlay) root.post {
                if (isFinishing || isDestroyed) return@post
                val missing = if (requestCommon) ManagerPermissions.missing(groups, ::granted) else emptyList()
                val overlayMissing = requestOverlay && !Settings.canDrawOverlays(this)
                if (missing.isNotEmpty()) {
                    requestOverlayAfterRuntime = overlayMissing
                    ask(groups)
                } else if (overlayMissing) {
                    openOverlayPermissionSettings()
                } else if (requestCommon) {
                    resultText.text = "常用权限已授权"
                }
            }
        }
    }

    private fun ask(selected: List<ManagerPermissions.Group>) {
        if (requesting) return
        val missing = ManagerPermissions.missing(selected, ::granted)
        if (missing.isEmpty()) { resultText.text = "所选权限已授权"; return }
        requesting = true
        refresh()
        request.launch(missing.toTypedArray())
    }

    private fun refresh() {
        if (!::requestAll.isInitialized) return
        requestAll.isEnabled = !requesting
        rows.forEach { (group, row) ->
            row.value.text = ManagerPermissions.status(group, ::granted)
            row.bind(!requesting, null)
        }
        if (::overlayRow.isInitialized) {
            overlayRow.value.text = overlayStatus()
            overlayRow.bind(!requesting, null)
        }
    }

    private fun overlayStatus() = if (Settings.canDrawOverlays(this)) "已允许" else "未授权"

    private fun openOverlayPermissionSettings() {
        if (Settings.canDrawOverlays(this)) {
            resultText.text = "悬浮窗权限已允许"
            refresh()
            return
        }
        resultText.text = "请在系统设置中允许悬浮窗；返回后会更新授权状态。"
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    override fun onResume() { super.onResume(); refresh() }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requesting-permissions", requesting)
        outState.putBoolean("request-overlay-after-runtime", requestOverlayAfterRuntime)
        super.onSaveInstanceState(outState)
    }
}
