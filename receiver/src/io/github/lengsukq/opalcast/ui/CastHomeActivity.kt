package io.github.lengsukq.opalcast.ui

import android.app.Activity
import io.github.lengsukq.opaldesk.net.Ipv6PairingLink
import io.github.lengsukq.opaldesk.net.Ipv6QrScanActivity
import io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.text.TextWatcher
import android.text.Editable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.lengsukq.opalcast.BuildConfig
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.compat.AndroidApiCompat
import io.github.lengsukq.opalcast.net.DiscoveredHostPeer
import io.github.lengsukq.opalcast.net.OpalCastClient
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.PeerDiscoveryManager
import io.github.lengsukq.opalcast.net.UsbTetherDiscovery
import io.github.lengsukq.opalcast.policy.ReceiverPolicy
import io.github.lengsukq.opalcast.policy.UsbTetherPolicy
import io.github.lengsukq.opalcast.prefs.ReceiverLocalePolicy
import io.github.lengsukq.opalcast.prefs.ReceiverPrefs

/**
 * OpalCast Companion Receiver Home Console (Android 5.0–17, universal 32/64-bit).
 * Pure Android Framework Views with Emerald-Teal Liquid Glass visual identity.
 */
class CastHomeActivity : Activity() {
    companion object {
        private const val REQ_LOCAL_NET = 201
        private const val REQ_IPV6_QR = 202
    }

    private lateinit var rootScroll: ScrollView
    private lateinit var contentColumn: LinearLayout
    private lateinit var localNetBanner: LinearLayout
    private lateinit var activeFloatingBanner: LinearLayout
    private lateinit var activeFloatingTitle: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var usbSectionCard: LinearLayout
    private lateinit var usbPeersContainer: LinearLayout
    private lateinit var usbScanStatus: TextView
    private lateinit var manualInput: EditText
    private lateinit var recentContainer: LinearLayout
    private lateinit var codecStatusText: TextView

    private var discoveredPeers: List<DiscoveredHostPeer> = emptyList()
    private var usbPeers: List<UsbTetherPolicy.DiscoveredUsbTetherPeer> = emptyList()
    private var usbScanning = false
    private var workspacePage = 0
    private var workspaceBackCallback: Any? = null
    private data class WorkspaceDevice(val title: String, val host: String, val port: Int)
    private var selectedDevice: WorkspaceDevice? = null
    private var deviceListScrollY = 0
    private var returnFocusTag: String? = null
    private lateinit var deviceDetail: LinearLayout
    private lateinit var selectPage: (Int) -> Unit
    private var settingsQuery = ""
    private var deviceLayout = 1
    private var discoveredRenderKey: List<Any>? = null
    private var usbRenderKey: List<Any>? = null
    private var deviceQuery = ""

    private fun matchesDevice(vararg values: String): Boolean = deviceQuery.trim().split(Regex("\\s+")).all { term ->
        values.any { it.contains(term, ignoreCase = true) }
    }
    private var activeFloating: FloatingCastService.ActiveFloatingInfo? = null

    private val peerListener: (List<DiscoveredHostPeer>) -> Unit = { list ->
        discoveredPeers = list
        renderDiscoveredPeers()
    }
    private val usbListener: (List<UsbTetherPolicy.DiscoveredUsbTetherPeer>, Boolean) -> Unit = { list, scanning ->
        usbPeers = list
        usbScanning = scanning
        renderUsbPeers()
    }
    private val floatingListener: (FloatingCastService.ActiveFloatingInfo?) -> Unit = { info ->
        activeFloating = info
        renderActiveFloatingBanner()
    }
    private val backgroundDeviceListener: () -> Unit = {
        selectedDevice?.let { renderDeviceWorkspace(it) }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ReceiverLocalePolicy.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceLayout = ReceiverPrefs.getWorkspaceLayout(this)
        buildContent()
    }

    override fun onStart() {
        super.onStart()
        PeerDiscoveryManager.addListener(peerListener)
        UsbTetherDiscovery.addListener(usbListener)
        FloatingCastService.addStateListener(floatingListener)
        BackgroundDevicePool.addListener(backgroundDeviceListener)
        refreshDiscoveryState()
    }

    override fun onStop() {
        PeerDiscoveryManager.removeListener(peerListener)
        UsbTetherDiscovery.removeListener(usbListener)
        FloatingCastService.removeStateListener(floatingListener)
        BackgroundDevicePool.removeListener(backgroundDeviceListener)
        PeerDiscoveryManager.stopBrowsing()
        if (!ReceiverPrefs.isUsbTetherEnabled(this)) {
            UsbTetherDiscovery.stop()
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val pal = OpalCastTheme.resolve(this)
        AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)
        renderRecentPeers()
        refreshDiscoveryState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val pal = OpalCastTheme.resolve(this)
            AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildUi()
    }

    @Deprecated("Activity result retained for Android 5 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IPV6_QR || resultCode != RESULT_OK) return
        val link = Ipv6PairingLink.parse(data?.getStringExtra(Ipv6QrScanActivity.EXTRA_RESULT))
        if (link == null || Ipv6PairingLink.isLocalNumericAddress(link.host)) {
            Toast.makeText(this, getString(R.string.home_invalid_ip_toast), Toast.LENGTH_SHORT).show()
            return
        }
        Ipv6TlsPinStore.stageInvite(link)
        manualInput.setText(Ipv6PairingLink.formatEndpoint(link.host, link.port))
        launchViewer(link.host, link.port, link.host, OpalCastClient.DISPLAY_MODE_DEX)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCAL_NET) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                refreshDiscoveryState()
            } else {
                Toast.makeText(this, getString(R.string.home_local_net_denied_toast), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshDiscoveryState() {
        val hasLocalNet = AndroidApiCompat.hasLocalNetworkPermission(this)
        localNetBanner.visibility = if (hasLocalNet) View.GONE else View.VISIBLE
        if (hasLocalNet) {
            PeerDiscoveryManager.startBrowsing(this)
        }
        val usbOn = ReceiverPrefs.isUsbTetherEnabled(this)
        usbSectionCard.visibility = if (usbOn) View.VISIBLE else View.GONE
        if (usbOn) {
            UsbTetherDiscovery.start(this)
        } else {
            UsbTetherDiscovery.stop()
        }
    }

    private fun buildContent() {
        val pal = OpalCastTheme.resolve(this)
        discoveredRenderKey = null
        usbRenderKey = null

        rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFillViewport = true
            // Keep clipToPadding = true so scrolled cards never collide visually with status bar icons.
            clipToPadding = true
        }
        val wide = resources.configuration.screenWidthDp >= 720
        val shell = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            background = OpalCastTheme.ambientCanvasBackground(this@CastHomeActivity, pal)
        }
        AndroidApiCompat.applySafeAreaPadding(shell)
        contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
        }

        // ---- Hero Brand Card ----
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            elevation = dp(2).toFloat()
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val appIcon = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        brandRow.addView(appIcon, LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(12) })

        val brandTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        titleLine.addView(
            OpalCastTheme.buildBadge(this, "v${BuildConfig.VERSION_NAME}", pal.chipBg, pal.inkSecondary, pal.border),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            },
        )
        titleLine.addView(
            OpalCastTheme.buildBadge(this, getString(R.string.home_join_qq_badge), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent).apply {
                isClickable = true
                isFocusable = true
                setOnClickListener { joinCastCommunityQqGroup(this@CastHomeActivity) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
            },
        )
        brandTextCol.addView(titleLine)
        brandTextCol.addView(TextView(this).apply {
            text = getString(R.string.home_subtitle)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        brandRow.addView(brandTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heroCard.addView(brandRow)

        val hwSummary = AndroidApiCompat.probeLocalHardwareDecoders()
        val badgesScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val badgesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val abiInfo = AndroidApiCompat.primaryAbiInfo()
        val abiLabel = when {
            abiInfo == null -> getString(R.string.home_abi_unknown)
            abiInfo.is64Bit -> getString(R.string.home_abi_64_fmt, abiInfo.abi)
            else -> getString(R.string.home_abi_32_fmt, abiInfo.abi)
        }
        val apiLabel = getString(R.string.home_api_badge_fmt, Build.VERSION.RELEASE, Build.VERSION.SDK_INT)
        val codecTag = when {
            hwSummary.hasHardwareHevc -> getString(R.string.home_codec_badge_hevc_h264)
            hwSummary.hasHardwareAvc -> getString(R.string.home_codec_badge_h264_fallback)
            else -> getString(R.string.home_codec_badge_sw)
        }
        for ((i, pair) in listOf(
            abiLabel to Pair(pal.accentSoft, pal.accent),
            apiLabel to Pair(pal.secondarySoft, pal.secondaryAccent),
            codecTag to Pair(pal.chipBg, pal.inkSecondary),
        ).withIndex()) {
            badgesRow.addView(
                OpalCastTheme.buildBadge(this, pair.first, pair.second.first, pair.second.second),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) leftMargin = dp(7)
                },
            )
        }
        badgesScroll.addView(badgesRow)
        heroCard.addView(badgesScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        contentColumn.addView(heroCard)

        // ---- Android 17 Local Network Permission Banner ----
        localNetBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.amberSoft, 16, pal.amber, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        localNetBanner.addView(
            TextView(this).apply {
                text = getString(R.string.home_local_net_banner)
                setTextColor(pal.inkPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) },
        )
        localNetBanner.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_local_net_grant), pal.amber, Color.WHITE) {
                AndroidApiCompat.requestRuntimePermissions(
                    this,
                    arrayOf(AndroidApiCompat.PERMISSION_ACCESS_LOCAL_NETWORK),
                    REQ_LOCAL_NET,
                )
            },
        )
        contentColumn.addView(localNetBanner, cardMargins())

        // ---- Active Floating Window Banner ----
        activeFloatingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.accentSoft, 16, pal.accentBorder, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        activeFloatingTitle = TextView(this).apply {
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        activeFloatingBanner.addView(activeFloatingTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        activeFloatingBanner.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_floating_close), pal.dangerSoft, pal.danger, pal.danger) {
                FloatingCastService.stop(this)
            },
        )
        contentColumn.addView(activeFloatingBanner, cardMargins())

        // Devices and preferences share the same live controllers, but occupy distinct pages.
        val workspaceTabs = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        val deviceWorkspace = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        val deviceColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val connectionColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val settingsColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun workspaceColumnParams(first: Boolean) = if (wide) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (first) marginEnd = dp(12)
            }
        } else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        deviceWorkspace.addView(deviceColumn, workspaceColumnParams(true))
        deviceWorkspace.addView(connectionColumn, workspaceColumnParams(false))
        contentColumn.addView(deviceWorkspace)
        contentColumn.addView(settingsColumn)
        deviceDetail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        contentColumn.addView(deviceDetail)
        val tabs = listOf(getString(R.string.home_discover_title), getString(R.string.home_settings_title)).map { title ->
            OpalCastTheme.buildPillButton(this, title, pal.bgCard, pal.inkSecondary) {}
        }
        fun selectWorkspacePage(page: Int) {
            workspacePage = page
            // Hardware/codec badges belong to settings, not between a device and its actions.
            badgesScroll.visibility = if (page == 1) View.VISIBLE else View.GONE
            heroCard.visibility = if (page == 0 && selectedDevice != null) View.GONE else View.VISIBLE
            syncWorkspaceBackCallback()
            deviceWorkspace.visibility = if (page == 0 && selectedDevice == null) View.VISIBLE else View.GONE
            deviceDetail.visibility = if (page == 0 && selectedDevice != null) View.VISIBLE else View.GONE
            settingsColumn.visibility = if (page == 1) View.VISIBLE else View.GONE
            tabs.forEachIndexed { index, button ->
                val selected = index == page
                button.isSelected = selected
                button.setTextColor(if (selected) pal.accent else pal.inkSecondary)
                fun updateNavBackground(focused: Boolean) {
                    button.background = OpalCastTheme.roundedDrawable(this, if (selected) pal.accentSoft else Color.TRANSPARENT, 18, if (focused) pal.accent else Color.TRANSPARENT, if (focused) 2f else 0f)
                }
                button.setOnFocusChangeListener { _, focused -> updateNavBackground(focused) }
                updateNavBackground(button.hasFocus())
            }
        }
        tabs.forEachIndexed { index, button ->
            workspaceTabs.addView(button, if (wide) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            button.setOnClickListener { if (index == 0) selectedDevice = null; selectWorkspacePage(index); rootScroll.scrollTo(0, 0) }
        }
        selectPage = ::selectWorkspacePage
        selectWorkspacePage(workspacePage)

        // ---- Discovered Nearby Host Devices Card ----
        val discoverCard = buildSectionCard(pal, getString(R.string.home_discover_title), getString(R.string.home_discover_subtitle)) { headerRow ->
            headerRow.addView(
                OpalCastTheme.buildPillButton(this, getString(R.string.common_refresh), pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                    PeerDiscoveryManager.restartBrowsing(this)
                    Toast.makeText(this, getString(R.string.home_discover_rescan_toast), Toast.LENGTH_SHORT).show()
                },
            )
        }

        discoverCard.addView(EditText(this).apply {
            hint = getString(R.string.workspace_device_search)
            setTextColor(pal.inkPrimary)
            setHintTextColor(pal.inkMuted)
            isSingleLine = true
            setText(deviceQuery)
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 16, pal.border, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    deviceQuery = s?.toString().orEmpty()
                    renderDiscoveredPeers(); renderUsbPeers(); renderRecentPeers()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }, cardMargins())

        val layoutOptions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val labels = listOf(R.string.workspace_list, R.string.workspace_grid, R.string.workspace_large)
        val layoutButtons = labels.mapIndexed { mode, label ->
            OpalCastTheme.buildPillButton(this, getString(label), pal.bgElevated, pal.inkPrimary, pal.border) {
                deviceLayout = mode
                ReceiverPrefs.setWorkspaceLayout(this, mode)
                rebuildUi()
            }.apply { isSelected = deviceLayout == mode; if (isSelected) setTextColor(pal.accent) }
        }
        layoutButtons.forEach { layoutOptions.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        discoverCard.addView(layoutOptions, cardMargins())
        peersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discoverCard.addView(peersContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        deviceColumn.addView(discoverCard, cardMargins())

        // ---- Optional USB Tethering Beta Card ----
        usbSectionCard = buildSectionCard(pal, getString(R.string.home_usb_title), getString(R.string.home_usb_disclaimer)) { headerRow ->
            headerRow.addView(
                OpalCastTheme.buildPillButton(this, getString(R.string.home_usb_probe), pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                    UsbTetherDiscovery.triggerScanAsync()
                },
            )
        }
        usbScanStatus = TextView(this).apply {
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        usbSectionCard.addView(usbScanStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        usbPeersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        usbSectionCard.addView(usbPeersContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        usbSectionCard.visibility = View.GONE
        deviceColumn.addView(usbSectionCard, cardMargins())

        // ---- Manual IP:Port Connect Card ----
        val manualCard = buildSectionCard(pal, getString(R.string.home_manual_title), getString(R.string.home_manual_subtitle))
        manualCard.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_ipv6_scan_qr), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent) {
                startActivityForResult(Intent(this, Ipv6QrScanActivity::class.java).apply {
                    putExtra(Ipv6QrScanActivity.EXTRA_HINT, getString(R.string.home_ipv6_scan_hint))
                    putExtra(Ipv6QrScanActivity.EXTRA_ERROR, getString(R.string.home_ipv6_camera_error))
                }, REQ_IPV6_QR)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) },
        )
        manualInput = EditText(this).apply {
            hint = getString(R.string.home_manual_hint)
            setHintTextColor(pal.inkMuted)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 16, pal.border, 1f)
            setPadding(dp(16), dp(16), dp(16), dp(14))
        }
        manualCard.addView(manualInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        val manualActions = LinearLayout(this).apply {
            orientation = if (useStackedActions()) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        manualActions.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_cast_desktop), pal.accent, Color.WHITE) {
                connectManual(OpalCastClient.DISPLAY_MODE_DEX)
            },
            actionParams(8),
        )
        manualActions.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_mirror), pal.secondarySoft, pal.secondaryAccent, pal.secondaryAccent) {
                connectManual(OpalCastClient.DISPLAY_MODE_MIRROR)
            },
            actionParams(8),
        )
        manualActions.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_action_app_window), pal.chipBg, pal.inkPrimary, pal.border) {
                openManualAppPicker()
            },
            actionParams(),
        )
        manualCard.addView(manualActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        recentContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        discoverCard.addView(recentContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        connectionColumn.addView(manualCard, cardMargins())
        val allDevicesCard = buildSectionCard(pal, getString(R.string.cast_all_devices), getString(R.string.cast_all_devices_hint))
        allDevicesCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.remote_files_all_tasks), pal.chipBg, pal.inkPrimary, pal.border) {
            startActivity(Intent(this, RemoteTransfersActivity::class.java))
        }, cardMargins())
        allDevicesCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.device_notifications), pal.chipBg, pal.inkPrimary, pal.border) {
            startActivity(Intent(this, DeviceNotificationsActivity::class.java))
        }, cardMargins())
        connectionColumn.addView(allDevicesCard, cardMargins())

        // ---- Settings & Compatibility Card ----
        val settingsCard = buildSectionCard(pal, getString(R.string.home_settings_title), getString(R.string.home_settings_subtitle))

        codecStatusText = TextView(this).apply {
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        settingsCard.addView(codecStatusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        settingsCard.addView(buildCodecSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        settingsCard.addView(TextView(this).apply {
            text = "视频码率（当前：${ReceiverPrefs.formatBitrateLabel(ReceiverPrefs.getPreferredBitrateKbps(this@CastHomeActivity))}）"
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })
        settingsCard.addView(buildCastBitrateSelectorRow(this, pal) { rebuildUi() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        settingsCard.addView(TextView(this).apply {
            text = getString(R.string.home_theme_label)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })
        settingsCard.addView(buildThemeSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        settingsCard.addView(TextView(this).apply {
            text = getString(R.string.home_language_label)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })
        settingsCard.addView(buildLanguageSelectorRow(pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // Connection settings are grouped separately from appearance and language.
        settingsCard.addView(TextView(this).apply {
            text = getString(R.string.workspace_connection_category)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, cardMargins())
        // USB Tether Beta Toggle
        val usbToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.bgElevated, 12, pal.border, 0.8f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val usbLabelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        usbLabelCol.addView(TextView(this).apply {
            text = getString(R.string.home_usb_toggle_title)
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        usbLabelCol.addView(TextView(this).apply {
            text = getString(R.string.home_usb_toggle_subtitle)
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        val usbOn = ReceiverPrefs.isUsbTetherEnabled(this)
        usbToggleRow.addView(usbLabelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        usbToggleRow.addView(
            OpalCastTheme.buildPillButton(
                this,
                getString(if (usbOn) R.string.common_on else R.string.common_off),
                if (usbOn) pal.accentSoft else pal.chipBg,
                if (usbOn) pal.accent else pal.inkSecondary,
                if (usbOn) pal.accentBorder else pal.border,
            ) {
                ReceiverPrefs.setUsbTetherEnabled(this, !usbOn)
                rebuildUi()
            },
        )
        settingsCard.addView(usbToggleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        settingsCard.addView(TextView(this).apply {
            text = getString(R.string.workspace_security_category)
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, cardMargins())
        // Clear auth tokens & signing info
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val shortCert = BuildConfig.RECEIVER_CERT_SHA256.take(12).uppercase().ifBlank { "LOCAL" }
        footerRow.addView(
            TextView(this).apply {
                text = getString(R.string.home_footer_cert_fmt, BuildConfig.VERSION_NAME, shortCert)
                setTextColor(pal.inkMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        footerRow.addView(
            OpalCastTheme.buildPillButton(this, getString(R.string.home_clear_trusted), pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                BackgroundDevicePool.disconnectAll()
                val n = ReceiverPrefs.clearAllPeerAuthTokens(this)
                val msg = if (n > 0) getString(R.string.home_clear_trusted_done_fmt, n) else getString(R.string.home_clear_trusted_empty)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            },
        )
        settingsCard.addView(footerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        val settingsSearch = EditText(this).apply {
            hint = getString(R.string.workspace_settings_search)
            setTextColor(pal.inkPrimary)
            setHintTextColor(pal.inkMuted)
            isSingleLine = true
            background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.inputBg, 16, pal.border, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        fun settingsText(view: View): String = when (view) {
            is TextView -> view.text?.toString().orEmpty()
            is ViewGroup -> (0 until view.childCount).joinToString(" ") { settingsText(view.getChildAt(it)) }
            else -> ""
        }
        val settingsEmpty = TextView(this).apply {
            text = getString(R.string.workspace_no_settings)
            setTextColor(pal.inkMuted)
            visibility = View.GONE
        }
        val settingsGroups = mutableListOf<MutableList<View>>()
        for (index in 1 until settingsCard.childCount) {
            val child = settingsCard.getChildAt(index)
            if (child is TextView || settingsGroups.isEmpty()) settingsGroups.add(mutableListOf())
            settingsGroups.last().add(child)
        }
        settingsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                settingsQuery = s?.toString().orEmpty()
                val q = settingsQuery.trim()
                var count = 0
                for (group in settingsGroups) {
                    val visible = q.isBlank() || q.split(Regex("\\s+")).all { term -> group.any { settingsText(it).contains(term, ignoreCase = true) } }
                    group.forEach { it.visibility = if (visible) View.VISIBLE else View.GONE }
                    if (visible) count++
                }
                settingsEmpty.visibility = if (count == 0 && q.isNotBlank()) View.VISIBLE else View.GONE
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        settingsSearch.setText(settingsQuery)
        settingsColumn.addView(settingsSearch, cardMargins())
        settingsColumn.addView(settingsCard, cardMargins())
        settingsColumn.addView(settingsEmpty, cardMargins())

        // ---- About OpalDesk Host & Open-Source Project Card ----
        settingsColumn.addView(buildCastProjectAboutCard(this, pal), cardMargins())

        rootScroll.addView(contentColumn)
        val navParams = if (wide) LinearLayout.LayoutParams(dp(176), ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(dp(10), dp(10), 0, dp(10)) }
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), dp(8)) }
        if (wide) shell.addView(workspaceTabs, navParams)
        shell.addView(rootScroll, if (wide) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (!wide) shell.addView(workspaceTabs, navParams)
        setContentView(shell)
        selectedDevice?.let { renderDeviceWorkspace(it) }
        AndroidApiCompat.applyHomeEdgeToEdge(this, pal.isDark, pal.bgCanvas)

        updateCodecStatusText()
        renderActiveFloatingBanner()
        renderDiscoveredPeers()
        renderUsbPeers()
        renderRecentPeers()
    }

    private fun buildSectionCard(
        pal: OpalCastPalette,
        title: String,
        subtitle: String,
        headerExtra: ((LinearLayout) -> Unit)? = null,
    ): LinearLayout = buildCastSectionCard(this, pal, title, subtitle, headerExtra).apply {
        background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal)
        elevation = dp(2).toFloat()
    }

    private fun buildCodecSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastCodecSelectorRow(this, pal) { rebuildUi() }

    private fun buildThemeSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastThemeSelectorRow(this, pal) { rebuildUi() }

    private fun buildLanguageSelectorRow(pal: OpalCastPalette): LinearLayout =
        buildCastLanguageSelectorRow(this, pal)

    private fun updateCodecStatusText() {
        val hw = AndroidApiCompat.probeLocalHardwareDecoders()
        val eff = AndroidApiCompat.resolvePreferredCastCodec(ReceiverPrefs.getVideoCodecPref(this)).uppercase()
        val avc = if (hw.hasHardwareAvc) "✓" else "✗"
        val hevc = if (hw.hasHardwareHevc) "✓" else "✗"
        codecStatusText.text = getString(R.string.home_codec_status_fmt, eff, avc, hevc)
    }

    private fun renderActiveFloatingBanner() {
        val info = activeFloating
        if (info == null) {
            activeFloatingBanner.visibility = View.GONE
        } else {
            activeFloatingTitle.text = getString(R.string.home_floating_active_fmt, info.appLabel)
            activeFloatingBanner.visibility = View.VISIBLE
        }
    }

    private fun renderDiscoveredPeers() {
        val visiblePeers = discoveredPeers.filter { matchesDevice(it.displayName, it.host, it.port.toString()) }
        val key = listOf(deviceLayout, deviceQuery, visiblePeers.map { listOf(it.displayName, it.host, it.port, it.shortFingerprint) })
        if (discoveredRenderKey == key) return
        discoveredRenderKey = key
        peersContainer.removeAllViews()
        val pal = OpalCastTheme.resolve(this)
        if (visiblePeers.isEmpty()) {
            peersContainer.addView(TextView(this).apply {
                text = getString(if (deviceQuery.isBlank()) R.string.home_discover_empty else R.string.workspace_no_matches)
                setTextColor(pal.inkMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                background = OpalCastTheme.roundedDrawable(this@CastHomeActivity, pal.bgElevated, 12, pal.border, 0.8f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
            })
            return
        }
        var gridRow: LinearLayout? = null
        for ((index, peer) in visiblePeers.withIndex()) {
            val subtitle = buildString {
                append("${peer.host}:${peer.port}")
                if (peer.shortFingerprint.isNotBlank()) append(getString(R.string.home_peer_fingerprint_fmt, peer.shortFingerprint))
            }
            gridRow = addDeviceCard(peersContainer, gridRow, index, buildPeerRow(pal, peer.displayName, subtitle, peer.host, peer.port))
        }
    }

    private fun renderUsbPeers() {
        val filtered = usbPeers.filter { matchesDevice(it.displayName, it.host, it.port.toString()) }
        val key = listOf(deviceLayout, deviceQuery, usbScanning, filtered.map { listOf(it.displayName, it.host, it.port, it.shortFingerprint, it.interfaceName) })
        if (usbRenderKey == key) return
        usbRenderKey = key
        usbPeersContainer.removeAllViews()
        val pal = OpalCastTheme.resolve(this)
        usbScanStatus.text = when {
            usbScanning -> getString(R.string.home_usb_scanning)
            usbPeers.isEmpty() -> getString(R.string.home_usb_empty)
            else -> getString(R.string.home_usb_found_fmt, usbPeers.size)
        }
        var gridRow: LinearLayout? = null
        for ((index, peer) in filtered.withIndex()) {
            val subtitle = "${peer.host}:${peer.port} · ${peer.interfaceName}" +
                if (peer.shortFingerprint.isNotBlank()) " · ${peer.shortFingerprint}" else ""
            gridRow = addDeviceCard(usbPeersContainer, gridRow, index, buildPeerRow(pal, peer.displayName, subtitle, peer.host, peer.port))
        }
    }

    private fun renderRecentPeers() {
        recentContainer.removeAllViews()
        val recents = ReceiverPrefs.getRecentPeers(this).filter { matchesDevice(it.label, it.host, it.port.toString()) }
        if (recents.isEmpty()) return
        val pal = OpalCastTheme.resolve(this)
        recentContainer.addView(TextView(this).apply {
            text = getString(R.string.home_recent_title)
            setTextColor(pal.inkMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recents.forEachIndexed { idx, item ->
            val label = if (item.label == item.host) "${item.host}:${item.port}" else "${item.label} (${item.host})"
            val targetTag = "recent:" + Ipv6PairingLink.formatEndpoint(item.host, item.port)
            row.addView(
                OpalCastTheme.buildPillButton(this, label, pal.chipBg, pal.inkSecondary, pal.border, bold = false) {
                    val text = if (item.port == ReceiverPolicy.DEFAULT_CAST_PORT) item.host else "${item.host}:${item.port}"
                    manualInput.setText(text)
                    manualInput.setSelection(text.length)
                    showDeviceWorkspace(item.label, item.host, item.port, targetTag)
                }.apply { tag = targetTag },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(7)
                },
            )
        }
        scroll.addView(row)
        recentContainer.addView(scroll)
    }

    private fun usesDeviceGrid(): Boolean = deviceLayout == 1 &&
        (resources.configuration.screenWidthDp >= 480 && resources.configuration.screenWidthDp < 720 || resources.configuration.screenWidthDp >= 1200) &&
        resources.configuration.fontScale <= 1.15f

    private fun addDeviceCard(container: LinearLayout, previous: LinearLayout?, index: Int, card: View): LinearLayout? {
        if (!usesDeviceGrid()) {
            container.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            return null
        }
        val row = if (index % 2 == 0 || previous == null) LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            container.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        } else previous
        row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (index % 2 == 0) marginEnd = dp(8) })
        return row
    }

    private fun buildPeerRow(pal: OpalCastPalette, title: String, subtitle: String, host: String, port: Int): LinearLayout {
        val targetTag = "peer:" + Ipv6PairingLink.formatEndpoint(host, port)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = OpalCastTheme.homeSurface(this@CastHomeActivity, pal, interactive = true)
            tag = targetTag
            isFocusable = true
            minimumHeight = dp(56)
            contentDescription = listOf(title, subtitle, getString(R.string.workspace_details)).joinToString(", ")
            setOnClickListener { showDeviceWorkspace(title, host, port, targetTag) }
            val inset = if (deviceLayout == 2) 20 else 14
            setPadding(dp(inset), dp(inset), dp(inset), dp(inset))
        }
        val identity = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        identity.addView(TextView(this).apply {
            text = title
            setTextColor(pal.inkPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        identity.addView(TextView(this).apply {
            text = subtitle
            setTextColor(pal.inkSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(identity, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(TextView(this).apply {
            text = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) "‹" else "›"
            textSize = 22f
            setTextColor(pal.inkSecondary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        return card
    }

    private fun useStackedActions(): Boolean =
        resources.configuration.screenWidthDp < 580 || resources.configuration.screenWidthDp >= 720 ||
            resources.configuration.fontScale > 1.15f || usesDeviceGrid()

    private fun actionParams(gap: Int = 0): LinearLayout.LayoutParams =
        if (useStackedActions()) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(gap) }
        else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(gap) }

    private fun showDeviceWorkspace(title: String, host: String, port: Int, originTag: String) {
        deviceListScrollY = rootScroll.scrollY
        returnFocusTag = originTag
        val device = WorkspaceDevice(title, host, port)
        selectedDevice = device
        renderDeviceWorkspace(device)
        selectPage(0)
        rootScroll.scrollTo(0, 0)
        deviceDetail.getChildAt(0)?.requestFocus()
    }

    private fun renderDeviceWorkspace(device: WorkspaceDevice) {
        val (title, host, port) = device
        val pal = OpalCastTheme.resolve(this)
        val oldFocus = deviceDetail.findFocus()?.tag
        deviceDetail.removeAllViews()
        deviceDetail.addView(OpalCastTheme.buildPillButton(this, getString(R.string.workspace_back_devices), pal.chipBg, pal.inkPrimary, pal.border) {
            navigateWorkspaceBack()
        }.apply { tag = "back" }, cardMargins())
        val panel = buildSectionCard(pal, title, Ipv6PairingLink.formatEndpoint(host, port))
        deviceDetail.addView(panel, cardMargins())
        panel.addView(OpalCastTheme.buildPillButton(this, getString(R.string.home_action_cast_desktop), pal.accent, Color.WHITE) {
            launchViewer(host, port, title, OpalCastClient.DISPLAY_MODE_DEX)
        }.apply { tag = "cast" }, cardMargins())
        panel.addView(OpalCastTheme.buildPillButton(this, getString(R.string.home_action_mirror), pal.chipBg, pal.inkPrimary, pal.border) {
            launchViewer(host, port, title, OpalCastClient.DISPLAY_MODE_MIRROR)
        }.apply { tag = "mirror" }, cardMargins())
        val tools = buildSectionCard(pal, getString(R.string.cast_device_tools), getString(R.string.cast_device_tools_hint))
        deviceDetail.addView(tools, cardMargins())
        tools.addView(OpalCastTheme.buildPillButton(this, getString(R.string.home_action_app_window), pal.chipBg, pal.inkPrimary, pal.border) {
            RemoteAppPickerDialog(this, host, port, title, onLaunched = { renderDeviceWorkspace(device) }, onFavoritesChanged = { renderDeviceWorkspace(device) }).show()
        }.apply { tag = "apps" }, cardMargins())
        val background = BackgroundDevicePool.snapshot(host, port)
        val backgroundLabel = when (background?.state) {
            BackgroundDevicePool.State.ONLINE -> R.string.background_online
            BackgroundDevicePool.State.CONNECTING -> R.string.background_connecting
            BackgroundDevicePool.State.FAILED -> R.string.background_failed
            BackgroundDevicePool.State.OFFLINE -> R.string.background_offline
            null -> R.string.background_connect
        }
        tools.addView(OpalCastTheme.buildPillButton(this, getString(backgroundLabel), pal.chipBg, pal.inkPrimary, pal.border) {
            if (!BackgroundDevicePool.toggle(this, host, port, title)) {
                Toast.makeText(this, getString(R.string.background_limit), Toast.LENGTH_SHORT).show()
            }
        }.apply { tag = "background" }, cardMargins())
        if (background?.state == BackgroundDevicePool.State.ONLINE) {
            tools.addView(OpalCastTheme.buildPillButton(this, getString(R.string.remote_files_title), pal.chipBg, pal.inkPrimary, pal.border) {
                val fingerprint = BackgroundDevicePool.fingerprint(host, port) ?: return@buildPillButton
                startActivity(Intent(this, RemoteFilesActivity::class.java).apply {
                    putExtra("host", host); putExtra("port", port); putExtra("name", title)
                    putExtra("fingerprint", fingerprint)
                    data = android.net.Uri.parse("opalcast-files://device/$fingerprint")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                })
            }.apply { tag = "files" }, cardMargins())
        }
        val apps = ReceiverPrefs.getWorkspaceApps(this, host, port)
        val appPanel = buildSectionCard(pal, getString(R.string.workspace_recent_apps), getString(R.string.workspace_recent_apps_hint))
        if (apps.isEmpty()) appPanel.addView(TextView(this).apply {
            text = getString(R.string.workspace_no_recent_apps)
            setTextColor(pal.inkMuted)
        }, cardMargins())
        apps.take(16).forEach { app ->
            val favorite = ReceiverPrefs.isWorkspaceFavorite(this, host, port, app.appKey)
            appPanel.addView(OpalCastTheme.buildPillButton(this, (if (favorite) "★  " else "") + app.label, pal.bgElevated, pal.inkPrimary, pal.border) {
                RemoteAppPickerDialog(this, host, port, title, onLaunched = { renderDeviceWorkspace(device) }, quickLaunchAppKey = app.appKey).show()
            }.apply { tag = "app:" + app.appKey }, cardMargins())
        }
        deviceDetail.addView(appPanel, cardMargins())
        if (oldFocus != null && !deviceDetail.isInTouchMode) {
            (deviceDetail.findViewWithTag<View>(oldFocus) ?: deviceDetail.findViewWithTag<View>("cast"))?.requestFocus()
        }
    }

    private fun navigateWorkspaceBack(): Boolean {
        if (workspacePage == 0 && selectedDevice != null) {
            selectedDevice = null
            selectPage(0)
            val tag = returnFocusTag
            if (tag != null && !rootScroll.isInTouchMode) rootScroll.findViewWithTag<View>(tag)?.requestFocus()
            rootScroll.scrollTo(0, deviceListScrollY)
            return true
        } else if (workspacePage != 0) selectPage(0)
        else return false
        rootScroll.scrollTo(0, 0)
        return true
    }

    // Register only while an internal back destination exists. At the root,
    // let the platform handle launcher/task back navigation normally.
    private fun syncWorkspaceBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needsCallback = workspacePage != 0 || selectedDevice != null
        if (needsCallback && workspaceBackCallback == null) {
            val callback = OnBackInvokedCallback { navigateWorkspaceBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            workspaceBackCallback = callback
        } else if (!needsCallback) {
            clearWorkspaceBackCallback()
        }
    }

    private fun clearWorkspaceBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (workspaceBackCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            workspaceBackCallback = null
        }
    }

    // Lint's GestureBackNavigation detector does not recognize per-activity
    // platform callback migration. API 33+ uses the registered callback above.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back dispatch for Android 5–12; API 33+ uses OnBackInvokedCallback")
    override fun onBackPressed() {
        if (!navigateWorkspaceBack()) super.onBackPressed()
    }

    override fun onDestroy() {
        CastUpdate.cancel(this)
        clearWorkspaceBackCallback()
        super.onDestroy()
    }

    private fun connectManual(displayMode: Int) {
        val parsed = ReceiverPolicy.parseHostPort(manualInput.text?.toString())
        if (parsed == null) {
            Toast.makeText(this, getString(R.string.home_invalid_ip_toast), Toast.LENGTH_SHORT).show()
            return
        }
        launchViewer(parsed.host, parsed.port, parsed.host, displayMode)
    }

    private fun openManualAppPicker() {
        val parsed = ReceiverPolicy.parseHostPort(manualInput.text?.toString())
        if (parsed == null) {
            Toast.makeText(this, getString(R.string.home_enter_ip_for_app_toast), Toast.LENGTH_SHORT).show()
            return
        }
        RemoteAppPickerDialog(this, parsed.host, parsed.port, parsed.host).show()
    }

    private fun launchViewer(host: String, port: Int, label: String, displayMode: Int) {
        startActivity(
            Intent(this, CastViewerActivity::class.java).apply {
                putExtra(CastViewerActivity.EXTRA_HOST, host)
                putExtra(CastViewerActivity.EXTRA_PORT, port)
                putExtra(CastViewerActivity.EXTRA_LABEL, label)
                putExtra(CastViewerActivity.EXTRA_INITIAL_DISPLAY_MODE, displayMode)
            },
        )
    }

    private fun rebuildUi() {
        val typed = manualInput.text?.toString().orEmpty()
        val scrollY = rootScroll.scrollY
        buildContent()
        rootScroll.post { rootScroll.scrollTo(0, scrollY) }
        if (typed.isNotEmpty()) {
            manualInput.setText(typed)
            manualInput.setSelection(typed.length)
        }
        refreshDiscoveryState()
    }

    private fun cardMargins(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        }

    private fun dp(v: Int): Int = OpalCastTheme.dp(this, v)
}
