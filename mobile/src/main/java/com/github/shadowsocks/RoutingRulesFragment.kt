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

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.shadowsocks.database.RoutingRule
import com.github.shadowsocks.database.RoutingRuleManager
import com.github.shadowsocks.utils.Action
import com.github.shadowsocks.widget.ListHolderListener
import com.github.shadowsocks.widget.MainListListener

class RoutingRulesFragment : ToolbarFragment(), Toolbar.OnMenuItemClickListener {
    private inner class RuleViewHolder(view: View) : RecyclerView.ViewHolder(view), View.OnClickListener {
        private lateinit var item: RoutingRule
        private val text1 = view.findViewById<TextView>(android.R.id.text1)
        private val text2 = view.findViewById<TextView>(android.R.id.text2)
        private val delete = view.findViewById<ImageButton>(R.id.delete)

        init {
            view.setOnClickListener(this)
            delete.setOnClickListener { confirmDelete(item) }
        }

        fun bind(rule: RoutingRule) {
            item = rule
            text1.text = rule.name
            val routeLabel = routeLabelMap[rule.route] ?: rule.route
            val boundCount = RoutingRuleManager.countBoundProfiles(rule.id)
            val boundSummary = getString(R.string.routing_rule_bound_profiles, boundCount)
            text2.text = "$routeLabel · $boundSummary"
        }

        override fun onClick(v: View?) {
            openRuleEditor(item)
        }
    }

    private inner class RulesAdapter : RecyclerView.Adapter<RuleViewHolder>() {
        private val rules = mutableListOf<RoutingRule>()

        fun reload() {
            rules.clear()
            rules.addAll(RoutingRuleManager.getAllRoutingRules())
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = RuleViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.layout_routing_rule_item, parent, false)
        )

        override fun onBindViewHolder(holder: RuleViewHolder, position: Int) = holder.bind(rules[position])
        override fun getItemCount() = rules.size
    }

    private val adapter = RulesAdapter()
    private val routeLabelMap by lazy {
        val entries = resources.getStringArray(R.array.route_entry)
        val values = resources.getStringArray(R.array.route_value)
        values.zip(entries).toMap()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? =
        inflater.inflate(R.layout.layout_list, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(view, ListHolderListener)
        toolbar.setTitle(R.string.routing_rules)
        toolbar.inflateMenu(R.menu.routing_rules_menu)
        toolbar.setOnMenuItemClickListener(this)

        val list = view.findViewById<RecyclerView>(R.id.list)
        ViewCompat.setOnApplyWindowInsetsListener(list, MainListListener)
        val layoutManager = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
        list.layoutManager = layoutManager
        list.addItemDecoration(DividerItemDecoration(context, layoutManager.orientation))
        list.itemAnimator = DefaultItemAnimator()
        list.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        adapter.reload()
    }

    override fun onMenuItemClick(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_add -> {
            val existing = RoutingRuleManager.getAllRoutingRules()
            val newRule = RoutingRule(name = getString(R.string.routing_rule_default_name, existing.size + 1))
            val created = RoutingRuleManager.createRoutingRule(newRule)
            openRuleEditor(created)
            true
        }
        else -> false
    }

    private fun openRuleEditor(rule: RoutingRule) {
        rule.serialize()
        startActivity(
            Intent(requireContext(), RoutingRuleConfigActivity::class.java)
                .putExtra(Action.EXTRA_ROUTING_RULE_ID, rule.id)
        )
    }

    private fun confirmDelete(rule: RoutingRule) {
        val boundCount = RoutingRuleManager.countBoundProfiles(rule.id)
        val message = if (boundCount > 0) {
            getString(R.string.routing_rule_delete_confirm_bound, rule.name, boundCount)
        } else {
            getString(R.string.routing_rule_delete_confirm, rule.name)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.delete)
            .setMessage(message)
            .setPositiveButton(R.string.yes) { _, _ ->
                RoutingRuleManager.delRoutingRule(rule.id)
                adapter.reload()
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }
}
