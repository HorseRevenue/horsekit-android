plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
}

android {
    namespace = "app.horserevenue.horsekit"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"${project.property("VERSION_NAME")}\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin {
    explicitApi()
}

dependencies {
    api(libs.coroutines.android)
    api(libs.serialization.json)
    implementation(libs.billing)
    implementation(libs.lifecycle.process)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

// HORSE_E2E_CONFIG points the end-to-end tests at a Horse test server; without it they skip.
tasks.withType<Test>().configureEach {
    providers.environmentVariable("HORSE_E2E_CONFIG").orNull?.let { environment("HORSE_E2E_CONFIG", it) }
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Maven Central: app.horserevenue:horsekit. Publishing needs the Central Portal token and a signing
// key in ~/.gradle/gradle.properties (mavenCentralUsername / mavenCentralPassword /
// signingInMemoryKey…), never in this repo. See sdk/android/README.md.
mavenPublishing {
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
    coordinates(project.property("GROUP").toString(), "horsekit", project.property("VERSION_NAME").toString())
    pom {
        name.set("HorseKit")
        description.set("Horse Revenue's Android SDK: Google Play subscriptions, entitlements, offerings, remote config and product analytics.")
        url.set("https://horserevenue.app")
        inceptionYear.set("2026")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("horserevenue")
                name.set("Horse Revenue")
                url.set("https://horserevenue.app")
            }
        }
        scm {
            url.set("https://github.com/HorseRevenue/horsekit-android")
        }
    }
}
