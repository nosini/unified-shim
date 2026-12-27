package eu.nosini.unifiedshim.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import eu.nosini.unifiedshim.App
import eu.nosini.unifiedshim.R
import eu.nosini.unifiedshim.common.BridgeStatus
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.distributor.DistributorService
import eu.nosini.unifiedshim.distributor.EndpointStore
import eu.nosini.unifiedshim.distributor.OwnerNudger
import eu.nosini.unifiedshim.owner.NudgeListener
import eu.nosini.unifiedshim.owner.OwnerBridge
import eu.nosini.unifiedshim.owner.OwnerConnector
import eu.nosini.unifiedshim.owner.OwnerListenerService
import eu.nosini.unifiedshim.owner.OwnerStore
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.role.RoleDetector
import eu.nosini.unifiedshim.role.ServiceLauncher
import eu.nosini.unifiedshim.transport.Pairing
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import org.unifiedpush.android.connector.UnifiedPush

/**
 * Status + control screen. Built in code to avoid layout resources. The owner
 * screen is where the user selects the ntfy app as distributor and triggers the
 * manual sync that provisions newly added accounts. A distributor profile (private
 * space or work profile) uses it to start the service and pair with the owner.
 */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var controls: LinearLayout
    private lateinit var pairingButton: Button
    private var queueStatus = "Checking push queue…"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }

        // targetSdk 35 forces edge-to-edge; without inset padding the top of the
        // content is clipped under the status bar / display cutout. Add the system
        // bar + cutout insets on top of the base 16dp content padding. Works down to
        // minSdk 29 via the androidx compat shim.
        val basePad = dp(16)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                left = basePad + bars.left,
                top = basePad + bars.top,
                right = basePad + bars.right,
                bottom = basePad + bars.bottom,
            )
            insets
        }

        status = TextView(this)
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        pairingButton = Button(this)
        root.addView(pairingButton)
        root.addView(status)
        root.addView(divider())
        root.addView(controls)
        setContentView(ScrollView(this).apply { addView(root) })

        requestNotificationsIfNeeded()
        refresh()
    }

    private var observing = false
    private val statusChanged: () -> Unit = {
        val role = RoleDetector.detect(this)
        status.text = buildStatus(role)
        if (role == Role.OWNER) {
            val store = OwnerStore.get(this)
            statusWorker.execute {
                val counts = "Queued pushes: ${store.pendingIds().size}   Dropped: ${store.droppedCount()}"
                runOnUiThread {
                    if (observing && counts != queueStatus) {
                        queueStatus = counts
                        status.text = buildStatus(role)
                    }
                }
            }
        }
    }

    private companion object {
        val statusWorker = Executors.newSingleThreadExecutor { Thread(it, "queue-status").apply { isDaemon = true } }
    }

    override fun onStart() {
        super.onStart()
        observing = true
        BridgeStatus.subscribe(statusChanged)
        statusChanged()
        // While the owner screen is open, host the nudge listener so a distributor's
        // announce lands with no FGS. applicationContext so the server never references
        // the activity; the "activity" holder is released in onStop.
        when (RoleDetector.detect(this)) {
            Role.OWNER -> NudgeListener.acquire(applicationContext, "activity")
            Role.PRIVATE -> startDistributorIfNeeded()
        }
    }

    override fun onStop() {
        observing = false
        BridgeStatus.unsubscribe(statusChanged)
        super.onStop()
        NudgeListener.release("activity")
    }

    override fun onResume() {
        super.onResume()
        // Opening the owner app is the manual provisioning trigger.
        if (RoleDetector.detect(this) == Role.OWNER) syncOwner()
    }

    // Private Space stops its apps on lock and skips BOOT_COMPLETED on unlock.
    private fun startDistributorIfNeeded() {
        if (DistributorService.running) return
        try {
            DistributorService.ensureStarted(this)
        } catch (e: Exception) {
            Logx.w("ui", "could not start distributor service: ${e.message}")
            toast("Could not start the distributor service")
        }
    }

    private fun refresh() {
        val role = RoleDetector.detect(this)
        controls.removeAllViews()
        status.text = buildStatus(role)

        val pairing = PairingDialogs(this) {
            refresh()
            if (role == Role.OWNER) syncOwner() else OwnerNudger.schedule(this)
        }
        pairingButton.text = getString(if (role == Role.OWNER) R.string.show_code else R.string.enter_code)
        pairingButton.setOnClickListener {
            if (role == Role.OWNER) pairing.showCode() else pairing.enterCode()
        }
        controls.addView(roleButton())

        when (role) {
            Role.PRIVATE -> {
                // Port assignment is fully automatic (see status: "Bridge port … (auto)").
                controls.addView(button("Start distributor service") {
                    startDistributorIfNeeded()
                    refresh()
                })
            }
            Role.OWNER -> {
                controls.addView(button("Sync now (provision pending accounts)") { syncOwner() })
                val cfg = Config(this)
                controls.addView(button("Auto-provision listener: ${if (cfg.ownerListenerEnabled) "ON" else "OFF"}") {
                    toggleOwnerListener()
                })
                controls.addView(TextView(this).apply {
                    text = "Listener port: ${Config.OWNER_LISTENER_PORT} (fixed, matches distributor nudge)"
                })
                controls.addView(TextView(this).apply { text = "\nSelect ntfy app as distributor:" })
                val self = packageName
                UnifiedPush.getDistributors(this).filter { it != self }.forEach { dist ->
                    controls.addView(button("Use: $dist") { selectDistributor(dist) })
                }
            }
        }
    }

    /** Cycle the forced-role override auto → OWNER → PRIVATE → auto and recreate. */
    private fun roleButton(): Button {
        val cfg = Config(this)
        val current = cfg.forcedRole?.name ?: "auto"
        return button("Role: $current (tap to change)") {
            val next = when (cfg.forcedRole) {
                null -> Role.OWNER
                Role.OWNER -> Role.PRIVATE
                Role.PRIVATE -> null
            }
            // Re-gate the manifest components for the new role before recreating, then
            // bring up the service that role needs.
            App.switchRole(this, next)
            runCatching { ServiceLauncher.startForRole(this) }
                .onFailure { Logx.w("ui", "could not start service for new role: ${it.message}") }
            recreate()
        }
    }

    private fun selectDistributor(dist: String) {
        OwnerConnector.select(this, dist)
        syncOwner()
    }

    private fun toggleOwnerListener() {
        val cfg = Config(this)
        val enable = !cfg.ownerListenerEnabled
        if (!OwnerListenerService.setEnabled(this, enable)) {
            toast("Could not change the auto-provision listener")
            return
        }
        toast(if (enable) "Auto-provision listener enabled" else "Auto-provision listener disabled")
        refresh()
    }

    private fun buildStatus(role: Role): String = buildString {
        appendLine("Role: $role")
        if (Pairing(this@MainActivity).code == null) {
            appendLine(if (role == Role.OWNER) "Pairing required. Tap Show pairing code."
                else "Pairing required. Enter the code from the owner profile.")
        } else {
            appendLine("Pairing code saved")
        }
        appendLine("UID: ${Process.myUid()} (appId=${Process.myUid() % 100_000}, user=${Process.myUid() / 100_000})")
        // Android 17 (API 37) gates cross-profile loopback behind INTERACT_ACROSS_USERS.
        if (Build.VERSION.SDK_INT >= 37) {
            appendLine()
            val user = Process.myUid() / 100_000
            if (checkSelfPermission(Config.PERM_INTERACT_ACROSS_USERS) == PackageManager.PERMISSION_GRANTED) {
                appendLine("INTERACT_ACROSS_USERS: granted")
            } else {
                appendLine("INTERACT_ACROSS_USERS: MISSING — bridge blocked!")
                appendLine("Grant via ADB, then restart the app:")
                appendLine("  pm grant --user $user $packageName \\")
                appendLine("    android.permission.INTERACT_ACROSS_USERS")
                appendLine("If that fails with \"Shell does not have permission to access user $user\", the profile owner sets no_debugging_features (e.g. Shelter work profiles) — see README.")
            }
        }
        appendLine()
        when (role) {
            Role.PRIVATE -> {
                appendLine("Bridge port: ${DistributorService.listeningPort ?: "not bound"}")
                if (DistributorService.startFailed) appendLine("Foreground start failed. Tap Start to retry.")
                appendLine("Service running: ${DistributorService.running}")
                val store = EndpointStore.get(this@MainActivity)
                appendLine("Registrations (${store.all().size}):")
                store.all().forEach { r ->
                    appendLine("  • ${r.app}")
                    appendLine("    token=${r.token}")
                    appendLine("    ${if (r.pending) "PENDING (awaiting owner)" else r.endpoint}")
                }
                val dp = store.deprovisionTokens()
                if (dp.isNotEmpty()) appendLine("Awaiting deprovision: ${dp.size}")
            }
            Role.OWNER -> {
                val cfg = Config(this@MainActivity)
                appendLine("Distributor ports (auto): ${cfg.ownerBridgePorts.joinToString(",")}")
                appendLine(
                    if (cfg.ownerListenerEnabled)
                        "Auto-provision listener: ON 127.0.0.1:${cfg.ownerListenerPort} (running=${OwnerListenerService.running})"
                    else "Auto-provision listener: OFF (manual provisioning)"
                )
                if (OwnerListenerService.startFailed && cfg.ownerListenerEnabled) {
                    appendLine("Auto-provision service failed to start")
                }
                appendLine("Nudge listener: ${if (NudgeListener.listening) "listening" else "not bound"}")
                if (OwnerBridge.lastSweep.isNotEmpty()) {
                    appendLine("Last sync:")
                    OwnerBridge.lastSweep.forEach { (port, answered) ->
                        appendLine("  :$port ${if (answered) "answered" else "no response"}")
                    }
                }
                appendLine("ntfy distributor: ${OwnerConnector.selected(this@MainActivity) ?: "(none selected)"}")
                val store = OwnerStore.get(this@MainActivity)
                appendLine(queueStatus)
                val eps = store.knownEndpoints()
                appendLine("Provisioned endpoints (${eps.size}):")
                eps.forEach { (token, ep) ->
                    appendLine("  • $token  (:${store.portFor(token) ?: "?"})")
                    appendLine("    $ep")
                }
            }
        }
    }

    private fun syncOwner() {
        if (Pairing(this).code == null) return
        val appContext = applicationContext
        val activity = WeakReference(this)
        Thread {
            OwnerBridge.reconcile(appContext) {
                val a = activity.get() ?: return@reconcile
                a.runOnUiThread {
                    a.refreshAfterReconcile()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun refreshAfterReconcile() {
        if (isFinishing || isDestroyed) return
        // Don't rebuild the controls out from under an active editor; status is safe.
        if (currentFocus is EditText) {
            status.text = buildStatus(RoleDetector.detect(this))
            return
        }
        refresh()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun divider() = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2)
        setBackgroundColor(0x33888888)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
