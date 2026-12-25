package sk.fotooframe.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Geocoder
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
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

    private val smbHost = "10.0.100.4"
    private val smbUser = ""
    private val smbPass = ""
    private val smbShareName = "USB_Fotky"
    private val smbFolder = ""
    private val slideIntervalMs = 6_000L
    private val trashFolderName = "_vyradene"

    private val haUrl = "http://10.0.100.9:8123"
    private val haToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiI4Y2UyYzZkOTdhNGM0NDJlODNjODVhZWNlYmRlYjZmMiIsImlhdCI6MTc5Nzg1ODA0OSwiZXhwIjoyMTEzMjE4MDQ5fQ.99aeSHKVyZMBbAlE881JR_vGSwVfo_IoSSjxYg0vx_Q"
    private val haTempEntity = "sensor.netatmo_okno_temperature"
    private val haWeatherEntity = "weather.wan_met_no_50_14"

    @Volatile
    private var currentPhotoPath: String? = null

    @Volatile
    private var skipCurrentSlideSignal: CompletableDeferred<Boolean>? = null

    @Volatile
    private var skipRequestedEarly = false

    @Volatile
    private var goBackRequested = false

    @Volatile
    private var activeShare: DiskShare? = null

    private var cachedIgnoredSet: MutableSet<String>? = null
    private var cachedSeenList: MutableList<String>? = null
    private val locationCache = mutableMapOf<String, String>()
    private var locationCacheLoaded = false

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

        val skipAction = View.OnClickListener {
            goBackRequested = false
            val currentSignal = skipCurrentSlideSignal
            if (currentSignal != null && !currentSignal.isCompleted) {
                skipRequestedEarly = false
                currentSignal.complete(true)
            } else {
                skipRequestedEarly = true
            }
        }

        centerSkipZone.setOnClickListener(skipAction)
        photoView.setOnClickListener(skipAction)

        btnPreviousPhoto.setOnClickListener {
            if (currentPhotoPath != null) {
                goBackRequested = true
                skipRequestedEarly = false
                skipCurrentSlideSignal?.complete(true)
            }
        }
        var currentMainBitmap: Bitmap? = null
        var currentBlurBitmap: Bitmap? = null

        var lastWeatherFetchTime = 0L
        var cachedWeatherData: Pair<String?, Int?> = Pair(null, null)

        btnDeletePhoto.setOnClickListener {
            val pathToRemove = currentPhotoPath ?: return@setOnClickListener
            currentPhotoPath = null
            goBackRequested = false
            skipRequestedEarly = false

            photoView.animate().cancel()
            photoView.visibility = View.INVISIBLE
            btnDeletePhoto.visibility = View.GONE
            txtPhotoName.text = "Presúvam do $trashFolderName..."

            skipCurrentSlideSignal?.complete(true)

            lifecycleScope.launch(Dispatchers.IO) {
                val errorMsg = movePhotoToTrashOnSmb(pathToRemove)
                if (errorMsg == null) {
                    markFileAsIgnored(pathToRemove)
                    removeFileFromSeenHistory(pathToRemove)
                    withContext(Dispatchers.Main) {
                        val toast = Toast.makeText(this@MainActivity, "Presunuté do $trashFolderName", Toast.LENGTH_SHORT)
                        toast.show()
                        delay(400L)
                        toast.cancel()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Chyba presunu: $errorMsg", Toast.LENGTH_LONG).show()
                    }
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
                        activeShare = share

                        synchronized(share) {
                            if (!share.folderExists(trashFolderName)) {
                                share.mkdir(trashFolderName)
                            }
                        }

                        val allFiles = synchronized(share) {
                            getAllImagesRecursive(share, smbFolder)
                        }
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

                                val bytes = synchronized(share) {
                                    share.openFile(
                                        fullPath,
                                        EnumSet.of(AccessMask.GENERIC_READ),
                                        null,
                                        SMB2ShareAccess.ALL,
                                        SMB2CreateDisposition.FILE_OPEN,
                                        null
                                    ).use { file ->
                                        file.inputStream.readBytes()
                                    }
                                }

                                val (exifDate, exifLocation, orientation) = extractExifMetadata(bytes)
                                val rawBitmap = decodeSampledBitmap(bytes, 1280, 800)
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
                                val slideSignal = CompletableDeferred<Boolean>()
                                if (skipRequestedEarly) {
                                    skipRequestedEarly = false
                                    slideSignal.complete(true)
                                }
                                skipCurrentSlideSignal = slideSignal

                                markFileAsSeen(fullPath)
                                val hasHistory = currentIndex > 0 || getSeenHistoryCount() > 1

                                withContext(Dispatchers.Main) {
                                    val oldMain = currentMainBitmap
                                    val oldBlur = currentBlurBitmap
                                    currentMainBitmap = bitmap
                                    currentBlurBitmap = blurBitmap

                                    bgBlurView.setImageBitmap(blurBitmap)
                                    bgBlurView.alpha = 0.45f
                                    if (oldBlur != null && !oldBlur.isRecycled) oldBlur.recycle()

                                    photoView.animate().cancel()
                                    photoView.visibility = View.VISIBLE
                                    photoView.animate().alpha(0f).setDuration(200).withEndAction {
                                        photoView.setImageBitmap(bitmap)
                                        photoView.animate().alpha(1f).setDuration(250).start()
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

                                withTimeoutOrNull(slideIntervalMs) {
                                    slideSignal.await()
                                }
                                skipCurrentSlideSignal = null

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
                                skipCurrentSlideSignal = null
                                playlist.removeAt(currentIndex)
                                continue
                            }
                        }
                    }
                } catch (e: Throwable) {
                    activeShare = null
                    skipCurrentSlideSignal = null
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
    private fun movePhotoToTrashOnSmb(fullPath: String): String? {
        return try {
            val share = activeShare ?: return "Nie je aktívne spojenie so serverom"
            val baseName = fullPath.substringAfterLast("\\")
            val targetPath = "$trashFolderName\\$baseName"

            synchronized(share) {
                share.openFile(
                    fullPath,
                    EnumSet.of(AccessMask.DELETE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                ).use { file ->
                    try {
                        file.rename(targetPath, false)
                    } catch (_: Exception) {
                        file.rename("$trashFolderName\\${System.currentTimeMillis()}_$baseName", false)
                    }
                }
            }
            null
        } catch (e: Exception) {
            e.printStackTrace()
            e.localizedMessage ?: e.javaClass.simpleName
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
                resolveLocationName(latLong[0], latLong[1])
            } else null

            Triple(formattedDate, locationName, orientation)
        } catch (_: Exception) {
            Triple(null, null, ExifInterface.ORIENTATION_NORMAL)
        }
    }

    private fun resolveLocationName(lat: Double, lon: Double): String {
        val remoteCachePath = "$trashFolderName\\fotoo-loc-cache.txt"

        if (!locationCacheLoaded) {
            locationCacheLoaded = true
            try {
                activeShare?.let { share ->
                    synchronized(share) {
                        if (share.fileExists(remoteCachePath)) {
                            val text = share.openFile(
                                remoteCachePath,
                                EnumSet.of(AccessMask.GENERIC_READ),
                                null,
                                SMB2ShareAccess.ALL,
                                SMB2CreateDisposition.FILE_OPEN,
                                null
                            ).use { it.inputStream.bufferedReader().readText() }

                            text.lines().forEach { line ->
                                val parts = line.split("|", limit = 2)
                                if (parts.size == 2) locationCache[parts[0]] = parts[1]
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val cacheKey = String.format(Locale.US, "%.2f,%.2f", lat, lon)
        locationCache[cacheKey]?.let { return it }

        val googleResult = try {
            if (Geocoder.isPresent()) {
                @Suppress("DEPRECATION")
                val addresses = Geocoder(this, Locale.getDefault()).getFromLocation(lat, lon, 1)
                if (!addresses.isNullOrEmpty()) {
                    val addr = addresses[0]
                    val city = addr.locality ?: addr.subAdminArea ?: addr.adminArea
                    val country = addr.countryName
                    listOfNotNull(city, country).joinToString(", ").ifEmpty { null }
                } else null
            } else null
        } catch (_: Exception) {
            null
        }

        if (googleResult != null) {
            locationCache[cacheKey] = googleResult
            appendLocationToSmb(remoteCachePath, "$cacheKey|$googleResult\n")
            return googleResult
        }

        val osmResult = try {
            val osmBase = "https://nominatim." + "openstreetmap.org/reverse"
            val url = URL("$osmBase?format=json&lat=$lat&lon=$lon&zoom=10&accept-language=sk")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "FotoFrameApp/1.0")
            conn.connectTimeout = 1000
            conn.readTimeout = 1000

            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val address = json.optJSONObject("address")
                if (address != null) {
                    val city = address.optString("city").ifEmpty {
                        address.optString("town").ifEmpty {
                            address.optString("village").ifEmpty {
                                address.optString("municipality").ifEmpty {
                                    address.optString("county")
                                }
                            }
                        }
                    }
                    val country = address.optString("country")
                    listOf(city, country).filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }
                } else null
            } else null
        } catch (_: Exception) {
            null
        }

        if (osmResult != null) {
            locationCache[cacheKey] = osmResult
            appendLocationToSmb(remoteCachePath, "$cacheKey|$osmResult\n")
            return osmResult
        }

        return String.format(Locale.US, "%.4f, %.4f", lat, lon)
    }

    private fun appendLocationToSmb(remotePath: String, line: String) {
        try {
            activeShare?.let { share ->
                synchronized(share) {
                    share.openFile(
                        remotePath,
                        EnumSet.of(AccessMask.FILE_APPEND_DATA, AccessMask.GENERIC_WRITE),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN_IF,
                        null
                    ).use { file ->
                        file.outputStream.use { it.write(line.toByteArray(Charsets.UTF_8)) }
                    }
                }
            }
        } catch (_: Exception) {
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

    private fun loadSeenList(): MutableList<String> {
        cachedSeenList?.let { return it }
        val seenFile = File(filesDir, "seen_photos.txt")
        val list = if (seenFile.exists()) {
            seenFile.readLines().filter { it.isNotBlank() }.toMutableList()
        } else {
            mutableListOf()
        }
        cachedSeenList = list
        return list
    }

    private fun saveSeenList(list: List<String>) {
        try {
            val seenFile = File(filesDir, "seen_photos.txt")
            seenFile.writeText(if (list.isEmpty()) "" else list.joinToString("\n") + "\n")
        } catch (_: Exception) {
        }
    }

    private fun getUnseenShuffledFiles(allFiles: List<String>): List<String> {
        val seenSet = loadSeenList().toHashSet()
        val ignoredSet = getIgnoredSet()

        var unseen = allFiles.filter { it !in seenSet && it !in ignoredSet }
        if (unseen.isEmpty() && allFiles.isNotEmpty()) {
            cachedSeenList?.clear()
            File(filesDir, "seen_photos.txt").delete()
            unseen = allFiles.filter { it !in ignoredSet }
        }
        return unseen.shuffled(SecureRandom())
    }

    private fun markFileAsSeen(path: String) {
        val list = loadSeenList()
        if (list.lastOrNull() != path) {
            list.add(path)
            try {
                File(filesDir, "seen_photos.txt").appendText("$path\n")
            } catch (_: Exception) {
            }
        }
    }

    private fun getSeenHistoryCount(): Int = loadSeenList().size

    private fun popLastSeenFromHistory(currentPath: String) {
        val list = loadSeenList()
        if (list.lastOrNull() == currentPath) {
            list.removeAt(list.lastIndex)
            saveSeenList(list)
        }
    }

    private fun popPreviousFromSeenHistory(currentPath: String): String? {
        val list = loadSeenList()
        if (list.lastOrNull() == currentPath) {
            list.removeAt(list.lastIndex)
        }
        val previous = list.lastOrNull()
        saveSeenList(list)
        return previous
    }

    private fun removeFileFromSeenHistory(path: String) {
        val list = loadSeenList()
        if (list.removeAll { it == path }) {
            saveSeenList(list)
        }
    }

    private fun getIgnoredSet(): MutableSet<String> {
        cachedIgnoredSet?.let { return it }
        val ignoredFile = File(filesDir, "ignored_photos.txt")
        val set = if (ignoredFile.exists()) {
            ignoredFile.readLines().filter { it.isNotBlank() }.toMutableSet()
        } else {
            mutableSetOf()
        }
        cachedIgnoredSet = set
        return set
    }

    private fun isFileIgnored(path: String): Boolean = path in getIgnoredSet()

    private fun markFileAsIgnored(path: String) {
        if (getIgnoredSet().add(path)) {
            try {
                File(filesDir, "ignored_photos.txt").appendText("$path\n")
            } catch (_: Exception) {
            }
        }
    }
}
