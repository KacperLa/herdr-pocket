plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "dev.kaspy.herdr"
 compileSdk = 37
 defaultConfig { applicationId = "dev.kaspy.herdr"; minSdk = 34; targetSdk = 36; versionCode = 168; versionName = "0.1-beta.68"; ndk { abiFilters += "arm64-v8a" } }
 buildFeatures { compose = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 packaging { dex.useLegacyPackaging = true; resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
}
// Sources the standalone SSH harness (tests/ssh/run.sh) compiles. Names resolve against the
// Android source sets, so a renamed or moved file fails printHarnessSources here instead of
// leaving the harness pointed at a stale path.
val harnessSources = mapOf(
    "main" to listOf(
        "AgentBackend.kt", "AgentSelection.kt", "AgentFiles.kt", "AgentSftp.kt",
        "AgentRosterRefresh.kt", "TuiMutations.kt", "PhysicalMouseWheel.kt", "TuiAttachFrame.kt",
        "ReconnectTarget.kt", "RemoteMachines.kt", "RemoteLaunchReady.kt", "SshSession.kt", "SshTransport.kt", "SshConfig.kt", "CoreSessions.kt", "HostTrust.kt",
        "PassphraseCipher.kt", "TerminalFont.kt", "TerminalMouse.kt", "TerminalTouchTap.kt",
        "StartupReconnect.kt", "LucidProtocol.kt", "LucidDiscovery.kt", "ShellCommand.kt",
        "HerdrEnvelope.kt",
    ),
    "test" to listOf(
        "SshSessionTest.kt", "SshTransportTest.kt", "AgentFilesTest.kt", "CoreSessionsTest.kt", "ReconnectTargetTest.kt",
        "HostTrustTest.kt", "PassphraseVaultTest.kt", "TerminalFontTest.kt", "TerminalMouseTest.kt",
        "TerminalTouchTapTest.kt", "StartupReconnectTest.kt", "TuiAgentsTest.kt",
        "AgentRosterRefreshTest.kt", "TuiMutationsTest.kt", "PhysicalMouseWheelTest.kt",
        "LucidAdvertisementTest.kt", "LucidDiscoveryTest.kt", "ShellCommandTest.kt",
        "HerdrEnvelopeTest.kt",
    ),
)

tasks.register("printHarnessSources") {
    description = "Prints <source set><tab><path> for each source tests/ssh/run.sh compiles"
    val sourceDirs = harnessSources.keys.associateWith {
        android.sourceSets.getByName(it).java.directories.map { dir -> project.file(dir) }
    }
    doLast {
        harnessSources.forEach { (sourceSet, names) ->
            names.forEach { name ->
                val matches = sourceDirs.getValue(sourceSet)
                    .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.name == name }.toList() }
                when (matches.size) {
                    1 -> println("$sourceSet\t${matches.single().absolutePath}")
                    0 -> throw GradleException("Harness source $name is not in the $sourceSet source set")
                    else -> throw GradleException("Harness source $name is ambiguous: $matches")
                }
            }
        }
    }
}

dependencies {
 implementation(project(":termlib"))
 implementation(platform("androidx.compose:compose-bom:2026.09.00"))
 implementation("androidx.activity:activity-compose:1.13.0")
 implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.ui:ui")
 implementation("androidx.compose.foundation:foundation")
 implementation("com.github.mwiede:jsch:2.28.8")
 implementation("org.commonmark:commonmark:0.30.0")
 implementation("org.commonmark:commonmark-ext-gfm-tables:0.30.0")
 implementation("org.bouncycastle:bcprov-jdk18on:1.87")
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.json:json:20250517")
}
