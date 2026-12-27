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

import com.github.shadowsocks.acl.Acl
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingRuleTest {
    @Test
    fun resolveRoutingUnboundUsesOwnFields() {
        val profile = Profile(
            id = 1,
            name = "Node A",
            route = Acl.BYPASS_CHN,
            proxyApps = true,
            bypass = true,
            individual = "com.example.a\ncom.example.b",
            routingRuleId = null,
        )
        val effective = profile.resolveRouting { null }
        assertEquals(Acl.BYPASS_CHN, effective.route)
        assertTrue(effective.proxyApps)
        assertTrue(effective.bypass)
        assertEquals("com.example.a\ncom.example.b", effective.individual)
    }

    @Test
    fun resolveRoutingBoundUsesSharedRuleAndReflectsUpdates() {
        val rules = mutableMapOf(
            10L to RoutingRule(
                id = 10L,
                name = "Work",
                route = Acl.BYPASS_LAN_CHN,
                proxyApps = true,
                bypass = false,
                individual = "com.work.app",
            )
        )
        val node1 = Profile(id = 1, name = "Node 1", route = Acl.ALL, routingRuleId = 10L)
        val node2 = Profile(id = 2, name = "Node 2", route = Acl.GFWLIST, routingRuleId = 10L)

        assertEquals(Acl.BYPASS_LAN_CHN, node1.resolveRouting(rules::get).route)
        assertEquals("com.work.app", node2.resolveRouting(rules::get).individual)

        // Update the shared rule once; both bound profiles immediately reflect the new routing.
        rules[10L] = rules[10L]!!.copy(
            route = Acl.CUSTOM_RULES,
            proxyApps = true,
            bypass = true,
            individual = "com.work.app\ncom.chat.app",
        )

        val eff1 = node1.resolveRouting(rules::get)
        val eff2 = node2.resolveRouting(rules::get)
        assertEquals(eff1, eff2)
        assertEquals(Acl.CUSTOM_RULES, eff1.route)
        assertTrue(eff1.bypass)
        assertEquals("com.work.app\ncom.chat.app", eff1.individual)
    }

    @Test
    fun resolveRoutingMissingRuleFallsBackToOwnFields() {
        val profile = Profile(
            id = 1,
            route = Acl.BYPASS_LAN,
            proxyApps = false,
            routingRuleId = 999L,
        )
        val effective = profile.resolveRouting { null }
        assertEquals(Acl.BYPASS_LAN, effective.route)
        assertFalse(effective.proxyApps)
    }

    @Test
    fun detachProfilesFromRuleFlattensRoutingAndClearsBinding() {
        val rule = RoutingRule(
            id = 5L,
            name = "Shared",
            route = Acl.BYPASS_LAN_CHN,
            proxyApps = true,
            bypass = true,
            individual = "com.pkg.one\ncom.pkg.two",
        )
        val p1 = Profile(id = 1, name = "P1", route = Acl.ALL, proxyApps = false, routingRuleId = 5L)
        val p2 = Profile(id = 2, name = "P2", route = Acl.GFWLIST, proxyApps = false, routingRuleId = 5L)

        val detached = RoutingRuleManager.detachProfilesFromRule(rule, listOf(p1, p2))
        assertEquals(2, detached.size)
        for (p in detached) {
            assertNull(p.routingRuleId)
            assertEquals(Acl.BYPASS_LAN_CHN, p.route)
            assertTrue(p.proxyApps)
            assertTrue(p.bypass)
            assertEquals("com.pkg.one\ncom.pkg.two", p.individual)
        }
    }

    @Test
    fun copyFeatureSettingsCopiesRoutingRuleId() {
        val src = Profile(route = Acl.BYPASS_CHN, routingRuleId = 42L)
        val dst = Profile()
        src.copyFeatureSettingsTo(dst)
        assertEquals(42L, dst.routingRuleId)
        assertEquals(Acl.BYPASS_CHN, dst.route)
    }

    /**
     * Exact legacy Profile.JsonParser logic (before shared routing rules) to verify
     * backward compatibility when an older app imports JSON exported by the new app.
     */
    private fun parseWithLegacyLogic(json: String): List<Profile> {
        val result = mutableListOf<Profile>()
        fun tryParse(obj: JSONObject): Profile? {
            val host = obj.optString("server")
            if (host.isNullOrEmpty()) return null
            val remotePort = obj.optInt("server_port")
            if (remotePort <= 0) return null
            val password = obj.optString("password")
            if (password.isNullOrEmpty()) return null
            val method = obj.optString("method")
            if (method.isNullOrEmpty()) return null
            return Profile().apply {
                this.host = host
                this.remotePort = remotePort
                this.password = password
                this.method = method
                name = obj.optString("remarks")
                route = obj.optString("route", route)
                remoteDns = obj.optString("remote_dns", remoteDns)
                ipv6 = obj.optBoolean("ipv6", ipv6)
                metered = obj.optBoolean("metered", metered)
                obj.optJSONObject("proxy_apps")?.also { pa ->
                    proxyApps = pa.optBoolean("enabled", proxyApps)
                    bypass = pa.optBoolean("bypass", bypass)
                    individual = pa.optJSONArray("android_list")?.let {
                        0.until(it.length()).joinToString("\n", transform = it::optString)
                    } ?: individual
                }
                udpdns = obj.optBoolean("udpdns", udpdns)
            }
        }
        fun process(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val p = tryParse(value)
                    if (p != null) result.add(p) else value.keys().forEach { process(value.opt(it)) }
                }
                is JSONArray -> 0.until(value.length()).forEach { process(value.opt(it)) }
            }
        }
        JSONTokener(json).apply { while (more()) process(nextValue()) }
        return result
    }

    @Test
    fun newExportParsedByLegacyAppGetsFlattenedRoutingWithoutErrors() {
        val sharedRule = RoutingRule(
            id = 7L,
            name = "Office",
            route = Acl.BYPASS_LAN_CHN,
            proxyApps = true,
            bypass = true,
            individual = "com.app.one\ncom.app.two",
        )
        val boundNode = Profile(
            id = 1L,
            name = "Bound",
            host = "1.2.3.4",
            remotePort = 8388,
            password = "secret",
            method = "aes-256-gcm",
            route = Acl.ALL,
            proxyApps = false,
            routingRuleId = 7L,
        )
        val independentNode = Profile(
            id = 2L,
            name = "Independent",
            host = "5.6.7.8",
            remotePort = 8389,
            password = "secret2",
            method = "chacha20-ietf-poly1305",
            route = Acl.GFWLIST,
            proxyApps = false,
            routingRuleId = null,
        )

        val exported = ProfileManager.serializeToJson(listOf(boundNode, independentNode), listOf(sharedRule))!!
        val legacyParsed = parseWithLegacyLogic(exported.toString())

        assertEquals(2, legacyParsed.size)
        val p0 = legacyParsed[0]
        assertEquals("Bound", p0.name)
        assertEquals(Acl.BYPASS_LAN_CHN, p0.route)
        assertTrue(p0.proxyApps)
        assertTrue(p0.bypass)
        assertEquals("com.app.one\ncom.app.two", p0.individual)

        val p1 = legacyParsed[1]
        assertEquals("Independent", p1.name)
        assertEquals(Acl.GFWLIST, p1.route)
        assertFalse(p1.proxyApps)
    }

    @Test
    fun legacyExportParsedByNewAppImportsAsIndependentProfiles() {
        val legacyJson = """
            [
              {
                "server": "9.9.9.9",
                "server_port": 8388,
                "password": "pwd",
                "method": "aes-256-gcm",
                "remarks": "Legacy Node",
                "route": "bypass-china",
                "proxy_apps": {
                  "enabled": true,
                  "bypass": false,
                  "android_list": ["com.legacy.app"]
                }
              }
            ]
        """.trimIndent()

        val createdRules = mutableListOf<RoutingRule>()
        val createdProfiles = mutableListOf<Profile>()
        var nextProfileId = 1L
        Profile.parseJson(
            legacyJson,
            createRoutingRule = { rule ->
                rule.id = (createdRules.size + 1).toLong()
                createdRules.add(rule)
                rule
            },
            create = { profile ->
                profile.id = nextProfileId++
                createdProfiles.add(profile)
                profile
            }
        )

        assertTrue(createdRules.isEmpty())
        assertEquals(1, createdProfiles.size)
        val p = createdProfiles.single()
        assertNull(p.routingRuleId)
        assertEquals("Legacy Node", p.name)
        assertEquals(Acl.BYPASS_CHN, p.route)
        assertTrue(p.proxyApps)
        assertFalse(p.bypass)
        assertEquals("com.legacy.app", p.individual)
    }

    @Test
    fun newExportRoundTripPreservesSharedRulesAndBindings() {
        val sharedRule = RoutingRule(
            id = 3L,
            name = "Home Rule",
            route = Acl.BYPASS_LAN_CHN,
            proxyApps = true,
            bypass = true,
            individual = "com.home.a\ncom.home.b",
        )
        val nodeA = Profile(
            id = 1L,
            name = "Node A",
            host = "a.example.com",
            remotePort = 8388,
            password = "pa",
            method = "aes-256-gcm",
            routingRuleId = 3L,
        )
        val nodeB = Profile(
            id = 2L,
            name = "Node B",
            host = "b.example.com",
            remotePort = 8388,
            password = "pb",
            method = "aes-256-gcm",
            routingRuleId = 3L,
        )
        val nodeC = Profile(
            id = 3L,
            name = "Node C",
            host = "c.example.com",
            remotePort = 8388,
            password = "pc",
            method = "aes-256-gcm",
            route = Acl.BYPASS_LAN,
            routingRuleId = null,
        )

        val exported = ProfileManager.serializeToJson(listOf(nodeA, nodeB, nodeC), listOf(sharedRule))!!

        val importedRules = mutableMapOf<Long, RoutingRule>()
        val importedProfiles = mutableListOf<Profile>()
        var nextRuleId = 100L
        var nextProfileId = 200L

        Profile.parseJson(
            exported.toString(),
            createRoutingRule = { rule ->
                rule.id = nextRuleId++
                importedRules[rule.id] = rule
                rule
            },
            create = { profile ->
                profile.id = nextProfileId++
                importedProfiles.add(profile)
                profile
            }
        )

        assertEquals(1, importedRules.size)
        val newRule = importedRules.values.single()
        assertEquals("Home Rule", newRule.name)
        assertEquals(Acl.BYPASS_LAN_CHN, newRule.route)
        assertTrue(newRule.proxyApps)
        assertTrue(newRule.bypass)
        assertEquals("com.home.a\ncom.home.b", newRule.individual)

        assertEquals(3, importedProfiles.size)
        assertEquals(newRule.id, importedProfiles[0].routingRuleId)
        assertEquals(newRule.id, importedProfiles[1].routingRuleId)
        assertNull(importedProfiles[2].routingRuleId)
        assertEquals(Acl.BYPASS_LAN, importedProfiles[2].route)
        assertNotNull(importedProfiles[0].resolveRouting(importedRules::get))
    }
}
