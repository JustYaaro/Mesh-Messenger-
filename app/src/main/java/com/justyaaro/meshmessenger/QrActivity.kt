package com.justyaaro.meshmessenger

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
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
 * QR add: show my QR (Mesh ID + display name + public key, so encryption
 * works immediately) or scan someone else's with the camera.
 *
 * QR content: mesh://add/<ID>?name=<urlencoded>&key=<urlencoded base64>
 * Camera permission is requested only when scanning.
 */
class QrActivity : SecureActivity(), SurfaceHolder.Callback, Camera.PreviewCallback {

    private var camera: Camera? = null
    private var scanning = false
    private var handled = false
    private var torchOn = false
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Glass.applyAurora(this)
        val scanMode = intent.getBooleanExtra(EXTRA_SCAN, false)
        if (scanMode) showScanner() else showMyQr()
    }

    // -------------------------------------------------------------- my QR

    private fun showMyQr() {
        val myId = Identity.myId(this)
        val name = Identity.myName(this)
        val key = Crypto.myPublicKeyB64(this)
        val content = "mesh://add/$myId" +
            "?name=" + URLEncoder.encode(name, "UTF-8") +
            "&key=" + URLEncoder.encode(key, "UTF-8")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.TRANSPARENT)
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.my_qr_title)
            textSize = 28f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@QrActivity, R.color.ios_label))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.my_qr_desc)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(20))
            setTextColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_secondary_label)
            )
        })
        val qrBitmap = encodeQr(content, dp(280))
        val qrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_id_card)
            elevation = dp(10).toFloat()
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        qrCard.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(280), dp(280))
            setImageBitmap(qrBitmap)
            // Solid white behind the QR itself — scannability first.
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        })
        root.addView(qrCard)
        root.addView(TextView(this).apply {
            text = name.ifBlank { "Mesh Messenger" }
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(18), 0, dp(2))
            setTextColor(ContextCompat.getColor(this@QrActivity, R.color.ios_label))
        })
        root.addView(TextView(this).apply {
            text = Identity.format(myId)
            textSize = 17f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_secondary_label)
            )
        })
        root.addView(Button(this).apply {
            text = getString(R.string.scan_friend_qr)
            setAllCaps(false)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_primary_button)
            stateListAnimator = null
            elevation = dp(8).toFloat()
            Glass.pressable(this, 0.97f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(28) }
            setOnClickListener {
                startActivity(
                    Intent(this@QrActivity, QrActivity::class.java)
                        .putExtra(EXTRA_SCAN, true)
                )
            }
        })
        root.addView(Button(this).apply {
            text = getString(R.string.close)
            setAllCaps(false)
            textSize = 17f
            setTextColor(
                ContextCompat.getColor(this@QrActivity, R.color.ios_blue)
            )
            setBackgroundResource(R.drawable.bg_glass_button)
            stateListAnimator = null
            elevation = dp(4).toFloat()
            Glass.pressable(this, 0.97f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(10) }
            setOnClickListener { finish() }
        })
        setContentView(root)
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

    private fun showScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
        val frame = FrameLayout(this)
        val preview = SurfaceView(this)
        preview.holder.addCallback(this)
        frame.addView(
            preview,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        val hint = TextView(this).apply {
            text = getString(R.string.scan_hint)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_glass_dark_chip)
            elevation = dp(8).toFloat()
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        frame.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(28) }
        )
        val torch = Button(this).apply {
            text = getString(R.string.torch)
            setAllCaps(false)
            textSize = 17f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_glass_dark_chip)
            stateListAnimator = null
            elevation = dp(8).toFloat()
            setPadding(dp(28), dp(12), dp(28), dp(12))
            Glass.pressable(this, 0.94f)
            setOnClickListener { toggleTorch() }
        }
        frame.addView(
            torch,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(28) }
        )
        setContentView(frame)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                this,
                R.string.camera_permission_needed,
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            camera = Camera.open()
            camera?.setPreviewDisplay(holder)
            camera?.setDisplayOrientation(90)
            camera?.setPreviewCallback(this)
            camera?.startPreview()
            scanning = true
        } catch (e: Exception) {
            Toast.makeText(this, R.string.camera_open_failed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Preview keeps running; ZXing reads raw frames as they come.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopCamera()
    }

    override fun onPause() {
        stopCamera()
        super.onPause()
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

    @Suppress("DEPRECATION")
    private fun toggleTorch() {
        val cam = camera ?: return
        try {
            val params = cam.parameters
            torchOn = !torchOn
            params.flashMode = if (torchOn) {
                Camera.Parameters.FLASH_MODE_TORCH
            } else {
                Camera.Parameters.FLASH_MODE_OFF
            }
            cam.parameters = params
        } catch (e: Exception) {
            Toast.makeText(this, R.string.torch_unavailable, Toast.LENGTH_SHORT).show()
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
