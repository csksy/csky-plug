package com.laddu100.animeinweb

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import com.lagradost.cloudstream3.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AnimeInWebSettings {

    private const val BG = 0xFF070709.toInt()
    private const val SURFACE = 0xFF1A1A1E.toInt()
    private const val SURFACE_2 = 0xFF2A2A2E.toInt()
    private const val BORDER = 0x1AFFFFFF.toInt()
    private const val BORDER_HI = 0x2EFFFFFF.toInt()
    private const val TEXT = 0xFFFFFFFF.toInt()
    private const val SUBTEXT = 0xFF98989F.toInt()
    private const val ACCENT = 0xFF0A84FF.toInt()
    private const val ACCENT_HI = 0xFF409CFF.toInt()
    private const val ACCENT_DEEP = 0xFF0060DF.toInt()
    private const val GREEN = 0xFF34C759.toInt()

    private const val PREFS = "animeinweb_settings"
    private const val KEY_PARALLEL = "parallel_episodes"
    private const val KEY_CACHE = "response_cache"
    private const val KEY_QUALITY = "best_quality_first"
    private const val KEY_ALL_SERVERS = "show_all_servers"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        AnimeInWebAuth.init(context)
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun parallelEpisodes(): Boolean = prefs()?.getBoolean(KEY_PARALLEL, true) ?: true
    fun cacheEnabled(): Boolean = prefs()?.getBoolean(KEY_CACHE, true) ?: true
    fun bestQualityFirst(): Boolean = prefs()?.getBoolean(KEY_QUALITY, true) ?: true
    fun showAllServers(): Boolean = prefs()?.getBoolean(KEY_ALL_SERVERS, true) ?: true

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    private fun shape(
        color: Int, radiusDp: Int, ctx: Context,
        strokeDp: Int = 0, strokeColor: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(ctx, strokeDp), strokeColor)
    }

    private fun themedSwitch(ctx: Context): SwitchCompat = SwitchCompat(ctx).apply {
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(GREEN, 0xFF3A3A3C.toInt())
        )
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFD1D1D6.toInt())
        )
    }

    private fun stagger(v: View, i: Int, base: Long = 60L) {
        v.alpha = 0f
        v.translationY = 30f
        v.animate().alpha(1f).translationY(0f)
            .setStartDelay(base * i).setDuration(400)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun slideIn(v: View, i: Int, base: Long = 90L) {
        v.animate().alpha(1f).translationX(0f)
            .setStartDelay(base + 80L * i).setDuration(430)
            .setInterpolator(OvershootInterpolator(0.9f)).start()
    }

    class LogoMark(context: Context) : View(context) {
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - width * 0.05f
            ring.color = 0x59FFFFFF.toInt()
            ring.strokeWidth = r * 0.15f
            canvas.drawCircle(cx, cy, r, ring)
            fill.shader = LinearGradient(
                cx - r, cy - r, cx + r, cy + r,
                ACCENT_HI, ACCENT_DEEP, Shader.TileMode.CLAMP
            )
            val s = r * 0.6f
            val tri = Path()
            tri.moveTo(cx - s * 0.55f, cy - s)
            tri.lineTo(cx - s * 0.55f, cy + s)
            tri.lineTo(cx + s * 0.85f, cy)
            tri.close()
            canvas.drawPath(tri, fill)
        }
    }

    private fun statusPill(ctx: Context, label: String, withDot: Boolean): LinearLayout {
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 20, ctx, 1, BORDER_HI)
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(ctx, 8) }
        }
        if (withDot) {
            pill.addView(View(ctx).apply { background = shape(GREEN, 4, ctx) },
                LinearLayout.LayoutParams(dp(ctx, 7), dp(ctx, 7)).apply {
                    rightMargin = dp(ctx, 7)
                })
        }
        pill.addView(TextView(ctx).apply {
            text = label; setTextColor(TEXT); textSize = 9.5f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.14f
        })
        return pill
    }

    private fun sectionHeader(ctx: Context, title: String): LinearLayout {
        val h = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        h.addView(View(ctx).apply { background = shape(0x66FFFFFF.toInt(), 2, ctx) },
            LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 3)).apply {
                rightMargin = dp(ctx, 10)
            })
        h.addView(TextView(ctx).apply {
            text = title; setTextColor(SUBTEXT); textSize = 11f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.18f
        })
        h.addView(View(ctx).apply { background = shape(BORDER, 1, ctx) },
            LinearLayout.LayoutParams(0, dp(ctx, 1), 1f).apply { leftMargin = dp(ctx, 12) })
        return h
    }

    private fun homeRow(
        ctx: Context,
        title: String,
        sub: String,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 18, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 18), dp(ctx, 16), dp(ctx, 18))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val bar = View(ctx).apply {
            background = shape(ACCENT, 2, ctx)
            scaleY = 0.55f
        }
        row.addView(bar, LinearLayout.LayoutParams(dp(ctx, 4), dp(ctx, 42)).apply {
            rightMargin = dp(ctx, 15)
        })
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = title; setTextColor(TEXT); textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(ctx).apply {
            text = sub; setTextColor(SUBTEXT); textSize = 11.5f
            setPadding(0, dp(ctx, 3), 0, 0)
        })
        row.addView(col)
        row.addView(TextView(ctx).apply {
            text = "›"; setTextColor(SUBTEXT); textSize = 24f
            setPadding(dp(ctx, 10), 0, 0, 0)
        })
        row.setOnClickListener { onClick() }
        return row
    }

    private fun labelBlock(ctx: Context, title: String, subtitle: String?): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 6))
            addView(TextView(ctx).apply {
                text = title; setTextColor(TEXT); textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.06f
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(ctx).apply {
                    text = subtitle; setTextColor(SUBTEXT); textSize = 11f
                    setPadding(0, dp(ctx, 3), 0, 0)
                })
            }
        }

    private fun toggleRow(
        ctx: Context,
        label: String,
        desc: String?,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): Pair<LinearLayout, SwitchCompat> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(SURFACE, 16, ctx, 1, BORDER)
            setPadding(dp(ctx, 16), dp(ctx, 15), dp(ctx, 16), dp(ctx, 15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 8) }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = label; setTextColor(TEXT); textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        if (!desc.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = desc; setTextColor(SUBTEXT); textSize = 11f
                setPadding(0, dp(ctx, 3), 0, 0)
            })
        }
        row.addView(col)
        val sw = themedSwitch(ctx)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> onChange(v) }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        return row to sw
    }

    private fun inputField(ctx: Context, hint: String, password: Boolean = false): EditText =
        EditText(ctx).apply {
            this.hint = hint
            setTextColor(TEXT)
            setHintTextColor(SUBTEXT)
            textSize = 14f
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            background = shape(SURFACE, 12, ctx, 1, BORDER)
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
        }

    private fun actionButton(
        ctx: Context,
        label: String,
        filled: Boolean = true,
        onClick: () -> Unit
    ): Button = Button(ctx).apply {
        text = label; textSize = 13f; letterSpacing = 0.16f
        isAllCaps = false
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (filled) Color.WHITE else TEXT)
        background = if (filled) {
            GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(ACCENT_HI, ACCENT_DEEP)
                cornerRadius = dp(ctx, 14).toFloat()
            }
        } else {
            shape(SURFACE_2, 14, ctx, 1, BORDER_HI)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 50)
        ).apply { topMargin = dp(ctx, 6) }
        setOnClickListener { onClick() }
    }

    private fun subWindow(
        ctx: Context,
        title: String,
        body: (LinearLayout) -> Unit
    ) {
        val dlg = Dialog(ctx).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(BG, 0, ctx)
            setPadding(dp(ctx, 20), dp(ctx, 40), dp(ctx, 20), dp(ctx, 20))
        }
        val header = TextView(ctx).apply {
            text = title; setTextColor(TEXT); textSize = 26f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.08f
        }
        root.addView(header)
        val sub = TextView(ctx).apply {
            text = "CSKY REPO · ANIMEINWEB"
            setTextColor(SUBTEXT); textSize = 10f
            letterSpacing = 0.22f
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 20))
        }
        root.addView(sub)

        val scroll = ScrollView(ctx)
        val bodyRoot = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(bodyRoot)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        body(bodyRoot)

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG); background = shape(TEXT, 14, ctx)
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 16) }
            setOnClickListener { dlg.dismiss() }
        }
        root.addView(close)

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))
        dlg.setOnShowListener {
            listOf(header, sub, close).forEachIndexed { i, v -> stagger(v, i, 40L) }
            for (i in 0 until bodyRoot.childCount) {
                stagger(bodyRoot.getChildAt(i), i + 1, 45L)
            }
        }
        dlg.show()
    }

    private fun restartApp(ctx: Context) {
        try {
            val pm = ctx.packageManager
            val intent = pm.getLaunchIntentForPackage(ctx.packageName)
            if (intent != null) {
                val componentName = intent.component
                val restartIntent = Intent.makeRestartActivityTask(componentName)
                ctx.startActivity(restartIntent)
                Runtime.getRuntime().exit(0)
            }
        } catch (_: Exception) {
        }
    }

    private fun confirmRestart(ctx: Context, message: String) {
        AlertDialog.Builder(ctx)
            .setTitle("Restart Required")
            .setMessage(message)
            .setPositiveButton("Restart") { _, _ -> restartApp(ctx) }
            .setNegativeButton("Later") { _, _ ->
                try {
                    MainActivity.reloadHomeEvent.invoke(true)
                } catch (_: Throwable) {
                }
            }
            .show()
    }

    fun show(context: Context) {
        var ctx = context
        var p: Context? = context
        while (p is android.content.ContextWrapper) {
            if (p is android.app.Activity) {
                ctx = p
                break
            }
            p = p.baseContext
        }

        val dlg = Dialog(ctx).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(BG, 0, ctx)
            setPadding(dp(ctx, 22), dp(ctx, 36), dp(ctx, 22), dp(ctx, 22))
        }

        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.TL_BR
                colors = intArrayOf(0xFF26262B.toInt(), 0xFF141418.toInt())
                cornerRadius = dp(ctx, 26).toFloat()
                setStroke(dp(ctx, 1), 0x33FFFFFF.toInt())
            }
            setPadding(dp(ctx, 20), dp(ctx, 22), dp(ctx, 20), dp(ctx, 18))
        }
        val heroTop = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroTop.addView(LogoMark(ctx), LinearLayout.LayoutParams(
            dp(ctx, 50), dp(ctx, 50)
        ).apply { rightMargin = dp(ctx, 16) })
        val heroCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        heroCol.addView(TextView(ctx).apply {
            text = "AnimeInWeb"; setTextColor(TEXT); textSize = 27f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.01f
        })
        heroCol.addView(TextView(ctx).apply {
            text = "CSKY REPOSITORY"; setTextColor(SUBTEXT); textSize = 9.5f
            letterSpacing = 0.24f; setPadding(0, dp(ctx, 5), 0, 0)
        })
        heroTop.addView(heroCol, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        hero.addView(heroTop)

        val pills = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(ctx, 16), 0, 0)
        }
        val loggedIn = AnimeInWebAuth.isLoggedIn()
        pills.addView(
            statusPill(
                ctx,
                if (loggedIn) "LOGGED IN" else "NOT LOGGED IN",
                withDot = loggedIn
            )
        )
        pills.addView(statusPill(ctx, "SUB INDO", withDot = false))
        hero.addView(pills)
        root.addView(hero)

        val section = sectionHeader(ctx, "OPTIONS")
        root.addView(section, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(ctx, 22); bottomMargin = dp(ctx, 6) })

        val accountRow = homeRow(ctx, "Account", "Google or username login") { openAccount(ctx) }
        root.addView(accountRow)

        val perfRow = homeRow(ctx, "Performance", "Loading speed and cache") { openPerformance(ctx) }
        root.addView(perfRow)

        val playRow = homeRow(ctx, "Playback", "Quality and server order") { openPlayback(ctx) }
        root.addView(playRow)

        val aboutRow = homeRow(ctx, "About", "Plugin and site info") { openAbout(ctx) }
        root.addView(aboutRow)

        root.addView(View(ctx), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val close = Button(ctx).apply {
            text = "CLOSE"; textSize = 13f; letterSpacing = 0.18f
            setTextColor(BG)
            background = GradientDrawable().apply {
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
                colors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFD9D9DE.toInt())
                cornerRadius = dp(ctx, 14).toFloat()
            }
            isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52)
            ).apply { topMargin = dp(ctx, 24) }
            setOnClickListener { dlg.dismiss() }
        }
        root.addView(close)

        hero.alpha = 0f; hero.translationY = 28f
        hero.scaleX = 0.94f; hero.scaleY = 0.94f
        section.alpha = 0f; section.translationX = 70f
        accountRow.alpha = 0f; accountRow.translationX = 70f
        perfRow.alpha = 0f; perfRow.translationX = 70f
        playRow.alpha = 0f; playRow.translationX = 70f
        aboutRow.alpha = 0f; aboutRow.translationX = 70f
        close.alpha = 0f

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dlg.window?.setBackgroundDrawable(shape(BG, 0, ctx))

        dlg.setOnShowListener {
            hero.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(460).setInterpolator(DecelerateInterpolator()).start()
            slideIn(section, 0)
            slideIn(accountRow, 1)
            slideIn(perfRow, 2)
            slideIn(playRow, 3)
            slideIn(aboutRow, 4)
            close.animate().alpha(1f).setStartDelay(320).setDuration(350)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        dlg.show()
    }

    private fun openAccount(ctx: Context) {
        subWindow(ctx, "ACCOUNT") { body ->
            if (AnimeInWebAuth.isLoggedIn()) {
                body.addView(labelBlock(
                    ctx,
                    "Signed in",
                    AnimeInWebAuth.username()?.let { "Watching as $it" } ?: "Session active"
                ))
                body.addView(actionButton(ctx, "REFRESH SESSION") {
                    CoroutineScope(Dispatchers.Main).launch {
                        try {
                            AnimeInWebAuth.loadProfile()
                            Toast.makeText(ctx, "Session refreshed", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            Toast.makeText(ctx, e.message ?: "Refresh failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
                body.addView(actionButton(ctx, "LOGOUT", filled = false) {
                    CoroutineScope(Dispatchers.Main).launch {
                        AnimeInWebAuth.logout()
                        Toast.makeText(ctx, "Logged out", Toast.LENGTH_SHORT).show()
                        try {
                            MainActivity.reloadHomeEvent.invoke(true)
                        } catch (_: Throwable) {
                        }
                    }
                })
                return@subWindow
            }

            body.addView(labelBlock(
                ctx,
                "Watch with your account",
                "The site now asks every viewer to sign in before streaming."
            ))
            body.addView(actionButton(ctx, "CONTINUE WITH GOOGLE") {
                AnimeInWebLoginWeb.show(ctx) { ok ->
                    if (ok) {
                        CoroutineScope(Dispatchers.Main).launch {
                            AnimeInWebAuth.loadProfile()
                            Toast.makeText(ctx, "Logged in with Google", Toast.LENGTH_SHORT).show()
                            try {
                                MainActivity.reloadHomeEvent.invoke(true)
                            } catch (_: Throwable) {
                            }
                        }
                    } else {
                        Toast.makeText(
                            ctx,
                            "Google login was not completed. Try username login.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            })
            body.addView(actionButton(ctx, "LOGIN WITH USERNAME", filled = false) { openLogin(ctx) })
            body.addView(actionButton(ctx, "CREATE ACCOUNT", filled = false) { openRegister(ctx) })
        }
    }

    private fun openLogin(ctx: Context) {
        subWindow(ctx, "LOGIN") { body ->
            body.addView(labelBlock(ctx, "Username login", "Use your AnimeInWeb username or email"))
            val identifier = inputField(ctx, "Username / email")
            val password = inputField(ctx, "Password", password = true)
            body.addView(identifier)
            body.addView(password)
            body.addView(actionButton(ctx, "LOGIN") {
                val id = identifier.text?.toString()?.trim().orEmpty()
                val pass = password.text?.toString().orEmpty()
                if (id.isEmpty() || pass.isEmpty()) {
                    Toast.makeText(ctx, "Fill in both fields", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        AnimeInWebAuth.login(id, pass)
                        AnimeInWebAuth.loadProfile()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, "Logged in", Toast.LENGTH_SHORT).show()
                            try {
                                MainActivity.reloadHomeEvent.invoke(true)
                            } catch (_: Throwable) {
                            }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, e.message ?: "Login failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            })
        }
    }

    private fun openRegister(ctx: Context) {
        subWindow(ctx, "CREATE ACCOUNT") { body ->
            body.addView(labelBlock(
                ctx,
                "New account",
                "Verify the email before the first login"
            ))
            val email = inputField(ctx, "Email")
            val username = inputField(ctx, "Username")
            val password = inputField(ctx, "Password", password = true)
            body.addView(email)
            body.addView(username)
            body.addView(password)

            body.addView(labelBlock(ctx, "Pick a partner", null))
            var pokemon = "155"
            val chips = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (id in listOf("152", "155", "158")) {
                val chip = TextView(ctx).apply {
                    text = id
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (id == pokemon) Color.WHITE else SUBTEXT)
                    background = if (id == pokemon) {
                        GradientDrawable().apply {
                            orientation = GradientDrawable.Orientation.LEFT_RIGHT
                            colors = intArrayOf(ACCENT_HI, ACCENT_DEEP)
                            cornerRadius = dp(ctx, 12).toFloat()
                        }
                    } else {
                        shape(SURFACE_2, 12, ctx, 1, BORDER_HI)
                    }
                    setPadding(dp(ctx, 20), dp(ctx, 10), dp(ctx, 20), dp(ctx, 10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(ctx, 8) }
                    setOnClickListener {
                        pokemon = id
                        for (i in 0 until chips.childCount) {
                            val view = chips.getChildAt(i) as? TextView ?: continue
                            val selected = view.text.toString() == id
                            view.setTextColor(if (selected) Color.WHITE else SUBTEXT)
                            view.background = if (selected) {
                                GradientDrawable().apply {
                                    orientation = GradientDrawable.Orientation.LEFT_RIGHT
                                    colors = intArrayOf(ACCENT_HI, ACCENT_DEEP)
                                    cornerRadius = dp(ctx, 12).toFloat()
                                }
                            } else {
                                shape(SURFACE_2, 12, ctx, 1, BORDER_HI)
                            }
                        }
                    }
                }
                chips.addView(chip)
            }
            body.addView(chips)

            body.addView(actionButton(ctx, "REGISTER") {
                val mail = email.text?.toString()?.trim().orEmpty()
                val user = username.text?.toString()?.trim().orEmpty()
                val pass = password.text?.toString().orEmpty()
                if (mail.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                    Toast.makeText(ctx, "Fill in every field", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        val message = AnimeInWebAuth.register(mail, user, pass, pokemon)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, e.message ?: "Registration failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            })
        }
    }

    private fun openPerformance(ctx: Context) {
        subWindow(ctx, "PERFORMANCE") { body ->
            body.addView(labelBlock(
                ctx,
                "Loading",
                "These apply the next time the home page or an episode loads"
            ))
            body.addView(toggleRow(
                ctx, "Parallel episode loading",
                "Fetch episode pages in batches instead of one by one",
                parallelEpisodes()
            ) { v -> prefs()?.edit()?.putBoolean(KEY_PARALLEL, v)?.apply() }.first)
            body.addView(toggleRow(
                ctx, "Response cache",
                "Keep catalog answers for a short while so browsing feels instant",
                cacheEnabled()
            ) { v -> prefs()?.edit()?.putBoolean(KEY_CACHE, v)?.apply() }.first)
        }
    }

    private fun openPlayback(ctx: Context) {
        subWindow(ctx, "PLAYBACK") { body ->
            body.addView(labelBlock(
                ctx,
                "Streams",
                "How the episode servers are ordered"
            ))
            body.addView(toggleRow(
                ctx, "Best quality first",
                "Sort direct links from 1080p down to 360p",
                bestQualityFirst()
            ) { v -> prefs()?.edit()?.putBoolean(KEY_QUALITY, v)?.apply() }.first)
            body.addView(toggleRow(
                ctx, "Show all servers",
                "Include the legacy embed servers as well as the direct ones",
                showAllServers()
            ) { v -> prefs()?.edit()?.putBoolean(KEY_ALL_SERVERS, v)?.apply() }.first)
        }
    }

    private fun openAbout(ctx: Context) {
        subWindow(ctx, "ABOUT") { body ->
            body.addView(labelBlock(
                ctx,
                "AnimeInWeb",
                "Anime sub indo with multiple qualities"
            ))
            body.addView(labelBlock(ctx, "Site", "https://animeinweb.com"))
            body.addView(labelBlock(ctx, "Version", "10"))
            body.addView(labelBlock(ctx, "Author", "KSHITIJ8473"))
            body.addView(labelBlock(
                ctx,
                "Login",
                "Google and username login are handled through the site's own auth API"
            ))
        }
    }
}
