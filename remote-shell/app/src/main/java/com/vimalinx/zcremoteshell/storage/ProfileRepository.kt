package com.vimalinx.zcremoteshell.storage

import com.vimalinx.zcremoteshell.model.DeviceProfile
import com.vimalinx.zcremoteshell.model.OfficialRemoteLink
import com.vimalinx.zcremoteshell.security.KeystoreVault
import org.json.JSONArray
import org.json.JSONObject

class ProfileRepository(private val vault: KeystoreVault) {
    private var cachedState: VaultState? = null

    @Synchronized
    fun listProfiles(): List<DeviceProfile> {
        return readState().profiles.sortedByDescending { it.lastUsedAt }
    }

    @Synchronized
    fun getActiveProfile(): DeviceProfile? {
        val state = readState()
        val id = state.activeId ?: return null
        return state.profiles.firstOrNull { it.id == id }
    }

    @Synchronized
    fun upsertAndActivate(link: OfficialRemoteLink): DeviceProfile {
        val state = readState()
        val now = System.currentTimeMillis()
        val key = link.profileKey
        val existingIndex = state.profiles.indexOfFirst { it.id == key }
        val profile = if (existingIndex >= 0) {
            val prev = state.profiles[existingIndex]
            prev.copy(
                label = link.name?.takeIf { it.isNotBlank() } ?: prev.label,
                rawUrl = link.rawUrl,
                sid = link.sid ?: prev.sid,
                mid = link.mid ?: prev.mid,
                appVersion = link.appVersion ?: prev.appVersion,
                lastUsedAt = now,
            )
        } else {
            DeviceProfile(
                id = key,
                label = link.defaultDisplayName(),
                rawUrl = link.rawUrl,
                sid = link.sid ?: key,
                mid = link.mid,
                appVersion = link.appVersion,
                createdAt = now,
                lastUsedAt = now,
            )
        }

        val updated = state.profiles.toMutableList()
        if (existingIndex >= 0) {
            updated[existingIndex] = profile
        } else {
            updated.add(0, profile)
        }
        writeState(VaultState(activeId = profile.id, profiles = updated))
        return profile
    }

    @Synchronized
    fun activateProfile(profileId: String): DeviceProfile? {
        val state = readState()
        val idx = state.profiles.indexOfFirst { it.id == profileId }
        if (idx < 0) return null
        val updatedProfile = state.profiles[idx].copy(lastUsedAt = System.currentTimeMillis())
        val updatedList = state.profiles.toMutableList().apply { this[idx] = updatedProfile }
        writeState(VaultState(activeId = updatedProfile.id, profiles = updatedList))
        return updatedProfile
    }

    @Synchronized
    fun deleteProfile(profileId: String): Boolean {
        val state = readState()
        val remaining = state.profiles.filterNot { it.id == profileId }
        if (remaining.size == state.profiles.size) return false
        val newActive = if (state.activeId == profileId) {
            remaining.maxByOrNull { it.lastUsedAt }?.id
        } else {
            state.activeId
        }
        writeState(VaultState(activeId = newActive, profiles = remaining))
        return true
    }

    @Synchronized
    fun clearActiveSelection() {
        val state = readState()
        writeState(state.copy(activeId = null))
    }

    private fun readState(): VaultState {
        cachedState?.let { return it }
        val raw = vault.readSecret(VAULT_KEY)
        if (raw == null) {
            // Do not permanently cache null if transient error happened; return empty safely
            return VaultState(null, emptyList())
        }
        val parsed = try {
            val root = JSONObject(raw)
            val activeId = root.optString("activeId", "").ifBlank { null }
            val arr = root.optJSONArray("profiles") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val rawUrl = obj.optString("rawUrl", "")
                    val sid = obj.optString("sid", id)
                    if (id.isBlank() || rawUrl.isBlank()) continue
                    add(
                        DeviceProfile(
                            id = id,
                            label = obj.optString("label", "ZCode Desktop"),
                            rawUrl = rawUrl,
                            sid = sid,
                            mid = obj.optString("mid", "").ifBlank { null },
                            appVersion = obj.optString("appVersion", "").ifBlank { null },
                            createdAt = obj.optLong("createdAt", 0L),
                            lastUsedAt = obj.optLong("lastUsedAt", 0L),
                        ),
                    )
                }
            }
            VaultState(activeId = activeId, profiles = list)
        } catch (_: Throwable) {
            VaultState(null, emptyList())
        }
        cachedState = parsed
        return parsed
    }

    private fun writeState(state: VaultState): Boolean {
        val root = JSONObject()
        if (state.activeId != null) {
            root.put("activeId", state.activeId)
        }
        val arr = JSONArray()
        for (p in state.profiles) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("label", p.label)
                    put("rawUrl", p.rawUrl)
                    put("sid", p.sid)
                    if (p.mid != null) put("mid", p.mid)
                    if (p.appVersion != null) put("appVersion", p.appVersion)
                    put("createdAt", p.createdAt)
                    put("lastUsedAt", p.lastUsedAt)
                },
            )
        }
        root.put("profiles", arr)
        val persisted = vault.writeSecret(VAULT_KEY, root.toString())
        if (persisted) {
            cachedState = state
        }
        return persisted
    }

    private data class VaultState(
        val activeId: String?,
        val profiles: List<DeviceProfile>,
    )

    companion object {
        private const val VAULT_KEY = "profiles_v2"
    }
}
