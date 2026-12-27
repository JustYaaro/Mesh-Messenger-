package com.justyaaro.meshmessenger

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Camera
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URLEncoder

/**
 * WhatsApp iOS QR screen: one segmented control, "My code | Scan code".
 *
 * My code is a flat card on the grouped background — avatar, name and
 * Mesh ID on top, the QR (Mesh ID + name + public key, so encryption
 * works immediately) below, Share pill underneath. Scan code is the
 * camera with a corner-bracket frame, flash toggle and close; the
 * segmented control stays on top so you can switch back. Camera
 * permission is requested only when the scan pane is opened, and the
 * camera runs only while that pane is visible.
 *
 * QR content: mesh://add/<ID>?name=<urlencoded>&key=<urlencoded base64>
 */
class QrActivity : SecureActivity(), SurfaceHolder.Callback, Camera.PreviewCallback {

    private var camera: Camera? = null
    private var scanning = false
    private var handled = false
    private var torchOn = false
    private var surfaceReady = false
    private var scanVisible = false
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    private lateinit var myPane: View
    private lateinit var scanPane: View
    private lateinit var segmentMy: TextView
    private lateinit var segmentScan: TextView
    private lateinit var segmented: LinearLayout
    private lateinit var closeButton: ImageView
    private lateinit var flashButton: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_grouped_bg)
            )
        }
        myPane = buildMyPane()
        scanPane = buildScanPane()
        root.addView(myPane)
        root.addView(scanPane)
        root.addView(buildTopBar())
        setContentView(root)

        showPane(intent.getBooleanExtra(EXTRA_SCAN, false))
    }

    // ------------------------------------------------------------ top bar

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        closeButton = circleButton(R.drawable.ic_close, R.string.close) { finish() }
        bar.addView(closeButton)

        segmented = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                0, dp(36), 1f
            ).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
            }
        }
        segmentMy = segment(R.string.qr_my_code) { showPane(false) }
        segmentScan = segment(R.string.qr_scan_code) { showPane(true) }
        segmented.addView(segmentMy)
        segmented.addView(segmentScan)
        bar.addView(segmented)

        flashButton = circleButton(R.drawable.ic_flash, R.string.flash_toggle) {
            toggleTorch()
        }
        bar.addView(flashButton)
        return bar
    }

    private fun segment(labelRes: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = getString(labelRes)
            textSize = 14f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
            )
            Glass.pressable(this, 0.97f)
            setOnClickListener {
                Haptics.perform(this, Haptics.Kind.TAB)
                onClick()
            }
        }

    private fun circleButton(
        iconRes: Int, descRes: Int, onClick: () -> Unit
    ): ImageView = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        setPadding(dp(9), dp(9), dp(9), dp(9))
        setImageResource(iconRes)
        contentDescription = getString(descRes)
        isClickable = true
        isFocusable = true
        Glass.pressable(this, 0.94f)
        setOnClickListener { onClick() }
    }

    private fun circleBg(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    /** Restyle the top bar for the grouped page or the camera. */
    private fun styleTopBar() {
        val label = ContextCompat.getColor(this, R.color.ios_label)
        val secondary = ContextCompat.getColor(this, R.color.ios_secondary_label)
        if (scanVisible) {
            segmented.background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(0x66000000)
            }
            segmentMy.background = null
            segmentScan.background = GradientDrawable().apply {
                cornerRadius = dp(7).toFloat()
                setColor(Color.WHITE)
            }
            segmentMy.setTextColor(Color.WHITE)
            segmentMy.setTypeface(null, Typeface.NORMAL)
            segmentScan.setTextColor(Color.BLACK)
            segmentScan.setTypeface(null, Typeface.BOLD)
            closeButton.background = circleBg(0x66000000)
            closeButton.setColorFilter(Color.WHITE)
            flashButton.visibility = View.VISIBLE
            flashButton.background = circleBg(
                if (torchOn) {
                    ContextCompat.getColor(this, R.color.wa_primary)
                } else {
                    0x66000000
                }
            )
            flashButton.setColorFilter(Color.WHITE)
        } else {
            segmented.setBackgroundResource(R.drawable.bg_wa_segmented)
            segmentMy.setBackgroundResource(R.drawable.bg_wa_segment_selected)
            segmentScan.background = null
            segmentMy.setTextColor(label)
            segmentMy.setTypeface(null, Typeface.BOLD)
            segmentScan.setTextColor(secondary)
            segmentScan.setTypeface(null, Typeface.NORMAL)
            closeButton.background = circleBg(
                ContextCompat.getColor(this, R.color.surface_chip)
            )
            closeButton.setColorFilter(label)
            flashButton.visibility = View.INVISIBLE
        }
    }

    private fun showPane(scan: Boolean) {
        scanVisible = scan
        myPane.visibility = if (scan) View.GONE else View.VISIBLE
        scanPane.visibility = if (scan) View.VISIBLE else View.GONE
        styleTopBar()
        if (scan) {
            handled = false
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            } else {
                startCamera()
            }
        } else {
            stopCamera()
        }
    }

    // -------------------------------------------------------------- my QR

    private fun buildMyPane(): View {
        val myId = Identity.myId(this)
        val name = Identity.myName(this)
        val key = Crypto.myPublicKeyB64(this)
        val content = "mesh://add/$myId" +
            "?name=" + URLEncoder.encode(name, "UTF-8") +
            "&key=" + URLEncoder.encode(key, "UTF-8")

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(64), dp(16), dp(28))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_id_card)
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            gravity = Gravity.CENTER
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            Avatar.bind(this, name.ifBlank { "?" }, myId)
        })
        val names = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(14) }
        }
        names.addView(TextView(this).apply {
            text = name.ifBlank { getString(R.string.app_name) }
            textSize = 20f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@QrActivity, R.color.ios_label))
        })
        names.addView(TextView(this).apply {
            text = Identity.format(myId)
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTextColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_secondary_label)
            )
            isClickable = true
            setOnClickListener {
                val clipboard =
                    getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("Mesh Messenger ID", Identity.format(myId))
                )
                Toast.makeText(this@QrActivity, R.string.id_copied, Toast.LENGTH_SHORT)
                    .show()
            }
        })
        header.addView(names)
        card.addView(header)
        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(16)
            }
            setBackgroundResource(R.drawable.bg_hairline)
        })

        val screenDp = (resources.displayMetrics.widthPixels /
            resources.displayMetrics.density).toInt()
        val qrDp = minOf(280, screenDp - 72).coerceAtLeast(180)
        card.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(qrDp), dp(qrDp)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            setImageBitmap(encodeQr(content, dp(qrDp)))
            // Solid white behind the QR itself — scannability first.
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = getString(R.string.my_qr_code)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.my_qr_desc)
            textSize = 13f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            setPadding(dp(4), dp(16), dp(4), 0)
            setTextColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_secondary_label)
            )
        })
        column.addView(card)

        column.addView(Button(this).apply {
            text = getString(R.string.share)
            setAllCaps(false)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_primary_button)
            stateListAnimator = null
            elevation = 0f
            val icon = ContextCompat.getDrawable(this@QrActivity, R.drawable.ic_share)
                ?.mutate()
            icon?.setTint(Color.WHITE)
            icon?.setBounds(0, 0, dp(20), dp(20))
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
            ).apply { topMargin = dp(16) }
            Glass.pressable(this, 0.97f)
            setOnClickListener { InviteShare.shareMyId(this@QrActivity) }
        })

        return ScrollView(this).apply {
            setBackgroundColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_grouped_bg)
            )
            addView(column)
        }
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

    // ------------------------------------------------------------- scanner

    private fun buildScanPane(): View {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val preview = SurfaceView(this)
        preview.holder.addCallback(this)
        frame.addView(
            preview,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        frame.addView(
            ScannerOverlayView(this),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        frame.addView(
            TextView(this).apply {
                text = getString(R.string.scan_hint)
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_glass_dark_chip)
                setPadding(dp(18), dp(10), dp(18), dp(10))
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(36)
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        )
        return frame
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (scanVisible) startCamera()
        } else {
            Toast.makeText(
                this,
                R.string.camera_permission_needed,
                Toast.LENGTH_LONG
            ).show()
            showPane(false)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (scanVisible) startCamera()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Preview keeps running; ZXing reads raw frames as they come.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopCamera()
    }

    override fun onResume() {
        super.onResume()
        if (scanVisible) startCamera()
    }

    override fun onPause() {
        stopCamera()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun startCamera() {
        if (camera != null || !surfaceReady) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val preview = (scanPane as FrameLayout).getChildAt(0) as SurfaceView
            camera = Camera.open()
            camera?.setPreviewDisplay(preview.holder)
            camera?.setDisplayOrientation(90)
            camera?.setPreviewCallback(this)
            camera?.startPreview()
            scanning = true
            if (torchOn) applyTorch()
        } catch (e: Exception) {
            stopCamera()
            Toast.makeText(this, R.string.camera_open_failed, Toast.LENGTH_LONG).show()
            showPane(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopCamera() {
        scanning = false
        try {
            camera?.setPreviewCallback(null)
            camera?.stopPreview()
            camera?.release()
        } catch (e: Exception) {
            // Already released.
        }
        camera = null
    }

    private fun toggleTorch() {
        if (camera == null) {
            Toast.makeText(this, R.string.torch_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        torchOn = !torchOn
        if (!applyTorch()) {
            torchOn = !torchOn
            Toast.makeText(this, R.string.torch_unavailable, Toast.LENGTH_SHORT).show()
        }
        styleTopBar()
    }

    @Suppress("DEPRECATION")
    private fun applyTorch(): Boolean {
        val cam = camera ?: return false
        return try {
            val params = cam.parameters
            val modes = params.supportedFlashModes
            val wanted = if (torchOn) {
                Camera.Parameters.FLASH_MODE_TORCH
            } else {
                Camera.Parameters.FLASH_MODE_OFF
            }
            if (modes != null && wanted !in modes) return false
            params.flashMode = wanted
            cam.parameters = params
            true
        } catch (e: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    override fun onPreviewFrame(data: ByteArray?, camera: Camera?) {
        if (!scanning || handled || data == null || camera == null) return
        try {
            val size = camera.parameters.previewSize
            // Rotate the frame 90 degrees to match the portrait preview.
            val rotated = ByteArray(data.size)
            for (y in 0 until size.height) {
                for (x in 0 until size.width) {
                    rotated[x * size.height + (size.height - y - 1)] =
                        data[y * size.width + x]
                }
            }
            val source = PlanarYUVLuminanceSource(
                rotated, size.height, size.width, 0, 0, size.height, size.width, false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = reader.decodeWithState(bitmap)
            handled = true
            onScanned(result.text)
        } catch (e: Exception) {
            // No QR in this frame; keep scanning.
        } finally {
            reader.reset()
        }
    }

    private fun onScanned(content: String) {
        val uri = try {
            Uri.parse(content)
        } catch (e: Exception) {
            null
        }
        val id = uri?.lastPathSegment?.let { Identity.normalize(it) }
        if (uri == null || uri.scheme != "mesh" || uri.host != "add" || id == null) {
            Toast.makeText(this, R.string.qr_not_mesh, Toast.LENGTH_LONG)
                .show()
            handled = false
            return
        }
        if (id == Identity.myId(this)) {
            Toast.makeText(this, R.string.qr_own, Toast.LENGTH_SHORT).show()
            handled = false
            return
        }
        val name = uri.getQueryParameter("name") ?: ""
        val key = CompactKey.expand(uri.getQueryParameter("key") ?: "") ?: ""
        Store.upsertContact(this, id, name)
        if (key.isNotBlank()) {
            Store.applyProfile(this, id, name, "", key)
            MeshEngine.flushPendingInvites(id)
        }
        // QR add is one-way: we now hold their key and will encrypt
        // at once, but they do not hold ours yet and would drop
        // everything we send. Repeat our profile over the next
        // minute so their phone reliably learns our key.
        MeshEngine.sendProfileRepeated(id)
        Toast.makeText(
            this,
            if (key.isNotBlank()) {
                getString(R.string.added_encrypted)
            } else {
                getString(R.string.contact_added)
            },
            Toast.LENGTH_LONG
        ).show()
        startActivity(
            Intent(this, ChatActivity::class.java)
                .putExtra(ChatActivity.EXTRA_CONTACT_ID, id)
                .putExtra(
                    ChatActivity.EXTRA_CONTACT_NAME,
                    Store.contact(this, id)?.displayName() ?: Identity.format(id)
                )
        )
        finish()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_SCAN = "scan"
        private const val REQ_CAMERA = 41
    }
}

/**
 * Scanner overlay: dims everything outside the scan square and draws
 * the WhatsApp white corner brackets around it.
 */
class ScannerOverlayView(context: Context) : View(context) {

    private val dimPaint = Paint().apply { color = 0x80000000.toInt() }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = resources.displayMetrics.density
        val side = minOf(w, h) * 0.72f
        val left = (w - side) / 2f
        val top = h * 0.46f - side / 2f
        val right = left + side
        val bottom = top + side
        val frame = RectF(left, top, right, bottom)

        // Dim outside the frame.
        canvas.drawRect(0f, 0f, w, frame.top, dimPaint)
        canvas.drawRect(0f, frame.bottom, w, h, dimPaint)
        canvas.drawRect(0f, frame.top, frame.left, frame.bottom, dimPaint)
        canvas.drawRect(frame.right, frame.top, w, frame.bottom, dimPaint)

        // Corner brackets.
        cornerPaint.strokeWidth = 4f * density
        val len = 36f * density
        val r = 14f * density
        // Top-left
        canvas.drawLine(left, top + len, left, top + r, cornerPaint)
        canvas.drawArc(RectF(left, top, left + 2 * r, top + 2 * r), 180f, 90f, false, cornerPaint)
        canvas.drawLine(left + r, top, left + len, top, cornerPaint)
        // Top-right
        canvas.drawLine(right - len, top, right - r, top, cornerPaint)
        canvas.drawArc(RectF(right - 2 * r, top, right, top + 2 * r), 270f, 90f, false, cornerPaint)
        canvas.drawLine(right, top + r, right, top + len, cornerPaint)
        // Bottom-right
        canvas.drawLine(right, bottom - len, right, bottom - r, cornerPaint)
        canvas.drawArc(
            RectF(right - 2 * r, bottom - 2 * r, right, bottom), 0f, 90f, false, cornerPaint
        )
        canvas.drawLine(right - r, bottom, right - len, bottom, cornerPaint)
        // Bottom-left
        canvas.drawLine(left + len, bottom, left + r, bottom, cornerPaint)
        canvas.drawArc(
            RectF(left, bottom - 2 * r, left + 2 * r, bottom), 90f, 90f, false, cornerPaint
        )
        canvas.drawLine(left, bottom - r, left, bottom - len, cornerPaint)
    }
}
