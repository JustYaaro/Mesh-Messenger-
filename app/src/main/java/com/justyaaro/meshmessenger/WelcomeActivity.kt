package com.justyaaro.meshmessenger

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URLEncoder
import kotlin.math.min
import kotlin.math.sin

/**
 * Onboarding (Phase 4): a 30-second animated how-it-works flow.
 *
 * First launch: welcome → how messages hop → permissions explained →
 * invite friends (share the APK by Bluetooth; the Mesh ID itself is
 * created in profile setup, so no ID is generated here — killing the
 * app mid-flow must not skip setup) → profile setup, exactly as
 * before. Existing users never see it unless they reopen it from
 * Settings ("How Mesh Messenger works", [EXTRA_REOPEN]), where the
 * invite page also shows their real QR code and the final button is
 * simply Done.
 */
class WelcomeActivity : SecureActivity() {

    private var page = 0
    private var reopen = false
    private lateinit var pageHost: FrameLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var primaryButton: Button
    private lateinit var skipButton: TextView
    private val pages = mutableListOf<View>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reopen = intent.getBooleanExtra(EXTRA_REOPEN, false)
        Glass.applyAurora(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(30), dp(20), dp(30), dp(28))
        }

        skipButton = TextView(this).apply {
            text = getString(R.string.onboarding_skip)
            textSize = 16f
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(64)
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.onboarding_skip)
            setTextColor(
                ContextCompat.getColor(this@WelcomeActivity, R.color.ios_blue)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.END }
            Glass.pressable(this, 0.94f)
            setOnClickListener { finishFlow() }
        }
        root.addView(skipButton)

        pageHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(pageHost)

        pages.add(pageWelcome())
        pages.add(pageHowItWorks())
        pages.add(pagePermissions())
        pages.add(pageInvite())
        for (view in pages) {
            view.visibility = View.GONE
            pageHost.addView(view)
        }

        dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(14))
        }
        root.addView(dotsRow)

        primaryButton = Button(this).apply {
            setAllCaps(false)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_primary_button)
            stateListAnimator = null
            elevation = dp(10).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            )
            Glass.pressable(this, 0.97f)
            setOnClickListener {
                Haptics.perform(this, Haptics.Kind.TAB)
                if (page < pages.lastIndex) showPage(page + 1) else finishFlow()
            }
        }
        root.addView(primaryButton)

        setContentView(root)
        showPage(0)
    }

    private fun showPage(index: Int) {
        val previous = page
        page = index
        pages.forEachIndexed { i, view ->
            view.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        // Spring in from the direction of travel.
        Glass.entrance(
            pages[index],
            fromX = if (index >= previous) dp(36).toFloat() else -dp(36).toFloat()
        )
        primaryButton.text = getString(
            when {
                index < pages.lastIndex -> R.string.onboarding_next
                reopen -> R.string.onboarding_done
                else -> R.string.get_started
            }
        )
        skipButton.visibility =
            if (index == pages.lastIndex) View.INVISIBLE else View.VISIBLE
        refreshDots()
    }

    private fun refreshDots() {
        dotsRow.removeAllViews()
        dotsRow.contentDescription =
            getString(R.string.onboarding_page_of, page + 1, pages.size)
        for (i in pages.indices) {
            val dot = View(this).apply {
                val selected = i == page
                layoutParams = LinearLayout.LayoutParams(
                    dp(if (selected) 22 else 8), dp(8)
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(4).toFloat()
                    setColor(
                        if (selected) {
                            ContextCompat.getColor(
                                this@WelcomeActivity, R.color.ios_blue
                            )
                        } else {
                            ContextCompat.getColor(
                                this@WelcomeActivity, R.color.ios_tertiary_label
                            )
                        }
                    )
                }
            }
            dotsRow.addView(dot)
        }
    }

    private fun finishFlow() {
        if (reopen) {
            finish()
        } else {
            startActivity(
                Intent(this, ProfileActivity::class.java)
                    .putExtra(ProfileActivity.EXTRA_SETUP, true)
            )
        }
    }

    // ------------------------------------------------------------ pages

    private fun scrollPage(content: LinearLayout): ScrollView =
        ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }

    private fun pageColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun title(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 28f
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        letterSpacing = -0.01f
        setTextColor(ContextCompat.getColor(this@WelcomeActivity, R.color.ios_label))
        setPadding(0, dp(18), 0, dp(8))
    }

    private fun body(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.3f)
        setTextColor(
            ContextCompat.getColor(this@WelcomeActivity, R.color.ios_secondary_label)
        )
        setPadding(0, 0, 0, dp(10))
    }

    private fun featureCard(
        iconRes: Int, tileRes: Int, titleRes: Int, descRes: Int
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_group_card)
            elevation = dp(5).toFloat()
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        card.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setBackgroundResource(tileRes)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setImageResource(iconRes)
            contentDescription = null
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(16) }
        }
        texts.addView(TextView(this).apply {
            text = getString(titleRes)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(this@WelcomeActivity, R.color.ios_label)
            )
        })
        texts.addView(TextView(this).apply {
            text = getString(descRes)
            textSize = 15f
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(2), 0, 0)
            setTextColor(
                ContextCompat.getColor(
                    this@WelcomeActivity, R.color.ios_secondary_label
                )
            )
        })
        card.addView(texts)
        return card
    }

    private fun pageWelcome(): View {
        val column = pageColumn()
        column.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(106))
            setBackgroundResource(R.drawable.bg_logo_squircle)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setImageResource(R.drawable.ic_launcher_foreground)
            elevation = dp(16).toFloat()
            contentDescription = getString(R.string.app_name)
        })
        column.addView(title(getString(R.string.app_name)))
        column.addView(body(getString(R.string.welcome_tagline)))
        column.addView(
            featureCard(
                R.drawable.ic_wifi_off, R.drawable.bg_feature_tile_blue,
                R.string.welcome_feature1_title, R.string.welcome_feature1_desc
            )
        )
        column.addView(
            featureCard(
                R.drawable.ic_id_card, R.drawable.bg_feature_tile_green,
                R.string.welcome_feature2_title, R.string.welcome_feature2_desc
            )
        )
        column.addView(
            featureCard(
                R.drawable.ic_shield, R.drawable.bg_feature_tile_purple,
                R.string.welcome_feature3_title, R.string.welcome_feature3_desc
            )
        )
        column.addView(TextView(this).apply {
            text = getString(R.string.welcome_honest)
            textSize = 13f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(20), 0, 0)
            setTextColor(
                ContextCompat.getColor(
                    this@WelcomeActivity, R.color.ios_secondary_label
                )
            )
        })
        return scrollPage(column)
    }

    private fun pageHowItWorks(): View {
        val column = pageColumn()
        column.addView(MeshDiagramView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(250)
            )
            youLabel = getString(R.string.onboarding_how_you)
            friendLabel = getString(R.string.onboarding_how_friend)
            contentDescription = getString(R.string.onboarding_how_desc)
        })
        column.addView(title(getString(R.string.onboarding_how_title)))
        column.addView(body(getString(R.string.onboarding_how_desc)))
        return scrollPage(column)
    }

    private fun pagePermissions(): View {
        val column = pageColumn()
        column.addView(title(getString(R.string.onboarding_permissions_title)))
        column.addView(body(getString(R.string.onboarding_permissions_desc)))
        column.addView(
            featureCard(
                R.drawable.ic_mesh_nodes, R.drawable.bg_feature_tile_blue,
                R.string.onboarding_perm_bluetooth,
                R.string.onboarding_perm_bluetooth_desc
            )
        )
        column.addView(
            featureCard(
                R.drawable.ic_tab_chats, R.drawable.bg_feature_tile_green,
                R.string.onboarding_perm_notifications,
                R.string.onboarding_perm_notifications_desc
            )
        )
        column.addView(
            featureCard(
                R.drawable.ic_shield, R.drawable.bg_feature_tile_orange,
                R.string.onboarding_perm_optional,
                R.string.onboarding_perm_optional_desc
            )
        )
        column.addView(
            featureCard(
                R.drawable.ic_wifi_off, R.drawable.bg_feature_tile_purple,
                R.string.onboarding_perm_no_internet,
                R.string.onboarding_perm_no_internet_desc
            )
        )
        return scrollPage(column)
    }

    private fun pageInvite(): View {
        val column = pageColumn()
        column.addView(title(getString(R.string.onboarding_invite_title)))
        column.addView(body(getString(R.string.onboarding_invite_desc)))

        if (Identity.hasId(this)) {
            // Reopened from Settings: show the real QR (same payload
            // as the My QR screen) so friends can add you on the spot.
            val myId = Identity.myId(this)
            val content = "mesh://add/$myId" +
                "?name=" + URLEncoder.encode(Identity.myName(this), "UTF-8") +
                "&key=" + URLEncoder.encode(Crypto.myPublicKeyB64(this), "UTF-8")
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_id_card)
                elevation = dp(8).toFloat()
                setPadding(dp(18), dp(18), dp(18), dp(18))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            card.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
                setImageBitmap(encodeQr(content, dp(200)))
                setBackgroundColor(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                contentDescription = getString(R.string.onboarding_qr_desc)
            })
            card.addView(TextView(this).apply {
                text = getString(R.string.onboarding_your_id) + "  " +
                    Identity.format(myId)
                textSize = 16f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
                setTextColor(
                    ContextCompat.getColor(
                        this@WelcomeActivity, R.color.ios_label
                    )
                )
            })
            column.addView(card)
            column.addView(body(getString(R.string.onboarding_qr_desc)))
        } else {
            column.addView(body(getString(R.string.onboarding_id_later)))
        }

        column.addView(Button(this).apply {
            text = getString(R.string.invite_share_apk)
            setAllCaps(false)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(this@WelcomeActivity, R.color.ios_blue)
            )
            setBackgroundResource(R.drawable.bg_glass_button)
            stateListAnimator = null
            elevation = dp(5).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(16) }
            Glass.pressable(this, 0.97f)
            setOnClickListener { InviteShare.shareApk(this@WelcomeActivity) }
        })
        if (Identity.hasId(this)) {
            column.addView(Button(this).apply {
                text = getString(R.string.share_my_id)
                setAllCaps(false)
                textSize = 17f
                setTextColor(
                    ContextCompat.getColor(
                        this@WelcomeActivity, R.color.ios_blue
                    )
                )
                setBackgroundResource(R.drawable.bg_glass_button)
                stateListAnimator = null
                elevation = dp(5).toFloat()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
                ).apply { topMargin = dp(10) }
                Glass.pressable(this, 0.97f)
                setOnClickListener { InviteShare.shareMyId(this@WelcomeActivity) }
            })
        }
        column.addView(body(getString(R.string.invite_desc)))
        return scrollPage(column)
    }

    private fun encodeQr(content: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_REOPEN = "reopen"
    }
}

/**
 * Animated mesh diagram for onboarding: a packet dot hops
 * You → phone → phone → Friend along a gentle arc, rings pulse at
 * each relay, then it loops. Static under reduced motion (dot rests
 * mid-journey, links still drawn).
 */
class MeshDiagramView(context: Context) : View(context) {

    var youLabel: String = "You"
    var friendLabel: String = "Friend"

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dark = Glass.isDark(context)
    private val density = resources.displayMetrics.density

    // Node positions as fractions of width/height: you, two relays, friend.
    private val nodeFractions = listOf(
        0.14f to 0.62f, 0.40f to 0.30f, 0.64f to 0.66f, 0.88f to 0.34f
    )
    private val nodeColors = listOf(
        0xFF007AFF.toInt(), 0xFFAF52DE.toInt(),
        0xFF00B8C9.toInt(), 0xFF34C759.toInt()
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val nodes = nodeFractions.map { (fx, fy) -> Pair(fx * w, fy * h) }
        val animate = isShown && !Glass.reducedMotion(context)
        val cycleMs = 3600L
        val t = if (animate) {
            (System.currentTimeMillis() % cycleMs) / cycleMs.toFloat()
        } else {
            0.5f
        }
        // Journey occupies the first 85% of the cycle, then rests.
        val journey = (t / 0.85f).coerceIn(0f, 1f)
        val segment = journey * (nodes.size - 1)
        val segmentIndex = min(segment.toInt(), nodes.size - 2)
        val segmentT = segment - segmentIndex

        // Links.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * density
        paint.color = if (dark) 0x59FFFFFF else 0x4D007AFF
        for (i in 0 until nodes.size - 1) {
            canvas.drawLine(
                nodes[i].first, nodes[i].second,
                nodes[i + 1].first, nodes[i + 1].second, paint
            )
        }
        paint.style = Paint.Style.FILL

        // Relay pulse rings when the dot lands on a node.
        if (animate) {
            for (i in nodes.indices) {
                val landAt = i.toFloat() / (nodes.size - 1)
                val since = journey - landAt
                if (since in 0f..0.18f) {
                    val ringT = since / 0.18f
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f * density
                    paint.color = Color.argb(
                        ((1f - ringT) * 160).toInt(), 10, 132, 255
                    )
                    canvas.drawCircle(
                        nodes[i].first, nodes[i].second,
                        (22f + 30f * ringT) * density, paint
                    )
                    paint.style = Paint.Style.FILL
                }
            }
        }

        // Nodes as glass orbs.
        nodes.forEachIndexed { index, (x, y) ->
            val orbRadius = (if (index == 0 || index == nodes.lastIndex) {
                24f
            } else {
                19f
            }) * density
            paint.shader = RadialGradient(
                x - orbRadius * 0.35f, y - orbRadius * 0.4f,
                orbRadius * 1.5f,
                lighten(nodeColors[index]), nodeColors[index],
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(x, y, orbRadius, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.4f * density
            paint.color = 0xB3FFFFFF.toInt()
            canvas.drawCircle(x, y, orbRadius, paint)
            paint.style = Paint.Style.FILL
            // Mesh glyph dot trio inside end nodes.
            paint.color = Color.WHITE
            canvas.drawCircle(x, y, 3.5f * density, paint)
        }

        // Labels under the two ends.
        paint.color = if (dark) Color.WHITE else 0xFF101014.toInt()
        paint.textSize = 14f * density
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        canvas.drawText(
            youLabel, nodes.first().first,
            nodes.first().second + 44f * density, paint
        )
        canvas.drawText(
            friendLabel, nodes.last().first,
            nodes.last().second + 44f * density, paint
        )
        paint.isFakeBoldText = false

        // Traveling packet dot with a soft glow, arcing between nodes.
        val from = nodes[segmentIndex]
        val to = nodes[segmentIndex + 1]
        val dotX = from.first + (to.first - from.first) * segmentT
        val arc = sin(segmentT * Math.PI).toFloat() * 26f * density
        val dotY = from.second + (to.second - from.second) * segmentT - arc
        paint.color = 0x400A84FF
        canvas.drawCircle(dotX, dotY, 13f * density, paint)
        paint.color = 0xFF0A84FF.toInt()
        canvas.drawCircle(dotX, dotY, 6f * density, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(
            dotX - 2f * density, dotY - 2f * density, 2f * density, paint
        )

        if (animate) postInvalidateDelayed(33L) // ~30fps is plenty
    }

    private fun lighten(color: Int): Int = Color.argb(
        255,
        (Color.red(color) + (255 - Color.red(color)) * 0.45f).toInt(),
        (Color.green(color) + (255 - Color.green(color)) * 0.45f).toInt(),
        (Color.blue(color) + (255 - Color.blue(color)) * 0.45f).toInt()
    )
}
