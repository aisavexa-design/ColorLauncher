package com.colorlauncher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.TargetApi
import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** App ka data. */
class AppItem(val label: String, val key: String, val intent: Intent, val icon: Bitmap)

/** Icon ka look. AppAdapter, DrawerView sab ise use karte hain. */
data class IconStyle(val sizeDp: Int, val shape: Int, val labels: Boolean, val gapH: Int, val gapV: Int)

/** App open animation: icon se rounded sheet expand hoti hai. */
class LaunchOverlay(ctx: Context) : View(ctx) {
    private val sheet = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val from = RectF()
    private val cur = RectF()
    private val dst = RectF()
    private var color = Color.DKGRAY
    private var icon: Bitmap? = null
    private var iconCorner = 0f
    private val screenCorner = 28f * resources.displayMetrics.density
    var t = 0f
        set(v) {
            field = v
            invalidate()
        }

    fun prepare(l: Float, tp: Float, r: Float, b: Float, c: Int, bmp: Bitmap) {
        from.set(l, tp, r, b)
        color = c
        icon = bmp
        iconCorner = (r - l) * 0.28f
        t = 0f
    }

    override fun onDraw(canvas: Canvas) {
        val tt = t.coerceIn(0f, 1f)
        val w = width.toFloat()
        val h = height.toFloat()
        cur.set(
            from.left * (1f - tt),
            from.top * (1f - tt),
            from.right + (w - from.right) * tt,
            from.bottom + (h - from.bottom) * tt
        )
        sheet.color = color
        sheet.alpha = (minOf(1f, tt * 6f) * 255).toInt()
        val flat = ((tt - 0.95f) / 0.05f).coerceIn(0f, 1f)
        val rad = (iconCorner + (screenCorner - iconCorner) * minOf(1f, tt * 2f)) * (1f - flat)
        canvas.drawRoundRect(cur, rad, rad, sheet)
        val bmp = icon ?: return
        val half = from.width() / 2f
        dst.set(cur.centerX() - half, cur.centerY() - half, cur.centerX() + half, cur.centerY() + half)
        canvas.drawBitmap(bmp, null, dst, iconPaint)
    }
}

class MainActivity : Activity(), GestureRoot.Host {

    private val bg = Executors.newSingleThreadExecutor()
    private val sharedPool = RecyclerView.RecycledViewPool()

    private lateinit var root: GestureRoot
    private lateinit var stage: FrameLayout
    private lateinit var overlay: LaunchOverlay
    private lateinit var wallpaperView: ImageView
    private lateinit var home: LinearLayout
    private lateinit var homeGrid: RecyclerView
    private lateinit var dock: RecyclerView
    private lateinit var hint: TextView
    private lateinit var drawerView: DrawerView
    private lateinit var homeAdapter: AppAdapter
    private lateinit var dockAdapter: AppAdapter

    private var allApps: List<AppItem> = emptyList()
    private val homeKeys = mutableListOf<String>()
    private val dockKeys = mutableListOf<String>()
    private val prefs by lazy { getSharedPreferences("home", MODE_PRIVATE) }

    private var dragBase = 0f
    private var pendingReturn = false
    private var returnedFromApp = false
    private var pivX = 0f
    private var pivY = 0f

    private var depth = 0f
    private var launchAnim: ValueAnimator? = null
    private var lastIconBlur = -1
    private val iconBlurMax by lazy { dp(8) }
    private var iconBlurOn = false
    private var gapH = 6
    private var gapV = 0
    private var dockDp = 56
    private val emphasized = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    private val openInterp = DecelerateInterpolator(1.2f)

    private val progress: Float get() = drawerView.progress

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWindow()
        enableHighRefresh()

        homeKeys.addAll(loadKeys("home"))
        dockKeys.addAll(loadKeys("dock"))

        homeAdapter = AppAdapter(true, { v, i -> launch(v, i) }, { showMenu(it, "home") })
        dockAdapter = AppAdapter(false, { v, i -> launch(v, i) }, { showMenu(it, "dock") })

        drawerView = DrawerView(
            this,
            emphasized,
            { v, i -> launch(v, i) },
            { setSearchMode(!drawerView.searching) },
            { startActivity(Intent(this, SettingsActivity::class.java)) },
            sharedPool,
            { v -> dp(v) },
            { p -> applyHome(p) }
        )
        drawerView.adapter.setLongClick { showMenu(it, "drawer") }

        wallpaperView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
        }

        val clock = TextClock(this).apply {
            format12Hour = "h:mm"
            format24Hour = "H:mm"
            textSize = 64f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val date = TextClock(this).apply {
            format12Hour = "EEE, d MMMM"
            format24Hour = "EEE, d MMMM"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        hint = TextView(this).apply {
            text = "Swipe up for apps. Long-press an app to add it here."
            textSize = 13f
            setTextColor(0xB3FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(32), dp(24), 0)
        }
        homeGrid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            adapter = homeAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            clipToPadding = false
            setPadding(dp(8), dp(16), dp(8), 0)
        }
        dock = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 1)
            adapter = dockAdapter
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            background = if (FeatureFlags.glassOn(this@MainActivity, FeatureFlags.KEY_GLASS_DOCK)) {
                GlassBackground.make(this@MainActivity, 30f)
            } else {
                GradientDrawable().apply {
                    cornerRadius = dp(30).toFloat()
                    setColor(0x33FFFFFF)
                }
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        home = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(clock, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(date, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(hint, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(homeGrid, LinearLayout.LayoutParams(MATCH, 0, 1f))
            addView(dock, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                setMargins(dp(14), 0, dp(14), dp(14))
            })
        }

        stage = FrameLayout(this)
        stage.addView(home, MATCH, MATCH)
        stage.addView(drawerView.layer, MATCH, MATCH)

        root = GestureRoot(this, this)
        root.addView(wallpaperView, MATCH, MATCH)
        root.addView(stage, MATCH, MATCH)

        overlay = LaunchOverlay(this).apply {
            visibility = View.GONE
            isClickable = true
        }
        root.addView(overlay, MATCH, MATCH)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            applyInsets(bars.top, bars.bottom, ime.bottom)
            insets
        }

        setContentView(root)
        applyPrefs()
        applyHome(0f)
        loadWallpaper()
        loadApps()
    }

    /** Settings ki values apply karo. Labels ab sirf "icon_label" key se control hote hain. */
    private fun applyPrefs() {
        val s = getSharedPreferences("settings", MODE_PRIVATE)
        val size = s.getInt("icon_size", 56)
        val shape = s.getInt("icon_shape", 0)
        val labels = s.getBoolean("icon_label", false)
        gapH = s.getInt("gap_h", 6)
        gapV = s.getInt("gap_v", 0)
        dockDp = arrayOf(48, 56, 64)[s.getInt("dock_size", 1).coerceIn(0, 2)]
        iconBlurOn = s.getBoolean("icon_blur", false)
        homeAdapter.applyStyle(IconStyle(size, shape, labels, gapH, gapV))
        dockAdapter.applyStyle(IconStyle(dockDp, shape, false, gapH, gapV))
        drawerView.setStyle(IconStyle(size, shape, labels, gapH, gapV))
    }

    private fun loadWallpaper() {
        try {
            val wm = WallpaperManager.getInstance(this)
            val d = wm.drawable
            if (d == null) {
                Toast.makeText(this, "Wallpaper null hai", Toast.LENGTH_LONG).show()
                return
            }
            wallpaperView.setImageDrawable(d)
            wallpaperView.visibility = View.VISIBLE
        } catch (e: Exception) {
            Toast.makeText(this, "Wallpaper error: ${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
    }

    private fun applyInsets(top: Int, bottom: Int, ime: Int) {
        home.setPadding(0, top + dp(24), 0, bottom)
        drawerView.setInsets(top, bottom, ime)
    }

    @Suppress("DEPRECATION")
    private fun enableHighRefresh() {
        try {
            val disp = windowManager.defaultDisplay
            val cur = disp.mode
            val best = disp.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate }
            if (best != null) {
                val lp = window.attributes
                lp.preferredDisplayModeId = best.modeId
                lp.preferredRefreshRate = best.refreshRate
                window.attributes = lp
            }
        } catch (e: Exception) {
        }
    }

    private fun loadKeys(name: String): List<String> =
        prefs.getString(name, "")!!.split("|").filter { it.isNotEmpty() }

    private fun save() {
        prefs.edit()
            .putString("home", homeKeys.joinToString("|"))
            .putString("dock", dockKeys.joinToString("|"))
            .apply()
        refreshHome()
    }

    private fun loadApps() {
        bg.execute {
            val pm = packageManager
            val sizePx = dp(getSharedPreferences("settings", MODE_PRIVATE).getInt("icon_size", 56))
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(main, 0).map { ri ->
                val cn = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                val intent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                AppItem(ri.loadLabel(pm).toString(), cn.flattenToString(), intent, toBitmap(ri.loadIcon(pm), sizePx))
            }.sortedBy { it.label.lowercase() }
            runOnUiThread {
                allApps = apps
                drawerView.submitApps(apps)
                refreshHome()
            }
        }
    }

    private fun refreshHome() {
        val map = allApps.associateBy { it.key }
        homeAdapter.submit(homeKeys.mapNotNull { map[it] })
        val dockItems = dockKeys.mapNotNull { map[it] }
        dockAdapter.submit(dockItems)
        (dock.layoutManager as GridLayoutManager).spanCount = maxOf(1, dockItems.size)
        dock.visibility = if (dockItems.isEmpty()) View.GONE else View.VISIBLE
        hint.visibility = if (homeKeys.isEmpty() && dockKeys.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun toBitmap(dr: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        dr.setBounds(0, 0, size, size)
        dr.draw(Canvas(bmp))
        return bmp
    }

    private fun setSearchMode(on: Boolean) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        drawerView.setSearch(on, imm)
    }

    private fun showMenu(item: AppItem, where: String) {
        val pkg = item.intent.component?.packageName ?: return
        val actions: List<Pair<String, () -> Unit>> = if (where == "drawer") listOf(
            "Add to Home" to { addTo(homeKeys, item.key, Int.MAX_VALUE, "Home") },
            "Add to Dock" to { addTo(dockKeys, item.key, 4, "Dock") },
            "App info" to { openAppInfo(pkg) }
        ) else listOf(
            "Remove" to {
                if (where == "home") homeKeys.remove(item.key) else dockKeys.remove(item.key)
                save()
            },
            "App info" to { openAppInfo(pkg) }
        )
        showSheet(item.label, item.icon, actions)
    }

    private fun openAppInfo(pkg: String) {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
        } catch (e: Exception) {
        }
    }

    private fun showSheet(heading: String, icon: Bitmap, actions: List<Pair<String, () -> Unit>>) {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(16), dp(8), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xF2202024.toInt())
            }
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            addView(ImageView(this@MainActivity).apply { setImageBitmap(icon) }, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(TextView(this@MainActivity).apply {
                text = heading
                textSize = 18f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), 0, 0, 0)
            })
        }
        card.addView(head)
        for ((label, action) in actions) {
            card.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(Color.WHITE)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                setOnClickListener {
                    d.dismiss()
                    action()
                }
            }, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(12), 0, dp(12), dp(24))
            addView(card, MATCH, WRAP)
        }
        d.setContentView(wrap)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(MATCH, WRAP)
            setDimAmount(0.4f)
            setWindowAnimations(android.R.style.Animation_InputMethod)
        }
        d.show()
    }

    private fun addTo(list: MutableList<String>, key: String, max: Int, name: String) {
        if (key in list) {
            Toast.makeText(this, "Already in $name", Toast.LENGTH_SHORT).show()
            return
        }
        if (list.size >= max) {
            Toast.makeText(this, "$name is full", Toast.LENGTH_SHORT).show()
            return
        }
        list.add(key)
        save()
        Toast.makeText(this, "Added to $name", Toast.LENGTH_SHORT).show()
    }

    private fun launch(view: View, item: AppItem) {
        if (pendingReturn) return
        try {
            val s = getSharedPreferences("settings", MODE_PRIVATE)
            val ms = s.getInt("anim_ms", 497).toLong()
            val custom = s.getBoolean("custom_anim", true)

            val loc = IntArray(2)
            val rl = IntArray(2)
            view.getLocationInWindow(loc)
            root.getLocationInWindow(rl)
            val l = (loc[0] - rl[0]).toFloat()
            val t = (loc[1] - rl[1]).toFloat()
            pivX = l + view.width / 2f
            pivY = t + view.height / 2f
            stage.pivotX = pivX
            stage.pivotY = pivY
            pendingReturn = true

            if (custom) {
                overlay.prepare(l, t, l + view.width.toFloat(), t + view.height.toFloat(), avgColor(item.icon), item.icon)
                overlay.t = 0f
                overlay.visibility = View.VISIBLE
                animateLaunch(1f, ms) { startApp(item, true, null) }
            } else {
                startApp(item, false, view)
                animateLaunch(1f, ms)
            }
        } catch (e: Exception) {
            resetLaunch()
        }
    }

    private fun startApp(item: AppItem, custom: Boolean, src: View?) {
        try {
            val opts = if (custom || src == null)
                ActivityOptions.makeCustomAnimation(this, 0, 0)
            else
                ActivityOptions.makeScaleUpAnimation(src, 0, 0, src.width, src.height)
            startActivity(item.intent, opts.toBundle())
            stage.postDelayed({
                if (pendingReturn && stage.hasWindowFocus()) resetLaunch()
            }, 4000)
        } catch (e: Exception) {
            resetLaunch()
        }
    }

    /** Wapas aane par stage fade-in ke saath normal hota hai (close_anim on ho to). */
    private fun resetLaunch() {
        pendingReturn = false
        launchAnim?.cancel()
        overlay.t = 0f
        overlay.visibility = View.GONE
        stage.setLayerType(View.LAYER_TYPE_NONE, null)
        val s = getSharedPreferences("settings", MODE_PRIVATE)
        val closeMs = s.getInt("close_anim_ms", 320).toLong()
        if (s.getBoolean("close_anim", true)) {
            applyDepth(0.6f)
            stage.alpha = 0f
            stage.animate().cancel()
            stage.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(closeMs)
                .setInterpolator(DecelerateInterpolator())
                .start()
            depth = 0f
        } else {
            applyDepth(0f)
        }
    }

    private fun animateLaunch(to: Float, duration: Long, onEnd: (() -> Unit)? = null) {
        launchAnim?.cancel()
        stage.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val a = ValueAnimator.ofFloat(depth, to)
        a.duration = duration
        a.interpolator = openInterp
        a.addUpdateListener {
            val v = it.animatedValue as Float
            applyDepth(v)
            overlay.t = v
        }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (!cancelled) {
                    stage.setLayerType(View.LAYER_TYPE_NONE, null)
                    onEnd?.invoke()
                }
            }
        })
        launchAnim = a
        a.start()
    }

    private fun avgColor(b: Bitmap): Int =
        Bitmap.createScaledBitmap(b, 1, 1, true).getPixel(0, 0) or 0xFF000000.toInt()

            override fun onStop() {
        super.onStop()
        if (pendingReturn) returnedFromApp = true
    }
        override fun onResume() {
        super.onResume()
        applyPrefs()
        val s = getSharedPreferences("settings", MODE_PRIVATE)
        if (s.getBoolean("close_anim", true) && (pendingReturn || returnedFromApp)) {
            returnedFromApp = false
            resetLaunch()
        } else if (pendingReturn) {
            resetLaunch()
        }
    }

    private fun applyDepth(d: Float) {
        depth = d
        val s = 1f + 0.12f * d
        stage.scaleX = s
        stage.scaleY = s
        stage.alpha = (1f - 0.5f * d).coerceIn(0f, 1f)
        if (Build.VERSION.SDK_INT >= 31 && iconBlurOn) {
            val step = (d.coerceIn(0f, 1f) * 8f + 0.5f).toInt()
            if (step != lastIconBlur) {
                lastIconBlur = step
                setIconBlur(step)
            }
        }
    }

    @TargetApi(31)
    private fun setIconBlur(step: Int) {
        val fx = if (step == 0) null else {
            val r = iconBlurMax.toFloat() * step / 8f
            RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
        }
        homeGrid.setRenderEffect(fx)
        dock.setRenderEffect(fx)
        drawerView.list.setRenderEffect(fx)
    }

    private fun dist(): Float = maxOf(1f, root.height * 0.5f)

    /** Home ka fade/scale, drawer progress ke saath. */
    private fun applyHome(p: Float) {
        home.alpha = 1f - p
        val s = 1f - 0.08f * p
        home.scaleX = s
        home.scaleY = s
        val hv = if (p > 0.999f) View.INVISIBLE else View.VISIBLE
        if (home.visibility != hv) home.visibility = hv
        if (p < 0.001f && drawerView.searching) setSearchMode(false)
    }

    private fun setLayers(on: Boolean) {
        val t = if (on) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE
        home.setLayerType(t, null)
        drawerView.layer.setLayerType(t, null)
    }

    // ---------- GestureRoot.Host ----------

    override fun canStartDrag(dy: Float): Boolean =
        if (progress > 0.5f) dy > 0 && !drawerView.list.canScrollVertically(-1) else dy < 0

    override fun onDragStart() {
        drawerView.cancelAnim()
        drawerView.setDrawerGesture(true)
        dragBase = progress
        setLayers(true)
    }

    override fun onDrag(dy: Float) {
        drawerView.setProgress((dragBase - dy / dist()).coerceIn(0f, 1f))
    }

    override fun onDragEnd(vy: Float) {
        val v = -vy / dist()
        val open = when {
            v > 0.6f -> true
            v < -0.6f -> false
            else -> progress > 0.5f
        }
        drawerView.setDrawerGesture(false)
        animateProgress(if (open) 1f else 0f, v)
    }

    override fun canStartPageSwipe(dx: Float): Boolean = false
    override fun onPageDrag(dx: Float) {}
    override fun onPageDragEnd(vx: Float) {}

    override fun isBusy(): Boolean = pendingReturn || drawerView.isAnimating()

    override fun canLongPress(): Boolean = false
    override fun onLongPress(rawX: Float, rawY: Float) {}

    /** Home par neeche swipe: drawer khulega aur search open hoga. */
    override fun onSearchSwipe() {
        if (pendingReturn) return
        animateProgress(1f, 0f)
        if (!drawerView.searching) setSearchMode(true)
    }

    private fun animateProgress(target: Float, velocity: Float) {
        setLayers(true)
        drawerView.animateTo(target, velocity) { setLayers(false) }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (pendingReturn) {
            resetLaunch()
        } else if (drawerView.searching) {
            setSearchMode(false)
        } else if (progress > 0.5f) {
            animateProgress(0f, 0f)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (pendingReturn && launchAnim?.isRunning == true) resetLaunch()
        if (progress > 0.01f) animateProgress(0f, 0f)
    }

    override fun onDestroy() {
        super.onDestroy()
        bg.shutdownNow()
    }
}
