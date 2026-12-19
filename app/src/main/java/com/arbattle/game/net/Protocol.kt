package com.arbattle.game.net

import com.arbattle.game.game.GameConfig
import com.arbattle.game.math.Vector3
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wire protocol for the multiplayer WebSocket.
 *
 * Transport is JSON text frames. Every message carries a `type` discriminator. The
 * server (`backend/`, Rust + Axum) is authoritative for match state, health, score and
 * hit validation; clients only send *intent* (`fire`, `pose`, `ready`, ...) and render
 * whatever the server sends back.
 *
 * Keeping this in one file makes the client/server contract easy to diff against
 * `backend/src/main.rs`.
 */
object Protocol {

    // ---------------------------------------------------------------- messages in

    const val TYPE_CREATE_ROOM = "create_room"
    const val TYPE_JOIN_ROOM = "join_room"
    const val TYPE_READY = "ready"
    const val TYPE_SYNC_ARENA = "sync_arena"
    const val TYPE_START_MATCH = "start_match"
    const val TYPE_POSE = "pose"
    const val TYPE_FIRE = "fire"
    const val TYPE_RELOAD = "reload"
    const val TYPE_SELECT_WEAPON = "select_weapon"
    const val TYPE_PICKUP = "pickup"
    const val TYPE_REMATCH = "rematch_request"
    const val TYPE_LEAVE = "leave"
    const val TYPE_PING = "ping"

    // ---------------------------------------------------------------- messages out

    const val TYPE_ROOM_CREATED = "room_created"
    const val TYPE_JOINED = "joined"
    const val TYPE_PLAYER_JOINED = "player_joined"
    const val TYPE_PLAYER_LEFT = "player_left"
    const val TYPE_READY_STATE = "ready_state"
    const val TYPE_ARENA_SYNC = "arena_sync"
    const val TYPE_MATCH_START = "match_start"
    const val TYPE_STATE = "state"
    const val TYPE_HIT_CONFIRMED = "hit_confirmed"
    const val TYPE_HIT_REJECTED = "hit_rejected"
    const val TYPE_MATCH_END = "match_end"
    const val TYPE_REMATCH_STATE = "rematch_state"
    const val TYPE_ERROR = "error"
    const val TYPE_PONG = "pong"
    const val TYPE_PICKUP_RESULT = "pickup_result"

    // ---------------------------------------------------------------- builders

    fun createRoom(name: String): JSONObject =
        JSONObject().put("type", TYPE_CREATE_ROOM).put("name", name)

    fun joinRoom(room: String, name: String, playerId: String?): JSONObject =
        JSONObject().put("type", TYPE_JOIN_ROOM)
            .put("room", room.uppercase())
            .put("name", name)
            .apply { if (playerId != null) put("player_id", playerId) }

    fun ready(value: Boolean): JSONObject =
        JSONObject().put("type", TYPE_READY).put("value", value)

    /**
     * Reports this device's camera pose at the sync moment so the server can pair the
     * two devices into one arena frame.
     */
    fun syncArena(
        role: String,
        yaw: Float,
        position: Vector3
    ): JSONObject = JSONObject().put("type", TYPE_SYNC_ARENA)
        .put("role", role)
        .put("yaw", yaw.toDouble())
        .put("pos", vectorJson(position))

    fun startMatch(): JSONObject = JSONObject().put("type", TYPE_START_MATCH)

    /** High-frequency pose broadcast (default 10 Hz). */
    fun pose(position: Vector3, yaw: Float, timestampMs: Long): JSONObject =
        JSONObject().put("type", TYPE_POSE)
            .put("pos", vectorJson(position))
            .put("yaw", yaw.toDouble())
            .put("ts", timestampMs)

    /**
     * Shot intent. The server re-validates origin/direction against the enemy's
     * server-side position; a client never reports "I hit you".
     */
    fun fire(origin: Vector3, direction: Vector3, timestampMs: Long): JSONObject =
        JSONObject().put("type", TYPE_FIRE)
            .put("origin", vectorJson(origin))
            .put("direction", vectorJson(direction))
            .put("ts", timestampMs)

    /** Reload intent. The server owns the 1600 ms timer and refills the magazine. */
    fun reload(): JSONObject = JSONObject().put("type", TYPE_RELOAD)

    fun pickup(pickupId: String): JSONObject =
        JSONObject().put("type", TYPE_PICKUP)
            .put("loot_id", pickupId)
            .put("id", pickupId) // legacy field for the old server

    /** Loadout choice from the lobby: "pistol" / "smg" / "sniper". */
    fun selectWeapon(weapon: String): JSONObject =
        JSONObject().put("type", TYPE_SELECT_WEAPON).put("weapon", weapon)

    fun rematch(): JSONObject = JSONObject().put("type", TYPE_REMATCH)

    fun leave(): JSONObject = JSONObject().put("type", TYPE_LEAVE)

    fun ping(timestampMs: Long): JSONObject =
        JSONObject().put("type", TYPE_PING).put("ts", timestampMs)

    // ---------------------------------------------------------------- parsing

    /** Parsed server message. Unknown types are ignored rather than crashing the client. */
    sealed class ServerMessage {
        abstract val type: String

        data class RoomCreated(
            val room: String,
            val playerId: String,
            val config: GameConfig,
            /** Arena spawn for this player; null on old servers. */
            val spawnPosition: Vector3? = null
        ) : ServerMessage() {
            override val type = TYPE_ROOM_CREATED
        }

        data class Joined(
            val room: String,
            val playerId: String,
            val role: String,
            val config: GameConfig,
            val players: List<RemotePlayer>,
            val spawnPosition: Vector3? = null
        ) : ServerMessage() {
            override val type = TYPE_JOINED
        }

        data class PlayerJoined(val playerId: String, val name: String) : ServerMessage() {
            override val type = TYPE_PLAYER_JOINED
        }

        data class PlayerLeft(val playerId: String) : ServerMessage() {
            override val type = TYPE_PLAYER_LEFT
        }

        data class ReadyState(val playerId: String, val ready: Boolean) : ServerMessage() {
            override val type = TYPE_READY_STATE
        }

        data class ArenaSync(
            val hostYaw: Float,
            val hostPos: Vector3,
            val guestYaw: Float,
            val guestPos: Vector3
        ) : ServerMessage() {
            override val type = TYPE_ARENA_SYNC
        }

        data class MatchStart(
            val startsInMs: Long,
            val round: Int,
            val config: GameConfig
        ) : ServerMessage() {
            override val type = TYPE_MATCH_START
        }

        data class State(
            val timeRemainingMs: Long,
            val players: List<RemotePlayer>,
            val loot: List<LootItem> = emptyList()
        ) : ServerMessage() {
            override val type = TYPE_STATE
        }

        data class HitConfirmed(
            val shooter: String,
            val target: String,
            val damage: Int,
            val targetHealth: Int,
            /** True for a headshot (36 base damage vs 18 body). Absent on old servers. */
            val headshot: Boolean = false
        ) : ServerMessage() {
            override val type = TYPE_HIT_CONFIRMED
        }

        data class HitRejected(val reason: String) : ServerMessage() {
            override val type = TYPE_HIT_REJECTED
        }

        data class MatchEnd(
            val winnerId: String?,
            val reason: String,
            val scores: Map<String, Int>
        ) : ServerMessage() {
            override val type = TYPE_MATCH_END
        }

        data class RematchState(val votes: Map<String, Boolean>) : ServerMessage() {
            override val type = TYPE_REMATCH_STATE
        }

        data class Error(val code: String, val message: String) : ServerMessage() {
            override val type = TYPE_ERROR
        }

        data class PickupResult(
            val ok: Boolean,
            val lootId: String,
            val lootType: String,
            val message: String
        ) : ServerMessage() {
            override val type = TYPE_PICKUP_RESULT
        }

        data object Pong : ServerMessage() {
            override val type = TYPE_PONG
        }

        /** Anything the client does not understand yet. Logged, never fatal. */
        data class Unknown(override val type: String, val raw: JSONObject) : ServerMessage()
    }

    /** A player as described by the server. */
    data class RemotePlayer(
        val id: String,
        val name: String,
        val health: Int,
        val score: Int,
        val ready: Boolean,
        val connected: Boolean,
        val position: Vector3,
        val yaw: Float,
        val down: Boolean,
        /** Magazine rounds, or null when the server predates ammo (keep local count). */
        val ammo: Int? = null,
        /** Reload in progress, or null when the server predates ammo. */
        val reloading: Boolean? = null,
        /** Equipped weapon id ("pistol"/"smg"/"sniper"), null on old servers. */
        val weapon: String? = null,
        val isHost: Boolean = false,
        /** Server spawn point; changes on respawn, own entry drives pose origin. */
        val spawnPosition: Vector3? = null
    )

    /** A loot drop on the arena floor: medkit / ammo / weapon_smg / weapon_sniper. */
    data class LootItem(
        val id: String,
        val type: String,
        val position: Vector3
    ) {
        val label: String
            get() = when (type) {
                "medkit" -> "MEDKIT"
                "ammo" -> "AMMO"
                "weapon_smg" -> "SMG"
                "weapon_sniper" -> "SNIPER"
                else -> type.uppercase()
            }
    }

    fun parse(raw: String): ServerMessage? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return parse(json)
    }

    fun parse(json: JSONObject): ServerMessage? {
        val type = json.optString("type")
        if (type.isEmpty()) return null

        return when (type) {
            TYPE_ROOM_CREATED -> ServerMessage.RoomCreated(
                room = json.optString("room"),
                playerId = json.optString("player_id"),
                config = readConfig(json.optJSONObject("config")),
                spawnPosition = readSpawn(json)
            )

            TYPE_JOINED -> ServerMessage.Joined(
                room = json.optString("room"),
                playerId = json.optString("player_id"),
                role = json.optString("role", "guest"),
                config = readConfig(json.optJSONObject("config")),
                players = readPlayers(json.optJSONArray("players")),
                spawnPosition = readSpawn(json)
            )

            TYPE_PLAYER_JOINED -> ServerMessage.PlayerJoined(
                playerId = json.optString("player_id"),
                name = json.optString("name")
            )

            TYPE_PLAYER_LEFT -> ServerMessage.PlayerLeft(playerId = json.optString("player_id"))

            TYPE_READY_STATE -> ServerMessage.ReadyState(
                playerId = json.optString("player_id"),
                ready = json.optBoolean("ready")
            )

            TYPE_ARENA_SYNC -> ServerMessage.ArenaSync(
                hostYaw = json.optDouble("host_yaw", 0.0).toFloat(),
                hostPos = readVector(json.optJSONArray("host_pos")),
                guestYaw = json.optDouble("guest_yaw", 0.0).toFloat(),
                guestPos = readVector(json.optJSONArray("guest_pos"))
            )

            TYPE_MATCH_START -> ServerMessage.MatchStart(
                startsInMs = json.optLong("starts_in_ms", 3_000L),
                round = json.optInt("round", 1),
                config = readConfig(json.optJSONObject("config"))
            )

            TYPE_STATE -> ServerMessage.State(
                timeRemainingMs = json.optLong("time_left_ms", 0L).coerceAtLeast(0L),
                players = readPlayers(json.optJSONArray("players")),
                loot = readLoot(json.optJSONArray("loot"))
            )

            TYPE_PICKUP_RESULT -> ServerMessage.PickupResult(
                ok = json.optBoolean("ok", false),
                lootId = json.optString("loot_id", json.optString("id")),
                // Server sends the loot kind as effect (medkit/ammo/weapon_*).
                lootType = json.optString("effect")
                    .ifEmpty { json.optString("loot_type") }
                    .ifEmpty { json.optString("kind") },
                message = json.optString("message")
                    .ifEmpty { json.optString("reason") }
            )

            TYPE_HIT_CONFIRMED -> ServerMessage.HitConfirmed(
                shooter = json.optString("shooter"),
                target = json.optString("target"),
                damage = json.optInt("damage", 0).coerceIn(0, 10_000),
                targetHealth = json.optInt("target_health", 0).coerceIn(0, 10_000),
                headshot = json.optBoolean("headshot", false)
            )

            TYPE_HIT_REJECTED -> ServerMessage.HitRejected(reason = json.optString("reason"))

            TYPE_MATCH_END -> ServerMessage.MatchEnd(
                winnerId = json.optString("winner_id").ifEmpty { null },
                reason = json.optString("reason"),
                scores = readScores(json.optJSONObject("scores"))
            )

            TYPE_REMATCH_STATE -> ServerMessage.RematchState(
                votes = readBools(json.optJSONObject("votes"))
            )

            TYPE_ERROR -> ServerMessage.Error(
                code = json.optString("code", "unknown"),
                message = json.optString("message")
            )

            TYPE_PONG -> ServerMessage.Pong

            else -> ServerMessage.Unknown(type, json)
        }
    }

    // ---------------------------------------------------------------- helpers

    /** spawn_position (Phase 2) or spawn_pos; null when absent/malformed. */
    fun readSpawn(json: JSONObject): Vector3? {
        val array = json.optJSONArray("spawn_position")
            ?: json.optJSONArray("spawn_pos")
            ?: return null
        if (array.length() < 3) return null
        return readVector(array)
    }

    fun readLoot(array: JSONArray?): List<LootItem> {
        if (array == null) return emptyList()
        val result = ArrayList<LootItem>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id").ifEmpty { o.optString("loot_id") }
            if (id.isEmpty()) continue
            result += LootItem(
                id = id,
                type = o.optString("type").ifEmpty { o.optString("kind", "loot") },
                position = readVector(
                    o.optJSONArray("position") ?: o.optJSONArray("pos")
                )
            )
        }
        return result
    }

    /** NaN/infinite coordinates must never reach the wire or the renderer. */
    private fun sanitize(value: Double, fallback: Double = 0.0): Double =
        if (value.isFinite()) value.coerceIn(-1_000.0, 1_000.0) else fallback

    fun vectorJson(v: Vector3): JSONArray = JSONArray()
        .put(sanitize(v.x.toDouble()))
        .put(sanitize(v.y.toDouble()))
        .put(sanitize(v.z.toDouble()))

    fun readVector(array: JSONArray?): Vector3 {
        if (array == null || array.length() < 3) return Vector3.ZERO
        return Vector3(
            sanitize(array.optDouble(0, 0.0)).toFloat(),
            sanitize(array.optDouble(1, 0.0)).toFloat(),
            sanitize(array.optDouble(2, 0.0)).toFloat()
        )
    }

    fun readPlayers(array: JSONArray?): List<RemotePlayer> {
        if (array == null) return emptyList()
        val result = ArrayList<RemotePlayer>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            result += RemotePlayer(
                id = o.optString("id"),
                name = o.optString("name"),
                health = o.optInt("health", 0).coerceIn(0, 10_000),
                score = o.optInt("score", 0).coerceIn(-100_000, 100_000),
                ready = o.optBoolean("ready"),
                connected = o.optBoolean("connected", true),
                position = readVector(o.optJSONArray("pos")),
                yaw = sanitize(o.optDouble("yaw", 0.0)).toFloat(),
                down = o.optBoolean("down"),
                // Nullable on purpose: an old server omits these, and the client
                // then keeps its locally predicted ammo instead of resetting to 12.
                ammo = if (o.has("ammo")) o.optInt("ammo", 12).coerceIn(0, 1_000) else null,
                reloading = if (o.has("reloading")) o.optBoolean("reloading", false) else null,
                weapon = o.optString("weapon").ifEmpty { null },
                isHost = o.optBoolean("is_host", o.optBoolean("host", false)),
                spawnPosition = readSpawn(o)
            )
        }
        return result
    }

    /**
     * Reads match rules from the server, falling back to client defaults for any field
     * the server omitted. Unknown fields are ignored.
     */
    fun readConfig(json: JSONObject?): GameConfig {
        val defaults = GameConfig.DEFAULT
        if (json == null) return defaults
        return defaults.copy(
            maxHealth = json.optInt("max_health", defaults.maxHealth).coerceIn(1, 10_000),
            damagePerHit = json.optInt(
                "body_damage",
                json.optInt("damage_per_hit", defaults.damagePerHit)
            ).coerceIn(0, 1_000),
            magSize = json.optInt("mag_size", defaults.magSize).coerceIn(1, 100),
            reloadMs = json.optLong("reload_ms", defaults.reloadMs).coerceIn(0L, 10_000L),
            bodyDamage = json.optInt(
                "body_damage",
                json.optInt("damage_per_hit", defaults.bodyDamage)
            ).coerceIn(0, 1_000),
            headshotDamage = json.optInt("headshot_damage", defaults.headshotDamage)
                .coerceIn(0, 1_000),
            fireCooldownMs = json.optLong("fire_cooldown_ms", defaults.fireCooldownMs)
                .coerceIn(0L, 5_000L),
            matchDurationSec = json.optInt("match_duration_sec", defaults.matchDurationSec)
                .coerceIn(10, 3_600),
            respawnEnabled = json.optBoolean("respawn_enabled", defaults.respawnEnabled),
            respawnDelayMs = json.optLong("respawn_delay_ms", defaults.respawnDelayMs)
                .coerceIn(0L, 60_000L),
            weaponRangeM = sanitize(
                json.optDouble("weapon_range_m", defaults.weaponRangeM.toDouble()),
                defaults.weaponRangeM.toDouble()
            ).toFloat().coerceIn(1f, 200f),
            playerMarkerRadiusM = sanitize(
                json.optDouble(
                    "player_marker_radius_m",
                    json.optDouble("target_radius_m", defaults.playerMarkerRadiusM.toDouble())
                ),
                defaults.playerMarkerRadiusM.toDouble()
            ).toFloat().coerceIn(0.05f, 2f),
            healthPickupCount = json.optInt("health_pickup_count", defaults.healthPickupCount)
                .coerceIn(0, 50),
            pickupHealAmount = json.optInt("pickup_heal_amount", defaults.pickupHealAmount)
                .coerceIn(0, 1_000),
            scorePerHit = json.optInt("score_per_hit", defaults.scorePerHit)
                .coerceIn(0, 100_000),
            scorePerWin = json.optInt("score_per_win", defaults.scorePerWin)
                .coerceIn(0, 100_000),
            hitAngularToleranceRad = sanitize(
                json.optDouble(
                    "hit_angular_tolerance_rad",
                    defaults.hitAngularToleranceRad.toDouble()
                ),
                defaults.hitAngularToleranceRad.toDouble()
            ).toFloat().coerceIn(0f, 0.5f),
            maxAllowedDamage = json.optInt("max_allowed_damage", defaults.maxAllowedDamage)
                .coerceIn(0, 1_000)
        )
    }

    private fun readScores(json: JSONObject?): Map<String, Int> {
        if (json == null) return emptyMap()
        val keys = json.keys()
        val result = HashMap<String, Int>()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = json.optInt(key, 0)
        }
        return result
    }

    private fun readBools(json: JSONObject?): Map<String, Boolean> {
        if (json == null) return emptyMap()
        val keys = json.keys()
        val result = HashMap<String, Boolean>()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = json.optBoolean(key)
        }
        return result
    }
}