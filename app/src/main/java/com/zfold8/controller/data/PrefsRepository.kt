package com.zfold8.controller.data

import android.content.Context
import com.zfold8.controller.model.AbxyLayout
import com.zfold8.controller.model.ControllerConfig
import com.zfold8.controller.model.ControllerLayoutStyle
import com.zfold8.controller.model.GamepadButton
import com.zfold8.controller.model.HapticLevel
import com.zfold8.controller.model.InputBackendMode
import com.zfold8.controller.model.LeftStickImeMapping
import com.zfold8.controller.model.OrientationLockMode
import com.zfold8.controller.model.RgbTheme
import com.zfold8.controller.model.TouchMappingProfile
import com.zfold8.controller.model.TouchTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

object PrefsRepository {
    private const val PREF_NAME = "zfold8_controller_prefs"
    private const val KEY_CONFIG = "controller_config_v2"
    private const val KEY_PROFILES_V2 = "touch_profiles_v2"
    private const val KEY_PROFILES = "touch_profiles_v3"

    private val _config = MutableStateFlow(ControllerConfig())
    val config: StateFlow<ControllerConfig> = _config.asStateFlow()

    private val _profiles = MutableStateFlow(defaultProfiles())
    val profiles: StateFlow<List<TouchMappingProfile>> = _profiles.asStateFlow()

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_CONFIG, null)?.let { json ->
                runCatching { _config.value = parseConfig(json) }
            }
            val savedV3 = prefs.getString(KEY_PROFILES, null)
            if (savedV3 != null) {
                runCatching {
                    val loaded = parseProfiles(savedV3)
                    if (loaded.isNotEmpty()) {
                        _profiles.value = mergeMissingDefaults(loaded)
                    }
                }
            } else {
                // Seamlessly migrate v2 top-half-normalized targets into full-screen (0..1) coordinates
                prefs.getString(KEY_PROFILES_V2, null)?.let { oldJson ->
                    runCatching {
                        val migrated = parseProfiles(oldJson).map { p ->
                            p.copy(targets = p.targets.map { t ->
                                t.copy(normY = (t.normY * 0.5f).coerceIn(0.02f, 0.98f))
                            })
                        }
                        if (migrated.isNotEmpty()) {
                            val merged = mergeMissingDefaults(migrated)
                            _profiles.value = merged
                            prefs.edit().putString(KEY_PROFILES, serializeProfiles(merged)).apply()
                        }
                    }
                }
            }
            initialized = true
        }
    }

    fun updateConfig(context: Context, transform: (ControllerConfig) -> ControllerConfig) {
        init(context)
        val updated = transform(_config.value)
        _config.value = updated
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CONFIG, serializeConfig(updated)).apply()
    }

    fun getActiveProfile(): TouchMappingProfile {
        val id = _config.value.activeProfileId
        return _profiles.value.firstOrNull { it.id == id } ?: _profiles.value.first()
    }

    fun saveProfile(context: Context, profile: TouchMappingProfile) {
        init(context)
        val list = _profiles.value.toMutableList()
        val index = list.indexOfFirst { it.id == profile.id }
        if (index >= 0) {
            list[index] = profile
        } else {
            list.add(profile)
        }
        _profiles.value = list
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PROFILES, serializeProfiles(list)).apply()
    }

    fun resetProfileToDefault(context: Context, profileId: String) {
        val defaultMatch = defaultProfiles().firstOrNull { it.id == profileId } ?: return
        saveProfile(context, defaultMatch)
    }

    private fun serializeConfig(c: ControllerConfig): String = JSONObject().apply {
        put("inputMode", c.inputMode.name)
        put("layoutStyle", c.layoutStyle.name)
        put("passThroughSkin", c.passThroughSkin)
        put("centerWindowFraction", c.centerWindowFraction.toDouble())
        put("controllerAlpha", c.controllerAlpha.toDouble())
        put("rgbTheme", c.rgbTheme.name)
        put("animateRgb", c.animateRgb)
        put("abxyLayout", c.abxyLayout.name)
        put("leftStickImeMapping", c.leftStickImeMapping.name)
        put("hapticLevel", c.hapticLevel.name)
        put("orientationMode", c.orientationMode.name)
        put("autoAlignHinge", c.autoAlignHinge)
        put("bottomHeightFraction", c.bottomHeightFraction.toDouble())
        put("stickDeadzone", c.stickDeadzone.toDouble())
        put("activeProfileId", c.activeProfileId)
    }.toString()

    private fun parseConfig(raw: String): ControllerConfig {
        val obj = JSONObject(raw)
        return ControllerConfig(
            inputMode = runCatching { InputBackendMode.valueOf(obj.getString("inputMode")) }
                .getOrDefault(InputBackendMode.TOUCH_MAPPER),
            layoutStyle = runCatching { ControllerLayoutStyle.valueOf(obj.getString("layoutStyle")) }
                .getOrDefault(ControllerLayoutStyle.CLASSIC),
            passThroughSkin = obj.optBoolean("passThroughSkin", false),
            centerWindowFraction = obj.optDouble("centerWindowFraction", 0.46).toFloat().coerceIn(0.36f, 0.56f),
            controllerAlpha = obj.optDouble("controllerAlpha", 1.0).toFloat().coerceIn(0.20f, 1.0f),
            rgbTheme = runCatching { RgbTheme.valueOf(obj.getString("rgbTheme")) }
                .getOrDefault(RgbTheme.RAINBOW),
            animateRgb = obj.optBoolean("animateRgb", false),
            abxyLayout = runCatching { AbxyLayout.valueOf(obj.getString("abxyLayout")) }
                .getOrDefault(AbxyLayout.NINTENDO),
            leftStickImeMapping = runCatching { LeftStickImeMapping.valueOf(obj.getString("leftStickImeMapping")) }
                .getOrDefault(LeftStickImeMapping.DPAD),
            hapticLevel = runCatching { HapticLevel.valueOf(obj.getString("hapticLevel")) }
                .getOrDefault(HapticLevel.CRISP),
            orientationMode = runCatching { OrientationLockMode.valueOf(obj.getString("orientationMode")) }
                .getOrDefault(OrientationLockMode.REVERSE_PORTRAIT),
            autoAlignHinge = obj.optBoolean("autoAlignHinge", false),
            bottomHeightFraction = obj.optDouble("bottomHeightFraction", 0.50).toFloat().coerceIn(0.40f, 0.60f),
            stickDeadzone = obj.optDouble("stickDeadzone", 0.12).toFloat().coerceIn(0.04f, 0.35f),
            activeProfileId = obj.optString("activeProfileId", "eden")
        )
    }

    private fun serializeProfiles(profiles: List<TouchMappingProfile>): String {
        val arr = JSONArray()
        profiles.forEach { p ->
            val pObj = JSONObject()
            pObj.put("id", p.id)
            pObj.put("name", p.name)
            val tArr = JSONArray()
            p.targets.forEach { t ->
                tArr.put(JSONObject().apply {
                    put("id", t.id)
                    put("label", t.label)
                    put("normX", t.normX.toDouble())
                    put("normY", t.normY.toDouble())
                    put("isStick", t.isStick)
                    put("stickRadiusNorm", t.stickRadiusNorm.toDouble())
                    put("enabled", t.enabled)
                })
            }
            pObj.put("targets", tArr)
            arr.put(pObj)
        }
        return arr.toString()
    }

    private fun parseProfiles(raw: String): List<TouchMappingProfile> {
        val arr = JSONArray(raw)
        val result = mutableListOf<TouchMappingProfile>()
        for (i in 0 until arr.length()) {
            val pObj = arr.getJSONObject(i)
            val tArr = pObj.getJSONArray("targets")
            val targets = mutableListOf<TouchTarget>()
            for (j in 0 until tArr.length()) {
                val tObj = tArr.getJSONObject(j)
                targets.add(
                    TouchTarget(
                        id = tObj.getString("id"),
                        label = tObj.getString("label"),
                        normX = tObj.getDouble("normX").toFloat().coerceIn(0.02f, 0.98f),
                        normY = tObj.getDouble("normY").toFloat().coerceIn(0.02f, 0.98f),
                        isStick = tObj.optBoolean("isStick", false),
                        stickRadiusNorm = tObj.optDouble("stickRadiusNorm", 0.14).toFloat(),
                        enabled = tObj.optBoolean("enabled", true)
                    )
                )
            }
            result.add(
                TouchMappingProfile(
                    id = pObj.getString("id"),
                    name = pObj.getString("name"),
                    targets = targets
                )
            )
        }
        return result
    }

    private fun mergeMissingDefaults(loaded: List<TouchMappingProfile>): List<TouchMappingProfile> {
        val defaultsById = defaultProfiles().associateBy { it.id }
        return loaded.map { profile ->
            val def = defaultsById[profile.id] ?: return@map profile
            val existingIds = profile.targets.map { it.id }.toSet()
            val missing = def.targets.filter { it.id !in existingIds }
            if (missing.isEmpty()) profile else profile.copy(targets = profile.targets + missing)
        }
    }

    fun defaultProfiles(): List<TouchMappingProfile> = listOf(
        TouchMappingProfile(
            id = "eden",
            name = "Eden / Peanut (Switch)",
            targets = listOf(
                TouchTarget("L_STICK", "L-Stick", 0.14f, 0.28f, isStick = true, stickRadiusNorm = 0.09f),
                TouchTarget("R_STICK", "R-Stick", 0.72f, 0.38f, isStick = true, stickRadiusNorm = 0.09f),
                TouchTarget(GamepadButton.DPAD_UP.name, "D↑", 0.25f, 0.35f),
                TouchTarget(GamepadButton.DPAD_DOWN.name, "D↓", 0.25f, 0.44f),
                TouchTarget(GamepadButton.DPAD_LEFT.name, "D←", 0.18f, 0.395f),
                TouchTarget(GamepadButton.DPAD_RIGHT.name, "D→", 0.32f, 0.395f),
                TouchTarget(GamepadButton.X.name, "X", 0.86f, 0.22f),
                TouchTarget(GamepadButton.B.name, "B", 0.86f, 0.32f),
                TouchTarget(GamepadButton.Y.name, "Y", 0.79f, 0.27f),
                TouchTarget(GamepadButton.A.name, "A", 0.93f, 0.27f),
                TouchTarget(GamepadButton.LT.name, "ZL", 0.08f, 0.10f),
                TouchTarget(GamepadButton.L1.name, "L", 0.19f, 0.10f),
                TouchTarget(GamepadButton.R1.name, "R", 0.81f, 0.10f),
                TouchTarget(GamepadButton.RT.name, "ZR", 0.92f, 0.10f),
                TouchTarget(GamepadButton.PAUSE.name, "-", 0.43f, 0.44f),
                TouchTarget(GamepadButton.START.name, "+", 0.57f, 0.44f),
                TouchTarget(GamepadButton.L3.name, "L3", 0.14f, 0.43f),
                TouchTarget(GamepadButton.R3.name, "R3", 0.86f, 0.43f),
                TouchTarget(GamepadButton.MENU.name, "Home", 0.50f, 0.44f, enabled = false)
            )
        ),
        TouchMappingProfile(
            id = "racing",
            name = "Đua xe (Racing)",
            targets = listOf(
                TouchTarget("L_STICK", "L-Stick", 0.16f, 0.36f, isStick = true, stickRadiusNorm = 0.09f),
                TouchTarget("R_STICK", "R-Stick", 0.65f, 0.28f, isStick = true, stickRadiusNorm = 0.09f, enabled = false),
                TouchTarget(GamepadButton.DPAD_UP.name, "D↑", 0.24f, 0.27f),
                TouchTarget(GamepadButton.DPAD_DOWN.name, "D↓", 0.24f, 0.37f),
                TouchTarget(GamepadButton.DPAD_LEFT.name, "D←", 0.10f, 0.39f),
                TouchTarget(GamepadButton.DPAD_RIGHT.name, "D→", 0.31f, 0.32f),
                TouchTarget(GamepadButton.RT.name, "RT", 0.88f, 0.40f),
                TouchTarget(GamepadButton.LT.name, "LT", 0.12f, 0.23f),
                TouchTarget(GamepadButton.A.name, "A", 0.88f, 0.28f),
                TouchTarget(GamepadButton.B.name, "B", 0.76f, 0.39f),
                TouchTarget(GamepadButton.X.name, "X", 0.76f, 0.28f),
                TouchTarget(GamepadButton.Y.name, "Y", 0.84f, 0.18f),
                TouchTarget(GamepadButton.L1.name, "L1", 0.16f, 0.14f),
                TouchTarget(GamepadButton.R1.name, "R1", 0.84f, 0.11f),
                TouchTarget(GamepadButton.L3.name, "L3", 0.36f, 0.42f),
                TouchTarget(GamepadButton.R3.name, "R3", 0.64f, 0.42f),
                TouchTarget(GamepadButton.PAUSE.name, "PAUSE", 0.93f, 0.07f),
                TouchTarget(GamepadButton.START.name, "START", 0.50f, 0.42f)
            )
        ),
        TouchMappingProfile(
            id = "action",
            name = "Hành động / ARPG",
            targets = listOf(
                TouchTarget("L_STICK", "L-Stick", 0.15f, 0.36f, isStick = true, stickRadiusNorm = 0.10f),
                TouchTarget("R_STICK", "R-Stick", 0.62f, 0.24f, isStick = true, stickRadiusNorm = 0.11f),
                TouchTarget(GamepadButton.DPAD_UP.name, "D↑", 0.34f, 0.33f),
                TouchTarget(GamepadButton.DPAD_DOWN.name, "D↓", 0.34f, 0.43f),
                TouchTarget(GamepadButton.DPAD_LEFT.name, "D←", 0.27f, 0.38f),
                TouchTarget(GamepadButton.DPAD_RIGHT.name, "D→", 0.41f, 0.38f),
                TouchTarget(GamepadButton.A.name, "A", 0.88f, 0.39f),
                TouchTarget(GamepadButton.B.name, "B", 0.77f, 0.41f),
                TouchTarget(GamepadButton.X.name, "X", 0.77f, 0.31f),
                TouchTarget(GamepadButton.Y.name, "Y", 0.88f, 0.27f),
                TouchTarget(GamepadButton.R1.name, "R1", 0.69f, 0.37f),
                TouchTarget(GamepadButton.RT.name, "RT", 0.90f, 0.18f),
                TouchTarget(GamepadButton.L1.name, "L1", 0.14f, 0.19f),
                TouchTarget(GamepadButton.LT.name, "LT", 0.26f, 0.19f),
                TouchTarget(GamepadButton.L3.name, "L3", 0.46f, 0.42f),
                TouchTarget(GamepadButton.R3.name, "R3", 0.58f, 0.42f),
                TouchTarget(GamepadButton.PAUSE.name, "PAUSE", 0.94f, 0.07f),
                TouchTarget(GamepadButton.START.name, "START", 0.08f, 0.07f)
            )
        ),
        TouchMappingProfile(
            id = "fps",
            name = "Bắn súng (FPS)",
            targets = listOf(
                TouchTarget("L_STICK", "L-Stick", 0.16f, 0.36f, isStick = true, stickRadiusNorm = 0.09f),
                TouchTarget("R_STICK", "R-Stick", 0.68f, 0.25f, isStick = true, stickRadiusNorm = 0.13f),
                TouchTarget(GamepadButton.DPAD_UP.name, "D↑", 0.35f, 0.33f),
                TouchTarget(GamepadButton.DPAD_DOWN.name, "D↓", 0.35f, 0.43f),
                TouchTarget(GamepadButton.DPAD_LEFT.name, "D←", 0.28f, 0.38f),
                TouchTarget(GamepadButton.DPAD_RIGHT.name, "D→", 0.42f, 0.38f),
                TouchTarget(GamepadButton.RT.name, "RT", 0.88f, 0.37f),
                TouchTarget(GamepadButton.LT.name, "LT", 0.90f, 0.24f),
                TouchTarget(GamepadButton.A.name, "A", 0.84f, 0.44f),
                TouchTarget(GamepadButton.B.name, "B", 0.74f, 0.44f),
                TouchTarget(GamepadButton.X.name, "X", 0.78f, 0.34f),
                TouchTarget(GamepadButton.Y.name, "Y", 0.52f, 0.43f),
                TouchTarget(GamepadButton.L1.name, "L1", 0.12f, 0.21f),
                TouchTarget(GamepadButton.R1.name, "R1", 0.66f, 0.39f),
                TouchTarget(GamepadButton.L3.name, "L3", 0.16f, 0.13f),
                TouchTarget(GamepadButton.R3.name, "R3", 0.64f, 0.44f),
                TouchTarget(GamepadButton.PAUSE.name, "PAUSE", 0.94f, 0.07f)
            )
        ),
        TouchMappingProfile(
            id = "moba",
            name = "MOBA / Liên Quân",
            targets = listOf(
                TouchTarget("L_STICK", "L-Stick", 0.15f, 0.38f, isStick = true, stickRadiusNorm = 0.09f),
                TouchTarget("R_STICK", "R-Stick", 0.62f, 0.23f, isStick = true, stickRadiusNorm = 0.10f),
                TouchTarget(GamepadButton.DPAD_UP.name, "D↑", 0.32f, 0.33f),
                TouchTarget(GamepadButton.DPAD_DOWN.name, "D↓", 0.32f, 0.43f),
                TouchTarget(GamepadButton.DPAD_LEFT.name, "D←", 0.25f, 0.38f),
                TouchTarget(GamepadButton.DPAD_RIGHT.name, "D→", 0.39f, 0.38f),
                TouchTarget(GamepadButton.A.name, "A", 0.90f, 0.41f),
                TouchTarget(GamepadButton.X.name, "X", 0.77f, 0.42f),
                TouchTarget(GamepadButton.Y.name, "Y", 0.81f, 0.32f),
                TouchTarget(GamepadButton.B.name, "B", 0.91f, 0.27f),
                TouchTarget(GamepadButton.R1.name, "R1", 0.66f, 0.42f),
                TouchTarget(GamepadButton.RT.name, "RT", 0.58f, 0.42f),
                TouchTarget(GamepadButton.L1.name, "L1", 0.48f, 0.42f),
                TouchTarget(GamepadButton.LT.name, "LT", 0.10f, 0.12f),
                TouchTarget(GamepadButton.L3.name, "L3", 0.14f, 0.21f),
                TouchTarget(GamepadButton.R3.name, "R3", 0.74f, 0.18f),
                TouchTarget(GamepadButton.PAUSE.name, "PAUSE", 0.95f, 0.07f)
            )
        )
    )
}
