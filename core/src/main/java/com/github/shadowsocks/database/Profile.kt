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

import android.annotation.TargetApi
import android.net.Uri
import android.os.Parcelable
import android.util.Base64
import android.util.LongSparseArray
import androidx.core.net.toUri
import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.TypeConverter
import androidx.room.Update
import com.github.shadowsocks.plugin.PluginConfiguration
import com.github.shadowsocks.plugin.PluginOptions
import com.github.shadowsocks.preference.DataStore
import com.github.shadowsocks.utils.Key
import com.github.shadowsocks.utils.parsePort
import kotlinx.parcelize.Parcelize
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import timber.log.Timber
import java.io.Serializable
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

@Entity
@Parcelize
data class Profile(
        @PrimaryKey(autoGenerate = true)
        var id: Long = 0,

        // user configurable fields
        var name: String? = "",

        var host: String = "example.shadowsocks.org",
        var remotePort: Int = 8388,
        var password: String = "u1rRWTssNv0p",
        var method: String = "aes-256-cfb",

        var route: String = "all",
        var remoteDns: String = "dns.google",
        var proxyApps: Boolean = false,
        var bypass: Boolean = false,
        var udpdns: Boolean = false,
        var ipv6: Boolean = false,
        @TargetApi(28)
        var metered: Boolean = false,
        var individual: String = "",
        var plugin: String? = null,
        var udpFallback: Long? = null,
        var routingRuleId: Long? = null,

        // managed fields
        var subscription: SubscriptionStatus = SubscriptionStatus.UserConfigured,
        var tx: Long = 0,
        var rx: Long = 0,
        var userOrder: Long = 0,

        @Ignore // not persisted in db, only used by direct boot
        var dirty: Boolean = false
) : Parcelable, Serializable {
    enum class SubscriptionStatus(val persistedValue: Int) {
        UserConfigured(0),
        Active(1),
        /**
         * This profile is no longer present in subscriptions.
         */
        Obsolete(2),
        ;

        companion object {
            @JvmStatic
            @TypeConverter
            fun of(value: Int) = entries.single { it.persistedValue == value }
            @JvmStatic
            @TypeConverter
            fun toInt(status: SubscriptionStatus) = status.persistedValue
        }
    }

    companion object {
        private const val serialVersionUID = 1L
        private val pattern =
                """(?i)ss://[-a-zA-Z0-9+&@#/%?=.~*'()|!:,;_\[\]]*[-a-zA-Z0-9+&@#/%=.~*'()|\[\]]""".toRegex()
        private val userInfoPattern = "^(.+?):(.*)$".toRegex()
        private val legacyPattern = "^(.+?):(.*)@(.+?):(\\d+?)$".toRegex()

        fun findAllUrls(data: CharSequence?, feature: Profile? = null) = pattern.findAll(data ?: "").map {
            val uri = it.value.toUri()
            try {
                if (uri.userInfo == null) {
                    val match = legacyPattern.matchEntire(String(Base64.decode(uri.host, Base64.NO_PADDING)))
                    if (match != null) {
                        val profile = Profile()
                        feature?.copyFeatureSettingsTo(profile)
                        profile.method = match.groupValues[1].lowercase(Locale.ENGLISH)
                        profile.password = match.groupValues[2]
                        profile.host = match.groupValues[3]
                        profile.remotePort = match.groupValues[4].toInt()
                        profile.plugin = uri.getQueryParameter(Key.plugin)
                        profile.name = uri.fragment
                        profile
                    } else {
                        Timber.e("Unrecognized ss:// URI")
                        null
                    }
                } else {
                    val match = userInfoPattern.matchEntire(String(Base64.decode(uri.userInfo,
                            Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)))
                    if (match != null) {
                        val profile = Profile()
                        feature?.copyFeatureSettingsTo(profile)
                        profile.method = match.groupValues[1]
                        profile.password = match.groupValues[2]
                        // bug in Android: https://code.google.com/p/android/issues/detail?id=192855
                        try {
                            val javaURI = URI(it.value)
                            profile.host = javaURI.host ?: ""
                            if (profile.host.firstOrNull() == '[' && profile.host.lastOrNull() == ']') {
                                profile.host = profile.host.substring(1, profile.host.length - 1)
                            }
                            profile.remotePort = javaURI.port
                            profile.plugin = uri.getQueryParameter(Key.plugin)
                            profile.name = uri.fragment ?: ""
                            profile
                        } catch (e: URISyntaxException) {
                            Timber.e("Invalid ss:// URI")
                            null
                        }
                    } else {
                        Timber.e("Unknown user info in ss:// URI")
                        null
                    }
                }
            } catch (e: IllegalArgumentException) {
                Timber.e("Invalid base64 detected in ss:// URI")
                null
            }
        }.filterNotNull()

        private class JsonParser(private val feature: Profile? = null) : ArrayList<Profile>() {
            val fallbackMap = mutableMapOf<Profile, Profile>()
            val routingRules = LinkedHashMap<Long, RoutingRule>()
            val routingRuleRefMap = mutableMapOf<Profile, Long>()

            private fun tryParse(json: JSONObject, fallback: Boolean = false): Profile? {
                val host = json.optString("server")
                if (host.isNullOrEmpty()) return null
                val remotePort = json.optInt("server_port")
                if (remotePort <= 0) return null
                val password = json.optString("password")
                if (password.isNullOrEmpty()) return null
                val method = json.optString("method")
                if (method.isNullOrEmpty()) return null
                return Profile().also {
                    it.host = host
                    it.remotePort = remotePort
                    it.password = password
                    it.method = method
                }.apply {
                    feature?.copyFeatureSettingsTo(this)
                    val id = json.optString("plugin")
                    if (!id.isNullOrEmpty()) {
                        plugin = PluginOptions(id, json.optString("plugin_opts")).toString(false)
                    }
                    name = json.optString("remarks")
                    route = json.optString("route", route)
                    if (fallback) return@apply
                    remoteDns = json.optString("remote_dns", remoteDns)
                    ipv6 = json.optBoolean("ipv6", ipv6)
                    metered = json.optBoolean("metered", metered)
                    json.optJSONObject("proxy_apps")?.also { obj ->
                        proxyApps = obj.optBoolean("enabled", proxyApps)
                        bypass = obj.optBoolean("bypass", bypass)
                        individual = obj.optJSONArray("android_list")?.let {
                            0.until(it.length()).joinToString("\n", transform = it::optString)
                        } ?: individual
                    }
                    udpdns = json.optBoolean("udpdns", udpdns)
                    if (json.has("routing_rule_id") && !json.isNull("routing_rule_id")) {
                        val refId = json.optLong("routing_rule_id", -1L)
                        if (refId > 0) routingRuleRefMap[this] = refId
                    } else {
                        routingRuleId = null
                    }
                    json.optJSONObject("udp_fallback")?.let { tryParse(it, true) }?.also { fallbackMap[this] = it }
                }
            }

            fun process(json: Any?) {
                when (json) {
                    is JSONObject -> {
                        val profile = tryParse(json)
                        if (profile != null) {
                            add(profile)
                        } else {
                            json.optJSONArray("routing_rules")?.let { arr ->
                                0.until(arr.length()).forEach { idx ->
                                    arr.optJSONObject(idx)?.let(RoutingRule::fromJson)?.also { rule ->
                                        if (rule.id > 0) routingRules[rule.id] = rule
                                    }
                                }
                            }
                            json.keys().forEach { key ->
                                if (key != "routing_rules") process(json.opt(key))
                            }
                        }
                    }
                    is JSONArray -> 0.until(json.length()).forEach { process(json.opt(it)) }
                    // ignore other types
                }
            }

            fun finalize(create: (Profile) -> Profile) {
                if (fallbackMap.isEmpty()) return
                val profiles = ProfileManager.getAllProfiles() ?: emptyList()
                for ((profile, fallback) in fallbackMap) {
                    val match = profiles.firstOrNull {
                        fallback.host == it.host && fallback.remotePort == it.remotePort &&
                                fallback.password == it.password && fallback.method == it.method &&
                                it.plugin.isNullOrEmpty()
                    }
                    profile.udpFallback = (match ?: create(fallback)).id
                    ProfileManager.updateProfile(profile)
                }
            }
        }

        fun parseJson(
            json: String,
            feature: Profile? = null,
            createRoutingRule: ((RoutingRule) -> RoutingRule)? = null,
            create: (Profile) -> Profile
        ) {
            JsonParser(feature).run {
                JSONTokener(json).apply { while (more()) process(nextValue()) }
                val ruleIdMap = mutableMapOf<Long, Long>()
                if (createRoutingRule != null) {
                    for ((exportedId, rule) in routingRules) {
                        val created = createRoutingRule(rule.copy(id = 0))
                        ruleIdMap[exportedId] = created.id
                    }
                }
                for (i in indices) {
                    val refId = routingRuleRefMap[this[i]]
                    this[i].routingRuleId = if (refId != null) ruleIdMap[refId] else null
                    val fallback = fallbackMap.remove(this[i])
                    this[i] = create(this[i])
                    fallback?.also { fallbackMap[this[i]] = it }
                }
                finalize(create)
            }
        }
    }

    @androidx.room.Dao
    interface Dao {
        @Query("SELECT * FROM `Profile` WHERE `id` = :id")
        operator fun get(id: Long): Profile?

        @Query("SELECT * FROM `Profile` WHERE `Subscription` != 2 ORDER BY `userOrder`")
        fun listActive(): List<Profile>

        @Query("SELECT * FROM `Profile`")
        fun listAll(): List<Profile>

        @Query("SELECT MAX(`userOrder`) + 1 FROM `Profile`")
        fun nextOrder(): Long?

        @Query("SELECT 1 FROM `Profile` LIMIT 1")
        fun isNotEmpty(): Boolean

        @Insert
        fun create(value: Profile): Long

        @Update
        fun update(value: Profile): Int

        @Query("DELETE FROM `Profile` WHERE `id` = :id")
        fun delete(id: Long): Int

        @Query("SELECT * FROM `Profile` WHERE `routingRuleId` = :routingRuleId")
        fun listByRoutingRule(routingRuleId: Long): List<Profile>

        @Query("SELECT COUNT(*) FROM `Profile` WHERE `routingRuleId` = :routingRuleId")
        fun countByRoutingRule(routingRuleId: Long): Int

        @Query("DELETE FROM `Profile`")
        fun deleteAll(): Int
    }

    val formattedAddress get() = (if (host.contains(":")) "[%s]:%d" else "%s:%d").format(host, remotePort)
    val formattedName get() = if (name.isNullOrEmpty()) formattedAddress else name!!

    fun resolveRouting(ruleLookup: (Long) -> RoutingRule?): EffectiveRouting {
        val rule = routingRuleId?.let(ruleLookup)
        return rule?.toEffectiveRouting() ?: EffectiveRouting(route, proxyApps, bypass, individual)
    }

    fun effectiveRouting(): EffectiveRouting = resolveRouting { RoutingRuleManager.getRoutingRule(it) }

    fun copyFeatureSettingsTo(profile: Profile) {
        profile.route = route
        profile.ipv6 = ipv6
        profile.metered = metered
        profile.proxyApps = proxyApps
        profile.bypass = bypass
        profile.individual = individual
        profile.udpdns = udpdns
        profile.routingRuleId = routingRuleId
    }

    fun toUri(): Uri {
        val auth = Base64.encodeToString("$method:$password".toByteArray(),
                Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
        val wrappedHost = if (host.contains(':')) "[$host]" else host
        val builder = Uri.Builder()
                .scheme("ss")
                .encodedAuthority("$auth@$wrappedHost:$remotePort")
        val configuration = PluginConfiguration(plugin ?: "")
        if (configuration.selected.isNotEmpty()) {
            builder.appendQueryParameter(Key.plugin, configuration.getOptions().toString(false))
        }
        if (!name.isNullOrEmpty()) builder.fragment(name)
        return builder.build()
    }

    override fun toString() = toUri().toString()

    fun toJson(
        profiles: LongSparseArray<Profile>? = null,
        routingRuleLookup: ((Long) -> RoutingRule?) = { RoutingRuleManager.getRoutingRule(it) }
    ): JSONObject = toJsonInternal(
        fallbackLookup = profiles?.let { { id -> it.get(id) } },
        routingRuleLookup = routingRuleLookup,
    )

    fun toJson(
        profiles: Map<Long, Profile>,
        routingRuleLookup: ((Long) -> RoutingRule?) = { RoutingRuleManager.getRoutingRule(it) }
    ): JSONObject = toJsonInternal(
        fallbackLookup = profiles::get,
        routingRuleLookup = routingRuleLookup,
    )

    private fun toJsonInternal(
        fallbackLookup: ((Long) -> Profile?)?,
        routingRuleLookup: (Long) -> RoutingRule?
    ): JSONObject = JSONObject().apply {
        put("server", host)
        put("server_port", remotePort)
        put("password", password)
        put("method", method)
        if (fallbackLookup == null) return@apply
        val effective = resolveRouting(routingRuleLookup)
        PluginConfiguration(plugin ?: "").getOptions().also {
            if (it.id.isNotEmpty()) {
                put("plugin", it.id)
                put("plugin_opts", it.toString())
            }
        }
        put("remarks", name)
        put("route", effective.route)
        put("remote_dns", remoteDns)
        put("ipv6", ipv6)
        put("metered", metered)
        put("proxy_apps", JSONObject().apply {
            put("enabled", effective.proxyApps)
            if (effective.proxyApps) {
                put("bypass", effective.bypass)
                // android_ prefix is used because package names are Android specific
                put("android_list", JSONArray(effective.individual.split("\n")))
            }
        })
        put("udpdns", udpdns)
        val boundRuleId = routingRuleId
        if (boundRuleId != null && routingRuleLookup(boundRuleId) != null) {
            put("routing_rule_id", boundRuleId)
        }
        val fallback = fallbackLookup(udpFallback ?: return@apply)
        if (fallback != null && fallback.plugin.isNullOrEmpty()) fallback.toJson().also { put("udp_fallback", it) }
    }

    fun serialize() {
        DataStore.editingId = id
        DataStore.privateStore.putString(Key.name, name)
        DataStore.privateStore.putString(Key.host, host)
        DataStore.privateStore.putString(Key.remotePort, remotePort.toString())
        DataStore.privateStore.putString(Key.password, password)
        DataStore.privateStore.putString(Key.route, route)
        DataStore.privateStore.putString(Key.remoteDns, remoteDns)
        DataStore.privateStore.putString(Key.method, method)
        DataStore.proxyApps = proxyApps
        DataStore.bypass = bypass
        DataStore.privateStore.putBoolean(Key.udpdns, udpdns)
        DataStore.privateStore.putBoolean(Key.ipv6, ipv6)
        DataStore.privateStore.putBoolean(Key.metered, metered)
        DataStore.individual = individual
        DataStore.plugin = plugin ?: ""
        DataStore.udpFallback = udpFallback
        DataStore.routingRuleId = routingRuleId
        DataStore.privateStore.remove(Key.dirty)
    }

    fun deserialize() {
        check(id == 0L || DataStore.editingId == id)
        DataStore.editingId = null
        // It's assumed that default values are never used, so 0/false/null is always used even if that isn't the case
        name = DataStore.privateStore.getString(Key.name) ?: ""
        // It's safe to trim the hostname, as we expect no leading or trailing whitespaces here
        host = (DataStore.privateStore.getString(Key.host) ?: "").trim()
        remotePort = parsePort(DataStore.privateStore.getString(Key.remotePort), 8388, 1)
        password = DataStore.privateStore.getString(Key.password) ?: ""
        method = DataStore.privateStore.getString(Key.method) ?: ""
        route = DataStore.privateStore.getString(Key.route) ?: ""
        remoteDns = DataStore.privateStore.getString(Key.remoteDns) ?: ""
        proxyApps = DataStore.proxyApps
        bypass = DataStore.bypass
        udpdns = DataStore.privateStore.getBoolean(Key.udpdns, false)
        ipv6 = DataStore.privateStore.getBoolean(Key.ipv6, false)
        metered = DataStore.privateStore.getBoolean(Key.metered, false)
        individual = DataStore.individual
        plugin = DataStore.plugin
        udpFallback = DataStore.udpFallback
        routingRuleId = DataStore.routingRuleId
    }
}
