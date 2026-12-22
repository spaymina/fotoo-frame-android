package sk.fotooframe.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Geocoder
import android.os.BatteryManager
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

class MainActivity : AppCompatActivity() {

    // ==========================================
    // NASTAVENIA TVOJHO SMB SERVERA
    // ==========================================
    private val smbHost = "10.0.100.4"
    private val smbUser = ""               // prázdne = automatický anonymný / guest prístup
    private val smbPass = ""               // prázdne = automatický anonymný / guest prístup
    private val smbShareName = "USB_Fotky" // názov zdieľaného priečinka na serveri
    private val smbFolder = ""             // nechaj prázdne pre prehľadanie celého USB_Fotky
    private val slideIntervalMs = 6_000L   // zmena fotky každých 6 sekúnd
    private val trashFolderName = "_vyradene"
    // ==========================================

    // ==========================================
    // NASTAVENIA HOME ASSISTANT (TEPLOTA + IKONA)
    // ==========================================
    private val haUrl = "http://10.0.100.9:8123"
    private val haToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiI4Y2UyYzZkOTdhNGM0NDJlODNjODVhZWNlYmRlYjZmMiIsImlhdCI6MTc5Nzg1ODA0OSwiZXhwIjoyMTEzMjE4MDQ5fQ.99aeSHKVyZMBbAlE881JR_vGSwVfo_IoSSjxYg0vx_Q"
    private val haTempEntity = "sensor.netatmo_okno_temperature"
    private val haWeatherEntity = "weather.wan_met_no_50_9097785_14_8008877"
    // ==========================================

    @Volatile
    private var currentPhotoPath: String? = null

    @Volatile
    private var skipCurrentSlideSignal: CompletableDeferred<Boolean>? = null

    @Volatile
    private var goBackRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        hideSystemUI()

        val bgBlurView = findViewById<ImageView>(R.id.bgBlurView)
        val photoView = findViewById<ImageView>(R.id.photoView)
        val txtPhotoName = findViewById<TextView>(R.id.txtPhotoName)
        val txtPhotoDate = findViewById<TextView>(R.id.txtPhotoDate)
        val txtPhotoLocation = findViewById<TextView>(R.id.txtPhotoLocation)
        val txtBattery = findViewById<TextView>(R.id.txtBattery)
        val imgWeather = findViewById<ImageView>(R.id.imgWeather)
        val txtTemperature = findViewById<TextView>(R.id.txtTemperature)
        val btnDeletePhoto = findViewById<View>(R.id.btnDeletePhoto)
        val btnPreviousPhoto = findViewById<View>(R.id.btnPreviousPhoto)
        val centerSkipZone = findViewById<View>(R.id.centerSkipZone)
        val btnBackToFully = findViewById<View>(R.id.btnBackToFully)
        
        btnBackToFully.setOnClickListener {
            val launchIntent = packageManager.getLaunchIntentForPackage("de.ozerov.fully")
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(launchIntent)
            }
            finish()
        }
        centerSkipZone.setOnClickListener {
            if (currentPhotoPath != null) {
                goBackRequested = false
                skipCurrentSlideSignal?.complete(true)
            }
        }

        // Kliknutie na tlačidlo šípky späť
        btnPreviousPhoto.setOnClickListener {
            if (currentPhotoPath != null) {
                goBackRequested = true
                skipCurrentSlideSignal?.complete(true)
            }
        }

        var currentMainBitmap: Bitmap? = null
        var currentBlurBitmap: Bitmap? = null

        var lastWeatherFetchTime = 0L
        var cachedWeatherData: Pair<String?, Int?> = Pair(null, null)

        // Kliknutie na tlačidlo koša: okamžite preskočí na ďalšiu fotku a vyradí tú aktuálnu
        btnDeletePhoto.setOnClickListener {
            val pathToRemove = currentPhotoPath ?: return@setOnClickListener
            currentPhotoPath = null
            goBackRequested = false
            skipCurrentSlideSignal?.complete(true)

            lifecycleScope.launch(Dispatchers.IO) {
                val movedOnServer = movePhotoToTrashOnSmb(pathToRemove)
                markFileAsIgnored(pathToRemove)
                removeFileFromSeenHistory(pathToRemove)
                withContext(Dispatchers.Main) {
                    val msg = if (movedOnServer) {
                        "Presunuté do $trashFolderName"
                    } else {
                        "Skryté (server nepovolil presun)"
                    }
                    val toast = Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT)
                    toast.show()
                    delay(500L)
                    toast.cancel()
                }
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val client = SMBClient()
                    client.connect(smbHost).use { connection ->
                        val session = if (smbUser.isEmpty()) {
                            try {
                                connection.authenticate(AuthenticationContext.anonymous())
                            } catch (_: Exception) {
                                connection.authenticate(AuthenticationContext.guest())
                            }
                        } else {
                            connection.authenticate(AuthenticationContext(smbUser, smbPass.toCharArray(), ""))
                        }

                        val share = session.connectShare(smbShareName) as DiskShare
                        val allFiles = getAllImagesRecursive(share, smbFolder)
                        val playlist = getUnseenShuffledFiles(allFiles).toMutableList()

                        if (playlist.isEmpty()) {
                            withContext(Dispatchers.Main) {
                                txtPhotoName.text = "V zložke sa nenašli žiadne fotky"
                                btnDeletePhoto.visibility = View.GONE
                                btnPreviousPhoto.visibility = View.GONE
                            }
                            delay(10_000L)
                        }

                        var currentIndex = 0
                        while (isActive && currentIndex < playlist.size) {
                            val fullPath = playlist[currentIndex]

                            if (isFileIgnored(fullPath)) {
                                playlist.removeAt(currentIndex)
                                continue
                            }

                            try {
                                val fileName = fullPath.substringAfterLast("\\")

                                val bytes = share.openFile(
                                    fullPath,
                                    EnumSet.of(AccessMask.GENERIC_READ),
                                    null,
                                    SMB2ShareAccess.ALL,
                                    SMB2CreateDisposition.FILE_OPEN,
                                    null
                                ).use { file ->
                                    file.inputStream.readBytes()
                                }

                                val (exifDate, exifLocation, orientation) = extractExifMetadata(bytes)
                                val rawBitmap = decodeSampledBitmap(bytes, 1920, 1080)
                                if (rawBitmap == null) {
                                    playlist.removeAt(currentIndex)
                                    continue
                                }
                                val bitmap = rotateBitmapIfRequired(rawBitmap, orientation)
                                val blurBitmap = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
                                val batPct = getBatteryPercentage()
                                val now = System.currentTimeMillis()
                                if (now - lastWeatherFetchTime >= 10 * 60 * 1000L || lastWeatherFetchTime == 0L) {
                                    cachedWeatherData = fetchHaWeatherAndTemp()
                                    lastWeatherFetchTime = now
                                }
                                val (tempStr, weatherIconRes) = cachedWeatherData

                                currentPhotoPath = fullPath
                                goBackRequested = false
                                val slideSignal = CompletableDeferred<Boolean>()
                                skipCurrentSlideSignal = slideSignal

                                markFileAsSeen(fullPath)
                                val hasHistory = currentIndex > 0 || getSeenHistoryCount() > 1

                                withContext(Dispatchers.Main) {
                                    val oldMain = currentMainBitmap
                                    val oldBlur = currentBlurBitmap
                                    currentMainBitmap = bitmap
                                    currentBlurBitmap = blurBitmap
                                    bgBlurView.animate().alpha(0f).setDuration(300).withEndAction {
                                        bgBlurView.setImageBitmap(blurBitmap)
                                        bgBlurView.animate().alpha(0.45f).setDuration(400).start()
                                        if (oldBlur != null && !oldBlur.isRecycled) oldBlur.recycle()
                                    }.start()

                                    photoView.animate().alpha(0f).setDuration(300).withEndAction {
                                        photoView.setImageBitmap(bitmap)
                                        photoView.animate().alpha(1f).setDuration(400).start()
                                        if (oldMain != null && !oldMain.isRecycled) oldMain.recycle()
                                    }.start()

                                    txtPhotoName.text = fileName.substringBeforeLast(".")
                                    btnDeletePhoto.visibility = View.VISIBLE
                                    btnPreviousPhoto.visibility = if (hasHistory) View.VISIBLE else View.GONE

                                    if (exifDate != null) {
                                        txtPhotoDate.visibility = View.VISIBLE
                                        txtPhotoDate.text = exifDate
                                    } else {
                                        txtPhotoDate.visibility = View.GONE
                                    }

                                    if (exifLocation != null) {
                                        txtPhotoLocation.visibility = View.VISIBLE
                                        txtPhotoLocation.text = exifLocation
                                    } else {
                                        txtPhotoLocation.visibility = View.GONE
                                    }

                                    txtBattery.text = "$batPct %"

                                    if (weatherIconRes != null) {
                                        imgWeather.visibility = View.VISIBLE
                                        imgWeather.setImageResource(weatherIconRes)
                                    } else {
                                        imgWeather.visibility = View.GONE
                                    }

                                    if (tempStr != null) {
                                        txtTemperature.visibility = View.VISIBLE
                                        txtTemperature.text = tempStr
                                    } else {
                                        txtTemperature.visibility = View.GONE
                                    }
                                }

                                // Čaká buď 6 sekúnd, alebo kým neťukneš na stred / kôš / šípku späť
                                withTimeoutOrNull(slideIntervalMs) {
                                    slideSignal.await()
                                }

                                if (goBackRequested) {
                                    goBackRequested = false
                                    if (currentIndex > 0) {
                                        popLastSeenFromHistory(fullPath)
                                        currentIndex--
                                    } else {
                                        val prevFromDisk = popPreviousFromSeenHistory(fullPath)
                                        if (prevFromDisk != null && !isFileIgnored(prevFromDisk)) {
                                            playlist.add(0, prevFromDisk)
                                        }
                                    }
                                } else {
                                    currentIndex++
                                }

                            } catch (_: Throwable) {
                                playlist.removeAt(currentIndex)
                                continue
                            }
                        }
                    }
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) {
                        txtPhotoName.text = "Chyba pripojenia: ${e.localizedMessage ?: e.javaClass.simpleName}"
                        txtPhotoDate.visibility = View.GONE
                        txtPhotoLocation.visibility = View.GONE
                        btnDeletePhoto.visibility = View.GONE
                        btnPreviousPhoto.visibility = View.GONE
                        txtBattery.text = "${getBatteryPercentage()} %"
                    }
                    delay(5000L)
                }
            }
        }
    }

    private fun movePhotoToTrashOnSmb(fullPath: String): Boolean {
        return try {
            val client = SMBClient()
            client.connect(smbHost).use { connection ->
                val session = if (smbUser.isEmpty()) {
                    try {
                        connection.authenticate(AuthenticationContext.anonymous())
                    } catch (_: Exception) {
                        connection.authenticate(AuthenticationContext.guest())
                    }
                } else {
                    connection.authenticate(AuthenticationContext(smbUser, smbPass.toCharArray(), ""))
                }

                val share = session.connectShare(smbShareName) as DiskShare
                if (!share.folderExists(trashFolderName)) {
                    share.mkdir(trashFolderName)
                }

                val baseName = fullPath.substringAfterLast("\\")
                val targetPath = "$trashFolderName\\${System.currentTimeMillis()}_$baseName"

                share.openFile(
                    fullPath,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                ).use { file ->
                    file.rename(targetPath, true)
                }
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun fetchHaEntityState(entityId: String): String? {
        return try {
            val url = URL("$haUrl/api/states/$entityId")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $haToken")
            conn.connectTimeout = 3000
            conn.readTimeout = 3000

            if (conn.responseCode == 200) {
                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val state = JSONObject(response).optString("state", "")
                if (state.isNotEmpty() && state != "unavailable" && state != "unknown") state else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchHaWeatherAndTemp(): Pair<String?, Int?> {
        val rawTemp = fetchHaEntityState(haTempEntity)
        val tempStr = rawTemp?.replace(",", ".")?.toDoubleOrNull()?.let {
            "${Math.round(it)} °C"
        }

        val weatherState = fetchHaEntityState(haWeatherEntity)?.lowercase()
        val iconRes = when (weatherState) {
            "sunny", "clear", "clear-night" -> R.drawable.ic_weather_sunny
            "partlycloudy", "cloudy", "overcast", "fog", "windy", "windy-variant" -> R.drawable.ic_weather_cloudy
            "rainy", "pouring", "lightning", "lightning-rainy" -> R.drawable.ic_weather_rain
            "snowy", "snowy-rainy", "hail" -> R.drawable.ic_weather_snow
            else -> if (tempStr != null) R.drawable.ic_weather_cloudy else null
        }

        return Pair(tempStr, iconRes)
    }
    private fun getAllImagesRecursive(share: DiskShare, currentFolder: String): List<String> {
        val imagePaths = mutableListOf<String>()
        for (item in share.list(currentFolder)) {
            val name = item.fileName
            if (name == "." || name == ".." || name.startsWith(".") || name.startsWith("$") || name == trashFolderName) continue

            val fullPath = if (currentFolder.isEmpty()) name else "$currentFolder\\$name"

            val isDirectory = (item.fileAttributes and 0x10L) != 0L
            if (isDirectory) {
                imagePaths.addAll(getAllImagesRecursive(share, fullPath))
            } else {
                val lower = name.lowercase()
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")) {
                    imagePaths.add(fullPath)
                }
            }
        }
        return imagePaths
    }

    private fun extractExifMetadata(bytes: ByteArray): Triple<String?, String?, Int> {
        return try {
            val exif = ExifInterface(ByteArrayInputStream(bytes))

            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )

            val rawDate = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME)

            val formattedDate = if (rawDate != null) {
                try {
                    val parser = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                    val formatter = SimpleDateFormat("d. M. yyyy", Locale.getDefault())
                    val date = parser.parse(rawDate)
                    if (date != null) formatter.format(date) else rawDate
                } catch (_: Exception) {
                    rawDate
                }
            } else null

            val latLong = exif.latLong
            val locationName = if (latLong != null) {
                try {
                    @Suppress("DEPRECATION")
                    val addresses = Geocoder(this, Locale.getDefault()).getFromLocation(latLong[0], latLong[1], 1)
                    if (!addresses.isNullOrEmpty()) {
                        val addr = addresses[0]
                        val city = addr.locality ?: addr.subAdminArea ?: addr.adminArea
                        val country = addr.countryName
                        listOfNotNull(city, country).joinToString(", ").ifEmpty { null }
                    } else null
                } catch (_: Exception) {
                    String.format(Locale.US, "%.4f, %.4f", latLong[0], latLong[1])
                }
            } else null

            Triple(formattedDate, locationName, orientation)
        } catch (_: Exception) {
            Triple(null, null, ExifInterface.ORIENTATION_NORMAL)
        }
    }

    private fun rotateBitmapIfRequired(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)

        var inSampleSize = 1
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }

        options.inJustDecodeBounds = false
        options.inSampleSize = inSampleSize
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun getBatteryPercentage(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    private fun getUnseenShuffledFiles(allFiles: List<String>): List<String> {
        val seenFile = File(filesDir, "seen_photos.txt")
        val seenSet = if (seenFile.exists()) seenFile.readLines().toHashSet() else emptySet()
        val ignoredSet = getIgnoredSet()

        var unseen = allFiles.filter { it !in seenSet && it !in ignoredSet }
        if (unseen.isEmpty() && allFiles.isNotEmpty()) {
            seenFile.delete()
            unseen = allFiles.filter { it !in ignoredSet }
        }
        return unseen.shuffled(SecureRandom())
    }

    private fun markFileAsSeen(path: String) {
        try {
            val seenFile = File(filesDir, "seen_photos.txt")
            val lines = if (seenFile.exists()) seenFile.readLines().filter { it.isNotBlank() } else emptyList()
            if (lines.lastOrNull() != path) {
                seenFile.appendText("$path\n")
            }
        } catch (_: Exception) {
        }
    }

    private fun getSeenHistoryCount(): Int {
        return try {
            val seenFile = File(filesDir, "seen_photos.txt")
            if (seenFile.exists()) seenFile.readLines().count { it.isNotBlank() } else 0
        } catch (_: Exception) {
            0
        }
    }

    private fun popLastSeenFromHistory(currentPath: String) {
        try {
            val seenFile = File(filesDir, "seen_photos.txt")
            if (!seenFile.exists()) return
            val lines = seenFile.readLines().filter { it.isNotBlank() }.toMutableList()
            if (lines.lastOrNull() == currentPath) {
                lines.removeAt(lines.lastIndex)
                seenFile.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n")
            }
        } catch (_: Exception) {
        }
    }

    private fun popPreviousFromSeenHistory(currentPath: String): String? {
        return try {
            val seenFile = File(filesDir, "seen_photos.txt")
            if (!seenFile.exists()) return null
            val lines = seenFile.readLines().filter { it.isNotBlank() }.toMutableList()
            if (lines.lastOrNull() == currentPath) {
                lines.removeAt(lines.lastIndex)
            }
            val previous = lines.lastOrNull()
            seenFile.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n")
            previous
        } catch (_: Exception) {
            null
        }
    }

    private fun removeFileFromSeenHistory(path: String) {
        try {
            val seenFile = File(filesDir, "seen_photos.txt")
            if (!seenFile.exists()) return
            val lines = seenFile.readLines().filter { it.isNotBlank() && it != path }
            seenFile.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n")
        } catch (_: Exception) {
        }
    }

    private fun getIgnoredSet(): Set<String> {
        val ignoredFile = File(filesDir, "ignored_photos.txt")
        return if (ignoredFile.exists()) ignoredFile.readLines().toHashSet() else emptySet()
    }

    private fun isFileIgnored(path: String): Boolean {
        return path in getIgnoredSet()
    }

    private fun markFileAsIgnored(path: String) {
        try {
            File(filesDir, "ignored_photos.txt").appendText("$path\n")
        } catch (_: Exception) {
        }
    }
}
