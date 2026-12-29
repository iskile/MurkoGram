package tw.nekomimi.nekogram.summary

import android.content.Context
import okhttp3.Request
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The official rates of the National Bank of Ukraine, loaded once a day while something is asked. The request is the same for
 * everyone: it says nothing about the user, the chats or the currencies in them. Without the rates the sums just stay as they are.
 */
object ExchangeRates {

    private const val URL = "https://bank.gov.ua/NBUStatService/v1/statdirectory/exchange?json"
    private const val MAX_BYTES = 256L * 1024
    private const val RETRY_MS = 10L * 60 * 1000
    // the date is told with the rates, but such old ones only mislead
    private const val MAX_AGE_MS = 10L * 24 * 60 * 60 * 1000

    // not in the settings: a change there makes a copy of them in the cloud
    private val preferences by lazy { ApplicationLoader.applicationContext.getSharedPreferences("ai_rates", Context.MODE_PRIVATE) }
    private var rates: Currencies.Rates? = null
    private var loading = false
    private var failedAt = 0L

    /** Loads the rates when they are not of this day. They are used from the next answer on. UI thread. */
    @JvmStatic
    fun refresh() {
        val now = System.currentTimeMillis()
        if (NekoConfig.aiCurrency.isEmpty() || loading || now - failedAt in 0 until RETRY_MS || isOfToday(now)) {
            return
        }
        loading = true
        Thread({
            val json = try {
                load()
            } catch (e: Exception) {
                FileLog.e(e)
                null
            }
            AndroidUtilities.runOnUIThread {
                loading = false
                if (json == null) {
                    failedAt = now
                } else {
                    rates = null
                    preferences.edit().putString("rates", json).putString("day", getDay(now)).putLong("at", now).apply()
                }
            }
        }, "ExchangeRates").start()
    }

    /** The clock of the phone can have been wrong when they were loaded. */
    private fun isOfToday(now: Long): Boolean = preferences.getString("day", "") == getDay(now) && preferences.getLong("at", 0) <= now

    @JvmStatic
    fun getChoice(): List<String> = Currencies.CHOICE

    /** What a model needs to add the sums in the currency of the user, empty if there are none in another one. UI thread. */
    @JvmStatic
    fun describe(question: String?, texts: List<String>): String {
        if (NekoConfig.aiCurrency.isEmpty() || System.currentTimeMillis() - preferences.getLong("at", 0) !in 0..MAX_AGE_MS) {
            return ""
        }
        return try {
            val known = rates ?: Currencies.parse(preferences.getString("rates", "[]")!!).also { rates = it }
            Currencies.describe(question, texts, known, NekoConfig.aiCurrency)
        } catch (e: Exception) {
            FileLog.e(e)
            ""
        }
    }

    /** Of the bank: it is the day that the rates are for. */
    private fun getDay(time: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Europe/Kyiv") }.format(Date(time))

    private fun load(): String = AiClient.httpClient.newCall(Request.Builder().url(URL).build()).execute().use { response ->
        val source = response.body.source()
        if (!response.isSuccessful || source.request(MAX_BYTES + 1)) {
            throw IOException("Rates: HTTP ${response.code}")
        }
        val json = source.readUtf8()
        if (Currencies.parse(json).isEmpty) {
            throw IOException("Rates: nothing in the answer")
        }
        json
    }
}
