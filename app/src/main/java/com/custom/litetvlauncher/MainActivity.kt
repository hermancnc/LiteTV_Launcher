package com.custom.litetvlauncher

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class AppItem(
    val label: String,
    val packageName: String,
    val icon: Drawable
)

class MainActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var pinnedRecyclerView: RecyclerView
    private lateinit var pinnedSection: LinearLayout
    private lateinit var bgWallpaper: ImageView
    private lateinit var tvPrayerCity: TextView
    private lateinit var tvPrayerTimes: TextView
    private lateinit var tvWeatherTemp: TextView
    private lateinit var tvWeatherDesc: TextView
    private lateinit var tvWeatherSub: TextView
    private lateinit var tvReorderBanner: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE) }

    private var allInstalledAppsCache: Map<String, AppItem> = emptyMap()

    // Status Mode Susun Urutan (Reorder)
    private var reorderingPackage: String? = null
    private var reorderingIsPinned: Boolean = false

    private val pickLocalWallpaper = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            saveWallpaperFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Mencegah tombol Back keluar dari launcher, atau keluar dari Mode Susun Urutan jika sedang aktif
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (reorderingPackage != null) {
                    stopReorderMode()
                }
            }
        })

        bgWallpaper = findViewById(R.id.bg_wallpaper)
        tvPrayerCity = findViewById(R.id.tv_prayer_city)
        tvPrayerTimes = findViewById(R.id.tv_prayer_times)
        tvWeatherTemp = findViewById(R.id.tv_weather_temp)
        tvWeatherDesc = findViewById(R.id.tv_weather_desc)
        tvWeatherSub = findViewById(R.id.tv_weather_sub)
        tvReorderBanner = findViewById(R.id.tv_reorder_banner)
        pinnedSection = findViewById(R.id.pinned_section)

        val prayerBar = findViewById<LinearLayout>(R.id.prayer_bar)
        val weatherBar = findViewById<LinearLayout>(R.id.weather_bar)

        loadSavedWallpaper()
        loadPrayerTimes()
        loadWeather(forceRefresh = false)

        prayerBar.setOnClickListener { showCityDialog() }
        weatherBar.setOnClickListener {
            Toast.makeText(this, "Memperbarui data cuaca...", Toast.LENGTH_SHORT).show()
            loadWeather(forceRefresh = true)
        }

        findViewById<Button>(R.id.btn_wallpaper).setOnClickListener { showWallpaperMenu() }
        findViewById<Button>(R.id.btn_wifi).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
        findViewById<Button>(R.id.btn_settings).setOnClickListener { showSettingsMenu() }

        pinnedRecyclerView = findViewById(R.id.pinned_recycler_view)
        pinnedRecyclerView.layoutManager = GridLayoutManager(this, 5)
        pinnedRecyclerView.itemAnimator = DefaultItemAnimator().apply { moveDuration = 220 }

        recyclerView = findViewById(R.id.apps_recycler_view)
        recyclerView.layoutManager = GridLayoutManager(this, 5)
        recyclerView.itemAnimator = DefaultItemAnimator().apply { moveDuration = 220 }

        loadApps()

        // Efek Transisi Masuk (Staggered Entrance Animation)
        runEntranceAnimations(prayerBar, weatherBar)
    }

    override fun onResume() {
        super.onResume()
        if (reorderingPackage == null) {
            loadApps()
        }
        loadPrayerTimes()
        loadWeather(forceRefresh = false)
    }

    private fun runEntranceAnimations(prayerBar: View, weatherBar: View) {
        val views = listOf(prayerBar, weatherBar, pinnedSection, recyclerView)
        views.forEachIndexed { index, view ->
            view.alpha = 0f
            view.translationY = 24f
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay((index * 75).toLong())
                .setDuration(350)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun showSettingsMenu() {
        val hiddenCount = getHiddenPackages().size
        val options = arrayOf(
            "Kelola Aplikasi Tersembunyi ($hiddenCount)",
            "Ubah Kota Jadwal Sholat & Cuaca",
            "Pengaturan Sistem Android TV"
        )

        AlertDialog.Builder(this)
            .setTitle("Pengaturan")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showUnhideDialog()
                    1 -> showCityDialog()
                    2 -> startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
            .show()
    }

    // ==========================================
    // FITUR 1: JADWAL SHOLAT (OTOMATIS + CACHE)
    // ==========================================
    private fun loadPrayerTimes() {
        val city = prefs.getString("prayer_city", "Jakarta") ?: "Jakarta"
        val today = SimpleDateFormat("dd-MM-yyyy", Locale.getDefault()).format(Date())
        val cachedDate = prefs.getString("prayer_date", "")
        val cachedCity = prefs.getString("prayer_cached_city", "")
        val cachedText = prefs.getString("prayer_text", null)

        tvPrayerCity.text = city

        if (cachedDate == today && cachedCity == city && cachedText != null) {
            tvPrayerTimes.text = cachedText
            return
        }

        executor.execute {
            try {
                val encodedCity = Uri.encode(city)
                val urlString =
                    "https://api.aladhan.com/v1/timingsByCity/$today?city=$encodedCity&country=Indonesia&method=20"
                val conn = URL(urlString).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000

                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(response)
                val timings = json.getJSONObject("data").getJSONObject("timings")

                val subuh = timings.getString("Fajr").substringBefore(" ")
                val dzuhur = timings.getString("Dhuhr").substringBefore(" ")
                val ashar = timings.getString("Asr").substringBefore(" ")
                val maghrib = timings.getString("Maghrib").substringBefore(" ")
                val isya = timings.getString("Isha").substringBefore(" ")

                val formatted =
                    "Subuh $subuh   •   Dzuhur $dzuhur   •   Ashar $ashar   •   Maghrib $maghrib   •   Isya $isya"

                prefs.edit()
                    .putString("prayer_date", today)
                    .putString("prayer_cached_city", city)
                    .putString("prayer_text", formatted)
                    .apply()

                mainHandler.post {
                    tvPrayerTimes.text = formatted
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (cachedText != null) {
                        tvPrayerTimes.text = cachedText
                    } else {
                        tvPrayerTimes.text = "Gagal memuat jadwal (Cek koneksi internet)"
                    }
                }
            }
        }
    }

    // ==========================================
    // FITUR 2: CUACA VISUAL BESAR (OPEN-METEO)
    // ==========================================
    private fun loadWeather(forceRefresh: Boolean) {
        val city = prefs.getString("prayer_city", "Jakarta") ?: "Jakarta"
        val now = System.currentTimeMillis()
        val lastFetch = prefs.getLong("weather_last_fetch", 0L)
        val cachedCity = prefs.getString("weather_city", "")
        val cachedTemp = prefs.getString("weather_temp", null)
        val cachedDesc = prefs.getString("weather_desc", null)
        val cachedSub = prefs.getString("weather_sub", null)

        if (!forceRefresh && cachedCity == city && cachedTemp != null && cachedDesc != null && cachedSub != null && (now - lastFetch) < 3600000L) {
            tvWeatherTemp.text = cachedTemp
            tvWeatherDesc.text = cachedDesc
            tvWeatherSub.text = cachedSub
            return
        }

        executor.execute {
            try {
                val encodedCity = Uri.encode(city)
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$encodedCity&count=1&language=id&format=json"
                val geoConn = URL(geoUrl).openConnection() as HttpURLConnection
                geoConn.connectTimeout = 8000
                geoConn.readTimeout = 8000

                val geoResponse = geoConn.inputStream.bufferedReader().use { it.readText() }
                val geoJson = JSONObject(geoResponse)
                val results = geoJson.optJSONArray("results")

                if (results == null || results.length() == 0) {
                    mainHandler.post {
                        tvWeatherDesc.text = "Lokasi tidak ditemukan"
                        tvWeatherSub.text = city
                    }
                    return@execute
                }

                val location = results.getJSONObject(0)
                val lat = location.getDouble("latitude")
                val lon = location.getDouble("longitude")

                val weatherUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true"
                val wConn = URL(weatherUrl).openConnection() as HttpURLConnection
                wConn.connectTimeout = 8000
                wConn.readTimeout = 8000

                val wResponse = wConn.inputStream.bufferedReader().use { it.readText() }
                val wJson = JSONObject(wResponse)
                val current = wJson.getJSONObject("current_weather")

                val temp = current.getDouble("temperature")
                val wind = current.getDouble("windspeed")
                val code = current.getInt("weathercode")

                val tempStr = "${temp.toInt()}°C"
                val descStr = interpretWeatherDesc(code)
                val subStr = "$city  •  Angin ${wind.toInt()} km/j"

                prefs.edit()
                    .putString("weather_city", city)
                    .putString("weather_temp", tempStr)
                    .putString("weather_desc", descStr)
                    .putString("weather_sub", subStr)
                    .putLong("weather_last_fetch", System.currentTimeMillis())
                    .apply()

                mainHandler.post {
                    tvWeatherTemp.text = tempStr
                    tvWeatherDesc.text = descStr
                    tvWeatherSub.text = subStr
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (cachedTemp != null && cachedDesc != null && cachedSub != null) {
                        tvWeatherTemp.text = cachedTemp
                        tvWeatherDesc.text = cachedDesc
                        tvWeatherSub.text = cachedSub
                    } else {
                        tvWeatherTemp.text = "--°C"
                        tvWeatherDesc.text = "Cuaca Offline"
                        tvWeatherSub.text = "$city  •  Cek koneksi internet"
                    }
                }
            }
        }
    }

    private fun interpretWeatherDesc(code: Int): String {
        return when (code) {
            0 -> "Langit Cerah"
            1, 2 -> "Cerah Berawan"
            3 -> "Berawan"
            45, 48 -> "Berkabut"
            51, 53, 55, 56, 57 -> "Gerimis Ringan"
            61, 63, 65, 66, 67 -> "Hujan"
            80, 81, 82 -> "Hujan Lokal"
            95, 96, 99 -> "Hujan Petir"
            else -> "Cerah Berawan"
        }
    }

    private fun showCityDialog() {
        val input = EditText(this).apply {
            hint = "Contoh: Jakarta, Bandung, Surabaya"
            setText(prefs.getString("prayer_city", "Jakarta"))
            setPadding(40, 30, 40, 30)
        }

        AlertDialog.Builder(this)
            .setTitle("Ubah Kota Jadwal Sholat & Cuaca")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val newCity = input.text.toString().trim()
                if (newCity.isNotEmpty()) {
                    prefs.edit()
                        .putString("prayer_city", newCity)
                        .remove("prayer_date")
                        .remove("weather_last_fetch")
                        .apply()
                    loadPrayerTimes()
                    loadWeather(forceRefresh = true)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ==========================================
    // FITUR 3: GANTI WALLPAPER (CROSSFADE)
    // ==========================================
    private fun showWallpaperMenu() {
        val options = arrayOf(
            "Dari URL Gambar (Web)",
            "Dari Penyimpanan Lokal / USB",
            "Reset ke Latar Gelap Default"
        )

        AlertDialog.Builder(this)
            .setTitle("Pengaturan Wallpaper")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showUrlWallpaperDialog()
                    1 -> {
                        try {
                            pickLocalWallpaper.launch(arrayOf("image/*"))
                        } catch (e: Exception) {
                            Toast.makeText(this, "File manager tidak ditemukan", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> resetWallpaper()
                }
            }
            .show()
    }

    private fun showUrlWallpaperDialog() {
        val input = EditText(this).apply {
            hint = "https://contoh.com/wallpaper.jpg"
            setPadding(40, 30, 40, 30)
        }

        AlertDialog.Builder(this)
            .setTitle("Masukkan URL Gambar")
            .setMessage("Tempel tautan langsung ke file gambar (.jpg / .png):")
            .setView(input)
            .setPositiveButton("Terapkan") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http")) {
                    downloadAndSaveWallpaper(url)
                } else {
                    Toast.makeText(this, "URL harus diawali http:// atau https://", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun downloadAndSaveWallpaper(imageUrl: String) {
        Toast.makeText(this, "Mengunduh wallpaper...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val conn = URL(imageUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.instanceFollowRedirects = true

                val bitmap = conn.inputStream.use { decodeSampledBitmap(it) }
                if (bitmap != null) {
                    saveBitmapToInternalStorage(bitmap)
                    mainHandler.post {
                        applyWallpaperWithFade(bitmap)
                        Toast.makeText(this, "Wallpaper berhasil diterapkan", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    mainHandler.post {
                        Toast.makeText(this, "Format gambar tidak didukung", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "Gagal mengunduh gambar dari URL", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveWallpaperFromUri(uri: Uri) {
        executor.execute {
            try {
                val bitmap = contentResolver.openInputStream(uri)?.use { decodeSampledBitmap(it) }
                if (bitmap != null) {
                    saveBitmapToInternalStorage(bitmap)
                    mainHandler.post {
                        applyWallpaperWithFade(bitmap)
                        Toast.makeText(this, "Wallpaper lokal diterapkan", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "Gagal membuka file gambar", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyWallpaperWithFade(bitmap: Bitmap) {
        bgWallpaper.alpha = 0f
        bgWallpaper.setImageBitmap(bitmap)
        bgWallpaper.animate().alpha(1f).setDuration(500).start()
    }

    private fun decodeSampledBitmap(inputStream: InputStream): Bitmap? {
        val bytes = inputStream.readBytes()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)

        var inSampleSize = 1
        val reqWidth = 1920
        val reqHeight = 1080
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    }

    private fun saveBitmapToInternalStorage(bitmap: Bitmap) {
        val file = File(filesDir, "custom_wallpaper.jpg")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
    }

    private fun loadSavedWallpaper() {
        val file = File(filesDir, "custom_wallpaper.jpg")
        if (file.exists()) {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            bgWallpaper.setImageBitmap(bitmap)
        }
    }

    private fun resetWallpaper() {
        val file = File(filesDir, "custom_wallpaper.jpg")
        if (file.exists()) file.delete()
        bgWallpaper.setImageDrawable(null)
        Toast.makeText(this, "Wallpaper dikembalikan ke default", Toast.LENGTH_SHORT).show()
    }

    // ==========================================
    // FITUR 4: SUSUN URUTAN, PIN & HIDE APPS
    // ==========================================
    private fun getSavedOrder(key: String): List<String> {
        val raw = prefs.getString(key, "") ?: ""
        return if (raw.isEmpty()) emptyList() else raw.split(",").filter { it.isNotEmpty() }
    }

    private fun saveOrder(key: String, list: List<AppItem>) {
        val joined = list.joinToString(",") { it.packageName }
        prefs.edit().putString(key, joined).apply()
    }

    private fun getPinnedPackages(): MutableSet<String> {
        return prefs.getStringSet("pinned_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun getHiddenPackages(): MutableSet<String> {
        return prefs.getStringSet("hidden_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun togglePinApp(pkgName: String) {
        val pinned = getPinnedPackages()
        if (pinned.contains(pkgName)) {
            pinned.remove(pkgName)
            Toast.makeText(this, "Dihapus dari Aplikasi Favorit", Toast.LENGTH_SHORT).show()
        } else {
            pinned.add(pkgName)
            // Tambahkan ke akhir urutan favorit
            val currentPinnedOrder = getSavedOrder("pinned_order").toMutableList()
            if (!currentPinnedOrder.contains(pkgName)) {
                currentPinnedOrder.add(pkgName)
                prefs.edit().putString("pinned_order", currentPinnedOrder.joinToString(",")).apply()
            }
            Toast.makeText(this, "Ditambahkan ke Aplikasi Favorit", Toast.LENGTH_SHORT).show()
        }
        prefs.edit().putStringSet("pinned_apps", pinned).apply()
        loadApps()
    }

    private fun hideApp(pkgName: String, label: String) {
        val hidden = getHiddenPackages()
        hidden.add(pkgName)

        val pinned = getPinnedPackages()
        pinned.remove(pkgName)

        prefs.edit()
            .putStringSet("hidden_apps", hidden)
            .putStringSet("pinned_apps", pinned)
            .apply()

        Toast.makeText(this, "$label disembunyikan", Toast.LENGTH_SHORT).show()
        loadApps()
    }

    private fun showUnhideDialog() {
        val hiddenSet = getHiddenPackages()
        if (hiddenSet.isEmpty()) {
            Toast.makeText(this, "Tidak ada aplikasi yang disembunyikan", Toast.LENGTH_SHORT).show()
            return
        }

        val hiddenItems = hiddenSet.map { pkg ->
            val label = allInstalledAppsCache[pkg]?.label ?: pkg
            Pair(pkg, label)
        }.sortedBy { it.second.lowercase() }

        val labels = hiddenItems.map { "Tampilkan kembali: ${it.second}" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Aplikasi Tersembunyi")
            .setItems(labels) { _, which ->
                val selected = hiddenItems[which]
                val updatedHidden = getHiddenPackages()
                updatedHidden.remove(selected.first)
                prefs.edit().putStringSet("hidden_apps", updatedHidden).apply()
                Toast.makeText(this, "${selected.second} ditampilkan kembali", Toast.LENGTH_SHORT).show()
                loadApps()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun startReorderMode(pkgName: String, isPinned: Boolean) {
        reorderingPackage = pkgName
        reorderingIsPinned = isPinned
        tvReorderBanner.visibility = View.VISIBLE

        val targetRv = if (isPinned) pinnedRecyclerView else recyclerView
        val adapter = targetRv.adapter as? AppAdapter ?: return
        val pos = adapter.apps.indexOfFirst { it.packageName == pkgName }

        adapter.notifyDataSetChanged()
        if (pos != -1) {
            targetRv.post {
                targetRv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
            }
        }
    }

    private fun stopReorderMode() {
        val wasPinned = reorderingIsPinned
        reorderingPackage = null
        tvReorderBanner.visibility = View.GONE

        val targetRv = if (wasPinned) pinnedRecyclerView else recyclerView
        (targetRv.adapter as? AppAdapter)?.notifyDataSetChanged()
        Toast.makeText(this, "Urutan aplikasi disimpan", Toast.LENGTH_SHORT).show()
    }

    private fun sortByCustomOrder(items: List<AppItem>, orderKey: String): MutableList<AppItem> {
        val savedOrder = getSavedOrder(orderKey)
        if (savedOrder.isEmpty()) {
            return items.sortedBy { it.label.lowercase() }.toMutableList()
        }
        val orderMap = savedOrder.withIndex().associate { it.value to it.index }
        return items.sortedWith(
            compareBy(
                { orderMap[it.packageName] ?: Int.MAX_VALUE },
                { it.label.lowercase() }
            )
        ).toMutableList()
    }

    private fun loadApps() {
        val pm = packageManager
        val appMap = mutableMapOf<String, AppItem>()

        val leanbackIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        }
        pm.queryIntentActivities(leanbackIntent, PackageManager.MATCH_ALL).forEach { info ->
            val pkg = info.activityInfo.packageName
            if (pkg != packageName) {
                val icon = info.activityInfo.loadBanner(pm) ?: info.loadIcon(pm)
                appMap[pkg] = AppItem(
                    label = info.loadLabel(pm).toString(),
                    packageName = pkg,
                    icon = icon
                )
            }
        }

        val standardIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        pm.queryIntentActivities(standardIntent, PackageManager.MATCH_ALL).forEach { info ->
            val pkg = info.activityInfo.packageName
            if (pkg != packageName && !appMap.containsKey(pkg)) {
                appMap[pkg] = AppItem(
                    label = info.loadLabel(pm).toString(),
                    packageName = pkg,
                    icon = info.loadIcon(pm)
                )
            }
        }

        pm.getInstalledApplications(PackageManager.MATCH_ALL).forEach { appInfo ->
            val pkg = appInfo.packageName
            if (pkg != packageName && !appMap.containsKey(pkg)) {
                val launchIntent = pm.getLeanbackLaunchIntentForPackage(pkg)
                    ?: pm.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    val icon = appInfo.loadBanner(pm) ?: appInfo.loadIcon(pm)
                    appMap[pkg] = AppItem(
                        label = appInfo.loadLabel(pm).toString(),
                        packageName = pkg,
                        icon = icon
                    )
                }
            }
        }

        allInstalledAppsCache = appMap

        val hiddenSet = getHiddenPackages()
        val visibleApps = appMap.values.filter { !hiddenSet.contains(it.packageName) }
        val pinnedSet = getPinnedPackages()

        val pinnedList = sortByCustomOrder(
            visibleApps.filter { pinnedSet.contains(it.packageName) },
            "pinned_order"
        )
        val regularList = sortByCustomOrder(
            visibleApps.filter { !pinnedSet.contains(it.packageName) },
            "regular_order"
        )

        if (pinnedList.isNotEmpty()) {
            pinnedSection.visibility = View.VISIBLE
            pinnedRecyclerView.adapter = AppAdapter(
                apps = pinnedList,
                isPinnedSection = true,
                onClick = { app ->
                    if (reorderingPackage != null) stopReorderMode() else launchApp(app.packageName)
                },
                onLongClick = { app -> showAppOptions(app, isPinned = true) }
            )
        } else {
            pinnedSection.visibility = View.GONE
        }

        recyclerView.adapter = AppAdapter(
            apps = regularList,
            isPinnedSection = false,
            onClick = { app ->
                if (reorderingPackage != null) stopReorderMode() else launchApp(app.packageName)
            },
            onLongClick = { app -> showAppOptions(app, isPinned = false) }
        )
    }

    private fun launchApp(pkgName: String) {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(pkgName)
            ?: packageManager.getLaunchIntentForPackage(pkgName)
        if (intent != null) {
            startActivity(intent)
        }
    }

    private fun showAppOptions(app: AppItem, isPinned: Boolean) {
        val pinOption = if (isPinned) "Lepas dari Favorit (Unpin)" else "Sematkan ke Favorit (Pin)"
        val options = arrayOf(
            "Susun Urutan (Geser Kiri/Kanan)",
            pinOption,
            "Sembunyikan Aplikasi (Hide)",
            "Buka Aplikasi",
            "Info Aplikasi (Force Stop / Cache)"
        )

        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startReorderMode(app.packageName, isPinned)
                    1 -> togglePinApp(app.packageName)
                    2 -> hideApp(app.packageName, app.label)
                    3 -> launchApp(app.packageName)
                    4 -> {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", app.packageName, null)
                        }
                        startActivity(intent)
                    }
                }
            }
            .show()
    }

    inner class AppAdapter(
        val apps: MutableList<AppItem>,
        private val isPinnedSection: Boolean,
        private val onClick: (AppItem) -> Unit,
        private val onLongClick: (AppItem) -> Unit
    ) : RecyclerView.Adapter<AppAdapter.AppViewHolder>() {

        inner class AppViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.app_icon)
            val label: TextView = view.findViewById(R.id.app_label)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app, parent, false)
            return AppViewHolder(view)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            val app = apps[position]
            val isBeingReordered = (reorderingPackage == app.packageName)

            holder.label.text = if (isBeingReordered) "◀ ${app.label} ▶" else app.label
            holder.label.setTextColor(if (isBeingReordered) Color.parseColor("#38BDF8") else Color.parseColor("#F1F5F9"))
            holder.icon.setImageDrawable(app.icon)

            // Efek Animasi Fokus Spring Overshoot
            holder.itemView.setOnFocusChangeListener { view, hasFocus ->
                val scale = if (hasFocus || isBeingReordered) 1.09f else 1.0f
                val elevation = if (hasFocus || isBeingReordered) 12f else 0f
                view.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .translationZ(elevation)
                    .setDuration(180)
                    .setInterpolator(OvershootInterpolator(1.5f))
                    .start()
            }

            // Kontrol D-Pad saat Mode Susun Urutan aktif
            holder.itemView.setOnKeyListener { _, keyCode, event ->
                if (isBeingReordered && event.action == KeyEvent.ACTION_DOWN) {
                    val currentPos = holder.bindingAdapterPosition
                    if (currentPos == RecyclerView.NO_POSITION) return@setOnKeyListener false

                    val targetPos = when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> currentPos - 1
                        KeyEvent.KEYCODE_DPAD_RIGHT -> currentPos + 1
                        KeyEvent.KEYCODE_DPAD_UP -> currentPos - 5
                        KeyEvent.KEYCODE_DPAD_DOWN -> currentPos + 5
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            stopReorderMode()
                            return@setOnKeyListener true
                        }
                        else -> return@setOnKeyListener false
                    }

                    if (targetPos in apps.indices) {
                        Collections.swap(apps, currentPos, targetPos)
                        notifyItemMoved(currentPos, targetPos)
                        val orderKey = if (isPinnedSection) "pinned_order" else "regular_order"
                        saveOrder(orderKey, apps)
                    }
                    return@setOnKeyListener true
                }
                false
            }

            holder.itemView.setOnClickListener { onClick(app) }
            holder.itemView.setOnLongClickListener {
                onLongClick(app)
                true
            }
        }

        override fun getItemCount(): Int = apps.size
    }
}