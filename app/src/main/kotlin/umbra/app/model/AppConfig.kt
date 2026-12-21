// What the Config screen holds: the UmbraDB server's and the Midnight node's addresses, the network and the genesis
// expected, the start date, the padding of the PIR calls, whether synced data is kept on the device, and the following
// of new heights; and, set on the Wallet screen, whether the wallet reads its unshielded tokens. Nothing of it is
// secret; it is kept in the app's settings as one JSON value (`Settings`), as the web wallet keeps its configuration in
// the browser's local storage (`src/ui/main.ts`, `loadConfig`).
//
// The default addresses come from the build (`BuildConfig.UMBRA_DEFAULT_SERVER`, `UMBRA_DEFAULT_NODE`, set in
// `app/build.gradle.kts`), as the web wallet's come from the addresses its dev server was started with: the public
// Preprod servers over TLS, which a phone reaches. A server of a developer's own is typed in Config, or given to a build
// as its default. A transfer is proved on the device by default; Config may set an external proof server instead, as the
// web wallet's Config does (`proving`, `proofServer`). A configuration saved by an earlier build, which held a proof
// server's address under another key (`prover`) or the iOS app's scan choice (`scanner`), loads as before; those keys are
// not read.
//
// The scan of the commitments file is the CPU's cores: the iOS app's choice of Metal has no counterpart here.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/AppConfig.swift.

package umbra.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import umbra.wallet.MaterialStore
import umbra.wallet.Padding
import umbra.wallet.SyncOptions
import umbra.wallet.WalletOptions
import umbra.wallet.preprodGenesis
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/** A network the app knows: the address prefix, its name, and the genesis a manifest must name (empty: the server's). */
data class KnownNetwork(val key: String, val label: String, val genesis: String)

/** The networks the app knows: the address prefix, and the genesis a manifest must name (empty: the server's is taken). */
val networks: List<KnownNetwork> = listOf(
    KnownNetwork("preprod", "Preprod", preprodGenesis),
    KnownNetwork("preview", "Preview", ""),
    KnownNetwork("mainnet", "Mainnet", ""),
    KnownNetwork("undeployed", "Undeployed (local)", ""),
)

fun networkLabel(key: String): String = networks.firstOrNull { it.key == key }?.label ?: key

/** A padding policy and what it does. */
data class PaddingText(val padding: Padding, val text: String)

/** The padding policies, each with what it does, in the web wallet's words. */
val paddingTexts: List<PaddingText> = listOf(
    PaddingText(Padding.full, "Always 32 requests. The server learns nothing from sizes"),
    PaddingText(Padding.pad8, "8 when 8 or fewer rows are read, 32 otherwise"),
    PaddingText(Padding.pad4, "4, 16 or 32"),
    PaddingText(Padding.pow2, "The next power of two, at least 1. The server cannot tell 0 rows from 1"),
    PaddingText(Padding.none, "No padding, and no call with nothing to read. The server learns the exact counts"),
)

/** Swift's `var`s: change one with `copy(…)`. */
@Serializable
data class AppConfig(
    val server: String,
    val network: String,
    val genesis: String,
    /** The wallet's start date, `YYYY-MM-DD`; empty reads every file from its start. */
    val startDate: String,
    val padding: String,
    val persist: Boolean,
    val follow: Boolean,
    /**
     * The delay, in blocks, between finding something of the wallet's in the files (a topic message, the files' tails)
     * and reading it privately in an incremental update; 0, the default, reads it at once. It replaced the setting for a
     * sync every N heights, whose saved value is not read.
     */
    val delay: Int,
    /** The Midnight node a transfer is submitted to. */
    val node: String,
    /** Where the prover's proving material is downloaded from (Details, Prover). */
    val materialSource: String = MaterialStore.defaultSource,
    /**
     * Whether the wallet reads its unshielded outputs (`/unshielded/…`, the topic `unshielded.changes`): on from the
     * first sync, until the switch of the Wallet screen's Unshielded tokens section turns it off. Each read names the
     * wallet's unshielded address to the server. A configuration saved before the switch existed loads with it on.
     */
    val unshielded: Boolean = true,
    /**
     * Where a transfer is proved: `app`, the prover in this app (the default), or `server`, the proof server at
     * `proofServer`, which is given the coins' secret keys and so should be the user's own.
     */
    val proving: String = provingInApp,
    /** The proof server's base URL, for `proving` `server`. */
    val proofServer: String = "",
) {
    companion object {
        val defaults: AppConfig
            get() = AppConfig(
                server = trimmingSpaces(BuildConfig.UMBRA_DEFAULT_SERVER), network = "preprod", genesis = preprodGenesis, startDate = "",
                padding = Padding.pow2.rawValue, persist = true, follow = true, delay = 0, node = trimmingSpaces(BuildConfig.UMBRA_DEFAULT_NODE),
            )

        private const val key = "umbra-wallet-config"

        /** `proving`'s two values. */
        const val provingInApp = "app"
        const val provingAtServer = "server"

        /** As Swift's `JSONDecoder` reads it: a key this build does not know is left unread. */
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /**
         * The configuration kept, over the defaults for any field it lacks; a key it no longer has (an earlier build's
         * `prover`, the iOS app's `scanner`) is left unread.
         */
        fun load(settings: SettingsStore = Settings.store): AppConfig {
            val text = settings.string(key) ?: return defaults
            val stored = try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return defaults
            val merged = JsonObject(json.encodeToJsonElement(serializer(), defaults) as JsonObject + stored)
            return try {
                json.decodeFromJsonElement(serializer(), merged)
            } catch (e: Exception) {
                defaults
            }
        }

        fun removeSaved(settings: SettingsStore = Settings.store) {
            settings.remove(key)
        }
    }

    fun save(settings: SettingsStore = Settings.store) {
        settings.setString(key, json.encodeToString(serializer(), this))
    }

    /** The wallet's options as this configuration gives them (`walletOptions` of the web wallet's page). */
    val walletOptions: WalletOptions
        get() {
            val g = trimmingSpaces(genesis)
            val n = trimmingSpaces(node)
            return WalletOptions(
                network = network,
                sync = SyncOptions(
                    expectedGenesis = g.ifEmpty { null },
                    startDate = startSeconds,
                    padding = Padding.fromRawValue(padding) ?: Padding.pow2,
                    maxCalls = 4,
                ),
                readDelay = maxOf(0, delay).toLong(),
                unshielded = unshielded,
                node = n.ifEmpty { null },
            )
        }

    /** The start date as seconds since 1970 at midnight UTC; null when none is set. */
    val startSeconds: Long?
        get() {
            if (startDate.isEmpty()) return null
            return try {
                LocalDate.parse(startDate).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            } catch (e: DateTimeParseException) {
                null
            }
        }

    val serverTrimmed: String get() = trimmingSpacesAndNewlines(server)

    /** The proof server a transfer is proved at: its base URL as typed, trimmed; null for the prover in this app. */
    val proofServerInUse: String?
        get() = if (proving == provingAtServer) trimmingSpacesAndNewlines(proofServer).ifEmpty { null } else null
}
