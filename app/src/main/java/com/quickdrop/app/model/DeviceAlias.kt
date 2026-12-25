package com.quickdrop.app.model

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.security.SecureRandom
import java.util.UUID

/**
 * Generates and persists a fun, recognizable English fruit/food alias
 * uniquely per physical device (mixing ANDROID_ID + SecureRandom).
 */
object DeviceAlias {

    private const val PREFS_NAME = "quickdrop_device_prefs"
    private const val KEY_ALIAS = "device_alias_en"
    private const val KEY_ID = "device_id"
    private val secureRandom = SecureRandom()

    private val ALIASES = listOf(
        "🥭 Golden Mango",
        "🍓 Sweet Berry",
        "🥑 Fresh Avocado",
        "🍉 Crisp Melon",
        "🧋 Boba Tea",
        "🍜 Warm Ramen",
        "🥐 Butter Croissant",
        "🍍 Sunny Pineapple",
        "🍑 Juicy Peach",
        "🍊 Citrus Orange",
        "🥟 Hot Dumpling",
        "🍇 Dark Grape",
        "🥥 Fresh Coconut",
        "🍋 Zesty Lemon",
        "🍒 Red Cherry",
        "🍌 Sweet Banana",
        "🍏 Green Apple",
        "🍐 Honey Pear",
        "🥝 Wild Kiwi",
        "🍰 Shortcake",
        "🍡 Soft Mochi",
        "🍣 Fresh Sushi",
        "🍕 Hot Pizza",
        "🌮 Crispy Taco",
        "🍧 Shaved Ice",
        "🍮 Caramel Flan",
        "🍈 Honeydew",
        "🥨 Warm Pretzel"
    )

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_ID, null)
        if (!existing.isNullOrBlank()) return existing

        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val rand = UUID.randomUUID().toString().replace("-", "").take(6)
        val created = "${androidId.take(6)}_$rand"
        prefs.edit().putString(KEY_ID, created).apply()
        return created
    }

    @SuppressLint("HardwareIds")
    fun getAlias(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_ALIAS, null)
        if (!existing.isNullOrBlank()) return existing

        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val seed = (androidId.hashCode().toLong() xor secureRandom.nextLong())
        val index = ((seed % ALIASES.size) + ALIASES.size).toInt() % ALIASES.size
        val picked = ALIASES[index]
        prefs.edit().putString(KEY_ALIAS, picked).apply()
        return picked
    }

    fun randomizeAlias(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getString(KEY_ALIAS, null)
        val candidates = ALIASES.filter { it != current }
        val next = candidates[secureRandom.nextInt(candidates.size)]
        prefs.edit().putString(KEY_ALIAS, next).apply()
        return next
    }
}
