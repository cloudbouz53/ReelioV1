package com.boz.reeliov1.data

import android.content.SharedPreferences

/** In-memory SharedPreferences: commit() applies atomically and can be made to fail. */
class MemoryPreferences(val values: MutableMap<String, Any?> = linkedMapOf()) : SharedPreferences {
    var failCommits = false
    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String, defValue: Int) = defValue
    override fun getLong(key: String, defValue: Long) = defValue
    override fun getFloat(key: String, defValue: Float) = defValue
    override fun getBoolean(key: String, defValue: Boolean) = defValue
    override fun contains(key: String) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = linkedMapOf<String, Any?>()
        private val removes = linkedSetOf<String>()
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putStringSet(key: String, v: MutableSet<String>?) = this
        override fun putInt(key: String, v: Int) = this
        override fun putLong(key: String, v: Long) = this
        override fun putFloat(key: String, v: Float) = this
        override fun putBoolean(key: String, v: Boolean) = this
        override fun remove(key: String) = apply { removes += key }
        override fun clear() = apply { removes += values.keys }
        override fun commit(): Boolean {
            if (failCommits) return false
            removes.forEach(values::remove)
            values.putAll(puts)
            return true
        }
        override fun apply() { commit() }
    }
}
