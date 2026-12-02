package com.vscodroid.webview

import android.content.SharedPreferences
import java.util.Collections

/**
 * A preferences file that lives in memory, with the two properties of the real one that matter to
 * a record kept in it: what a read hands back is not for changing (the real file returns its own set,
 * and a caller that edits it changes the stored value without writing), and what one editor stages is
 * written as one transaction.
 *
 * Every transaction is written down in [transactions], with whether it was made to the disk before the
 * call returned (`commit`) or left for later (`apply`), so a case can say what was written together and
 * how.
 */
internal class InMemoryPreferences : SharedPreferences {
    private val values = HashMap<String, Any>()

    /** One editor's writes: the keys it staged, and whether the caller waited for the disk. */
    class Transaction(val keys: Set<String>, val committed: Boolean)

    val transactions = mutableListOf<Transaction>()

    /** Every key that was ever written, in the order the writes were made. */
    val writes: List<String>
        get() = transactions.flatMap { it.keys }

    override fun getAll(): MutableMap<String, *> = HashMap(values)

    override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (values[key] as? Set<String>)?.let { Collections.unmodifiableSet(HashSet(it)) } ?: defValues

    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = key in values

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val staged = LinkedHashMap<String, Any?>()
        private var clear = false

        private fun stage(key: String, value: Any?) = apply { staged[key] = value }

        override fun putString(key: String, value: String?) = stage(key, value)
        override fun putStringSet(key: String, values: MutableSet<String>?) = stage(key, values?.toSet())
        override fun putInt(key: String, value: Int) = stage(key, value)
        override fun putLong(key: String, value: Long) = stage(key, value)
        override fun putFloat(key: String, value: Float) = stage(key, value)
        override fun putBoolean(key: String, value: Boolean) = stage(key, value)
        override fun remove(key: String) = stage(key, null)
        override fun clear() = apply { clear = true }

        override fun commit(): Boolean {
            write(committed = true)
            return true
        }

        override fun apply() = write(committed = false)

        private fun write(committed: Boolean) {
            synchronized(this@InMemoryPreferences) {
                if (clear) values.clear()
                for ((key, value) in staged) {
                    if (value == null) values.remove(key) else values[key] = value
                }
                transactions += Transaction(staged.keys.toSet(), committed)
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
}
