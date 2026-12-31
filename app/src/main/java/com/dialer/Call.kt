package com.dialer

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.telecom.*
import android.view.*
import android.widget.*

private const val RINGING = Call.STATE_RINGING
private const val CHOOSE_SIM = 8

/** The saved contact name for a number, or null. */
internal fun Context.contactName(number: String): String? {
    if (number.isEmpty() || checkSelfPermission("android.permission.READ_CONTACTS") != 0) return null
    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
    return contentResolver.query(uri, arrayOf("display_name"), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
}

class CallService : InCallService() {

    companion object {
        var service: CallService? = null
        var call: Call? = null
        var muted = false
        var audio = "ear"
        var typed = ""
        var listener: (() -> Unit)? = null
        // Choices made before the system handed the call over; applied once it does.
        var wantMute: Boolean? = null
        var wantAudio: String? = null
        var queued = ""

        fun reset() {
            muted = false; audio = "ear"; typed = ""
            wantMute = null; wantAudio = null; queued = ""
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    private fun applyWanted() {
        wantMute?.let { setMuted(it) }
        wantAudio?.let { route(it) }
    }

    /** Sends the digits typed before the call object existed, one tone at a time. */
    private fun sendQueued(target: Call) {
        val digits = queued
        queued = ""
        digits.forEachIndexed { i, k ->
            handler.postDelayed({ target.playDtmfTone(k) }, 500L + i * 300L)
            handler.postDelayed({ target.stopDtmfTone() }, 660L + i * 300L)
        }
    }

    private var endpoints = listOf<CallEndpoint>()

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            if (state == Call.STATE_ACTIVE) {
                applyWanted()
                wantMute = null; wantAudio = null
                sendQueued(call)
            }
            notifyCall()
            listener?.invoke()
        }
    }

    override fun onCallAdded(call: Call) {
        // A network code gets the system's own reply window, never our call screen.
        if (call.details.handle?.schemeSpecificPart?.endsWith("#") == true) return
        service = this
        CallService.call = call
        if (call.details.state == Call.STATE_RINGING) reset()
        call.registerCallback(callback)
        applyWanted()
        if (call.details.state == Call.STATE_ACTIVE) sendQueued(call)
        notifyCall()
        if (call.details.state != Call.STATE_RINGING) startActivity(screen())
        listener?.invoke()
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        if (CallService.call == call) CallService.call = calls.firstOrNull { it != call }
        if (CallService.call == null) {
            reset()
            getSystemService(NotificationManager::class.java).cancel(1)
        } else notifyCall()
        listener?.invoke()
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        endpoints = availableEndpoints
        wantAudio?.let { route(it) }
    }

    override fun onMuteStateChanged(isMuted: Boolean) {
        muted = isMuted
        listener?.invoke()
    }

    fun toggleMute() = setMuted(!muted)

    fun toggleAudio(target: String) {
        val next = if (audio == target) "ear" else target
        wantAudio = null
        route(next)
        audio = next
        listener?.invoke()
    }

    private fun route(next: String) {
        if (Build.VERSION.SDK_INT >= 34) {
            val type = when (next) {
                "speaker" -> CallEndpoint.TYPE_SPEAKER
                "bluetooth" -> CallEndpoint.TYPE_BLUETOOTH
                else -> CallEndpoint.TYPE_EARPIECE
            }
            val endpoint = endpoints.firstOrNull { it.endpointType == type }
            if (endpoint != null) {
                val result = object : OutcomeReceiver<Void, CallEndpointException> {
                    override fun onResult(result: Void?) = Unit
                    override fun onError(error: CallEndpointException) = Unit
                }
                requestCallEndpointChange(endpoint, mainExecutor, result)
                return
            }
        }
        // Also used while the endpoint list has not arrived yet.
        setAudioRoute(
            when (next) {
                "speaker" -> CallAudioState.ROUTE_SPEAKER
                "bluetooth" -> CallAudioState.ROUTE_BLUETOOTH
                else -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
            }
        )
    }

    private fun screen() = Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun notifyCall() {
        val current = call ?: return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("calls", "المكالمات", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, 0, screen(), PendingIntent.FLAG_IMMUTABLE)
        val number = current.details.handle?.schemeSpecificPart.orEmpty()
        val builder = Notification.Builder(this, "calls")
            .setSmallIcon(R.drawable.call_white)
            .setContentTitle(if (current.details.state == Call.STATE_RINGING) "مكالمة واردة" else "مكالمة جارية")
            .setContentText(contactName(number) ?: number.ifEmpty { "رقم خاص" })
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(open)
        if (current.details.state == Call.STATE_RINGING) builder.setFullScreenIntent(open, true)
        manager.notify(1, builder.build())
    }
}

class CallActivity : Activity() {
    private var had = false
    private var since = SystemClock.elapsedRealtime()
    private var keys = false
    private val handler = Handler(Looper.getMainLooper())
    private var timer: TextView? = null
    private var drawn = ""
    private var mode = ""
    private var lastOn = setOf<String>()
    private var on = mutableSetOf<String>()
    private val ink = Color.parseColor("#12202B")
    private val blue = Color.parseColor("#2448D8")
    private val green = Color.parseColor("#0F7B4F")
    private val red = Color.parseColor("#B3261E")
    private val tick = object : Runnable {
        override fun run() {
            val since = CallService.call?.details?.connectTimeMillis ?: 0
            if (since > 0) timer?.text = android.text.format.DateUtils.formatElapsedTime((System.currentTimeMillis() - since) / 1000)
            if (!had) render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val bg = Color.parseColor("#F2F5F8")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        if (i.hasExtra("number")) { had = false; since = SystemClock.elapsedRealtime(); drawn = "" }
    }

    private var tones: ToneGenerator? = null
    // Same press/release flow as phone-kt: cancel the previous stop before starting a new DTMF tone.
    private val stopTone = Runnable { CallService.call?.stopDtmfTone() }

    /** Best effort audio control while the app has no call object yet. */
    private fun earlyRoute(target: String) {
        val next = if (CallService.audio == target) "ear" else target
        val audio = getSystemService(AudioManager::class.java)
        val types = when (next) {
            "speaker" -> listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            "bluetooth" -> listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
            else -> listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        }
        val device = audio.availableCommunicationDevices.firstOrNull { it.type in types }
        if (next == "bluetooth" && device == null) {
            Toast.makeText(this, "لا توجد سماعة بلوتوث متصلة", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (next == "ear") audio.clearCommunicationDevice()
            else if (device != null) audio.setCommunicationDevice(device)
            audio.isSpeakerphoneOn = next == "speaker"
        } catch (e: Exception) {
            android.util.Log.w("Dialer", "route", e)
        }
        CallService.audio = next
        CallService.wantAudio = next
        render()
    }

    private fun earlyMute() {
        val next = !CallService.muted
        try { getSystemService(AudioManager::class.java).isMicrophoneMute = next }
        catch (e: Exception) { android.util.Log.w("Dialer", "mute", e) }
        CallService.muted = next
        CallService.wantMute = next
        render()
    }

    private fun localTone(k: Char) {
        val tone = when (k) { '*' -> 10; '#' -> 11; else -> k - '0' }
        try {
            if (tones == null) tones = ToneGenerator(AudioManager.STREAM_DTMF, 70)
            tones?.startTone(tone, 120)
        } catch (e: RuntimeException) {
            android.util.Log.w("Dialer", "tone", e)
        }
    }

    private fun hangUp() {
        val call = CallService.call
        if (call != null) { call.disconnect(); return }
        if (checkSelfPermission("android.permission.ANSWER_PHONE_CALLS") != 0)
            requestPermissions(arrayOf("android.permission.ANSWER_PHONE_CALLS"), 9)
        else {
            (getSystemService(Context.TELECOM_SERVICE) as TelecomManager).endCall()
            CallService.reset()
            finishAndRemoveTask()
        }
    }

    override fun onDestroy() {
        tones?.release()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        CallService.listener = { render() }
        drawn = ""
        render()
        handler.post(tick)
    }

    override fun onPause() {
        CallService.listener = null
        handler.removeCallbacks(tick)
        handler.removeCallbacks(stopTone)
        stopTone.run()
        super.onPause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); gravity = Gravity.CENTER
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); setCornerRadius(dp(radius).toFloat())
    }

    /** Three-column touch keypad copied from phone-kt's working keypad structure. */
    private fun keypad(rowHeight: Int, bind: (View, String) -> Unit): LinearLayout {
        val digits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#")
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            digits.chunked(3).forEach { line ->
                val lineView = LinearLayout(this@CallActivity).apply {
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                line.forEach { digit ->
                    val key = LinearLayout(this@CallActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        isClickable = true
                        isSoundEffectsEnabled = false
                        contentDescription = digit
                        background = shape(Color.WHITE, 22)
                    }
                    key.addView(text(digit, 32f, ink, true).apply { includeFontPadding = false })
                    bind(key, digit)
                    lineView.addView(key, LinearLayout.LayoutParams(0, rowHeight, 1f).apply {
                        setMargins(dp(4), 0, dp(4), 0)
                    })
                }
                addView(lineView, LinearLayout.LayoutParams(-1, rowHeight))
            }
        }
    }

    private fun press(v: View) = v.setOnTouchListener { view, e ->
        val down = e.actionMasked == MotionEvent.ACTION_DOWN
        if (down || e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            val to = if (down) 0.92f else 1f
            view.animate().scaleX(to).scaleY(to).setStartDelay(0).setDuration(if (down) 80L else 220L)
                .setInterpolator(android.animation.TimeInterpolator { t -> val u = t - 1f; u * u * (4f * u + 3f) + 1f }).start()
        }
        false
    }

    private fun tile(s: String, icon: Int, selected: Boolean, fontSize: Float = 15f, click: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setGravity(Gravity.CENTER)
        val fill = shape(if (selected) blue else Color.WHITE, 22)
        background = fill
        val fg = if (selected) Color.WHITE else ink
        if (icon != 0) addView(ImageView(context).apply { setImageResource(icon); setColorFilter(fg) },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { bottomMargin = dp(8) })
        addView(text(s, fontSize, fg, true))
        if (selected) on.add(s)
        if (selected != (s in lastOn) && drawn.isNotEmpty()) android.animation.ValueAnimator
            .ofArgb(if (selected) Color.WHITE else blue, if (selected) blue else Color.WHITE).apply {
                duration = 250
                addUpdateListener { fill.setColor(it.animatedValue as Int) }
                start()
            }
        contentDescription = s
        setOnClickListener { click() }
        press(this)
    }

    private fun big(s: String, color: Int, click: () -> Unit) = text(s, 18f, Color.WHITE, true).apply {
        background = shape(color, 40)
        setOnClickListener { click() }
        press(this)
    }

    private fun render() {
        val call = CallService.call
        val dialing = intent.getStringExtra("number")
        // Outgoing call that the system has not handed over yet: same screen, same buttons.
        val early = call == null && !had && dialing != null
        if (early) {
            val telecom = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val busy = try { telecom.isInCall } catch (e: SecurityException) { true }
            if (!busy && SystemClock.elapsedRealtime() - since > 8000) { finishAndRemoveTask(); return }
        } else if (call == null || call.details.state == Call.STATE_DISCONNECTED) { finishAndRemoveTask(); return }
        else had = true
        val number = call?.details?.handle?.schemeSpecificPart ?: dialing.orEmpty()
        val state = call?.details?.state ?: Call.STATE_DIALING
        val muted = CallService.muted
        val route = CallService.audio
        val key = "$early $number $state $route $muted $keys"
        if (key == drawn) return

        val newMode = if (state == RINGING) "ring" else if (state == CHOOSE_SIM) "sim" else "call"
        val enter = newMode != mode
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#F2F5F8"))
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        fun add(v: View, h: Int = -2, top: Int = 16) =
            root.addView(v, LinearLayout.LayoutParams(-1, h).apply { topMargin = dp(top) })
        fun row(h: Int, vararg views: View) {
            val line = LinearLayout(this)
            for (v in views) line.addView(v, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            add(line, dp(h), 14)
        }
        fun space(w: Float) = root.addView(View(this), LinearLayout.LayoutParams(1, 0, w))

        space(1f)
        val name = contactName(number)
        add(text(name ?: number.ifEmpty { "رقم خاص" }, 30f, bold = true))
        if (name != null) add(text(number, 18f, Color.parseColor("#4A5A68")).apply { textDirection = View.TEXT_DIRECTION_LTR }, top = 12)
        val status = text(when (state) {
            RINGING -> "مكالمة واردة"
            Call.STATE_ACTIVE -> "00:00"
            Call.STATE_HOLDING -> "قيد الانتظار"
            CHOOSE_SIM -> "اختر الشريحة"
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> "انتهت المكالمة"
            else -> "جارٍ الاتصال…"
        }, 18f, green)
        timer = if (state == Call.STATE_ACTIVE) status else null
        add(status, top = 12)
        if (state == Call.STATE_DIALING || state == RINGING) android.animation.ObjectAnimator
            .ofFloat(status, "alpha", 1f, 0.3f).apply { duration = 700; repeatCount = -1; repeatMode = 2; start() }
        space(1.4f)
        val controls = root.childCount
        on = mutableSetOf()

        val canKeypad = state != RINGING && state != CHOOSE_SIM
        val screen = text(CallService.typed, 24f, ink, true).apply { textDirection = View.TEXT_DIRECTION_LTR; maxLines = 1 }
        var downAt = 0L
        val numberPad = keypad(dp(60)) { key, digit ->
            key.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        handler.removeCallbacks(stopTone)
                        stopTone.run()
                        val current = CallService.call
                        if (current != null) current.playDtmfTone(digit[0])
                        else {
                            CallService.queued = (CallService.queued + digit[0]).takeLast(24)
                            localTone(digit[0])
                        }
                        downAt = SystemClock.uptimeMillis()
                        CallService.typed = (CallService.typed + digit).takeLast(24)
                        screen.text = CallService.typed
                        view.alpha = 0.5f
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (CallService.call != null) {
                            handler.postDelayed(stopTone,
                                (120L - (SystemClock.uptimeMillis() - downAt)).coerceAtLeast(0L))
                        }
                        view.alpha = 1f
                    }
                }
                true
            }
        }
        when (state) {
            RINGING -> {
                add(big("رد", green) { call?.answer(VideoProfile.STATE_AUDIO_ONLY) }, dp(68))
                add(big("رفض", red) { call?.reject(false, null) }, dp(68))
            }
            CHOOSE_SIM -> {
                val telecom = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                val accounts = try { telecom.callCapablePhoneAccounts } catch (e: SecurityException) { emptyList<PhoneAccountHandle>() }
                accounts.forEachIndexed { i, a ->
                    val label = telecom.getPhoneAccount(a)?.label ?: "SIM ${i + 1}"
                    add(big(label.toString(), blue) { call?.phoneAccountSelected(a, false) }, dp(60))
                }
                add(big("إلغاء", red) { call?.disconnect() }, dp(68))
            }
            else -> {
                if (keys && canKeypad) {
                    add(screen, top = 8)
                    add(numberPad, top = 8)
                }
                row(96,
                    tile("بلوتوث", R.drawable.r_bt, route == "bluetooth") { if (CallService.call != null) CallService.service?.toggleAudio("bluetooth") else earlyRoute("bluetooth") },
                    tile("مكبّر الصوت", R.drawable.r_spk, route == "speaker") { if (CallService.call != null) CallService.service?.toggleAudio("speaker") else earlyRoute("speaker") },
                    tile("سماعة الهاتف", R.drawable.r_ear, route == "ear") { if (route != "ear") { if (CallService.call != null) CallService.service?.toggleAudio("ear") else earlyRoute("ear") } })
                row(68,
                    tile("كتم الصوت", 0, muted) { if (CallService.call != null) CallService.service?.toggleMute() else earlyMute() },
                    tile("لوحة الأرقام", 0, keys) { keys = !keys; render() })
                if (state == Call.STATE_HOLDING) add(big("استئناف", blue) { call?.unhold() }, dp(56))
                add(big("إنهاء المكالمة", red) { hangUp() }, dp(76), 18)
            }
        }
        lastOn = on
        drawn = key
        mode = newMode
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#F2F5F8"))
            addView(root)
        })
        if (enter) for (i in 0 until root.childCount) root.getChildAt(i).let { v ->
            v.alpha = 0f
            v.translationY = dp(if (i < controls) 16 else 80).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(i * 45L).setDuration(360)
                .setInterpolator(android.animation.TimeInterpolator { t -> 1f - (1f - t) * (1f - t) }).start()
        }
    }
}

/** Keeps the last crash so the next launch can show it. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            getSharedPreferences("app", Context.MODE_PRIVATE).edit()
                .putString("crash", android.util.Log.getStackTraceString(error).take(3000)).commit()
            next?.uncaughtException(thread, error)
        }
    }
}
