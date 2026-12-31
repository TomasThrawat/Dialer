package com.dialer

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.CallLog.Calls
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.*

private const val MATCH = LayoutParams.MATCH_PARENT
private const val WRAP = LayoutParams.WRAP_CONTENT
private const val PHONE = "android.permission.READ_PHONE_STATE"
private const val CALL = "android.permission.CALL_PHONE"
private const val LOG = "android.permission.READ_CALL_LOG"
private const val CONTACTS = "android.permission.READ_CONTACTS"

private class Contact(val name: String, val digits: String)

private class Recent(val id: Long, val name: String, val number: String, val type: Int, val date: Long,
    val ids: List<Long> = listOf(id))

class MainActivity : Activity() {
    private var number = ""
    private var showLog = true
    private val picked = mutableSetOf<Long>()
    private var selecting = false
    private var everything = false
    private var deleting = false
    private var missedOnly = false
    private var pending = ""
    private var recents = listOf<Recent>()
    private var contacts = listOf<Contact>()
    /** Current contact name per call log number; CACHED_NAME goes stale after a contact is edited. */
    private var names = mapOf<String, String?>()
    private var drawn: String? = null
    private val bg = Color.parseColor("#F2F5F8")
    private val ink = Color.parseColor("#12202B")
    private val muted = Color.parseColor("#4A5A68")
    private val track = Color.parseColor("#E2E8EF")
    private val red = Color.parseColor("#B3261E")
    private val green = Color.parseColor("#0F7B4F")
    private val chip = Color.parseColor("#D5DEFA")

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        number = state?.getString("n") ?: ""
        showLog = state?.getBoolean("log", true) ?: true
        if (state == null) dialIntent(intent)
        if (state == null) firstRun()
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        if (dialIntent(i)) render()
    }

    /** Fills the keypad when another app asks to dial. It never places the call itself. */
    private fun dialIntent(i: Intent?): Boolean {
        if (i == null || (i.action != Intent.ACTION_DIAL && i.action != Intent.ACTION_VIEW)) return false
        showLog = false
        number = digits(i.data?.schemeSpecificPart ?: "").take(30)
        return true
    }

    private fun isDefault() =
        (getSystemService("telecom") as android.telecom.TelecomManager).defaultDialerPackage == packageName

    private fun askDefault() {
        try {
            val i = if (android.os.Build.VERSION.SDK_INT >= 29) {
                val roles = getSystemService("role")!!
                roles.javaClass.getMethod("createRequestRoleIntent", String::class.java)
                    .invoke(roles, "android.app.role.DIALER") as Intent
            } else {
                Intent("android.telecom.action.CHANGE_DEFAULT_DIALER")
                    .putExtra("android.telecom.extra.CHANGE_DEFAULT_DIALER_PACKAGE_NAME", packageName)
            }
            startActivityForResult(i, 4)
        } catch (e: Exception) {
            Toast.makeText(this, "اختر Dialer من إعدادات التطبيقات الافتراضية", Toast.LENGTH_LONG).show()
        }
    }

    /** On the very first launch: every permission at once, then the default dialer prompt. */
    private fun firstRun() {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (prefs.getBoolean("asked2", false)) return
        prefs.edit().putBoolean("asked2", true).apply()
        val missing = (arrayOf(CALL, LOG, "android.permission.WRITE_CALL_LOG", CONTACTS, PHONE) +
            if (android.os.Build.VERSION.SDK_INT >= 33) arrayOf("android.permission.POST_NOTIFICATIONS") else arrayOf()).filter { !granted(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 5)
        else if (!isDefault()) askDefault()
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putString("n", number)
        out.putBoolean("log", showLog)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        prefs.getString("crash", null)?.let { crash ->
            prefs.edit().remove("crash").apply()
            android.app.AlertDialog.Builder(this).setTitle("توقف التطبيق سابقاً").setMessage(crash)
                .setPositiveButton("نسخ") { _, _ ->
                    (getSystemService("clipboard") as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("crash", crash))
                }.show()
        }
        if (CallService.call != null) startActivity(Intent(this, CallActivity::class.java))
        load()
        loadContacts()
        render()
    }

    private fun granted(p: String) = checkSelfPermission(p) == PERMISSION_GRANTED

    private fun digits(s: String) = buildString {
        for (c in s) {
            val d = Character.digit(c, 10)
            if (d >= 0) append(d) else if (c == '*' || c == '#' || c == '+') append(c)
        }
    }

    private fun loadContacts() {
        if (!granted(CONTACTS)) { contacts = listOf(); names = mapOf(); return }
        val numbers = recents.map { it.number }.distinct()
        Thread {
            val out = mutableListOf<Contact>()
            val phone = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            try {
                contentResolver.query(phone, arrayOf("display_name", "data1"), null, null, "times_contacted DESC, display_name")?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        out.add(Contact(name, digits(c.getString(1) ?: continue)))
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("Dialer", "contacts", e)
            }
            val found = HashMap<String, String?>()
            for (n in numbers) {
                if (n.isBlank()) continue
                try {
                    found[n] = contactName(n)
                } catch (e: Exception) {
                    android.util.Log.w("Dialer", "lookup", e)
                }
            }
            runOnUiThread {
                contacts = out
                if (found != names) {
                    names = found
                    load()
                    render()
                } else refreshName?.invoke()
            }
        }.start()
    }

    private var refreshName: (() -> Unit)? = null

    /** Best name for the typed digits: prefix matches first, then anywhere in the number. */
    private fun match(typed: String): String? {
        if (typed.length < 2) return null
        val q = digits(typed)
        // A local leading 0 is replaced by the country code in saved numbers.
        val local = if (q.startsWith("0") && !q.startsWith("00") && q.length > 3) q.drop(1) else null
        val all = contacts.map { it.name to it.digits } +
            recents.filter { it.name != it.number }.map { it.name to digits(it.number) }
        val hits = all.filter { it.second.startsWith(q) }.ifEmpty {
            all.filter { it.second.contains(q) || (local != null && it.second.startsWith("+") && it.second.contains(local)) }
        }.map { it.first }
        return hits.firstOrNull()
    }

    /** Shrinks a view while it is pressed and springs it back. */
    private fun bounce(v: View) = v.setOnTouchListener { view, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                view.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.animation.TimeInterpolator { t -> val u = t - 1f; u * u * (4f * u + 3f) + 1f }).start()
        }
        false
    }

    private fun appear(v: View, delay: Long) {
        v.alpha = 0f
        v.translationY = dp(18).toFloat()
        v.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(260)
            .setInterpolator(android.animation.TimeInterpolator { t -> 1f - (1f - t) * (1f - t) }).start()
    }

    private fun load() {
        if (!granted(LOG)) return
        val out = mutableListOf<Recent>()
        val cols = arrayOf(Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE, Calls.DATE, "_id")
        val c = contentResolver.query(Calls.CONTENT_URI, cols, null, null, Calls.DATE + " DESC")
        if (c != null) {
            while (out.size < 2000 && c.moveToNext()) {
                val n = c.getString(0) ?: ""
                val name = if (names.containsKey(n)) names[n] else c.getString(1)
                val shown = if (name.isNullOrBlank()) (if (n.isBlank()) "رقم خاص" else n) else name
                out.add(Recent(c.getLong(4), shown, n, c.getInt(2), c.getLong(3)))
            }
            c.close()
        }
        recents = out
    }

    /** One row per name (or unsaved number), newest first, holding every call id behind it. */
    private fun grouped(calls: List<Recent>) =
        calls.groupBy { if (it.number.isBlank()) "" else it.name }.values.map { g ->
            val last = g.first()
            Recent(last.id, last.name, last.number, last.type, last.date, g.map { it.id })
        }.take(50)

    private fun call(n: String) {
        if (n.isBlank()) return
        if (!granted(CALL)) { pending = n; requestPermissions(arrayOf(CALL, PHONE), 1); return }
        if (!granted(PHONE)) { pending = n; requestPermissions(arrayOf(PHONE), 1); return }
        // Only the default dialer gets the call, so no call starts without the role.
        if (!isDefault()) { pending = n; askDefault(); return }
        try {
            val telecom = getSystemService("telecom") as android.telecom.TelecomManager
            val accounts = if (granted(PHONE)) telecom.callCapablePhoneAccounts else listOf()
            val preferred = if (granted(PHONE)) telecom.getDefaultOutgoingPhoneAccount("tel") else null
            if (preferred == null && accounts.size > 1) {
                val names = accounts.mapIndexed { i, a ->
                    telecom.getPhoneAccount(a)?.label?.toString() ?: "SIM ${i + 1}"
                }.toTypedArray()
                android.app.AlertDialog.Builder(this).setTitle("اختر الشريحة")
                    .setItems(names) { _, i -> place(n, accounts[i]) }.show()
            } else place(n, preferred ?: accounts.firstOrNull())
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر الاتصال: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun place(n: String, account: android.telecom.PhoneAccountHandle?) {
        try {
            val telecom = getSystemService("telecom") as android.telecom.TelecomManager
            // Codes such as #0# or *100# are run by the phone itself, not treated as a call.
            if (n.startsWith("*#*#") && n.endsWith("#*#*")) {
                val phone = getSystemService("phone") as android.telephony.TelephonyManager
                phone.javaClass.getMethod("sendDialerSpecialCode", String::class.java)
                    .invoke(phone, n.substring(4, n.length - 4))
                return
            }
            if (n.endsWith("#") && isDefault() &&
                (if (account != null) telecom.handleMmi(n, account) else telecom.handleMmi(n))) return
            val extras = Bundle()
            if (account != null) extras.putParcelable("android.telecom.extra.PHONE_ACCOUNT_HANDLE", account)
            if (CallService.call == null) CallService.reset()
            telecom.placeCall(Uri.fromParts("tel", n, null), extras)
            // Opened from here too, since some phones block a service from opening a screen.
            if (!n.endsWith("#")) startActivity(Intent(this, CallActivity::class.java).putExtra("number", n))
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر الاتصال: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != 4) return
        val n = pending
        pending = ""
        if (n.isNotEmpty()) {
            if (isDefault()) call(n) else Toast.makeText(this, "عيّن Dialer كتطبيق افتراضي لبدء المكالمة", Toast.LENGTH_LONG).show()
        }
        render()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (code == 1 && r.isNotEmpty() && r[0] != PERMISSION_GRANTED && !granted(CALL) && !shouldShowRequestPermissionRationale(CALL)) {
            Toast.makeText(this, "فعّل إذن الهاتف من الأذونات", Toast.LENGTH_LONG).show()
            startActivity(Intent("android.settings.APPLICATION_DETAILS_SETTINGS", Uri.fromParts("package", packageName, null)))
        }
        // Take the number first: call() may set pending again for the next prompt.
        val n = pending
        pending = ""
        if (n.isNotEmpty() && code == 1 && r.isNotEmpty() && r.all { it == PERMISSION_GRANTED }) call(n)
        if (code == 6 && r.isNotEmpty() && r[0] == PERMISSION_GRANTED) confirmDelete()
        if (code == 5 && !isDefault()) askDefault()
        load()
        loadContacts()
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        setCornerRadius(dp(radius).toFloat())
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(s: String, size: Int, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(s: String, color: Int, radius: Int, size: Int, click: () -> Unit) =
        label(s, size, ink, true).apply {
            gravity = Gravity.CENTER
            background = shape(color, radius)
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { click() }
            bounce(this)
        }

    private fun icon(res: Int, color: Int, radius: Int, desc: String, click: () -> Unit) =
        ImageButton(this).apply {
            setImageResource(res)
            background = shape(color, radius)
            contentDescription = desc
            setOnClickListener { click() }
            bounce(this)
        }

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun render() {
        val root = column().apply {
            setBackgroundColor(bg)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            fitsSystemWindows = true
        }
        root.addView(if (showLog) logView() else padView(), lp(MATCH, 0, 1f))
        if (!isDefault()) root.addView(pill("تعيين كتطبيق الاتصال الافتراضي", chip, 12, 14) { askDefault() },
            lp(MATCH, dp(44)).apply { setMargins(dp(16), 0, dp(16), dp(8)) })
        val tabs = LinearLayout(this).apply {
            background = shape(track, 16)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        tabs.addView(pill("لوحة الأرقام", if (showLog) track else Color.WHITE, 12, 15) {
            showLog = false; stopSelect(); render()
        }, lp(0, dp(52), 1f))
        tabs.addView(pill("الأخيرة", if (showLog) Color.WHITE else track, 12, 15) {
            showLog = true; stopSelect(); render()
        }, lp(0, dp(52), 1f))
        root.addView(tabs, lp(MATCH, WRAP).apply { setMargins(dp(16), 0, dp(16), dp(16)) })
        setContentView(root)
        val screen = "$showLog$missedOnly"
        if (screen != drawn) {
            appear(root.getChildAt(0), 0)
            drawn = screen
        }
    }

    private fun padView(): View {
        val page = column().apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        val display = column().apply { setGravity(Gravity.CENTER) }
        val shown = label(number, 36).apply { gravity = Gravity.CENTER; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.START }
        val hint = label("", 15, muted).apply { gravity = Gravity.CENTER }
        display.addView(shown, lp(MATCH, WRAP))
        display.addView(hint, lp(MATCH, WRAP))
        page.addView(display, lp(MATCH, 0, 1f))
        fun update() {
            val grew = number.length > shown.text.length
            shown.text = number
            if (grew) {
                shown.scaleX = 1.1f; shown.scaleY = 1.1f
                shown.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            val name = match(number)
            val next = name ?: when {
                !granted(CONTACTS) -> "اضغط للسماح بعرض أسماء جهات الاتصال"
                number.isEmpty() -> "اكتب الرقم"
                else -> ""
            }
            hint.setTextColor(if (name != null) green else muted)
            hint.textSize = if (name != null) 20f else 15f
            if (hint.text.toString() != next) {
                hint.text = next
                if (next.isNotEmpty()) appear(hint, 0)
            }
        }
        hint.setOnClickListener { if (!granted(CONTACTS)) requestPermissions(arrayOf(CONTACTS), 3) }
        refreshName = { update() }
        update()
        val card = column().apply {
            background = shape(Color.WHITE, 24)
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }
        for (keys in listOf("123", "456", "789", "*0#")) {
            val row = LinearLayout(this)
            for (k in keys) {
                val b = pill(k.toString(), bg, 14, 26) {
                    if (number.length < 30) number += k
                    update()
                }
                b.setPadding(0, 0, 0, 0)
                if (k == '0') b.setOnLongClickListener { number += "+"; update(); true }
                row.addView(b, lp(0, dp(52), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            card.addView(row)
        }
        page.addView(card, lp(MATCH, WRAP))
        val actions = LinearLayout(this).apply { setGravity(Gravity.CENTER_VERTICAL) }
        val callCell = FrameLayout(this)
        callCell.addView(icon(R.drawable.call_white, green, 32, "اتصال") { call(number) },
            FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        val eraseCell = FrameLayout(this)
        val erase = icon(R.drawable.erase, bg, 14, "مسح") { number = number.dropLast(1); update() }
        erase.setOnLongClickListener { number = ""; update(); true }
        eraseCell.addView(erase, FrameLayout.LayoutParams(dp(64), dp(48), Gravity.CENTER))
        actions.addView(View(this), lp(0, 1, 1f))
        actions.addView(callCell, lp(0, WRAP, 1f))
        actions.addView(eraseCell, lp(0, WRAP, 1f))
        page.addView(actions, lp(MATCH, WRAP).apply { topMargin = dp(16) })
        return page
    }

    private fun stopSelect() { selecting = false; everything = false; picked.clear() }

    override fun onBackPressed() {
        if (selecting) { stopSelect(); render() } else super.onBackPressed()
    }

    private var removeRows: (() -> Unit)? = null

    private fun confirmDelete() {
        if (picked.isEmpty() || deleting) return
        val write = "android.permission.WRITE_CALL_LOG"
        if (!granted(write)) { requestPermissions(arrayOf(write), 6); return }
        val what = if (!everything) "${pickedCalls().size} من المكالمات المحددة"
            else if (missedOnly) "كل المكالمات الفائتة" else "سجل المكالمات بالكامل"
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val card = column().apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = shape(Color.WHITE, 24)
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }
        card.addView(label("حذف", 22, ink, true))
        card.addView(label("هل تريد حذف $what؟", 16, muted), lp(MATCH, WRAP).apply { topMargin = dp(12) })
        val buttons = LinearLayout(this)
        buttons.addView(pill("إلغاء", track, 16, 15) { dialog.dismiss() },
            lp(0, dp(52), 1f).apply { marginEnd = dp(8) })
        val yes = pill("حذف", red, 16, 15) { dialog.dismiss(); deleting = true; removeRows?.invoke() }
        yes.setTextColor(Color.WHITE)
        buttons.addView(yes, lp(0, dp(52), 1f))
        card.addView(buttons, lp(MATCH, WRAP).apply { topMargin = dp(24) })
        dialog.setContentView(card)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(resources.displayMetrics.widthPixels - dp(32), WRAP)
        appear(card, 0)
    }

    /** Every call behind the selected rows. */
    private fun pickedCalls() =
        grouped(if (missedOnly) recents.filter { it.type == Calls.MISSED_TYPE } else recents)
            .filter { it.id in picked }.flatMap { it.ids }

    private fun delete() {
        val where = if (!everything) "_id IN (${pickedCalls().joinToString(",")})"
            else if (missedOnly) "${Calls.TYPE} = ${Calls.MISSED_TYPE}" else null
        Thread {
            val error = try { contentResolver.delete(Calls.CONTENT_URI, where, null); null } catch (e: Exception) { e.message }
            runOnUiThread {
                if (error != null) Toast.makeText(this, "تعذر الحذف: $error", Toast.LENGTH_LONG).show()
                deleting = false
                stopSelect()
                load()
                drawn = null
                render()
            }
        }.start()
    }

    private fun logView(): View {
        val page = column().apply { setPadding(dp(16), dp(24), dp(16), dp(12)) }
        val items = grouped(if (missedOnly) recents.filter { it.type == Calls.MISSED_TYPE } else recents)
        picked.retainAll(items.map { it.id })
        val title = label("", 28, ink, true)
        page.addView(title)
        val chips = LinearLayout(this)
        chips.addView(pill("الكل", if (missedOnly) bg else chip, 12, 14) {
            missedOnly = false; stopSelect(); render()
        }, lp(WRAP, dp(44)))
        chips.addView(pill("الفائتة", if (missedOnly) chip else bg, 12, 14) {
            missedOnly = true; stopSelect(); render()
        }, lp(WRAP, dp(44)))
        var update: () -> Unit = {}
        page.addView(chips, lp(MATCH, WRAP).apply { setMargins(0, dp(12), 0, dp(12)) })
        val bar = LinearLayout(this)
        val all = pill("تحديد الكل", chip, 12, 14) {
            everything = !everything
            picked.clear()
            if (everything) picked.addAll(items.map { it.id })
            update()
        }
        val remove = pill("حذف", Color.parseColor("#F9DEDC"), 12, 14) { confirmDelete() }
        remove.setTextColor(red)
        bar.addView(all, lp(0, dp(48), 1f).apply { marginEnd = dp(8) })
        bar.addView(remove, lp(0, dp(48), 1f))
        val list = column()
        val rows = mutableListOf<Pair<Long, View>>()
        val updates = mutableListOf<() -> Unit>()
        if (!granted(LOG)) {
            list.addView(label("اسمح بقراءة سجل المكالمات لعرضها هنا.", 15, muted))
            list.addView(pill("السماح", chip, 12, 15) { requestPermissions(arrayOf(LOG), 2) },
                lp(MATCH, dp(48)).apply { topMargin = dp(12) })
        } else if (items.isEmpty()) {
            val empty = label("لا توجد مكالمات.", 15, muted)
            list.addView(empty)
            appear(empty, 100)
        } else items.forEachIndexed { i, r ->
            val (item, refresh) = row(r) { update() }
            rows.add(r.id to item)
            updates.add(refresh)
            list.addView(item, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
            if (drawn != "$showLog$missedOnly" && i < 12) appear(item, i * 45L)
        }
        page.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f))
        page.addView(bar, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        update = {
            title.text = if (selecting) "المحدد: " + (if (everything) "الكل" else picked.size.toString()) else "الأخيرة"
            all.text = if (everything) "إلغاء تحديد الكل" else "تحديد الكل"
            remove.alpha = if (picked.isEmpty()) 0.4f else 1f
            if (selecting && bar.visibility != View.VISIBLE) appear(bar, 0)
            bar.visibility = if (selecting) View.VISIBLE else View.GONE
            updates.forEach { it() }
        }
        bar.visibility = View.GONE
        update()
        removeRows = {
            val gone = rows.filter { it.first in picked }
            gone.take(12).forEachIndexed { i, it ->
                it.second.animate().translationX(-it.second.width.toFloat()).alpha(0f)
                    .setStartDelay(i * 40L).setDuration(240).start()
            }
            page.postDelayed({ delete() }, 240L + 40L * minOf(gone.size, 12))
        }
        return page
    }

    private fun row(r: Recent, changed: () -> Unit): Pair<View, () -> Unit> {
        val missed = r.type == Calls.MISSED_TYPE
        val type = when (r.type) {
            Calls.MISSED_TYPE -> "فائتة"
            Calls.OUTGOING_TYPE -> "صادرة"
            Calls.INCOMING_TYPE -> "واردة"
            else -> "مكالمة"
        }
        val row = LinearLayout(this).apply {
            setGravity(Gravity.CENTER_VERTICAL)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val fill = shape(Color.WHITE, 16)
        row.background = fill
        val avatar = label("", 18, ink, true).apply { gravity = Gravity.CENTER }
        row.addView(avatar, lp(dp(44), dp(44)))
        val texts = column().apply { setPadding(dp(12), 0, dp(12), 0) }
        // Isolate unsaved numbers so they stay left-to-right beside the count.
        val title = if (r.name == r.number) "\u2066${r.name}\u2069" else r.name
        texts.addView(label(if (r.ids.size > 1) "$title (${r.ids.size})" else title, 16, if (missed) red else ink, true))
        texts.addView(label(type + "، " + DateUtils.getRelativeTimeSpanString(r.date), 13, muted))
        row.addView(texts, lp(0, WRAP, 1f))
        val dial = icon(R.drawable.call_green, Color.parseColor("#E2F2EA"), 22, "اتصال بـ " + r.name) {
            call(r.number)
        }
        row.addView(dial, lp(dp(44), dp(44)))
        fun toggle() {
            if (!picked.remove(r.id)) picked.add(r.id)
            everything = false
            if (picked.isEmpty()) selecting = false
            changed()
        }
        row.setOnClickListener {
            if (selecting) toggle() else { number = r.number; showLog = false; render() }
        }
        row.setOnLongClickListener { selecting = true; toggle(); true }
        bounce(row)
        var was: Boolean? = null
        return row to {
            val on = r.id in picked
            dial.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
            fill.setColor(if (on) chip else Color.WHITE)
            avatar.text = if (on) "✓" else r.name.take(1)
            avatar.setTextColor(if (on) Color.WHITE else ink)
            avatar.background = shape(if (on) Color.parseColor("#2448D8") else track, 22)
            if (was != null && was != on) {
                avatar.scaleX = 0.4f; avatar.scaleY = 0.4f
                avatar.animate().scaleX(1f).scaleY(1f).setDuration(220).start()
            }
            was = on
        }
    }
}
