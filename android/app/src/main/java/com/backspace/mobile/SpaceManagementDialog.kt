package com.backspace.mobile

import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.net.BackspaceApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class SpaceManagementDialog(
    private val activity: AppCompatActivity,
    private val session: AuthSession,
    spaceId: String,
    private val isCurrent: () -> Boolean,
    private val onChanged: () -> Unit,
    private val onInvite: () -> Unit,
) {
    private val space = listOf("spaces", spaceId)

    private fun JSONObject.rows(key: String): List<JSONObject> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }

    private fun can(detail: JSONObject, bit: Int): Boolean =
        detail.optString("myPermissions").toBigIntegerOrNull()?.let {
            it.signum() >= 0 && (it.testBit(0) || it.testBit(bit))
        } == true

    private fun load(show: (JSONObject) -> Unit) = request("GET", space) { show(JSONObject(it)) }

    fun open() {
        load { detail ->
            if (!can(detail, 0)) return@load
            val choices = buildList<Pair<String, () -> Unit>> {
                if (can(detail, 2)) {
                    add(activity.getString(R.string.space_manage_channels) to { channels(detail) })
                    add(activity.getString(R.string.space_manage_categories) to { categories(detail) })
                }
                if (can(detail, 3)) add(activity.getString(R.string.space_manage_roles) to { roles(detail) })
                if (can(detail, 3) || can(detail, 6)) {
                    add(activity.getString(R.string.space_manage_members) to { members(detail) })
                }
                if (can(detail, 5)) add(activity.getString(R.string.nav_invite) to onInvite)
            }
            choose(activity.getString(R.string.space_manage_title), choices)
        }
    }

    private fun channels(detail: JSONObject) {
        choose(activity.getString(R.string.space_manage_channels), buildList {
            add(activity.getString(R.string.space_manage_create) to {
                choose(activity.getString(R.string.space_manage_channels), listOf(
                    activity.getString(R.string.space_manage_text) to { createChannel("text") },
                    activity.getString(R.string.space_manage_voice) to { createChannel("voice") },
                ))
            })
            detail.rows("channels").sortedBy { it.optInt("position") }.forEach { channel ->
                val path = listOf("channels", channel.getString("id"))
                add(channel.optString("name") to {
                    editOptions(channel, path, after = { load(::channels) }, extra = listOf(
                        activity.getString(R.string.space_manage_move_category) to {
                            val candidates = listOf(
                                activity.getString(R.string.space_manage_no_category) to JSONObject.NULL,
                            ) + detail.rows("categories").map { it.optString("name") to it.getString("id") }
                            choose(activity.getString(R.string.space_manage_move_category), candidates.map { (name, id) ->
                                name to { mutate("PATCH", path, JSONObject().put("categoryId", id)) { load(::channels) } }
                            })
                        },
                    ))
                })
            }
        })
    }

    private fun createChannel(type: String) {
        field(R.string.space_manage_name, "") { name ->
            mutate("POST", space + "channels", JSONObject().put("name", name).put("type", type)) { load(::channels) }
        }
    }

    private fun categories(detail: JSONObject) {
        choose(activity.getString(R.string.space_manage_categories), buildList {
            add(activity.getString(R.string.space_manage_create) to {
                field(R.string.space_manage_name, "") { name ->
                    mutate("POST", space + "categories", JSONObject().put("name", name)) { load(::categories) }
                }
            })
            detail.rows("categories").sortedBy { it.optInt("position") }.forEach { item ->
                add(item.optString("name") to { editOptions(item, listOf("categories", item.getString("id")), { load(::categories) }) })
            }
        })
    }

    private fun roles(detail: JSONObject) {
        choose(activity.getString(R.string.space_manage_roles), buildList {
            add(activity.getString(R.string.space_manage_create) to {
                field(R.string.space_manage_name, "") { name ->
                    mutate("POST", space + "roles", JSONObject().put("name", name)) { load(::roles) }
                }
            })
            detail.rows("roles").filterNot { it.optBoolean("isEveryone") }.sortedByDescending { it.optInt("position") }.forEach { role ->
                add(role.optString("name") to {
                    val rolePath = space + listOf("roles", role.getString("id"))
                    editOptions(role, rolePath, { load(::roles) }, extra = listOf(
                        activity.getString(R.string.space_manage_role_permissions) to {
                            editRolePermissions(detail, role, rolePath)
                        },
                    ))
                })
            }
        })
    }

    private fun editRolePermissions(detail: JSONObject, role: JSONObject, path: List<String>) {
        val current = role.optString("permissions").toBigIntegerOrNull()?.takeIf { it.signum() >= 0 } ?: return
        val allowed = listOf(
            0 to R.string.space_perm_admin,
            1 to R.string.space_perm_view,
            2 to R.string.space_manage_channels,
            3 to R.string.space_manage_roles,
            5 to R.string.nav_invite,
            6 to R.string.space_manage_kick,
            10 to R.string.space_perm_send,
            11 to R.string.space_perm_messages,
            12 to R.string.space_perm_files,
            13 to R.string.space_perm_history,
            14 to R.string.space_perm_reactions,
            20 to R.string.space_perm_connect,
            21 to R.string.space_perm_speak,
            25 to R.string.space_perm_stream,
        ).filter { (bit, _) -> can(detail, bit) }
        var permissions = current
        AlertDialog.Builder(activity).setTitle(R.string.space_manage_role_permissions)
            .setMultiChoiceItems(
                allowed.map { activity.getString(it.second) }.toTypedArray(),
                allowed.map { current.testBit(it.first) }.toBooleanArray(),
            ) { _, index, checked ->
                val bit = allowed[index].first
                permissions = if (checked) permissions.setBit(bit) else permissions.clearBit(bit)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (permissions != current && isCurrent()) {
                    val payload = JSONObject().put("permissions", permissions.toString())
                    // Same optimistic concurrency version as the web client (FNV-1a 64-bit).
                    val version = ("role:" + current.toString()).fold(0xcbf29ce484222325UL) { hash, char ->
                        (hash xor char.code.toULong()) * 0x100000001b3UL
                    }.toString(16).padStart(16, '0')
                    payload.put("permissionsVersion", version)
                    mutate("PATCH", path, payload) { load(::roles) }
                }
            }.show()
    }

    private fun members(detail: JSONObject) {
        val manageableRoles = detail.rows("roles").filterNot { it.optBoolean("isEveryone") }
        choose(activity.getString(R.string.space_manage_members), detail.rows("members").mapNotNull { member ->
            val userId = member.optString("userId")
            val user = member.optJSONObject("user")
            if (userId.isBlank() || userId == session.userId || userId == detail.optString("ownerId")) return@mapNotNull null
            val name = member.optString("nickname").takeUnless { it.isBlank() || it == "null" }
                ?: user?.optString("displayName")?.takeIf(String::isNotBlank)
                ?: user?.optString("username") ?: userId
            val path = space + listOf("members", userId)
            name to {
                val actions = buildList<Pair<String, () -> Unit>> {
                    if (can(detail, 6)) add(activity.getString(R.string.space_manage_kick) to {
                        confirm(name, R.string.space_manage_kick) { mutate("DELETE", path) { load(::members) } }
                    })
                    if (can(detail, 3)) add(activity.getString(R.string.space_manage_roles) to {
                        val assigned = member.rows("roles").map { it.optString("id") }.toSet()
                        choose(name, manageableRoles.map { role ->
                            val roleId = role.getString("id")
                            val hasRole = roleId in assigned
                            (if (hasRole) "✓ " else "") + role.optString("name") to {
                                if (hasRole) mutate("DELETE", path + listOf("roles", roleId)) { load(::members) }
                                else mutate("POST", path + "roles", JSONObject().put("roleId", roleId)) { load(::members) }
                            }
                        })
                    })
                }
                choose(name, actions)
            }
        })
    }

    private fun editOptions(item: JSONObject, path: List<String>, after: () -> Unit, extra: List<Pair<String, () -> Unit>> = emptyList()) {
        val name = item.optString("name")
        choose(name, listOf(
            activity.getString(R.string.space_manage_rename) to {
                field(R.string.space_manage_name, name) { value ->
                    mutate("PATCH", path, JSONObject().put("name", value), after)
                }
            },
            activity.getString(R.string.space_manage_order) to {
                field(R.string.space_manage_order, item.optInt("position").toString(), number = true) { value ->
                    val position = value.toIntOrNull()
                    if (position != null && position >= 0) mutate("PATCH", path, JSONObject().put("position", position), after)
                }
            },
            activity.getString(R.string.space_manage_delete) to {
                confirm(name, R.string.space_manage_delete) { mutate("DELETE", path, after = after) }
            },
        ) + extra)
    }

    private fun choose(title: String, choices: List<Pair<String, () -> Unit>>) {
        if (!isCurrent() || activity.isFinishing || activity.isDestroyed) return
        val builder = AlertDialog.Builder(activity).setTitle(title).setNegativeButton(android.R.string.cancel, null)
        if (choices.isEmpty()) builder.setMessage(R.string.space_manage_empty)
        else builder.setItems(choices.map { it.first }.toTypedArray()) { _, index ->
            if (isCurrent()) choices[index].second()
        }
        builder.show()
    }

    private fun field(title: Int, initial: String, number: Boolean = false, save: (String) -> Unit) {
        val input = EditText(activity).apply {
            inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(initial)
        }
        AlertDialog.Builder(activity).setTitle(title).setView(input)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                input.text.toString().trim().takeIf(String::isNotEmpty)?.let { if (isCurrent()) save(it) }
            }.show()
    }

    private fun confirm(name: String, action: Int, submit: () -> Unit) {
        AlertDialog.Builder(activity).setTitle(action).setMessage(name)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(action) { _, _ ->
                if (isCurrent()) submit()
            }.show()
    }

    private fun mutate(method: String, path: List<String>, payload: JSONObject? = null, after: () -> Unit) {
        request(method, path, payload) {
            onChanged()
            after()
        }
    }

    private fun request(method: String, path: List<String>, payload: JSONObject? = null, onSuccess: (String) -> Unit) {
        if (!isCurrent()) return
        activity.lifecycleScope.launch {
            try {
                val result = BackspaceApi.spaceAdminRequest(session.token, method, path, payload)
                if (isCurrent()) onSuccess(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isCurrent()) Toast.makeText(activity,
                    error.message ?: activity.getString(R.string.space_manage_failed), Toast.LENGTH_LONG).show()
            }
        }
    }
}
