package app.horserevenue.horsekit

/** Horse Revenue's API. */
public const val HORSE_PRODUCTION_URL: String = "https://tally-api-755619271848.us-central1.run.app"

public enum class HorseLogLevel { DEBUG, INFO, WARN, ERROR, NONE }

/**
 * How previously owned Google Play purchases reach a customer.
 *
 * - [ON_RESTORE] (default): nothing happens until the user taps Restore Purchases (or buys), or the
 *   app calls [Horse.syncPurchases]. Entitlements follow *your* app user id, so a fresh install
 *   starts locked and the paywall is testable.
 * - [AUTOMATIC]: the SDK claims them silently at launch. Convenient, but a reinstall unlocks
 *   itself and you never see the paywall again on that device.
 *
 * Purchases made **in this install**, and renewals of them, are always recognised at once.
 */
public enum class RestorePolicy { ON_RESTORE, AUTOMATIC }

/**
 * Whether the SDK reaches the network by itself ([AUTOMATIC]: config, customer and remote config
 * at launch and on every foreground) or only when the app asks ([ON_DEMAND]: a kids app whose play
 * area is offline by rule). Under [ON_DEMAND], analytics must be off as well.
 */
public enum class StartPolicy { AUTOMATIC, ON_DEMAND }

public data class HorseConfiguration(
    /** The app's public key (`pk_…`), on the app's Settings tab in the dashboard. Safe in the app. */
    val apiKey: String,
    /** Your id for this user; null → an anonymous id this install keeps. */
    val appUserId: String? = null,
    val baseUrl: String = HORSE_PRODUCTION_URL,
    val logLevel: HorseLogLevel = HorseLogLevel.WARN,
    val restorePolicy: RestorePolicy = RestorePolicy.ON_RESTORE,
    val startPolicy: StartPolicy = StartPolicy.AUTOMATIC,
    /**
     * Product analytics: sessions, screens, the paywall funnel and [Horse.track]. On by default;
     * off sends nothing at all, not even a session.
     */
    val analytics: Boolean = true,
    /**
     * Consume consumables once the server has them (default). Set false if the app consumes them
     * itself; Horse still acknowledges every purchase so Google Play doesn't refund it.
     */
    val consumeConsumables: Boolean = true,
)
