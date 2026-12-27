package dev.dualwield.emu

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var games = listOf<Store.Game>()
    private var shown = listOf<Store.Game>()
    private var tab: Sys? = null
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var action: TextView
    private lateinit var tabs: LinearLayout
    private var scanning = false
    private var iisuPending = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = dp(16)
        tabs = LinearLayout(this)
        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(8)
            selector = android.graphics.drawable.ColorDrawable(0)
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(24))
            adapter = rows
            setOnItemClickListener { _, _, i, _ -> play(shown[i]) }
        }
        empty = TextView(this).apply { setTextColor(INK_MUTED); textSize = 16f; gravity = Gravity.CENTER; setPadding(pad, pad * 2, pad, pad) }
        action = pill("") {}
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            background = AeroBackground(resources.displayMetrics.density)
            setPadding(pad, pad, pad, 0)
            addView(tabs)
            addView(empty)
            addView(action, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        fun tab(label: String, s: Sys?) = tabs.addView(pill(label) { select(s) }.apply { tag = s ?: "all" }, tabParams())
        tab("All", null)
        tab("DS", Sys.NDS); tab("GBA", Sys.GBA); tab("N64", Sys.N64); tab("PS2", Sys.PS2)
        tabs.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        tabs.addView(pill("Settings") { settings() }, tabParams())
        select(null)
    }

    private fun tabParams() = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }

    override fun onResume() {
        super.onResume()
        refresh()
        if (iisuPending && Store.hasAccess(this)) { iisuPending = false; addToIisu() }
    }

    private fun select(s: Sys?) {
        tab = s
        for (i in 0 until tabs.childCount) tabs.getChildAt(i).let { it.isSelected = it.tag == (s ?: "all") }
        show()
    }

    /** L1/R1 switch tabs. */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        val step = when (code) { KeyEvent.KEYCODE_BUTTON_R1 -> 1; KeyEvent.KEYCODE_BUTTON_L1 -> -1; else -> return super.onKeyDown(code, e) }
        val order = listOf(null) + Sys.entries
        select(order[(order.indexOf(tab) + step + order.size) % order.size])
        return true
    }

    private fun refresh() {
        if (!Store.hasAccess(this)) { show(); return }
        if (scanning) return
        scanning = true
        show()
        thread {
            Store.prepareFolders()
            val found = runCatching { Store.scan(this) }.getOrDefault(emptyList())
            runOnUiThread { games = found; scanning = false; show() }
        }
    }

    private fun show() {
        shown = games.filter { tab == null || it.system == tab }
        rows.notifyDataSetChanged()
        val access = Store.hasAccess(this)
        val blank = !access || shown.isEmpty()
        empty.visibility = if (blank) View.VISIBLE else View.GONE
        action.visibility = if (blank && !scanning) View.VISIBLE else View.GONE
        list.visibility = if (blank) View.GONE else View.VISIBLE
        if (!access) {
            empty.text = "DualWield needs access to your files to find games and keep saves in the DualWield folder."
            action.text = "Allow file access"
            action.setOnClickListener { requestAccess() }
        } else {
            empty.text = if (scanning) "Looking for games…"
                else "No ${tab?.label ?: ""} games found. DualWield looks in ROMs folders on internal storage and the SD card.".replace("  ", " ")
            action.text = "Add a game folder"
            action.setOnClickListener { pickFolder() }
        }
    }

    private val rows = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = glassCard()
                addView(TextView(context).apply { setTextColor(INK); textSize = 17f; maxLines = 1 }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply { setTextColor(INK_MUTED); textSize = 13f })
            }
            (row.getChildAt(0) as TextView).text = shown[i].title
            (row.getChildAt(1) as TextView).text = shown[i].system.id.uppercase()
            return row
        }
    }

    private fun play(g: Store.Game) {
        thread { runCatching { LaunchActivity.start(this, g.file, g.system) }.onFailure { e -> runOnUiThread { message("Cannot start this game", e.message ?: "") } } }
    }

    // ------------------------------------------------------------ settings

    private fun settings(selected: Int = 0) {
        val driver = Driver.name(this, Driver.selected(this)) ?: "Mesa Turnip (bundled)"
        glassMenu("Settings", listOf(
            MenuItem("Controls", "All systems", "remap") { controlsMenu { settings(0) } },
            MenuItem("PS2 BIOS", null, "chip", ::biosMenu),
            MenuItem("Graphics driver", driver, "driver", ::chooseDriver),
            MenuItem("Add DualWield to iiSU", null, "link", ::addToIisu),
            MenuItem("Add a game folder", null, "folder", ::pickFolder),
            MenuItem("Licenses", null, "info") {
                message("Licenses", "DualWield is free software under the GNU GPL v3.\n\nCores: melonDS DS (GPLv3), mGBA (MPL 2.0), " +
                    "Mupen64Plus-Next with ParaLLEl-RDP (GPLv2 and others), ARMSX2 / PCSX2 (GPLv3).\n" +
                    "Graphics: Mesa Turnip (MIT), libadrenotools (BSD 2-Clause).")
            },
        ), selected = selected)
    }

    private fun biosMenu() {
        if (!Store.hasAccess(this)) { requestAccess(); return }
        thread {
            val all = Bios.installed()
            val current = Bios.selected(this, all)
            runOnUiThread {
                if (!isFinishing) glassMenu("PS2 BIOS", all.map { b ->
                    MenuItem(b.label, b.date, if (b === current) "check" else null) { Bios.select(this, b.name); biosMenu() }
                } + MenuItem("Add a BIOS", ".bin, .zip or .7z", "folder") { pickFile(REQ_BIOS) },
                    if (all.isEmpty()) "No BIOS yet. Use one dumped from your own console." else "Games start with the one that is ticked.")
            }
        }
    }

    /** The archive holds several: let the user pick instead of copying them all. */
    private fun chooseBios(file: File, found: List<Bios.Image>) {
        if (isFinishing) return
        glassMenu("Choose a BIOS", found.map { b ->
            MenuItem(b.label, b.date, "chip") {
                thread {
                    val error = runCatching { Bios.install(this, file, b) }.exceptionOrNull()
                    file.parentFile?.deleteRecursively()
                    runOnUiThread { if (error != null) message("That did not work", error.message ?: "Unknown error") else biosMenu() }
                }
            }
        }, "Pick the one that matches your console and the region of your games.")
    }

    private fun addToIisu() {
        if (!Store.hasAccess(this)) {
            iisuPending = true
            glassMessage("iiSU", "DualWield needs file access to add itself to iiSU's emulator list. Turn it on in the next screen, then come back.",
                "Continue", "Cancel", onCancel = { iisuPending = false }) { requestAccess() }
            return
        }
        thread { val m = Iisu.install(this); runOnUiThread { message("iiSU", m) } }
    }

    private fun chooseDriver() {
        val gpu = Native.gpuName().ifEmpty { "Unknown GPU" }
        val now = Driver.selected(this)
        fun item(label: String, id: String) = MenuItem(label, null, if (id == now) "check" else null) { Driver.select(this, id); settings(2) }
        val items = mutableListOf(item("Mesa Turnip for Adreno 6xx/7xx (bundled)", Driver.TURNIP), item("System driver", Driver.SYSTEM))
        Driver.name(this, Driver.CUSTOM)?.let { items += item(it, Driver.CUSTOM) }
        items += MenuItem("Install a driver package", ".zip", "folder") { pickFile(REQ_DRIVER) }
        glassMenu("Graphics driver", items, gpu)
    }

    private fun message(title: String, text: String) {
        if (!isFinishing) glassMessage(title, text)
    }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(app) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
    }

    private fun pickFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    private fun pickFile(req: Int) =
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), req)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        thread {
            val error = runCatching {
                when (req) {
                    REQ_FOLDER -> {
                        val (vol, rel) = (DocumentsContract.getTreeDocumentId(uri) + ":").split(":")
                        val dir = File(if (vol == "primary") android.os.Environment.getExternalStorageDirectory() else File("/storage/$vol"), rel)
                        check(dir.canRead()) { "DualWield cannot read that folder." }
                        Store.prefs(this).edit().putStringSet("folders", Store.extraFolders(this) + dir.path).commit()
                    }
                    REQ_BIOS -> {
                        val dir = File(cacheDir, "bios").apply { deleteRecursively(); mkdirs() }
                        val file = File(dir, File(Store.displayName(this, uri) ?: "bios.bin").name)
                        contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
                        val found = Bios.find(file)
                        check(found.isNotEmpty()) { "There is no PS2 BIOS in that file. DualWield accepts a BIOS file, or a .zip or .7z that contains one." }
                        if (found.size == 1) { Bios.install(this, file, found[0]); dir.deleteRecursively() }
                        else runOnUiThread { chooseBios(file, found) }
                    }
                    REQ_DRIVER -> {
                        contentResolver.openInputStream(uri)!!.use { Driver.install(this, Driver.CUSTOM, it) }
                        Driver.select(this, Driver.CUSTOM)
                    }
                }
            }.exceptionOrNull()
            runOnUiThread { if (error != null) message("That did not work", error.message ?: "Unknown error") else refresh() }
        }
    }

    private companion object { const val REQ_FOLDER = 10; const val REQ_BIOS = 11; const val REQ_DRIVER = 12 }
}
