/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2017 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package com.github.shadowsocks.database

import android.os.Parcelable
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.github.shadowsocks.acl.Acl
import com.github.shadowsocks.preference.DataStore
import com.github.shadowsocks.utils.Key
import kotlinx.parcelize.Parcelize
import org.json.JSONArray
import org.json.JSONObject
import java.io.Serializable

data class EffectiveRouting(
    val route: String,
    val proxyApps: Boolean,
    val bypass: Boolean,
    val individual: String,
) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

@Entity
@Parcelize
data class RoutingRule(
    @PrimaryKey(autoGenerate = true)
    var id: Long = 0,
    var name: String = "",
    var route: String = Acl.ALL,
    var proxyApps: Boolean = false,
    var bypass: Boolean = false,
    var individual: String = "",
) : Parcelable, Serializable {
    companion object {
        private const val serialVersionUID = 1L

        fun fromJson(json: JSONObject): RoutingRule? {
            val name = json.optString("name")
            if (name.isNullOrEmpty()) return null
            return RoutingRule().apply {
                id = json.optLong("id", 0)
                this.name = name
                route = json.optString("route", route)
                json.optJSONObject("proxy_apps")?.also { obj ->
                    proxyApps = obj.optBoolean("enabled", proxyApps)
                    bypass = obj.optBoolean("bypass", bypass)
                    individual = obj.optJSONArray("android_list")?.let {
                        0.until(it.length()).joinToString("\n", transform = it::optString)
                    } ?: individual
                }
            }
        }
    }

    @androidx.room.Dao
    interface Dao {
        @Query("SELECT * FROM `RoutingRule` WHERE `id` = :id")
        operator fun get(id: Long): RoutingRule?

        @Query("SELECT * FROM `RoutingRule` ORDER BY `id`")
        fun listAll(): List<RoutingRule>

        @Insert
        fun create(value: RoutingRule): Long

        @Update
        fun update(value: RoutingRule): Int

        @Query("DELETE FROM `RoutingRule` WHERE `id` = :id")
        fun delete(id: Long): Int

        @Query("DELETE FROM `RoutingRule`")
        fun deleteAll(): Int
    }

    fun toEffectiveRouting() = EffectiveRouting(route, proxyApps, bypass, individual)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("route", route)
        put("proxy_apps", JSONObject().apply {
            put("enabled", proxyApps)
            if (proxyApps) {
                put("bypass", bypass)
                put("android_list", JSONArray(if (individual.isEmpty()) emptyList<String>() else individual.split("\n")))
            }
        })
    }

    fun serialize() {
        DataStore.privateStore.putString(Key.routingRuleName, name)
        DataStore.privateStore.putString(Key.route, route)
        DataStore.proxyApps = proxyApps
        DataStore.bypass = bypass
        DataStore.individual = individual
        DataStore.privateStore.remove(Key.dirty)
    }

    fun deserialize() {
        name = (DataStore.privateStore.getString(Key.routingRuleName) ?: "").trim()
        route = DataStore.privateStore.getString(Key.route) ?: Acl.ALL
        proxyApps = DataStore.proxyApps
        bypass = DataStore.bypass
        individual = DataStore.individual
    }
}
