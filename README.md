# HorseKit for Android

The Android SDK for [Horse Revenue](https://horserevenue.app): Google Play subscriptions and
one-time products, entitlements, offerings (paywalls), remote config, access codes and product
analytics. The same API as HorseKit for iPhone, the Kotlin way, and the same Horse app: an app sold
on both stores shares its customers, entitlements, offerings and remote config.

Kotlin, coroutines, Google Play Billing Library 9, minSdk 24.

> **Status: preview.** The SDK works end to end against Horse, but it is not on Maven Central yet
> and the dashboard's Google Play setup screens are still being built. To try it now, build it from
> this repository (below) and write to [info@horserevenue.app](mailto:info@horserevenue.app) so we
> can set your Play app up with you.

## Install

Once released, from Maven Central:

```kotlin
dependencies {
    implementation("app.horserevenue:horsekit:1.0.0")
}
```

Until then, `./gradlew :horsekit:publishToMavenLocal` builds the same artifact into `~/.m2`, and
`mavenLocal()` in your repositories picks it up.

## Set up in Horse

1. **The Play developer account.** Give Horse read access to it: in Play Console → Users and
   permissions, invite the service account Horse gives you with *View app information*, *View
   financial data* and *Manage orders and subscriptions* for the app.
2. **The app's Play listing.** Its package name. An app sold on both stores keeps one Horse app.
3. **Products.** Import them from Play or add them by hand. A subscription is one product per base
   plan, `subscriptionId:basePlanId` (`premium:monthly`); a one-time product is its product id.
   Attach entitlements as on iPhone.
4. **Offerings.** Each package names its Play product beside its App Store one; a package with only
   one store's product is shown only on that store's phones.
5. **Notifications.** Play Console → Monetization setup → Real-time developer notifications: the
   topic `projects/tally-iap-prod/topics/play-rtdn`. Until it is set, renewals and cancellations
   reach Horse only when the app opens.

## Use

```kotlin
// Application.onCreate:
Horse.configure(this, HorseConfiguration(apiKey = "pk_…", appUserId = currentUserId))   // null → anonymous

// Paywall (from a coroutine):
val offerings = Horse.shared.offerings()
val result = Horse.shared.purchase(activity, offerings.current!!.monthly!!)
if (!result.userCancelled) close()

// Access:
if (Horse.shared.isEntitled("pro")) unlock()
Horse.shared.customerInfoFlow.collect { info -> render(info?.isEntitled("pro") == true) }

// Remote config:
val headline = Horse.shared.remoteConfig.string("paywall_headline")
```

- **Which offer is bought.** A package's product is one base plan; `purchase` buys its
  `defaultOption`: the longest free trial Play still offers this user, else the cheapest intro
  price, else the base plan. Pass a `SubscriptionOption` from `storeProduct.subscriptionOptions` to
  choose another; tag an offer `horse-ignore-offer` in Play Console to keep it from being chosen by
  default (a win-back offer you show yourself).
- **Upgrades and downgrades.** `purchase(activity, pkg, oldPurchaseToken = current.purchaseToken)`
  replaces that subscription now, with the unused time credited.
- **Restore.** `restorePurchases()` behind a Restore button claims everything the Google account
  owns for the current user. As on iPhone, a fresh install starts locked (`RestorePolicy.ON_RESTORE`);
  `RestorePolicy.AUTOMATIC` claims at launch instead.
- **Sign-in.** `logIn(userId)` moves an anonymous user's purchases to the signed-in id; `logOut()`
  starts a new anonymous id.
- **Pending payments.** A purchase Play holds (cash, a slow card) throws
  `HorseException.PurchasePending`; when it is paid it reaches Horse by itself.
- **Consumables** are consumed once Horse has them (`consumeConsumables = false` to do it yourself).
- **Paywall conversion**: `paywallShown(offering, placement)` where the paywall appears and
  `paywallClosed(…)` where it goes; `purchase(activity, pkg)` credits the purchase to it.
- **Analytics**: `track("export_started", mapOf("stems" to 4))`, `screen("Settings")`. Sessions,
  the paywall funnel and purchases are recorded without app code. `analytics = false` sends nothing.
- **Access codes**: `redeem(code)` → `RedeemCodeException` when it can't be redeemed.

### What HorseKit does on its own

Every purchase carries the customer's `appAccountToken` as Play's obfuscated account id, so
Google's notifications name the customer. Horse acknowledges each purchase once it has stored it;
when Horse can't be reached the purchase unlocks from Play, waits in a queue and is sent on the next
launch, foreground or call — and if it still hasn't arrived after two days the device acknowledges
it, because Google refunds a purchase nobody acknowledged within three. Customer info and remote
config are cached for offline use.

## Developing

```bash

./gradlew :horsekit:testDebugUnitTest   # unit tests (no server)
./gradlew :horsekit:lintRelease :horsekit:assembleRelease
```

`HorseCoreE2ETest` runs against a real Horse server and is skipped unless `HORSE_E2E_CONFIG` points
at one; the other tests need nothing.

### Releasing to Maven Central

The artifacts are `app.horserevenue:horsekit` (version in `gradle.properties`). Once, before the
first release: register the namespace `app.horserevenue` at central.sonatype.com and prove it with
the TXT record it gives for horserevenue.app; make a Central Portal token and a GPG signing key, and
put them in `~/.gradle/gradle.properties` (never in the repo):

```
mavenCentralUsername=…
mavenCentralPassword=…
signingInMemoryKey=…
signingInMemoryKeyId=…
signingInMemoryKeyPassword=…
```

Then bump `VERSION_NAME` and run `./gradlew :horsekit:publishAndReleaseToMavenCentral`.
`./gradlew :horsekit:publishToMavenLocal` builds the same artifacts into `~/.m2` to try them first.

## Support

Questions, bugs and feature requests: open an issue here, or write to
[info@horserevenue.app](mailto:info@horserevenue.app). The iOS SDK is
[HorseRevenue/horsekit-ios](https://github.com/HorseRevenue/horsekit-ios).

## License

MIT — see [LICENSE](LICENSE).
