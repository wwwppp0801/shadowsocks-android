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

import android.database.sqlite.SQLiteCantOpenDatabaseException
import com.github.shadowsocks.Core
import com.github.shadowsocks.preference.DataStore
import com.github.shadowsocks.utils.DirectBoot
import timber.log.Timber
import java.io.IOException
import java.sql.SQLException

object RoutingRuleManager {
    @Throws(SQLException::class)
    fun createRoutingRule(rule: RoutingRule = RoutingRule()): RoutingRule {
        rule.id = 0
        rule.id = PrivateDatabase.routingRuleDao.create(rule)
        return rule
    }

    @Throws(SQLException::class)
    fun updateRoutingRule(rule: RoutingRule) {
        check(PrivateDatabase.routingRuleDao.update(rule) == 1)
        val boundProfiles = PrivateDatabase.profileDao.listByRoutingRule(rule.id)
        if (boundProfiles.any { it.id in Core.activeProfileIds }) {
            if (DataStore.directBootAware) DirectBoot.update()
            Core.reloadService()
        }
    }

    @Throws(IOException::class)
    fun getRoutingRule(id: Long): RoutingRule? = try {
        PrivateDatabase.routingRuleDao[id]
    } catch (ex: SQLiteCantOpenDatabaseException) {
        throw IOException(ex)
    } catch (ex: SQLException) {
        Timber.w(ex)
        null
    }

    @Throws(IOException::class)
    fun getAllRoutingRules(): List<RoutingRule> = try {
        PrivateDatabase.routingRuleDao.listAll()
    } catch (ex: SQLiteCantOpenDatabaseException) {
        throw IOException(ex)
    } catch (ex: SQLException) {
        Timber.w(ex)
        emptyList()
    }

    @Throws(IOException::class)
    fun countBoundProfiles(ruleId: Long): Int = try {
        PrivateDatabase.profileDao.countByRoutingRule(ruleId)
    } catch (ex: SQLiteCantOpenDatabaseException) {
        throw IOException(ex)
    } catch (ex: SQLException) {
        Timber.w(ex)
        0
    }

    /**
     * Detaches all bound profiles from [rule], flattening the rule's routing values onto each
     * profile so no routing configuration is lost when the shared rule is deleted.
     */
    fun detachProfilesFromRule(rule: RoutingRule, boundProfiles: List<Profile>): List<Profile> {
        return boundProfiles.map { profile ->
            profile.route = rule.route
            profile.proxyApps = rule.proxyApps
            profile.bypass = rule.bypass
            profile.individual = rule.individual
            profile.routingRuleId = null
            profile
        }
    }

    @Throws(SQLException::class)
    fun delRoutingRule(id: Long) {
        val rule = PrivateDatabase.routingRuleDao[id]
        val boundProfiles = PrivateDatabase.profileDao.listByRoutingRule(id)
        val affectedActive = boundProfiles.any { it.id in Core.activeProfileIds }
        if (rule != null) {
            detachProfilesFromRule(rule, boundProfiles).forEach {
                ProfileManager.updateProfile(it)
            }
        } else {
            boundProfiles.forEach {
                it.routingRuleId = null
                ProfileManager.updateProfile(it)
            }
        }
        check(PrivateDatabase.routingRuleDao.delete(id) == 1)
        if (affectedActive && DataStore.directBootAware) DirectBoot.update()
        ProfileManager.listener?.reloadProfiles()
    }
}
