package com.flexclash.android.core

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置档本地存储。
 *
 * 用 SharedPreferences + JSON 而非引入 Room/DataStore：当前只有个位数的配置档，
 * 一次性 JSON 读写足够，且不引入额外依赖与后台线程成本。
 * 若 V1.3 需要按订阅分组或按更新时间排序，再评估迁移到 Room。
 */
class ProfileStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 当前生效的配置档 id；null 表示仍在使用内置最小配置。 */
    var activeId: String?
        get() = prefs.getString(KEY_ACTIVE, null)
        set(value) = prefs.edit { putString(KEY_ACTIVE, value) }

    fun list(): List<ProfileImporter.ProfileRecord> {
        val raw = prefs.getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    add(
                        ProfileImporter.ProfileRecord(
                            id = o.getString("id"),
                            name = o.getString("name"),
                            originUrl = o.getString("url"),
                            fileName = o.getString("file"),
                            updatedAtMillis = o.getLong("updatedAt"),
                        ),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    fun upsert(record: ProfileImporter.ProfileRecord) {
        val all = list().filterNot { it.id == record.id } + record
        persist(all)
    }

    fun remove(id: String) {
        persist(list().filterNot { it.id == id })
        if (activeId == id) activeId = null
    }

    private fun persist(records: List<ProfileImporter.ProfileRecord>) {
        val array = JSONArray()
        records.forEach { r ->
            array.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("name", r.name)
                    put("url", r.originUrl)
                    put("file", r.fileName)
                    put("updatedAt", r.updatedAtMillis)
                },
            )
        }
        prefs.edit { putString(KEY_LIST, array.toString()) }
    }

    private companion object {
        const val PREFS_NAME = "flexclash_profiles"
        const val KEY_LIST = "list"
        const val KEY_ACTIVE = "active"
    }
}