package fr.local.convertisseuraudio

import android.Manifest
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.*
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.text.*
import java.io.File
import java.text.DecimalFormat
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var screenFrame: LinearLayout
    private var headerRow: LinearLayout? = null
    private var page = "converter"
    private val library by lazy { LibraryMeta(this) }
    private var noteField: EditText? = null
    private var noteKey: String? = null
    private var savedNote = ""
    private var noteToggle: (() -> Unit)? = null
    private fun flushNote() {
        val key=noteKey ?: return
        val value=noteField?.text?.toString() ?: return
        if(value==savedNote) return
        try { library.updateNote(key,value); savedNote=value }
        catch(_:Exception) { Toast.makeText(this,"Impossible de sauvegarder la note",Toast.LENGTH_LONG).show() }
    }
    private fun clearNoteEditor() { flushNote(); noteField=null; noteKey=null; noteToggle=null }
    private fun inlineNotes(file:AudioStorage.Recording) {
        savedNote=library.get(file.key).note; noteKey=file.key
        val editor=EditText(this).apply {
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(savedNote); hint="Ajouter une note…"; textSize=15f; gravity=Gravity.TOP or Gravity.START
            setTextColor(colors[0]); setHintTextColor(colors[1]); minLines=3; maxLines=6; setPadding(dp(12),dp(10),dp(12),dp(10))
            background=android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius=dp(12).toFloat() }
            isVerticalScrollBarEnabled=true
            setOnTouchListener { v,event -> v.parent?.requestDisallowInterceptTouchEvent(event.actionMasked!=MotionEvent.ACTION_UP && event.actionMasked!=MotionEvent.ACTION_CANCEL && (v.canScrollVertically(1)||v.canScrollVertically(-1))); false }
        }
        noteField=editor
        val header=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(44); isClickable=true; isFocusable=true }
        val label=text("Notes",15f,true).apply { setTextColor(accent) }
        val chevron=text("",20f).apply { setTextColor(accent); gravity=Gravity.CENTER }
        header.addView(label,LinearLayout.LayoutParams(0,-2,1f)); header.addView(chevron,LinearLayout.LayoutParams(dp(40),-2))
        root.addView(header); root.addView(editor,LinearLayout.LayoutParams(-1,-2))
        var expanded=prefs.getBoolean("notes_expanded",true)
        fun render() { editor.visibility=if(expanded) View.VISIBLE else View.GONE; chevron.text=if(expanded) "⌃" else "⌄"; header.contentDescription=if(expanded) "Replier les notes" else "Ouvrir les notes" }
        fun toggle() { if(expanded) { flushNote(); (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editor.windowToken,0); editor.clearFocus() }; expanded=!expanded; prefs.edit().putBoolean("notes_expanded",expanded).apply(); render() }
        header.setOnClickListener { toggle() }; noteToggle={ if(!expanded) toggle(); editor.requestFocus(); (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT) }; render()
    }
    private var favoritesOnly=false
    private var folderFilter: String?=null
    private fun editNote(file:AudioStorage.Recording) {
        val entry=library.get(file.key)
        val input=field(entry.note,"Note").apply { setSingleLine(false); minLines=5; gravity=Gravity.TOP }
        android.app.AlertDialog.Builder(this).setTitle("Notes · ${file.title}").setView(input).setNegativeButton("Annuler",null).setPositiveButton("Enregistrer") { _,_ -> library.put(file.key,library.get(file.key).copy(note=input.text.toString())) }.show()
    }
    private fun toggleFavorite(file:AudioStorage.Recording) { val entry=library.get(file.key); library.put(file.key,entry.copy(favorite=!entry.favorite)); if(page=="files") showFiles() else Toast.makeText(this,if(entry.favorite) "Favori retiré" else "Favori ajouté",Toast.LENGTH_SHORT).show() }
    private fun assignFolder(file:AudioStorage.Recording) {
        val entry=library.get(file.key); val input=field(entry.folder,"Ex. Projets/Réunion")
        android.app.AlertDialog.Builder(this).setTitle("Dossier de classement").setMessage("Utilise / pour les sous-dossiers. Vide = racine.").setView(input).setNegativeButton("Annuler",null).setPositiveButton("Enregistrer") { _,_ -> library.put(file.key,library.get(file.key).copy(folder=input.text.toString().trim().split('/').map { it.trim() }.filter { it.isNotEmpty() && it!="." && it!=".." }.joinToString("/"))); if(page=="files") showFiles() }.show()
    }
    private fun chooseSort() {
        val labels=arrayOf("Date décroissante","Date croissante","Nom A–Z","Nom Z–A","Durée décroissante","Durée croissante","Taille décroissante","Taille croissante")
        android.app.AlertDialog.Builder(this).setTitle("Trier").setSingleChoiceItems(labels,prefs.getInt("library_sort",0).coerceIn(0,7)) { d,i -> prefs.edit().putInt("library_sort",i).apply(); d.dismiss(); showFiles() }.show()
    }
    private fun chooseFolder() {
        val options=listOf("Tous les dossiers", "Racine")+library.folders().flatMap { path -> val parts=path.split('/'); parts.indices.map { parts.take(it+1).joinToString("/") } }.distinct().sorted()
        android.app.AlertDialog.Builder(this).setTitle("Dossiers").setItems(options.toTypedArray()) { _,i -> folderFilter=when(i) { 0->null; 1->""; else->options[i] }; showFiles() }.show()
    }
    private var player: MediaPlayer? = null
    private var activeFile: String? = null
    private fun releasePlayer() {
        player?.let { m -> activeFile?.let { k -> runCatching { prefs.edit().putInt("position:$k", m.currentPosition).apply() } } }
        player?.release(); player = null; activeFile = null
    }
    private fun mediaFor(file: AudioStorage.Recording): MediaPlayer? {
        if (activeFile == file.key && player != null) return player
        releasePlayer()
        val m = MediaPlayer()
        return try {
            if (file.uri != null) m.setDataSource(this, file.uri) else m.setDataSource(file.file!!.absolutePath)
            m.prepare(); m.seekTo(prefs.getInt("position:${file.key}",0).coerceIn(0,m.duration.coerceAtLeast(0)))
            player=m; activeFile=file.key; m.setOnCompletionListener { if(player===m && page=="files") showFiles() }; m
        } catch (_: Exception) { m.release(); null }
    }
    private val durationCache = mutableMapOf<String, Pair<Long, Long>>()
    private fun durationOf(file: AudioStorage.Recording): Long {
        durationCache[file.key]?.takeIf { it.first == file.modified }?.let { return it.second }
        val r = android.media.MediaMetadataRetriever()
        val ms = try { if(file.uri!=null) r.setDataSource(this,file.uri) else r.setDataSource(file.file!!.path); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L }
        catch (_: Exception) { -1L } finally { runCatching { r.release() } }
        if(ms >= 0) durationCache[file.key] = file.modified to ms
        return ms
    }
    private fun shortTime(ms: Long) = if(ms < 0) "—" else if(ms in 1L..999L) String.format(Locale.FRANCE,"%.2f s",ms/1000.0) else String.format(Locale.FRANCE,"%02d:%02d",ms/60000,ms/1000%60)
    private inner class GlyphButton(context: Context): Button(context) {
        private var glyph = 0
        private var art: android.graphics.drawable.Drawable? = null
        fun updateGlyph(value: Int) {
            if(glyph==value) return
            glyph=value; art=if(value!=0) context.getDrawable(value)?.mutate() else null; invalidate()
        }
        override fun onDraw(canvas:android.graphics.Canvas) {
            if(glyph==0) { super.onDraw(canvas); return }
            val icon=art ?: return
            val size=dp(if(width>=dp(64) && height>=dp(64)) 30 else 24)
            val left=(width-size)/2; val top=(height-size)/2
            icon.setBounds(left,top,left+size,top+size); icon.setTint(currentTextColor); icon.draw(canvas)
        }
    }
    private fun iconFor(label:String):Int=when(label) {
        "‹" -> R.drawable.ui_back; "⚙" -> R.drawable.ui_settings; "♲", "⌫", "Supprimer" -> R.drawable.ui_trash
        "☑" -> R.drawable.ui_select; "☐" -> R.drawable.ui_select_empty; "☷" -> R.drawable.ui_folder; "✓" -> R.drawable.ui_check; "⋮" -> R.drawable.ui_more
        "▶" -> R.drawable.ui_play; "Ⅱ" -> R.drawable.ui_pause; "■" -> R.drawable.ui_stop; "●" -> R.drawable.ui_record
        "↶", "↶ Restaurer" -> R.drawable.ui_restore; "↶ 10" -> R.drawable.ui_rewind; "10 ↷" -> R.drawable.ui_forward
        "Partager" -> R.drawable.ui_share; "Repères", "+ Repère", "Marqueur" -> R.drawable.ui_bookmark; "Améliorer" -> R.drawable.ui_wave; "Raccourcir" -> R.drawable.ui_scissors
        "Rechercher" -> R.drawable.ui_search; "×" -> R.drawable.ui_close; "⇅" -> R.drawable.ui_swap; "▢" -> R.drawable.ui_copy; "☆" -> R.drawable.ui_star
        else -> 0
    }
    private fun showGlyph(b:Button?,label:String) { if(b is GlyphButton) { b.updateGlyph(iconFor(label)); val displayed=if(iconFor(label)==0) label else ""; if(b.text.toString()!=displayed) b.text=displayed } else b?.text=label }
    private fun iconButton(label:String, description:String, action:()->Unit): Button = GlyphButton(this).apply {
        isAllCaps=false; minWidth=0; minimumWidth=0; minHeight=0; minimumHeight=0; textSize=15f; gravity=Gravity.CENTER; contentDescription=description; setTextColor(colors[0]); setPadding(0,0,0,0)
        val mask=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(-1) }
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22596B8D),null,mask)
        showGlyph(this,label); setOnClickListener { action() }
    }
    private fun bottomSpace() { root.addView(Space(this),LinearLayout.LayoutParams(1,0,1f)) }
    private fun labeledControl(label:String, description:String, action:()->Unit):LinearLayout=LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; addView(iconButton(label,description,action),LinearLayout.LayoutParams(dp(48),dp(48)))
        addView(text(description,11f).apply { gravity=Gravity.CENTER; setPadding(0,0,0,0) }); setOnClickListener { action() }
    }
    private fun labeledPrimary(label:String, description:String, action:()->Unit):LinearLayout=LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; addView(primary(label,action),LinearLayout.LayoutParams(dp(72),dp(72)))
        addView(text(description,11f).apply { gravity=Gravity.CENTER; setPadding(0,0,0,0) })
    }


    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    // Conversion factors expressed relative to the SI/reference unit of each family.
    private val categories = linkedMapOf(
        "Longueur" to linkedMapOf("mm" to .001, "cm" to .01, "m" to 1.0, "km" to 1000.0, "in" to .0254, "ft" to .3048, "yd" to .9144, "mile" to 1609.344),
        "Surface" to linkedMapOf("mm²" to .000001, "cm²" to .0001, "m²" to 1.0, "km²" to 1e6, "ha" to 10000.0, "ft²" to .09290304),
        "Volume" to linkedMapOf("mL" to .001, "cL" to .01, "L" to 1.0, "m³" to 1000.0, "ft³" to 28.316846592, "gal US" to 3.785411784),
        "Masse" to linkedMapOf("mg" to 1e-6, "g" to .001, "kg" to 1.0, "t" to 1000.0, "lb" to .45359237, "oz" to .028349523125),
        "Température" to linkedMapOf("°C" to 1.0, "°F" to 1.0, "K" to 1.0),
        "Écart de température" to linkedMapOf("K" to 1.0, "°C" to 1.0, "°F" to 5.0/9.0),
        "Vitesse" to linkedMapOf("m/s" to 1.0, "km/h" to 1.0/3.6, "mph" to .44704, "nœud" to .514444444),
        "Débit volumique • CVC" to linkedMapOf("m³/h" to 1.0, "m³/s" to 3600.0, "L/s" to 3.6, "L/min" to .06, "CFM" to 1.69901079552, "ft³/h" to .028316846592),
        "Débit massique • CVC" to linkedMapOf("kg/s" to 1.0, "kg/h" to 1.0/3600.0, "t/h" to 1000.0/3600.0, "lb/h" to .45359237/3600.0),
        "Pression • CVC" to linkedMapOf("Pa" to 1.0, "hPa" to 100.0, "kPa" to 1000.0, "bar" to 1e5, "mbar" to 100.0, "mmCE" to 9.80665, "mCE" to 9806.65, "inH₂O" to 249.08891, "psi" to 6894.757293),
        "Puissance • CVC" to linkedMapOf("W" to 1.0, "kW" to 1000.0, "MW" to 1e6, "BTU/h" to .29307107017, "kBTU/h" to 293.07107017, "TR" to 3516.8528421, "kcal/h" to 1.163),
        "Énergie • CVC" to linkedMapOf("J" to 1.0, "kJ" to 1000.0, "MJ" to 1e6, "Wh" to 3600.0, "kWh" to 3.6e6, "BTU" to 1055.05585262, "kcal" to 4184.0),
        "Coefficient U" to linkedMapOf("W/(m²·K)" to 1.0, "BTU/(h·ft²·°F)" to 5.678263337),
        "Résistance thermique R" to linkedMapOf("m²·K/W" to 1.0, "h·ft²·°F/BTU" to .1761101838),
        "Conductivité thermique" to linkedMapOf("W/(m·K)" to 1.0, "mW/(m·K)" to .001, "BTU/(h·ft·°F)" to 1.730734666),
        "Chaleur massique" to linkedMapOf("J/(kg·K)" to 1.0, "kJ/(kg·K)" to 1000.0, "BTU/(lb·°F)" to 4186.8),
        "Masse volumique" to linkedMapOf("kg/m³" to 1.0, "g/cm³" to 1000.0, "lb/ft³" to 16.01846337),
        "Viscosité dynamique" to linkedMapOf("Pa·s" to 1.0, "mPa·s" to .001, "cP" to .001),
        "Viscosité cinématique" to linkedMapOf("m²/s" to 1.0, "mm²/s" to 1e-6, "cSt" to 1e-6),
        "Fréquence" to linkedMapOf("Hz" to 1.0, "kHz" to 1000.0, "MHz" to 1e6, "tr/min" to 1.0/60.0),
        "Temps" to linkedMapOf("s" to 1.0, "min" to 60.0, "h" to 3600.0, "jour" to 86400.0),
        "Angle" to linkedMapOf("°" to 1.0, "rad" to 180.0/Math.PI, "tour" to 360.0)
    )
    private var lastVolumePress = 0L
    private var consumeVolumeUp = false
    private var privacyPending = false
    private var savePanel: android.app.Dialog? = null
    private var privacyPanel: android.app.Dialog? = null
    private val privacyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (prefs.getString("lock_action", "stay") == "privacy" && page in setOf("audio", "files", "player", "audio_settings", "voice_settings")) privacyPending = true
        }
    }
    private val receiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (RecorderService.state == "idle") {
                lastVolumePress = 0L
                when (intent?.getStringExtra("navigation")) {
                    "stop_exit" -> { savePanel?.dismiss(); privacyPanel?.dismiss(); finishAndRemoveTask(); return }
                    "stop_home" -> { savePanel?.dismiss(); privacyPanel?.dismiss(); privacyPending = false; renderConverter(); return }
                }
            }
            if (page == "audio") updateRecorderControls()
            intent?.getStringExtra("message")?.let { Toast.makeText(this@MainActivity,it,Toast.LENGTH_SHORT).show(); if(page=="audio") showAudio() }
        }
    }
    private fun registerLocal(filter: String, r: android.content.BroadcastReceiver) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, IntentFilter(filter), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(r, IntentFilter(filter))
    }
    private var profileText: TextView? = null
    private var status: TextView? = null
    private var timerText: TextView? = null
    private var routeText: TextView? = null
    private var pauseButton: Button? = null
    private var liveMarkerButton: Button? = null
    private var waveform: WaveformView? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val meterTick = object : Runnable { override fun run() { if (page == "audio") { updateRecorderControls(); waveform?.live(RecorderService.peaks, RecorderService.recordedMs); waveform?.markers(if(RecorderService.state=="idle") emptyList() else RecorderService.liveMarkers); uiHandler.postDelayed(this, 40) } } }
    private var startButton: Button? = null
    private val dark get() = resources.configuration.uiMode and 0x30 == 0x20
    private val colors get() = if (dark) intArrayOf(0xffE4E8EF.toInt(), 0xffADB8C8.toInt()) else intArrayOf(0xff263244.toInt(), 0xff596579.toInt())
    private val accent get() = if (dark) 0xffA9BADA.toInt() else 0xff596B8D.toInt()
    private val surface get() = if (dark) 0xff292929.toInt() else 0xffFFFFFF.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (dark) R.style.AppThemeDark else R.style.AppTheme)
        super.onCreate(savedInstanceState)
        // Protects screen content in recent-app previews and screenshots.
        applyPrivacy()
        registerLocal(RecorderService.ACTION_STATE, receiver)
        registerLocal(Intent.ACTION_SCREEN_OFF, privacyReceiver)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 22)
        if (getDatabasePath("library.db").exists()) DurableMetadata.changed(this)
        else DurableMetadata.recoverIfMissing(this) {
            runOnUiThread { if (page == "files" && !isDestroyed) showFiles() }
        }
        renderConverter()
    }
    override fun onStart() { super.onStart(); if (page == "audio") { uiHandler.removeCallbacks(meterTick); uiHandler.post(meterTick) } }
    override fun onPause() { flushNote(); super.onPause() }
    override fun onStop() { player?.let { m -> activeFile?.let { key -> runCatching { val pos=m.currentPosition; if(prefs.getInt("position:$key",0)!=pos){prefs.edit().putInt("position:$key",pos).apply(); DurableMetadata.changed(this)} } } }; lastVolumePress = 0L; consumeVolumeUp = false; uiHandler.removeCallbacks(meterTick); super.onStop() }
    override fun onResume() {
        super.onResume()
        if (privacyPending) {
            privacyPending = false
            val active = RecorderService.state in setOf("recording", "paused", "connecting", "saving")
            val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setBackgroundColor(if (dark) 0xff191919.toInt() else 0xffF6F6F6.toInt())
                setPadding(dp(24), dp(24), dp(24), dp(24))
                addView(this@MainActivity.text(if (active) "Enregistrement audio actif" else "Contenu audio protégé", 20f, true))
                addView(this@MainActivity.button("Afficher l’écran audio") { dialog.dismiss() })
            }
            privacyPanel = dialog
            dialog.setOnDismissListener { privacyPanel = null }
            dialog.setContentView(panel); dialog.setCancelable(false)
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show(); dialog.window?.setLayout(-1, -1)
        }
    }
    override fun onDestroy() { whisperCancel?.set(true); transcriptDialog?.dismiss(); clearNoteEditor(); savePanel?.dismiss(); privacyPanel?.dismiss(); runCatching { unregisterReceiver(receiver) }; runCatching { unregisterReceiver(privacyReceiver) }; releasePlayer(); uiHandler.removeCallbacksAndMessages(null); super.onDestroy() }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val choice = prefs.getString("volume_action", "off")
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_UP && consumeVolumeUp) { consumeVolumeUp = false; return true }
        if (page != "audio" || choice == "off" || RecorderService.state !in setOf("recording", "paused")) {
            lastVolumePress = 0L
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val now = SystemClock.elapsedRealtime()
            if (lastVolumePress != 0L && now - lastVolumePress <= 650L) {
                lastVolumePress = 0L; consumeVolumeUp = true
                sendAction(if (choice == "stop_exit") RecorderService.ACTION_STOP_EXIT else RecorderService.ACTION_STOP)
                return true
            }
            lastVolumePress = now
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onBackPressed() {
        when (page) { "converter" -> super.onBackPressed(); "settings" -> renderConverter(); "audio" -> leaveRecorder(); "audio_settings" -> showAudio(); "voice_settings", "whisper_settings" -> showAudioSettings(); "files" -> { if(selectionMode) { selectionMode=false; selected.clear(); showFiles(); return }; selected.clear(); if(trashMode) { trashMode=false; showFiles() } else showAudio() }; "player" -> showFiles(); "trim", "treatment" -> { editingFile?.let { showPlayer(it) } ?: showFiles() }; else -> renderConverter() }
    }
    private fun applyPrivacy() {
        if (prefs.getBoolean("secure_screen", false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float = 16f, bold: Boolean = false): TextView = TextView(this).apply {
        setText(s); textSize = size; setTextColor(if (bold) colors[0] else colors[1]); if (bold) setTypeface(null, 1); setPadding(0, dp(6), 0, dp(6))
    }
    private fun button(label: String, f: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(colors[0]); backgroundTintList = android.content.res.ColorStateList.valueOf(if (dark) 0xff384353.toInt() else 0xffE5EAF2.toInt())
        setPadding(dp(8),dp(8),dp(8),dp(8)); setOnClickListener { f() }
    }
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(18),dp(16),dp(18),dp(16))
        background = android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius = dp(22).toFloat() }
        elevation = 0f
    }
    private fun cardAdd(view: View) { root.addView(view, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(14) }) }

    private fun field(value: String, hint: String = ""): EditText = EditText(this).apply {
        setText(value); setSingleLine(true); setSelectAllOnFocus(true); this.hint = hint
    }
    private fun screen(title: String, subtitle: String? = null) {
        clearNoteEditor(); transcriptDialog?.dismiss(); transcriptTick=null
        val scroll = ScrollView(this).apply { isFillViewport = true }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(20)); if(page in listOf("audio","files","player","audio_settings","voice_settings","trim","treatment","whisper_settings")) setBackgroundColor(if(dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()) }
        scroll.addView(root)
        headerRow=null
        screenFrame=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; isFocusableInTouchMode=true; if(page in listOf("audio","files","player","audio_settings","voice_settings","trim","treatment","whisper_settings")) setBackgroundColor(if(dark) 0xff191919.toInt() else 0xffF8F9FB.toInt()); addView(scroll,LinearLayout.LayoutParams(-1,0,1f)) }
        setContentView(screenFrame)
        screenFrame.requestFocus()
        root.addView(text(title, 28f, true))
        if (subtitle != null) root.addView(text(subtitle, 13f))
        space(14)
    }
    private fun space(h: Int) { root.addView(Space(this).apply { minimumHeight = dp(h) }) }
    private fun spinner(items: List<String>, initial: Int = 0): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(initial.coerceIn(0, items.lastIndex))
    }
    private fun heading(s: String) { space(12); root.addView(text(s, 18f, true)) }
    private fun rule(label: String, key: String, default: String) {
        root.addView(text(label, 15f))
        val choices = listOf("Ne rien faire", "Pause", "Arrêt et sauvegarde")
        val codes = listOf("none", "pause", "stop")
        val sp = spinner(choices, codes.indexOf(prefs.getString(key, default)).coerceAtLeast(0))
        root.addView(sp)
        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString(key, codes[position]).apply() }
        }
    }
    private fun renderConverter() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "converter"; screen("Convertisseur"); releasePlayer()
        root.removeAllViews()
        root.setBackgroundColor(if(dark) 0xff1C1C1C.toInt() else 0xffF6F6F6.toInt())
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(text("Convertisseur",28f,true),LinearLayout.LayoutParams(0,-2,1f))
        top.addView(iconButton("⚙","Paramètres") { showSettings() },LinearLayout.LayoutParams(dp(48),dp(48))); root.addView(top)
        val search=field("","Rechercher une grandeur").apply { background=android.graphics.drawable.GradientDrawable().apply { setColor(if(dark) 0xff272727.toInt() else 0xffEAEAEA.toInt()); cornerRadius=dp(18).toFloat() }; setPadding(dp(16),dp(12),dp(16),dp(12)) }
        root.addView(search); space(12); root.addView(text("Catégorie",14f))
        val categoryNames=categories.keys.toList()
        val cat=spinner(categoryNames,prefs.getInt("category",0)); root.addView(cat); space(12)
        val source=field("1","Valeur").apply { textSize=32f; background=null; setPadding(0,0,0,0); inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED }
        val from=spinner(listOf("m")); val to=spinner(listOf("km")); val answer=text("",32f,true)
        fun conversionBlock(label:String,value:View,unit:View,outlined:Boolean) {
            val block=card().apply { background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=dp(22).toFloat(); setColor(if(dark) (if(outlined) 0xff1C1C1C.toInt() else 0xff272727.toInt()) else (if(outlined) 0xffF6F6F6.toInt() else 0xffEAEAEA.toInt())); if(outlined) setStroke(dp(1),if(dark) 0xff414141.toInt() else 0xffC7C7C7.toInt()) } }
            block.addView(text(label,14f)); val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }; row.addView(value,LinearLayout.LayoutParams(0,-2,1f)); row.addView(unit,LinearLayout.LayoutParams(dp(110),-2)); block.addView(row); root.addView(block)
        }
        conversionBlock("De",source,from,true); space(8)
        val swapRow=LinearLayout(this).apply { gravity=Gravity.CENTER }; swapRow.addView(iconButton("⇅","Inverser les unités") { val a=from.selectedItemPosition; from.setSelection(to.selectedItemPosition); to.setSelection(a) },LinearLayout.LayoutParams(dp(54),dp(54))); root.addView(swapRow); space(8)
        conversionBlock("Vers",answer,to,false)
        val actions=LinearLayout(this).apply { gravity=Gravity.END }; actions.addView(iconButton("☆","Mémoriser les unités") { prefs.edit().putString("favorite_from",from.selectedItem.toString()).putString("favorite_to",to.selectedItem.toString()).putInt("favorite_category",cat.selectedItemPosition).apply(); Toast.makeText(this,"Conversion mémorisée",Toast.LENGTH_SHORT).show() }); actions.addView(iconButton("▢","Copier le résultat") { (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("Conversion", "${answer.text} ${to.selectedItem}")) }); root.addView(actions)
        root.addView(text("Autres équivalences",14f)); val equivalents=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(equivalents)
        search.addTextChangedListener(object:TextWatcher { override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}; override fun afterTextChanged(s:Editable?){}; override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){ val q=s.toString().trim(); if(q.isNotEmpty()) categoryNames.indexOfFirst { it.contains(q,true) }.takeIf { it>=0 }?.let { cat.setSelection(it) } } })
        val format = DecimalFormat("#,##0.##########")
        var refreshing = false
        fun calculate() {
            val n = source.text.toString().replace(" ","").replace("\u202f","").replace(',', '.').toDoubleOrNull()
            if (n == null) { answer.text = "—"; equivalents.removeAllViews(); return }
            val category = categoryNames.getOrNull(cat.selectedItemPosition) ?: return
            val units = categories.getValue(category)
            val left = from.selectedItem.toString(); val right = to.selectedItem.toString()
            if(left !in units || right !in units) return
            fun convert(right: String): Double = if (category == "Température") {
                val kelvin = when (left) { "°C" -> n + 273.15; "°F" -> (n - 32) * 5.0 / 9 + 273.15; else -> n }
                when (right) { "°C" -> kelvin - 273.15; "°F" -> (kelvin - 273.15) * 9.0 / 5 + 32; else -> kelvin }
            } else n * units.getValue(left) / units.getValue(right)
            val result=convert(right)
            answer.text = if (result.isFinite()) format.format(result) else "—"
            equivalents.removeAllViews()
            units.keys.filter { it!=left && it!=right }.forEach { u -> val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }; row.addView(text(u,16f),LinearLayout.LayoutParams(0,-2,1f)); row.addView(text(format.format(convert(u)),16f,true)); equivalents.addView(row) }
        }
        fun refreshUnits() {
            refreshing = true
            val names = categories.getValue(categoryNames.getOrNull(cat.selectedItemPosition) ?: return).keys.toList()
            from.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            to.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            if(prefs.getInt("favorite_category",-1)==cat.selectedItemPosition) {
                from.setSelection(names.indexOf(prefs.getString("favorite_from",null)).coerceAtLeast(0))
                to.setSelection(names.indexOf(prefs.getString("favorite_to",null)).coerceAtLeast(0))
            } else to.setSelection(if (names.size > 2) 2 else 1)
            refreshing = false
            calculate()
        }
        val selections = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { if (!refreshing && from.selectedItem != null && to.selectedItem != null) calculate() }
        }
        from.onItemSelectedListener = selections; to.onItemSelectedListener = selections
        cat.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putInt("category", position).apply(); refreshUnits() }
        }
        source.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = calculate()
            override fun afterTextChanged(s: Editable?) {}
        })
        refreshUnits()
    }
    private fun showSettings() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "settings"; screen("Paramètres", "Convertisseur et modules")
        root.addView(button("← Convertisseur") { renderConverter() })
        root.addView(CheckBox(this).apply { text="Bloquer les captures d’écran"; isChecked=prefs.getBoolean("secure_screen",false); setOnCheckedChangeListener { _,checked -> prefs.edit().putBoolean("secure_screen",checked).apply(); applyPrivacy() } })
        heading("Modules")
        root.addView(button("Enregistreur audio  ›") { showAudio() })
        heading("Application")
        root.addView(text("Stockage local uniquement. Pas de connexion réseau, compte ou suivi publicitaire."))
        root.addView(text("Version 0.9.2", 13f))
    }
    private fun toolbar(back: () -> Unit, action: String, next: () -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("‹ Retour", back)); row.addView(Space(this), LinearLayout.LayoutParams(0,1,1f)); row.addView(button(action,next)); root.addView(row)
    }
    private fun audioHeader(title: String, back: () -> Unit, action: String, description: String, next: () -> Unit) {
        root.removeAllViews()
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16),dp(6),dp(16),dp(4)) }
        bar.addView(iconButton(if(page=="files" && selectionMode) "×" else "‹", "Retour", back), LinearLayout.LayoutParams(dp(44),dp(48)))
        bar.addView(text(title,20f,true).apply { maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END },LinearLayout.LayoutParams(0,-2,1f))
        if(action.isNotEmpty()) bar.addView(iconButton(action,description,next),LinearLayout.LayoutParams(dp(48),dp(48))) else bar.addView(Space(this),LinearLayout.LayoutParams(dp(48),dp(48)))
        headerRow=bar; screenFrame.addView(bar,0,LinearLayout.LayoutParams(-1,dp(58))); space(10)
    }
    private fun leaveRecorder() {
        val st=RecorderService.state
        if(st=="idle") { showSettings(); return }
        if(st=="saving") { showSettings(); return }
        if(st=="connecting") { sendAction(RecorderService.ACTION_STOP); showSettings(); return }
        if(st=="recording") sendAction(RecorderService.ACTION_PAUSE)
        val dialog=android.app.Dialog(this)
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(16),dp(20),dp(24)); background=android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius=dp(24).toFloat() } }
        val bar=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
        val name=field(RecorderService.currentRecordingName ?: RecordingNames.fresh(this))
        bar.addView(iconButton("⌫","Mettre à la corbeille") { startService(Intent(this,RecorderService::class.java).setAction(RecorderService.ACTION_DISCARD).putExtra("name",name.text.toString().trim())); dialog.dismiss(); showSettings(); Toast.makeText(this,"Mise à la corbeille en cours",Toast.LENGTH_SHORT).show() },LinearLayout.LayoutParams(dp(48),dp(48)))
        bar.addView(text("Sauvegarder",18f,true),LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(iconButton("✓","Sauvegarder") { val n=name.text.toString().trim(); if(!RecordingNames.valid(n)) { name.error="Nom invalide"; return@iconButton }; val i=Intent(this,RecorderService::class.java).setAction(RecorderService.ACTION_STOP).putExtra("name",n); startService(i); dialog.dismiss(); showSettings() },LinearLayout.LayoutParams(dp(48),dp(48)))
        panel.addView(bar); panel.addView(text("Nom du fichier",12f)); panel.addView(name); panel.addView(iconButton("Reprendre l’enregistrement","Reprendre") { dialog.dismiss(); sendAction(RecorderService.ACTION_RESUME) })
        savePanel = dialog; dialog.setOnDismissListener { savePanel = null }
        dialog.setContentView(panel); dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout(-1,-2); setGravity(Gravity.BOTTOM) }; dialog.show(); dialog.window?.setLayout(-1,-2)
    }
    private fun controlRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER
        views.forEach { addView(it,LinearLayout.LayoutParams(0,dp(70),1f).apply { marginStart=dp(3); marginEnd=dp(3) }) }
    }
    private fun controls(vararg views: View) { root.addView(controlRow(*views)) }
    private fun primary(label: String, action: () -> Unit): Button = iconButton(label,label,action).apply {
        val circle=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(accent) }; background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF),circle,null)
        backgroundTintList=null; setTextColor(if(dark) 0xff182235.toInt() else -1); textSize=26f
    }
    private fun showAudio() {
        releasePlayer(); page = "audio"; screen("Enregistreur audio")
        audioHeader("Enregistreur", {leaveRecorder()}, "⚙", "Réglages", {showAudioSettings()})
        space(24)
        profileText=text("",13f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        timerText = text("00:00,00", 44f, false).apply { gravity=Gravity.CENTER; typeface=android.graphics.Typeface.create("sans-serif-light",0); setTextColor(colors[0]) }.also { root.addView(it) }
        status = text("", 15f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        routeText = text("", 13f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        waveform = WaveformView(this).also { root.addView(it, LinearLayout.LayoutParams(-1,-2)) }
        bottomSpace(); space(24)
        val row = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER }
        row.addView(iconButton("☷","Fichiers") { showFiles(); discoverAudio() },LinearLayout.LayoutParams(0,dp(52),1f))
        liveMarkerButton=iconButton("Marqueur","Ajouter un marqueur") { sendAction(RecorderService.ACTION_MARK) }.also { row.addView(it,LinearLayout.LayoutParams(0,dp(52),1f)) }
        startButton=primary("●") { if(RecorderService.state=="idle") startRecording() else sendAction(RecorderService.ACTION_STOP) }.also { row.addView(it,LinearLayout.LayoutParams(dp(76),dp(76)).apply { marginStart=dp(12); marginEnd=dp(12) }) }
        pauseButton=iconButton("Ⅱ","Pause ou reprise") { sendAction(if(RecorderService.state=="paused") RecorderService.ACTION_RESUME else RecorderService.ACTION_PAUSE) }.also { row.addView(it,LinearLayout.LayoutParams(0,dp(52),1f)) }
        row.addView(Space(this),LinearLayout.LayoutParams(0,dp(52),1f))
        screenFrame.addView(row,LinearLayout.LayoutParams(-1,dp(90))); updateRecorderControls()
        uiHandler.removeCallbacks(meterTick); uiHandler.post(meterTick)
    }
    private fun showAudioSettings() {
        uiHandler.removeCallbacks(meterTick); waveform = null
        page = "audio_settings"; screen("Réglages audio", "Paramètres appliqués à la prochaine session")
        audioHeader("Réglages audio", {showAudio()}, "", "", {})
        heading("Enregistrement")
        root.addView(text("Source audio", 15f))
        val sources = listOf("auto", "internal", "wired", "bluetooth")
        val mic = spinner(listOf("Automatique", "Microphone du téléphone", "Casque filaire", "Microphone Bluetooth"), sources.indexOf(prefs.getString("mic_source", "auto")).coerceAtLeast(0))
        root.addView(mic)
        mic.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString("mic_source",sources[position]).apply() }
        }
        root.addView(text("Durée maximale", 15f))
        val choices = listOf("Sans limite", "1 minute", "2 minutes", "3 minutes", "5 minutes", "10 minutes", "15 minutes", "30 minutes", "Personnalisée (minutes)")
        val limits = listOf(0L, 60L, 120L, 180L, 300L, 600L, 900L, 1800L)
        val saved = prefs.getLong("limit_seconds", 180L)
        val choiceIdx = limits.indexOf(saved).takeIf { it >= 0 } ?: limits.size
        val duration = spinner(choices, choiceIdx)
        root.addView(duration)
        val custom = field(if (choiceIdx == limits.size) (saved / 60L).toString() else "4", "Minutes")
        custom.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        root.addView(custom)
        root.addView(button("Enregistrer la durée") {
            val selected = duration.selectedItemPosition
            val secs = if (selected == limits.size) custom.text.toString().toLongOrNull()?.takeIf { it in 1L..1440L }?.times(60L) else limits[selected]
            if (secs == null) Toast.makeText(this, "Durée invalide", Toast.LENGTH_SHORT).show()
            else { prefs.edit().putLong("limit_seconds", secs).apply(); Toast.makeText(this, "Durée mémorisée pour la prochaine session", Toast.LENGTH_SHORT).show() }
        })
        root.addView(text("Comportement du minuteur",15f))
        val modes = listOf("Temps effectivement enregistré", "Temps écoulé, pauses comprises")
        val timer = spinner(modes, if (prefs.getString("timer_mode", "record") == "elapsed") 1 else 0)
        root.addView(timer)
        timer.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString("timer_mode", if (position == 0) "record" else "elapsed").apply() }
        }
        heading("Commandes rapides et navigation")
        fun navigationSetting(label: String, key: String, labels: List<String>, values: List<String>) {
            root.addView(text(label, 15f))
            val control = spinner(labels, values.indexOf(prefs.getString(key, values.first())).coerceAtLeast(0))
            root.addView(control)
            control.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putString(key, values[position]).apply(); lastVolumePress = 0L }
            }
        }
        navigationSetting("Comportement à l’extinction de l’écran", "lock_action", listOf("Conserver l’écran actuel", "Confidentialité au retour", "Arrêter, sauvegarder et revenir au convertisseur", "Arrêter, sauvegarder et quitter"), listOf("stay", "privacy", "stop_home", "stop_exit"))
        navigationSetting("Double appui Volume − (enregistreur affiché)", "volume_action", listOf("Désactivé", "Arrêter et sauvegarder", "Arrêter, sauvegarder et quitter"), listOf("off", "stop", "stop_exit"))
        root.addView(text("La fermeture intervient après la sauvegarde. Les touches restent normales hors enregistrement.", 13f))
        heading("Transcription")
        root.addView(button("Transcription · moteurs et langue") { showWhisperSettings() })
        heading("Stockage")
        root.addView(button(if(DurableMetadata.enabled(this)) "Dossier de métadonnées · configuré" else "Configurer la sauvegarde durable") { chooseMetadataFolder() })
        if(Build.VERSION.SDK_INT>=29) root.addView(button("Autoriser la détection des audios existants") { val permission=if(Build.VERSION.SDK_INT>=33)Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE; if(checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED)requestPermissions(arrayOf(permission),23) else Toast.makeText(this,"Accès audio autorisé",Toast.LENGTH_SHORT).show() })
        controls(button("Sauvegarder les métadonnées") { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="application/json"; putExtra(Intent.EXTRA_TITLE,"convertisseur-metadonnees.json") },103) },button("Restaurer les métadonnées") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="application/json" },104) })
        root.addView(text(if (Build.VERSION.SDK_INT >= 29) "Nouveaux enregistrements : Music/Convertisseur/Recordings. Un seul original, accessible dans le gestionnaire de fichiers." else "Stockage interne sur Android 8 et 9 ; export manuel disponible.", 14f))
        heading("Règles de connexion")
        rule("Jack : débranchement", "jack_off", "pause")
        rule("Jack : branchement", "jack_on", "none")
        rule("Bluetooth : déconnexion", "bt_off", "pause")
        rule("Bluetooth : connexion", "bt_on", "none")
        heading("Qualité")
        val chosen=VoiceProfile.labels.getOrElse(prefs.getInt("voice_profile",0)) { "Original" }
        val voiceRow=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(54); setOnClickListener { showVoiceSettings() }; addView(text("Traitement vocal",16f,true),LinearLayout.LayoutParams(0,-2,1f)); addView(text("$chosen  ›",14f)) }; root.addView(voiceRow)
        root.addView(CheckBox(this).apply { text="Prétraitement vocal Android (selon appareil)"; isChecked=prefs.getBoolean("voice_capture",false); setOnCheckedChangeListener { _,v -> prefs.edit().putBoolean("voice_capture",v).apply() } })
        root.addView(text("Traitement fourni par le téléphone, efficacité variable selon le microphone.",13f))
        val quality = spinner(listOf("AAC mono • 64 kbit/s", "AAC mono • 128 kbit/s"), if (prefs.getInt("bitrate", 64000) == 128000) 1 else 0)
        root.addView(quality)
        quality.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { prefs.edit().putInt("bitrate", if (position == 0) 64000 else 128000).apply() }
        }
        root.addView(text("Les nouveaux paramètres prennent effet à la prochaine session.", 13f))
    }
    private fun showVoiceSettings() {
        page="voice_settings"; screen("Traitement vocal")
        audioHeader("Traitement vocal",{showAudioSettings()},"","",{})
        root.addView(text("Profil d’enregistrement",14f,true))
        var chosen=prefs.getInt("voice_profile",0).coerceIn(0,4)
        val choices=RadioGroup(this).apply { orientation=LinearLayout.VERTICAL }
        val summaries=listOf("Sans filtre numérique", "Voix naturelle · bruit léger", "Bruit ambiant · intelligibilité", "Atténuation plus forte · risque d’altération", "Réglages indépendants")
        VoiceProfile.labels.forEachIndexed { i,label -> choices.addView(RadioButton(this).apply { id=View.generateViewId(); text="$label\n${summaries[i]}"; textSize=15f; setPadding(0,dp(7),0,dp(7)); setTextColor(colors[0]); isChecked=i==chosen }) }
        root.addView(choices)
        val noiseLabel=text("",14f); root.addView(noiseLabel)
        val noise=SeekBar(this).apply { max=100 }; root.addView(noise)
        val clarityLabel=text("",14f); root.addView(clarityLabel)
        val clarity=SeekBar(this).apply { max=100 }; root.addView(clarity)
        val gain=CheckBox(this).apply { text="Gain automatique doux" }; root.addView(gain)
        val rumble=CheckBox(this).apply { text="Atténuer les grondements" }; root.addView(rumble)
        var updating=false
        fun refresh() {
            updating=true
            val profile=VoiceProfile.forIndex(prefs,chosen)
            noise.progress=profile.noise; clarity.progress=profile.clarity; gain.isChecked=profile.gain; rumble.isChecked=profile.rumble
            noiseLabel.text="Réduction du bruit : ${profile.noise} %"; clarityLabel.text="Clarté vocale : ${profile.clarity} %"
            noise.isEnabled=chosen==4; clarity.isEnabled=chosen==4; gain.isEnabled=chosen==4; rumble.isEnabled=chosen==4
            updating=false
        }
        fun saveCustom() {
            if(updating || chosen!=4) return
            prefs.edit().putInt("voice_noise",noise.progress).putInt("voice_clarity",clarity.progress).putBoolean("voice_gain",gain.isChecked).putBoolean("voice_rumble",rumble.isChecked).apply()
            noiseLabel.text="Réduction du bruit : ${noise.progress} %"; clarityLabel.text="Clarté vocale : ${clarity.progress} %"
        }
        choices.setOnCheckedChangeListener { group,id -> val i=(0 until group.childCount).indexOfFirst { group.getChildAt(it).id==id }; if(i>=0) { chosen=i; prefs.edit().putInt("voice_profile",i).apply(); refresh() } }
        val listener=object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:SeekBar?,value:Int,user:Boolean) { if(user) saveCustom() }
            override fun onStartTrackingTouch(bar:SeekBar?) {}
            override fun onStopTrackingTouch(bar:SeekBar?) {}
        }
        noise.setOnSeekBarChangeListener(listener); clarity.setOnSeekBarChangeListener(listener)
        gain.setOnCheckedChangeListener { _,_ -> saveCustom() }; rumble.setOnCheckedChangeListener { _,_ -> saveCustom() }
        refresh()
        root.addView(text("Les filtres sont appliqués avant l’encodage AAC. Les pourcentages sont des intensités, pas une mesure de réduction du bruit. Le prétraitement Android reste indépendant.",13f))
        root.addView(text("Pour comparer les profils, réalise deux enregistrements d’essai dans les mêmes conditions.",13f))
        root.addView(button("Faire un essai dans l’enregistreur") { showAudio() })
    }
    private fun improveFile(file:AudioStorage.Recording) {
        val labels=(VoiceProfile.labels.drop(1)+listOf("RNNoise · léger", "RNNoise · équilibré", "RNNoise · renforcé", "Traitement combiné")).toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Améliorer l’audio").setItems(labels) { _,index ->
            if(index==7) { combinedTreatment(file); return@setItems }
            val profile=VoiceProfile.forIndex(prefs,index+1)
            val neural=listOf(35,65,100).getOrNull(index-4)
            processFile(file,profile,neural)
        }.setNegativeButton("Annuler",null).show()
    }
    private fun combinedTreatment(file:AudioStorage.Recording) {
        editingFile=file; page="treatment"; screen("Améliorer l’audio")
        audioHeader("Améliorer",{showPlayer(file)},"✓","Préécouter") { }
        val noise=CheckBox(this).apply { text="RNNoise"; isChecked=prefs.getBoolean("post_rn",true) }; root.addView(noise)
        val strength=SeekBar(this).apply { max=100; progress=prefs.getInt("post_strength",65) }; root.addView(strength)
        val eq=CheckBox(this).apply { text="Clarté vocale"; isChecked=prefs.getBoolean("post_eq",true) }; root.addView(eq)
        val clarity=SeekBar(this).apply { max=100; progress=prefs.getInt("post_clarity",35) }; root.addView(clarity)
        val gain=CheckBox(this).apply { text="Gain automatique doux"; isChecked=prefs.getBoolean("post_gain",false) }; root.addView(gain)
        val rumble=CheckBox(this).apply { text="Atténuer les grondements"; isChecked=prefs.getBoolean("post_rumble",false) }; root.addView(rumble)
        val apply={ prefs.edit().putBoolean("post_rn",noise.isChecked).putInt("post_strength",strength.progress).putBoolean("post_eq",eq.isChecked).putInt("post_clarity",clarity.progress).putBoolean("post_gain",gain.isChecked).putBoolean("post_rumble",rumble.isChecked).apply(); processFile(file,VoiceProfile(0,if(eq.isChecked) clarity.progress else 0,gain.isChecked,rumble.isChecked),if(noise.isChecked) strength.progress else null) }
        headerRow?.getChildAt((headerRow?.childCount ?: 1)-1)?.setOnClickListener { apply() }
        root.addView(button("Préécouter") { apply() })
    }
    private var editingFile:AudioStorage.Recording?=null
    private fun trimFile(file:AudioStorage.Recording) {
        val m=mediaFor(file) ?: return
        editingFile=file; page="trim"; screen("Raccourcir l’enregistrement")
        val duration=m.duration.coerceAtLeast(1)
        var from:Int?=null; var to:Int?=null; var remove=false; var modeChosen=false
        fun save() { val a=from; val b=to; if(a==null || b==null || b<=a || !modeChosen) { Toast.makeText(this,"Choisis une section et une action",Toast.LENGTH_SHORT).show(); return }; if(remove && a==0 && b==duration) return; processFile(file,VoiceProfile(0,0,false,false),null,a.toLong()..b.toLong(),remove) }
        audioHeader("Raccourcir",{showPlayer(file)},"✓","Valider") { save() }
        val time=text("",42f).apply { gravity=Gravity.CENTER }; root.addView(time)
        root.addView(text(formatTime(duration.toLong()),14f).apply { gravity=Gravity.CENTER })
        val wave=WaveformView(this); root.addView(wave); wave.playback(emptyList(),duration,m.currentPosition) { m.seekTo(it) }; wave.markers(Markers.read(this,file.key))
        Thread { val peaks=AudioStorage.decodePeaks(this,file); runOnUiThread { if(player===m && wave.isAttachedToWindow) wave.playback(peaks,duration,m.currentPosition) { m.seekTo(it) } } }.start()
        val label=text("Sélectionne le début",14f); root.addView(label)
        fun refresh() { val a=from; val b=to; wave.selection(a?:-1,b?:a?:-1); label.text=if(a==null) "Sélectionne le début" else if(b==null) "Début : ${formatTime(a.toLong())}" else "${formatTime(a.toLong())} — ${formatTime(b.toLong())}"+(if(modeChosen) if(remove) " · Supprimer" else " · Conserver" else "") }
        controls(button("Commencer le découpage") { from=m.currentPosition; to=null; modeChosen=false; refresh() },button("Terminer le découpage") { val a=from; if(a!=null && m.currentPosition>a) { to=m.currentPosition; modeChosen=false; refresh() } })
        Markers.read(this,file.key).forEachIndexed { i,ms -> root.addView(button("${shortTime(ms.toLong())} · ${Markers.name(this,file.key,ms,"Marqueur ${i+1}")}") { m.seekTo(ms) }) }
        bottomSpace()
        val play=primary("▶") { if(m.isPlaying) m.pause() else m.start() }
        screenFrame.addView(controlRow(button("Supprimer") { remove=true; modeChosen=true; refresh() },play,button("Raccourcir") { remove=false; modeChosen=true; refresh() }))
        uiHandler.post(object:Runnable { override fun run() { if(page!="trim" || player!==m || !wave.isAttachedToWindow) return; val pos=m.currentPosition; time.text=formatTime(pos.toLong()); wave.position(pos); showGlyph(play,if(m.isPlaying) "Ⅱ" else "▶"); uiHandler.postDelayed(this,40) } })
    }
    private fun processFile(file:AudioStorage.Recording,profile:VoiceProfile,neural:Int?,range:LongRange?=null,remove:Boolean=false) {
        flushNote()
        player?.runCatching { if(isPlaying) pause() }
        val progress=android.app.ProgressDialog(this).apply { setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL); max=100; setMessage("Traitement audio…"); setCancelable(false) }
        val app=applicationContext; val bitrate=prefs.getInt("bitrate",64000)
        var last=-1
        val worker=Thread({
            val result=runCatching { VoiceFileProcessor.process(app,file,profile,bitrate,neural,range,remove) { value -> if(value!=last) { last=value; runOnUiThread { if(progress.isShowing) progress.progress=value } } } }
            runOnUiThread {
                if(isFinishing || isDestroyed || !progress.isShowing) { result.getOrNull()?.delete(); return@runOnUiThread }
                progress.dismiss(); result.onSuccess { previewProcessed(file,it,if(range==null) "traité" else "montage",range,remove) }.onFailure { android.app.AlertDialog.Builder(this).setTitle("Traitement impossible").setMessage(it.localizedMessage ?: "Erreur audio").setPositiveButton("OK",null).show() }
            }
        },"voice-file")
        progress.setButton(android.content.DialogInterface.BUTTON_NEGATIVE,"Annuler") { _,_ -> worker.interrupt() }; progress.show(); worker.start()
    }
    private fun previewProcessed(file:AudioStorage.Recording,temp:File,suffix:String="traité",range:LongRange?=null,remove:Boolean=false) {
        var preview:MediaPlayer?=null
        var position=if(suffix=="traité") player?.currentPosition ?: 0 else 0
        var current=""
        fun listen(processed:Boolean) {
            val name=if(processed) "processed" else "original"
            if(current==name && preview?.isPlaying==true) { preview?.pause(); return }
            if(current==name && preview!=null) { preview?.start(); return }
            preview?.let { position=runCatching { it.currentPosition }.getOrDefault(0); it.release() }; preview=null
            val m=MediaPlayer()
            try {
                if(processed) m.setDataSource(temp.path) else if(file.uri!=null) m.setDataSource(this,file.uri) else m.setDataSource(file.file!!.path)
                m.prepare(); m.seekTo(position.coerceIn(0,m.duration.coerceAtLeast(0))); m.start(); preview=m; current=name
            } catch(_:Exception) { m.release(); Toast.makeText(this,"Préécoute impossible",Toast.LENGTH_SHORT).show() }
        }
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(12),dp(20),dp(12)) }
        panel.addView(text("Compare les deux versions. Le fichier original reste intact.",14f))
        panel.addView(button("Écouter / pause · Original") { listen(false) })
        panel.addView(button("Écouter / pause · Traité") { listen(true) })
        var keep=false
        val dialog=android.app.AlertDialog.Builder(this).setTitle("Préécoute").setView(panel).setNegativeButton("Annuler",null).setPositiveButton("Enregistrer une copie",null).create()
        dialog.setOnDismissListener { preview?.release(); preview=null; if(!keep) temp.delete() }
        dialog.show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            preview?.let { if(it.isPlaying) it.pause() }
            val suggestion=runCatching { RecordingNames.copySuggestion(this,file.title,suffix) }.getOrElse { Toast.makeText(this,"Bibliothèque inaccessible",Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            val naming=android.app.Dialog(this)
            val sheet=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(16),dp(20),dp(24)); background=android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius=dp(24).toFloat() } }
            val bar=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
            val input=field(suggestion,"Nom du fichier")
            bar.addView(iconButton("×","Annuler") { naming.dismiss() },LinearLayout.LayoutParams(dp(48),dp(48)))
            bar.addView(text("Enregistrer une copie",18f,true),LinearLayout.LayoutParams(0,-2,1f))
            val confirm=iconButton("✓","Sauvegarder") {
                val name=input.text.toString().trim().removeSuffix(".m4a").trim()
                if(!RecordingNames.valid(name)) { input.error="Nom invalide"; return@iconButton }
                val used=runCatching { RecordingNames.occupied(this) }.getOrElse { input.error="Bibliothèque inaccessible"; return@iconButton }
                if("$name.m4a".lowercase(Locale.ROOT) in used) { input.error="Ce nom est déjà utilisé"; return@iconButton }
                keep=true; naming.dismiss(); dialog.dismiss()
                val app=applicationContext
                Thread({
                    val result=runCatching { VoiceFileProcessor.saveCopy(app,temp,name) }
                    val metaOk=result.getOrNull()?.let { key -> runCatching { Markers.copyEdited(app,file.key,key,range,remove); LibraryMeta(app).use { db -> db.put(key,db.get(file.key)) } }.isSuccess } ?: false
                    runOnUiThread {
                        if(!isFinishing && !isDestroyed) {
                            if(result.isSuccess) { temp.delete(); Toast.makeText(this,if(metaOk) "Copie enregistrée" else "Copie enregistrée, métadonnées incomplètes",Toast.LENGTH_SHORT).show(); showFiles() }
                            else { Toast.makeText(this,"Échec de la sauvegarde : ${result.exceptionOrNull()?.localizedMessage}",Toast.LENGTH_LONG).show(); previewProcessed(file,temp,suffix,range,remove) }
                        } else temp.delete()
                    }
                },"voice-copy").start()
            }
            bar.addView(confirm,LinearLayout.LayoutParams(dp(48),dp(48))); sheet.addView(bar)
            val nameRow=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
            nameRow.addView(input,LinearLayout.LayoutParams(0,-2,1f)); nameRow.addView(iconButton("×","Effacer le nom") { input.text.clear(); input.requestFocus() },LinearLayout.LayoutParams(dp(40),dp(48)))
            sheet.addView(nameRow); sheet.addView(text("L’original sera conservé.",13f))
            naming.setContentView(sheet); naming.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setGravity(Gravity.BOTTOM); setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE) }; naming.show(); naming.window?.setLayout(-1,-2); input.requestFocus(); input.selectAll()
        }
    }

    private fun updateRecorderControls() {
        val state = RecorderService.state
        profileText?.text = if(state=="idle") VoiceProfile.labels.getOrElse(prefs.getInt("voice_profile",0)) { "Original" } else RecorderService.activeProfileLabel
        startButton?.isEnabled=state!="saving"
        status?.text = when (state) {
            "recording" -> "Enregistrement en cours" + if(RecorderService.liveMarkers.isEmpty()) "" else " · ${RecorderService.liveMarkers.size} marqueur(s)"
            "paused" -> "En pause" + if(RecorderService.liveMarkers.isEmpty()) "" else " · ${RecorderService.liveMarkers.size} marqueur(s)"
            "connecting" -> "Connexion Bluetooth…"
            "saving" -> "Sauvegarde…"
            else -> "Prêt à enregistrer"
        }
        timerText?.text = formatTime(if(state=="idle") 0L else RecorderService.recordedMs)
        routeText?.text = if(state=="idle") "" else RecorderService.routeLabel
        showGlyph(startButton,if(state=="idle") "●" else "■")
        startButton?.contentDescription = if(state=="idle") "Démarrer l’enregistrement" else "Arrêter et sauvegarder"
        liveMarkerButton?.isEnabled=state=="recording" || state=="paused"
        liveMarkerButton?.contentDescription="Ajouter un marqueur (${if(state=="idle") 0 else RecorderService.liveMarkers.size})"
        liveMarkerButton?.alpha=if(liveMarkerButton?.isEnabled==true) 1f else .35f
        pauseButton?.isEnabled = state == "recording" || state == "paused"
        pauseButton?.alpha=if(pauseButton?.isEnabled==true) 1f else .35f
        showGlyph(pauseButton,if (state == "paused") "▶" else "Ⅱ")
    }
    private fun startRecording() {
        if (Build.VERSION.SDK_INT >= 31 && prefs.getString("mic_source","auto")=="bluetooth" && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT),18); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 17)
        } else {
            sendAction(RecorderService.ACTION_START)
            Handler(Looper.getMainLooper()).postDelayed({ updateRecorderControls() }, 600)
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 23 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) { discoverAudio(); if (page == "files" && !selectionMode) showFiles() }
        if (requestCode in listOf(17,18) && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
    }
    private fun sendAction(action: String) {
        val intent = Intent(this, RecorderService::class.java).setAction(action)
        if (action == RecorderService.ACTION_START) startForegroundService(intent) else startService(intent)
    }
    private val selected = linkedSetOf<String>()
    private var selectionMode = false
    private var trashMode = false
    private var fileQuery = ""
    private fun shareFiles(files: List<AudioStorage.Recording>) {
        if(files.isEmpty()) return
        val uris = ArrayList(files.mapNotNull { it.uri })
        if(uris.size != files.size) {
            if(files.size != 1) { Toast.makeText(this,"Export groupé indisponible pour ces fichiers internes",Toast.LENGTH_SHORT).show(); return }
            pendingExport=files.first(); startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="audio/mp4"; putExtra(Intent.EXTRA_TITLE,files.first().name) },101); return
        }
        val intent=Intent(if(uris.size==1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type="audio/mp4"; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if(uris.size==1) putExtra(Intent.EXTRA_STREAM,uris.first()) else putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
            clipData=ClipData.newRawUri("Audio",uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        }; startActivity(Intent.createChooser(intent,"Partager"))
    }
    private fun fileAction(files: List<AudioStorage.Recording>, restore: Boolean = false) {
        flushNote()
        if(files.isEmpty()) return
        if(files.any { it.key==activeFile }) releasePlayer()
        val permanent = trashMode && !restore
        fun applyAction() {
            val succeeded=files.filter { f -> runCatching { if(permanent) f.delete(this) else f.trash(this,!restore) }.getOrDefault(false) }
            val failures=files.size-succeeded.size
            if(permanent) succeeded.forEach { DurableMetadata.forget(this,it); library.remove(it.key) }; if(succeeded.isNotEmpty()) DurableMetadata.changed(this)
            Toast.makeText(this,if(failures>0) "$failures opération(s) impossible(s)" else if(restore) "Fichiers restaurés" else if(permanent) "Fichiers supprimés" else "Déplacé dans la corbeille",Toast.LENGTH_SHORT).show()
            selectionMode=false; selected.clear(); showFiles()
            if(!permanent && !restore && succeeded.any { it.uri!=null }) {
                val keys=succeeded.map { it.key }.toSet()
                
                val undo=button("Déplacé dans la corbeille · Annuler") {
                    val trashed=AudioStorage.list(this,true).filter { it.key in keys }
                    trashed.forEach { runCatching { it.trash(this,false) } }; DurableMetadata.changed(this); showFiles()
                }; screenFrame.addView(undo); uiHandler.postDelayed({ (undo.parent as? android.view.ViewGroup)?.removeView(undo) },7000)
            }
        }
        if(permanent) android.app.AlertDialog.Builder(this).setTitle("Supprimer définitivement ?").setMessage("${files.size} fichier(s)").setNegativeButton("Annuler",null).setPositiveButton("Supprimer") { _,_ -> applyAction() }.show() else applyAction()
    }
    private fun showFiles() {
        uiHandler.removeCallbacks(meterTick); waveform=null
        page = "files"; screen(if(trashMode) "Corbeille" else "Enregistrements")
        val allFiles = runCatching { AudioStorage.list(this,trashMode) }.getOrElse { root.addView(text("Bibliothèque inaccessible")); return }
        val filtered=if(trashMode) allFiles else allFiles.filter { f ->
            val meta=library.get(f.key); val folder=folderFilter
            (fileQuery.isBlank() || f.title.contains(fileQuery,true)) && (!favoritesOnly || meta.favorite) && (folder==null || meta.folder==folder || (folder.isNotEmpty() && meta.folder.startsWith("$folder/")))
        }
        val files=when(prefs.getInt("library_sort",0)) { 1->filtered.sortedBy { it.modified }; 2->filtered.sortedBy { it.title.lowercase(Locale.ROOT) }; 3->filtered.sortedByDescending { it.title.lowercase(Locale.ROOT) }; 4->filtered.sortedByDescending { durationOf(it) }; 5->filtered.sortedBy { durationOf(it) }; 6->filtered.sortedByDescending { it.size }; 7->filtered.sortedBy { it.size }; else->filtered.sortedByDescending { it.modified } }
        audioHeader(if(selectionMode) "${selected.size} sélectionné(s)" else if(trashMode) "Corbeille" else "Enregistrements", {onBackPressed()}, if(selectionMode) (if(selected.size==files.size && files.isNotEmpty()) "☑" else "☐") else if(trashMode) "⋮" else "♲", if(selectionMode) "Tout sélectionner ou désélectionner" else if(trashMode) "Sélectionner" else "Corbeille") {
            if(selectionMode) { if(selected.size==files.size) selected.clear() else selected.addAll(files.map { it.key }); showFiles() }
            else if(trashMode) { selectionMode=true; showFiles() } else { selected.clear(); trashMode=true; showFiles() }
        }
        if(!selectionMode && !trashMode) {
            val header=requireNotNull(headerRow)
            header.addView(iconButton("Rechercher","Rechercher") { val query=field(fileQuery,"Nom du fichier"); android.app.AlertDialog.Builder(this).setTitle("Rechercher").setView(query).setNeutralButton("Effacer") { _,_ -> fileQuery=""; showFiles() }.setNegativeButton("Annuler",null).setPositiveButton("Rechercher") { _,_ -> fileQuery=query.text.toString().trim(); showFiles() }.show() },header.childCount-1,LinearLayout.LayoutParams(dp(48),dp(48)))
            if(fileQuery.isNotBlank()) root.addView(text("Recherche : $fileQuery",13f))
            controls(button("Trier") { chooseSort() },button(if(favoritesOnly) "★ Favoris" else "☆ Tous") { favoritesOnly=!favoritesOnly; showFiles() })
            controls(button(folderFilter ?: "Dossiers") { chooseFolder() },button("Importer") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type="audio/*"; addCategory(Intent.CATEGORY_OPENABLE) },102) })
        }
        if(files.isEmpty()) root.addView(text("Aucun fichier."))
        val dates=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
        files.forEach { file ->
            val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL; setPadding(0,dp(7),0,dp(7)) }
            val toggle={ selectionMode=true; if(!selected.add(file.key)) selected.remove(file.key); showFiles() }
            val details=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; addView(text((if(library.get(file.key).favorite) "★ " else "")+file.title.replace('_',' '),16f,false).apply { setTextColor(if(activeFile==file.key) accent else colors[0]); maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END }); addView(text("${shortTime(durationOf(file))} · ${dates.format(java.util.Date(file.modified))}",12f)); setOnClickListener { if(selectionMode || trashMode) toggle() else showPlayer(file) }; setOnLongClickListener { toggle(); true } }
            row.addView(details,LinearLayout.LayoutParams(0,-2,1f))
            if(!trashMode && !selectionMode) row.addView(iconButton(if(activeFile==file.key && player?.isPlaying==true) "Ⅱ" else "▶","Lecture rapide") { val m=mediaFor(file); if(m!=null) { if(m.isPlaying) m.pause() else m.start(); showFiles() } },LinearLayout.LayoutParams(dp(48),dp(48)))
            if(selectionMode) row.addView(CheckBox(this).apply { isChecked=file.key in selected; setOnClickListener { toggle() } })
            else if(trashMode) row.addView(iconButton("↶","Restaurer") { fileAction(listOf(file),true) })
            else row.addView(iconButton("⋮","Actions") { android.app.AlertDialog.Builder(this).setItems(arrayOf("Partager","Mettre à la corbeille","Favori","Dossier","Notes")) { _,i -> when(i) { 0->shareFiles(listOf(file)); 1->fileAction(listOf(file)); 2->toggleFavorite(file); 3->assignFolder(file); 4->editNote(file) } }.show() },LinearLayout.LayoutParams(dp(44),dp(44)))
            root.addView(row)
            if(!trashMode && activeFile==file.key && !selectionMode) {
                val m=player!!; val bar=SeekBar(this).apply { max=m.duration.coerceAtLeast(1); progress=m.currentPosition; setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(b:SeekBar?,v:Int,user:Boolean){ if(user && player===m) m.seekTo(v) }; override fun onStartTrackingTouch(b:SeekBar?){}; override fun onStopTrackingTouch(b:SeekBar?){} }) }; root.addView(bar)
                val t=text("",12f); root.addView(t)
                uiHandler.post(object:Runnable { override fun run(){ if(page!="files" || player!==m || !bar.isAttachedToWindow) return; bar.progress=m.currentPosition; t.text="${shortTime(m.currentPosition.toLong())} / ${shortTime(m.duration.toLong())}"; uiHandler.postDelayed(this,150) } })
            }
            root.addView(View(this).apply { setBackgroundColor(if(dark) 0xff303030.toInt() else 0xffE5E8ED.toInt()) },LinearLayout.LayoutParams(-1,dp(1)))
        }
        if(selectionMode) {
            val chosen=allFiles.filter { it.key in selected }
            val footer=controlRow(labeledControl(if(trashMode) "↶ Restaurer" else "Partager",if(trashMode) "Restaurer" else "Partager") { if(trashMode) fileAction(chosen,true) else shareFiles(chosen) },labeledControl("Supprimer","Supprimer") { fileAction(chosen) }).apply { setPadding(dp(12),dp(4),dp(12),dp(8)) }
            screenFrame.addView(footer,LinearLayout.LayoutParams(-1,-2))
        }
    }
    private fun formatTime(ms: Long): String = String.format(Locale.FRANCE, "%02d:%02d,%02d", ms / 60000, ms / 1000 % 60, ms / 10 % 100)
    private fun showPlayer(file: AudioStorage.Recording) {
        page = "player"; screen(file.title)
        audioHeader(file.title,{showFiles()},"⋮","Actions") {
            android.app.AlertDialog.Builder(this).setItems(arrayOf("Renommer","Partager","Supprimer","Améliorer l’audio","Raccourcir","Favori","Dossier","Notes","Transcription")) { _,i -> when(i) {
                0 -> { flushNote(); val input=field(file.title); android.app.AlertDialog.Builder(this).setTitle("Renommer").setView(input).setNegativeButton("Annuler",null).setPositiveButton("OK") { _,_ -> releasePlayer(); if(file.rename(this,input.text.toString().trim())) { DurableMetadata.forget(this,file); DurableMetadata.changed(this); showFiles() } }.show() }
                1 -> shareFiles(listOf(file)); 2 -> fileAction(listOf(file)); 3 -> improveFile(file); 4 -> trimFile(file); 5 -> toggleFavorite(file); 6 -> assignFolder(file); 7 -> noteToggle?.invoke(); 8 -> mediaFor(file)?.let { showTranscript(file, it) }
            } }.show()
        }
        val media=mediaFor(file) ?: run { root.addView(text("Lecture impossible")); return }
        val duration = media.duration.coerceAtLeast(1)
        val time = text("", 42f, false).apply { gravity=Gravity.CENTER; setTextColor(colors[0]); typeface=android.graphics.Typeface.create("sans-serif-light",0) }.also { root.addView(it) }
        val totalTime=text(formatTime(duration.toLong()),14f).apply { gravity=Gravity.CENTER }.also { root.addView(it) }
        val wave = WaveformView(this).also { root.addView(it) }
        wave.playback(emptyList(), duration, 0) { media.seekTo(it) }
        Thread {
            val peaks = AudioStorage.decodePeaks(this, file)
            runOnUiThread { if (player === media) wave.playback(peaks, duration, media.currentPosition) { media.seekTo(it) } }
        }.start()
        val seek = SeekBar(this).apply { max = duration; setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) { if (user) media.seekTo(value) }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        }) }; root.addView(seek)
        inlineNotes(file)
        val markerList=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(markerList)
        fun refreshMarkers() {
            val marks=Markers.read(this,file.key); wave.markers(marks); markerList.removeAllViews()
            if(marks.isNotEmpty()) markerList.addView(text("Marqueurs (${marks.size})",14f,true))
            marks.forEachIndexed { index,ms ->
                val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
                row.addView(text(shortTime(ms.toLong()),13f).apply { setTextColor(accent); setOnClickListener { media.seekTo(ms.coerceIn(0,duration)) } },LinearLayout.LayoutParams(dp(62),-2))
                row.addView(text(Markers.name(this,file.key,ms,"Marqueur ${index+1}"),15f).apply { setOnClickListener { media.seekTo(ms.coerceIn(0,duration)) }; setOnLongClickListener { val input=field(Markers.name(this@MainActivity,file.key,ms,"Marqueur ${index+1}")); android.app.AlertDialog.Builder(this@MainActivity).setTitle("Renommer le marqueur").setView(input).setNegativeButton("Annuler",null).setPositiveButton("OK") { _,_ -> Markers.rename(this@MainActivity,file.key,ms,input.text.toString().trim()); refreshMarkers() }.show(); true } },LinearLayout.LayoutParams(0,-2,1f))
                row.addView(iconButton("×","Supprimer le marqueur") { Markers.remove(this,file.key,ms); refreshMarkers() },LinearLayout.LayoutParams(dp(44),dp(44)))
                markerList.addView(row)
            }
        }
        refreshMarkers()
        bottomSpace(); space(18)
        val play = primary("▶") { if (media.isPlaying) media.pause() else media.start() }
        val playbackRow=LinearLayout(this).apply { gravity=Gravity.CENTER }
        playbackRow.addView(labeledControl("↶ 10","−10 s") { media.seekTo((media.currentPosition-10000).coerceAtLeast(0)) },LinearLayout.LayoutParams(0,dp(64),1f))
        playbackRow.addView(play,LinearLayout.LayoutParams(dp(72),dp(72)))
        playbackRow.addView(labeledControl("10 ↷","+10 s") { media.seekTo((media.currentPosition+10000).coerceAtMost(duration)) },LinearLayout.LayoutParams(0,dp(64),1f)); screenFrame.addView(playbackRow,LinearLayout.LayoutParams(-1,dp(80)))
        val speeds = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)
        var speedIndex=speeds.indexOf(runCatching { media.playbackParams.speed }.getOrDefault(1f)).takeIf { it>=0 } ?: 2
        var speedGlyph:Button?=null
        val speedButton=labeledControl("×1", "Vitesse") {
            android.app.AlertDialog.Builder(this).setTitle("Vitesse de lecture").setSingleChoiceItems(speeds.map { "×$it" }.toTypedArray(),speedIndex) { dlg, i ->
                runCatching { val wasPlaying=media.isPlaying; media.playbackParams=media.playbackParams.setSpeed(speeds[i]); if(!wasPlaying) media.pause(); speedIndex=i; showGlyph(speedGlyph,"×${speeds[i]}") }; dlg.dismiss()
            }.setNegativeButton("Annuler",null).show()
        }
        speedGlyph=speedButton.getChildAt(0) as? Button
        showGlyph(speedGlyph,"×${speeds[speedIndex]}")
        space(16)
        screenFrame.addView(controlRow(labeledControl("Marqueur","Marqueur") { Markers.write(this,file.key,Markers.read(this,file.key)+media.currentPosition); refreshMarkers() },speedButton,labeledControl("Raccourcir","Raccourcir") { trimFile(file) },labeledControl("Améliorer","Améliorer") { improveFile(file) },labeledControl("Partager","Partager") { shareFiles(listOf(file)) }),LinearLayout.LayoutParams(-1,-2))
        uiHandler.post(object : Runnable { override fun run() {
            if (player !== media || page != "player" || !wave.isAttachedToWindow) return
            showGlyph(play,if(media.isPlaying) "Ⅱ" else "▶"); play.contentDescription=if(media.isPlaying) "Pause" else "Lecture"; val current = media.currentPosition; time.text = formatTime(current.toLong()); seek.progress = current; wave.position(current); transcriptTick?.invoke(current); uiHandler.postDelayed(this, 40)
        } })
    }
    private var whisperCancel: java.util.concurrent.atomic.AtomicBoolean? = null
    private var transcriptTick: ((Int) -> Unit)? = null
    private var transcriptDialog: android.app.Dialog? = null
    private var pendingTranscriptExport: String? = null
    private fun showWhisperSettings() {
        page = "whisper_settings"
        screen("Transcription", "Moteurs locaux prioritaires, puis services en ligne facultatifs")
        audioHeader("Transcription", { showAudioSettings() }, "", "", {})
        heading("Whisper · hors ligne")
        root.addView(text("Aucun audio envoyé sur Internet. Silero VAD (~1 Mo) est téléchargé avec le premier modèle.", 14f))
        val selectedModel = prefs.getString("whisper_model", "base")
        WhisperModels.models.forEach { m ->
            val installed = WhisperModels.installed(this, m)
            val row = card()
            row.addView(text("${m.label} · ${m.mb} Mo", 16f, true))
            row.addView(text(if (installed) if (m.id == selectedModel) "Installé · sélectionné" else "Installé" else "Non téléchargé", 13f))
            row.addView(button(if (installed) "Utiliser ce modèle" else "Télécharger") {
                if (installed) {
                    prefs.edit().putString("whisper_model", m.id).apply()
                    showWhisperSettings()
                } else {
                    downloadWhisper(m)
                }
            })
            if (installed) {
                row.addView(button("Supprimer le modèle") {
                    if (WhisperModels.busy.get()) return@button
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Supprimer ${m.id} ?")
                        .setMessage("Les transcriptions existantes seront conservées.")
                        .setNegativeButton("Annuler", null)
                        .setPositiveButton("Supprimer") { _, _ ->
                            WhisperModels.file(this, m).delete()
                            showWhisperSettings()
                        }
                        .show()
                })
            }
            cardAdd(row)
        }
        heading("Sherpa-ONNX · hors ligne")
        root.addView(text("Zipformer français · environ 130 Mo. Horodatage par passage, fin estimée. Modèle expérimental.", 14f))
        root.addView(button(if (SherpaTranscriber.installed(this)) "Supprimer le modèle Sherpa" else "Télécharger Sherpa français") {
            if (WhisperModels.busy.get()) return@button
            if (SherpaTranscriber.installed(this)) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Supprimer le modèle ?")
                    .setMessage("Les transcriptions restent disponibles.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Supprimer") { _, _ ->
                        SherpaTranscriber.remove(this)
                        showWhisperSettings()
                    }
                    .show()
            } else {
                val app = applicationContext
                whisperJob("Téléchargement de Sherpa…", { stop, update ->
                    SherpaTranscriber.download(app, stop, update)
                }) { r ->
                    r.onSuccess { showWhisperSettings() }.onFailure { showWhisperError(it) }
                }
            }
        })
        heading("Services en ligne · facultatifs")
        root.addView(text("Les audios ne sont envoyés qu’après confirmation. Utilise uniquement une clé associée à un projet gratuit si tu souhaites éviter des frais. L’application ne peut pas vérifier la facturation du compte.", 14f))
        for ((provider, label) in listOf("groq" to "Groq · Large V3 / Turbo", "gemini" to "Gemini · Transcribe")) {
            val configured = CloudKeys.get(this, provider) != null
            root.addView(button("$label · ${if (configured) "clé configurée" else "configurer"}") {
                editCloudKey(provider, label)
            })
            if (provider == "gemini" && configured) {
                root.addView(button("Vérifier l’accès à Gemini (sans audio)") {
                    val key = CloudKeys.get(this, "gemini") ?: return@button
                    var model = ""
                    whisperJob("Vérification de Gemini…", { stop, update ->
                        model = CloudTranscriber.testGemini(key, stop)
                        update(100)
                    }) { r ->
                        r.onSuccess {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Accès au modèle confirmé")
                                .setMessage("$model : le modèle est accessible. Aucun audio envoyé. Ce test ne garantit ni la transcription ni la gratuité du compte.")
                                .setPositiveButton("OK", null)
                                .show()
                        }.onFailure { showWhisperError(it) }
                    }
                })
            }
        }
        heading("Langue")
        val lang = spinner(listOf("Automatique", "Français"), if (prefs.getString("whisper_lang", "fr") == "fr") 1 else 0)
        root.addView(lang)
        lang.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putString("whisper_lang", if (position == 1) "fr" else "auto").apply()
            }
        }
        root.addView(text("Small est plus précis, mais peut être lent ou manquer de mémoire sur certains appareils. Base est conseillé pour commencer.", 13f))
    }
    private fun whisperJob(
        message: String,
        work: (java.util.concurrent.atomic.AtomicBoolean, (Int) -> Unit) -> Unit,
        done: (Result<Unit>) -> Unit
    ) {
        if (!WhisperModels.busy.compareAndSet(false, true)) {
            Toast.makeText(this, "Une opération de transcription est déjà en cours", Toast.LENGTH_SHORT).show()
            return
        }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        whisperCancel = cancel
        val dialog = android.app.ProgressDialog(this).apply {
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            setMessage(message)
            setCancelable(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, "Annuler") { _, _ -> cancel.set(true) }
        }
        dialog.show()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            var last = -1
            val result = runCatching {
                work(cancel) { p ->
                    if (p != last) {
                        last = p
                        runOnUiThread { if (!isDestroyed && dialog.isShowing) dialog.progress = p }
                    }
                }
            }
            WhisperModels.busy.set(false)
            runOnUiThread {
                if (whisperCancel === cancel) whisperCancel = null
                if (!isDestroyed && !isFinishing) {
                    dialog.dismiss()
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    if (!cancel.get()) done(result)
                }
            }
        }, "whisper-worker").start()
    }
    private fun downloadWhisper(model: WhisperModels.Model) {
        val app = applicationContext
        whisperJob("Téléchargement de ${model.id}…", { stop, update ->
            if (!WhisperModels.installed(app, WhisperModels.vad)) {
                WhisperModels.download(app, WhisperModels.vad, stop) { update(it / 10) }
            }
            WhisperModels.download(app, model, stop) { update(10 + it * 90 / 100) }
        }) { result ->
            result.onSuccess {
                prefs.edit().putString("whisper_model", model.id).apply()
                showWhisperSettings()
            }.onFailure { showWhisperError(it) }
        }
    }
    private fun showWhisperError(error: Throwable) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Transcription")
            .setMessage(error.localizedMessage ?: error.javaClass.simpleName)
            .setPositiveButton("OK", null)
            .show()
    }
    private fun editCloudKey(provider: String, label: String) {
        val input = field("", "Nouvelle clé API").apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(label)
            .setMessage("La clé est chiffrée avec Android Keystore. Elle n’est pas incluse dans les sauvegardes. Une clé vide supprime la configuration.")
            .setView(input)
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Enregistrer", null)
            .create()
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            runCatching { CloudKeys.put(this, provider, input.text.toString().trim()) }
                .onSuccess {
                    dialog.dismiss()
                    showWhisperSettings()
                }
                .onFailure { showWhisperError(it) }
        }
    }
    private fun startTranscription(file: AudioStorage.Recording) {
        transcriptDialog?.dismiss()
        val installed = WhisperModels.models.filter { WhisperModels.installed(this, it) }
        val engines = mutableListOf<Pair<String, String>>()
        installed.forEach { engines.add("local:${it.id}" to "Whisper ${it.label} · local") }
        if (SherpaTranscriber.installed(this)) engines.add("sherpa" to "Sherpa français · local")
        if (CloudKeys.get(this, "groq") != null) {
            engines.add("whisper-large-v3" to "Groq Large V3 · en ligne")
            engines.add("whisper-large-v3-turbo" to "Groq Turbo · en ligne")
        }
        if (CloudKeys.get(this, "gemini") != null) {
            engines.add("gemini-3.5-transcribe" to "Gemini Transcribe · en ligne")
        }
        if (engines.isEmpty()) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Aucun moteur configuré")
                .setMessage("Télécharge un modèle local ou configure une clé API.")
                .setNegativeButton("Annuler", null)
                .setPositiveButton("Réglages") { _, _ -> showWhisperSettings() }
                .show()
            return
        }
        val preferred = "local:${prefs.getString("whisper_model", "base")}"
        var choice = engines.indexOfFirst { it.first == preferred }.coerceAtLeast(0)
        fun launch(id: String, label: String, key: String?) {
            flushNote()
            player?.runCatching { if (isPlaying) pause() }
            val app = applicationContext
            val lang = prefs.getString("whisper_lang", "fr") ?: "fr"
            whisperJob("Transcription · $label…", { stop, update ->
                val t = when {
                    id.startsWith("local:") -> WhisperTranscriber.transcribe(
                        app,
                        file,
                        installed.first { it.id == id.substringAfter(':') },
                        lang,
                        stop,
                        update
                    )
                    id == "sherpa" -> SherpaTranscriber.transcribe(app, file, stop, update)
                    else -> CloudTranscriber.transcribe(app, file, id, lang, requireNotNull(key), stop, update)
                }
                if (!stop.get()) LibraryMeta(app).use { it.addTranscript(file, t) }
            }) { r ->
                r.onSuccess {
                    if (page != "player" || activeFile != file.key) showPlayer(file)
                    mediaFor(file)?.let { showTranscript(file, it) }
                }.onFailure { showWhisperError(it) }
            }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Transcrire l’intégralité de l’audio")
            .setSingleChoiceItems(engines.map { it.second }.toTypedArray(), choice) { _, i -> choice = i }
            .setNeutralButton("Réglages") { _, _ -> showWhisperSettings() }
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Continuer") { _, _ ->
                val (id, label) = engines[choice]
                if (id.startsWith("local:") || id == "sherpa") {
                    launch(id, label, null)
                } else {
                    val provider = if (id.startsWith("whisper-")) "groq" else "gemini"
                    val key = CloudKeys.get(this, provider)
                    if (key == null) {
                        showWhisperSettings()
                        return@setPositiveButton
                    }
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Autoriser l’envoi à ${if (provider == "groq") "Groq" else "Google"} ?")
                        .setMessage(
                            "L’intégralité de cet audio sera transmise en blocs. Le prestataire traite les données selon ses propres conditions. " +
                                (if (provider == "gemini") "Google reçoit des fichiers temporaires ; leur suppression est demandée après chaque bloc. " else "") +
                                "Vérifie que le projet API est gratuit ; des frais sont possibles si la facturation est active. Aucun autre service ne sera utilisé automatiquement."
                        )
                        .setNegativeButton("Annuler", null)
                        .setPositiveButton("Envoyer et transcrire") { _, _ -> launch(id, label, key) }
                        .show()
                }
            }
            .show()
    }
    private fun showTranscript(file: AudioStorage.Recording, media: MediaPlayer) {
        transcriptDialog?.dismiss()
        flushNote()
        val loaded = runCatching { library.transcript(file) }
        if (loaded.isFailure) {
            showWhisperError(IllegalStateException("Transcription illisible : les données sont conservées."))
            return
        }
        var transcript = loaded.getOrNull()
        val dialog = android.app.Dialog(this, if (dark) R.style.AppThemeDark else R.style.AppTheme)
        transcriptDialog = dialog
        val frame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(if (dark) 0xff191919.toInt() else 0xffF8F9FB.toInt())
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(iconButton("‹", "Fermer la transcription") { dialog.dismiss() }, LinearLayout.LayoutParams(dp(44), dp(48)))
        header.addView(text("Transcription", 20f, true), LinearLayout.LayoutParams(0, -2, 1f))
        frame.addView(header)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        frame.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f))
        val playback = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val play = iconButton(if (media.isPlaying) "Ⅱ" else "▶", "Lecture / pause") {
            if (media.isPlaying) media.pause() else media.start()
        }
        val position = text(formatTime(media.currentPosition.toLong()), 14f)
        playback.addView(play, LinearLayout.LayoutParams(dp(56), dp(48)))
        playback.addView(position, LinearLayout.LayoutParams(0, -2, 1f))
        playback.addView(button("Fermer") { dialog.dismiss() })
        frame.addView(playback)
        dialog.setContentView(frame)
        dialog.setOnDismissListener {
            if (transcriptDialog === dialog) {
                transcriptDialog = null
                transcriptTick = null
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        fun tick(pos: Int) {
            position.text = formatTime(pos.toLong())
            showGlyph(play, if (media.isPlaying) "Ⅱ" else "▶")
        }
        transcriptTick = { pos -> tick(pos) }
        if (transcript == null) {
            panel.gravity = Gravity.CENTER_VERTICAL
            panel.addView(text("Aucune transcription enregistrée pour cet audio.", 15f))
            panel.addView(button("Transcrire") { startTranscription(file) })
            panel.addView(button("Réglages des moteurs") { dialog.dismiss(); showWhisperSettings() })
            return
        }
        panel.addView(text("${transcript!!.model} · ${transcript!!.language} · ${transcript!!.segments.size} passages", 13f))
        if (transcript!!.segments.any { it.uncertain }) {
            panel.addView(text("⚠ Passages à vérifier : appui long pour corriger.", 13f))
        }
        if (transcript!!.history.isNotEmpty()) {
            panel.addView(button("Versions · ${transcript!!.history.size + 1}") {
                val current = transcript!!
                val versions = listOf(current.copy(history = emptyList())) + current.history
                android.app.AlertDialog.Builder(this)
                    .setTitle("Choisir une transcription")
                    .setItems(versions.mapIndexed { i, t -> "${i + 1}. ${t.model} · ${t.segments.size} passages" }.toTypedArray()) { _, i ->
                        library.saveTranscript(file, versions[i].copy(history = versions.filterIndexed { j, _ -> j != i }))
                        showTranscript(file, media)
                    }
                    .show()
            })
        }
        val search = field("", "Rechercher dans la transcription").apply { setSelectAllOnFocus(false) }
        panel.addView(search)
        val modes = spinner(listOf("Horodatée", "Texte intégral"))
        panel.addView(modes)
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            setOnTouchListener { v, e ->
                v.parent?.requestDisallowInterceptTouchEvent(e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL)
                false
            }
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rows)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val nav = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val label = text("", 12f)
        var pageNo = 0
        val perPage = 60
        var active = -1
        var lastFollow = -1
        var filtered = listOf<Int>()
        val views = mutableMapOf<Int, TextView>()
        fun persist(t: Transcript) {
            library.saveTranscript(file, t)
            transcript = t
        }
        fun render() {
            val t = transcript!!
            val q = search.text.toString().trim()
            filtered = t.segments.indices.filter { t.segments[it].text.contains(q, true) }
            val maxPage = ((filtered.size - 1).coerceAtLeast(0)) / perPage
            pageNo = pageNo.coerceIn(0, maxPage)
            label.text = "${pageNo + 1}/${maxPage + 1} · ${filtered.size}"
            views.clear()
            rows.removeAllViews()
            if (filtered.isEmpty()) {
                rows.addView(text(if (q.isEmpty()) "Aucune parole détectée" else "Aucun résultat", 14f))
                return
            }
            if (modes.selectedItemPosition == 1) {
                rows.addView(text(filtered.drop(pageNo * perPage).take(perPage).joinToString(" ") { t.segments[it].text }, 15f))
                return
            }
            filtered.drop(pageNo * perPage).take(perPage).forEach { i ->
                val s = t.segments[i]
                val line = text("${Transcript.stamp(s.start).substringBeforeLast('.')}  ${if (s.uncertain) "⚠ " else ""}${s.text}", 15f).apply {
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setTextColor(if (i == active) accent else colors[0])
                    setBackgroundColor(if (i == active) surface else android.graphics.Color.TRANSPARENT)
                    setOnClickListener { media.seekTo(s.start.coerceIn(0, media.duration.toLong()).toInt()) }
                    setOnLongClickListener {
                        val input = field(s.text).apply { setSingleLine(false); minLines = 3 }
                        android.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle("Corriger le passage")
                            .setView(input)
                            .setNegativeButton("Annuler", null)
                            .setPositiveButton("Enregistrer") { _, _ ->
                                val old = transcript!!
                                persist(old.copy(segments = old.segments.mapIndexed { j, x ->
                                    if (j == i) x.copy(text = input.text.toString(), uncertain = false) else x
                                }))
                                render()
                            }
                            .show()
                        true
                    }
                }
                views[i] = line
                rows.addView(line)
            }
        }
        nav.addView(button("‹") { pageNo--; render(); scroll.scrollTo(0, 0) })
        nav.addView(label)
        nav.addView(button("›") { pageNo++; render(); scroll.scrollTo(0, 0) })
        panel.addView(nav)
        val actions = LinearLayout(this)
        actions.addView(button("Retranscrire") { startTranscription(file) }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("Copier") {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Transcription", transcript!!.export("txt")))
            Toast.makeText(this, "Transcription copiée", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("Exporter") {
            val types = arrayOf("txt", "srt", "vtt")
            android.app.AlertDialog.Builder(this)
                .setTitle("Exporter la transcription")
                .setItems(types.map { it.uppercase(Locale.ROOT) }.toTypedArray()) { _, i ->
                    val ext = types[i]
                    pendingTranscriptExport = transcript!!.export(ext)
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        type = "text/plain"
                        addCategory(Intent.CATEGORY_OPENABLE)
                        putExtra(Intent.EXTRA_TITLE, "${file.title}.$ext")
                    }, 106)
                }
                .show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(actions)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { pageNo = 0; render() }
            override fun afterTextChanged(s: Editable?) {}
        })
        modes.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { render() }
        }
        render()
        transcriptTick = { pos ->
            tick(pos)
            if (dialog.isShowing && modes.selectedItemPosition == 0) {
                val t = transcript!!
                val idx = t.segments.binarySearchBy(pos.toLong()) { it.start }
                    .let { if (it < 0) -it - 2 else it }
                    .takeIf { it >= 0 && pos < t.segments[it].end } ?: -1
                if (idx != active) {
                    views[active]?.apply { setTextColor(colors[0]); setBackgroundColor(android.graphics.Color.TRANSPARENT) }
                    active = idx
                    if (idx >= 0 && search.text.isEmpty() && media.isPlaying && idx != lastFollow) {
                        val p = idx / perPage
                        if (p != pageNo) { pageNo = p; render() }
                        views[idx]?.let { scroll.smoothScrollTo(0, it.top) }
                        lastFollow = idx
                    }
                    views[idx]?.apply { setTextColor(accent); setBackgroundColor(surface) }
                }
            }
        }
    }
    private fun chooseMetadataFolder() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Sauvegarde indépendante de SQLite")
            .setMessage("Sélectionne Music/Convertisseur (ou un dossier de sauvegarde dédié). Si une sauvegarde existe dans ce dossier, elle sera restaurée avant activation. Les fichiers JSON contiennent tes notes et transcriptions en clair.")
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Choisir") { _, _ ->
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }, 105)
            }
            .show()
    }
    private fun discoverAudio() {
        if (Build.VERSION.SDK_INT < 29) return
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            if (!prefs.getBoolean("media_permission_asked", false)) {
                prefs.edit().putBoolean("media_permission_asked", true).apply()
                requestPermissions(arrayOf(permission), 23)
            }
            return
        }
        if (discoveryRunning || android.os.SystemClock.elapsedRealtime() - lastDiscovery < 3000) return
        discoveryRunning = true
        lastDiscovery = android.os.SystemClock.elapsedRealtime()
        val app = applicationContext
        Thread({
            try {
                val found = AudioStorage.unindexed(app)
                if (found.isNotEmpty()) {
                    val left = java.util.concurrent.atomic.AtomicInteger(found.size)
                    android.media.MediaScannerConnection.scanFile(app, found.toTypedArray(), null) { _, _ ->
                        if (left.decrementAndGet() == 0) runOnUiThread {
                            discoveryRunning = false
                            lastDiscovery = android.os.SystemClock.elapsedRealtime()
                        }
                    }
                } else {
                    runOnUiThread { discoveryRunning = false }
                }
            } catch (_: Exception) {
                runOnUiThread { discoveryRunning = false }
            }
        }, "audio-discovery").start()
    }
    private var discoveryRunning = false
    private var lastDiscovery = -10000L
    private var pendingExport: AudioStorage.Recording? = null
    @Deprecated("Document export result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 106) {
            val value = pendingTranscriptExport
            pendingTranscriptExport = null
            if (resultCode == RESULT_OK && value != null) {
                val uri = data?.data ?: return
                Thread {
                    val r = runCatching { requireNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(value) } }
                    runOnUiThread { Toast.makeText(this, if (r.isSuccess) "Transcription exportée" else "Export impossible", Toast.LENGTH_LONG).show() }
                }.start()
            }
            return
        }
        if (requestCode == 105 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                DurableMetadata.connect(this, uri) { r ->
                    runOnUiThread {
                        if (!isDestroyed) {
                            Toast.makeText(this, if (r.isSuccess) if (r.getOrNull() == true) "Métadonnées restaurées" else "Sauvegarde activée" else "Échec : ${r.exceptionOrNull()?.localizedMessage}", Toast.LENGTH_LONG).show()
                            showAudioSettings()
                        }
                    }
                }
            } catch (e: Exception) {
                showWhisperError(e)
            }
            return
        }
        if(requestCode in 103..104 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            Thread {
                val result=runCatching {
                    if(requestCode==103) requireNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(MetadataBackup.export(this)) }
                    else requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { MetadataBackup.restore(this,it.readText()) }
                }
                runOnUiThread { Toast.makeText(this,if(result.isSuccess) "Métadonnées ${if(requestCode==103) "sauvegardées" else "restaurées"}" else "Erreur : ${result.exceptionOrNull()?.localizedMessage}",Toast.LENGTH_LONG).show() }
            }.start(); return
        }
        if(requestCode==102 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            Thread { val result=runCatching { AudioStorage.importAudio(applicationContext,uri) }; runOnUiThread { if(!isFinishing && !isDestroyed) { Toast.makeText(this,if(result.isSuccess) "Audio importé" else "Import impossible : ${result.exceptionOrNull()?.localizedMessage}",Toast.LENGTH_LONG).show(); showFiles() } } }.start()
            return
        }
        if (requestCode == 101 && resultCode == RESULT_OK) {
            val src = pendingExport; val uri = data?.data
            if (src != null && uri != null) {
                try { contentResolver.openOutputStream(uri)?.use { out -> src.open(this).use { it.copyTo(out) } }; Toast.makeText(this, "Fichier exporté", Toast.LENGTH_SHORT).show() }
                catch (_: Exception) { Toast.makeText(this, "Échec de l'export", Toast.LENGTH_SHORT).show() }
            }
            pendingExport = null
        }
    }
}