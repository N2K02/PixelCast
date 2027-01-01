package com.pixelcast.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import dev.n2k02.updater.UpdateAutoInstallGuard
import dev.n2k02.updater.UpdateAutoInstallLease
import java.util.concurrent.atomic.AtomicLong

/**
 * UI lifetime conservatively covers file choosers, permission callbacks, and
 * pending work tied to the screen. Sessions/services also have independent work
 * tickets so destroying or backgrounding UI cannot make ongoing playback idle.
 * A lost start intent intentionally retains its bounded pending ticket until
 * process death: unknown admission is not proof of idle.
 */
@Keep
internal object SessionAdmission : UpdateAutoInstallGuard {
    private const val TAG = "UpdateAdmission"
    private const val EXTRA = "com.pixelcast.app.UPDATE_ADMISSION"
    private val gate = OperationGate()
    private val next = AtomicLong()
    private val pending = mutableMapOf<Long, OperationGate.Ticket>()

    fun beginUi() = gate.begin(true)
    fun beginWork(label: String): OperationGate.Ticket? = gate.begin(false)?.also {
        if (label != "pending-service") Log.i(TAG, "Active operation admitted: " + label)
    }
    fun manualIdle() = gate.manualIdle()
    fun idleNow() = gate.idle()
    // This exact reservation is also called by the signed CI instrumentation.
    fun reserveIdle(): AutoCloseable? = gate.reserve()

    fun reservedIdle(lease: AutoCloseable) = (lease as? OperationGate.Lease)?.valid() == true

    override suspend fun isIdleForAutomaticUpdate() = idleNow()
    override suspend fun tryAcquireInstallLease(): UpdateAutoInstallLease? {
        val lease = reserveIdle() as? OperationGate.Lease ?: return null
        return object : UpdateAutoInstallLease {
            override suspend fun isStillIdle() = reservedIdle(lease)
            override fun close() = lease.close()
        }
    }

    fun notifyBusy(context: Context) {
        Toast.makeText(context, "App is busy. Please try again shortly.", Toast.LENGTH_SHORT).show()
    }

    /** Admission is acquired BEFORE asynchronous dispatch, not on service creation. */
    fun dispatch(context: Context, intent: Intent, foreground: Boolean): Boolean {
        val ticket = beginWork("pending-service") ?: return false
        val id = next.incrementAndGet()
        synchronized(pending) {
            if (pending.size >= 128) {
                ticket.close()
                return false
            }
            pending[id] = ticket
        }
        return try {
            intent.putExtra(EXTRA, id)
            val component = if (foreground) context.startForegroundService(intent) else context.startService(intent)
            if (component == null) {
                consume(intent)
                false
            } else true
        } catch (t: RuntimeException) {
            consume(intent)
            Log.w(TAG, "Service dispatch was rejected")
            false
        }
    }

    /** Called only after a service has acquired its lifetime ticket, or rejected its start. */
    fun consume(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA, 0L) ?: return
        if (id == 0L) return
        synchronized(pending) { pending.remove(id) }?.close()
    }
}

/** Registration belongs to Application so a background update job never depends on a screen. */
class UpdateApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LiveUpdater.init(this)
    }
}

abstract class AdmittedActivity : ComponentActivity() {
    private var uiTicket: OperationGate.Ticket? = null
    protected val sessionAdmitted: Boolean get() = uiTicket != null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uiTicket = SessionAdmission.beginUi()
        if (!sessionAdmitted) {
            SessionAdmission.notifyBusy(this)
            finish()
        }
    }
    override fun onDestroy() {
        try { super.onDestroy() } finally {
            uiTicket?.close()
            uiTicket = null
        }
    }
}
