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

package com.github.shadowsocks

import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import com.github.shadowsocks.database.RoutingRuleManager
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import com.github.shadowsocks.plugin.fragment.Empty
import com.github.shadowsocks.preference.DataStore
import com.github.shadowsocks.preference.OnPreferenceDataStoreChangeListener
import com.github.shadowsocks.utils.Action
import com.github.shadowsocks.utils.Key
import com.github.shadowsocks.widget.ListListener
import com.google.android.material.snackbar.Snackbar

class RoutingRuleConfigFragment : PreferenceFragmentCompat(), OnPreferenceDataStoreChangeListener {
    private var ruleId = -1L
    private lateinit var isProxyApps: SwitchPreference

    private fun makeDirty() {
        DataStore.dirty = true
        (activity as RoutingRuleConfigActivity).unsavedChangesHandler.isEnabled = true
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.privateStore
        val activity = requireActivity()
        ruleId = activity.intent.getLongExtra(Action.EXTRA_ROUTING_RULE_ID, -1L)
        if (ruleId <= 0L || RoutingRuleManager.getRoutingRule(ruleId) == null) {
            activity.finish()
            return
        }
        activity.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) =
                menuInflater.inflate(R.menu.profile_config_menu, menu)

            override fun onMenuItemSelected(item: MenuItem) = when (item.itemId) {
                R.id.action_delete -> {
                    confirmDelete()
                    true
                }
                R.id.action_apply -> {
                    saveAndExit()
                    true
                }
                else -> false
            }
        }, this)

        addPreferencesFromResource(R.xml.pref_routing_rule)
        val serviceMode = DataStore.serviceMode
        isProxyApps = findPreference(Key.proxyApps)!!
        isProxyApps.isEnabled = serviceMode == Key.modeVpn
        isProxyApps.setOnPreferenceChangeListener { _, newValue ->
            startActivity(Intent(activity, AppManager::class.java))
            if (newValue as Boolean) makeDirty()
            newValue
        }
        DataStore.privateStore.registerChangeListener(this)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)
        AlertDialogFragment.setResultListener<ProfileConfigActivity.UnsavedChangesDialogFragment, Empty>(this) { which, _ ->
            when (which) {
                DialogInterface.BUTTON_POSITIVE -> saveAndExit()
                DialogInterface.BUTTON_NEGATIVE -> requireActivity().finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isProxyApps.isChecked = DataStore.proxyApps
    }

    private fun confirmDelete() {
        val rule = RoutingRuleManager.getRoutingRule(ruleId) ?: return
        val boundCount = RoutingRuleManager.countBoundProfiles(ruleId)
        val message = if (boundCount > 0) {
            getString(R.string.routing_rule_delete_confirm_bound, rule.name, boundCount)
        } else {
            getString(R.string.routing_rule_delete_confirm, rule.name)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.delete)
            .setMessage(message)
            .setPositiveButton(R.string.yes) { _, _ ->
                RoutingRuleManager.delRoutingRule(ruleId)
                requireActivity().finish()
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun saveAndExit() {
        val rule = RoutingRuleManager.getRoutingRule(ruleId) ?: run {
            requireActivity().finish()
            return
        }
        rule.deserialize()
        if (rule.name.isBlank()) {
            Snackbar.make(requireView(), R.string.routing_rule_name_empty, Snackbar.LENGTH_LONG).show()
            return
        }
        RoutingRuleManager.updateRoutingRule(rule)
        requireActivity().finish()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.proxyApps && findPreference<Preference>(key) != null) makeDirty()
    }

    override fun onDestroy() {
        DataStore.privateStore.unregisterChangeListener(this)
        super.onDestroy()
    }
}
