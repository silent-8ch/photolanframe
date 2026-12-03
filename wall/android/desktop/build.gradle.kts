// The Photo Wall host for a desktop JVM (the Mac). It compiles the very same framework-free
// host sources the Android app uses, so behaviour is identical.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin {
    sourceSets["main"].kotlin.srcDir("../app/src/main/java/dd/p4u1/photowall/core")
}

dependencies {
    // Android ships org.json in the platform; on the JVM it is this artifact.
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

application {
    mainClass.set("dd.p4u1.photowall.desktop.DesktopHost")
    applicationName = "photowall-host"
    // headless: image work only, no Dock icon
    applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true", "-Xmx1g")
}

tasks.test {
    useJUnit()
    systemProperty("java.awt.headless", "true")
}
