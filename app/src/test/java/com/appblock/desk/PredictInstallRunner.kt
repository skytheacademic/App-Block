package com.appblock.desk

import com.appblock.engine.EngineCodec
import com.appblock.engine.SeedFile
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The entry point behind `./gradlew :app:predictInstall -Psnapshot=<file>`. Skipped (not failed) in a
 * normal test run, where no snapshot is given.
 *
 * Writes the report to `appblock.predictOut` (a temp file outside the repo, which the gradle task
 * prints and deletes) and **prints nothing**: test stdout is kept in `app/build/test-results`, and a
 * report full of the phone's real hours has no business sitting in the build tree.
 */
class PredictInstallRunner {

    @Test fun predict() {
        val snapshot = System.getProperty("appblock.snapshot")
        assumeTrue("no -Psnapshot given", !snapshot.isNullOrBlank())
        val out = File(System.getProperty("appblock.predictOut") ?: error("appblock.predictOut not set"))
        val result = runCatching {
            val text = File(snapshot!!).readText()
            val seedFile = System.getProperty("appblock.seedFile")?.let { File(it) }?.takeIf { it.exists() }
                ?.let { SeedFile.parse(it.readText()) } ?: SeedFile.Seed.EMPTY
            InstallPrediction.predict(
                snapshotText = text,
                sourceVersionName = System.getProperty("appblock.versionName") ?: "?",
                sourceVersionCode = System.getProperty("appblock.versionCode")?.toLongOrNull(),
                seedFile = seedFile,
            ).let { r ->
                // For the post-install hook: what the phone's blob line should read once migrated.
                r.report + "predicted.blob=" + (r.after?.let { EngineCodec.encodeDurable(it) } ?: "") + "\n"
            }
        }.getOrElse { "prediction failed: ${it.javaClass.simpleName}\nverdict=NOT CHECKED\n" }
        out.writeText(result)
    }
}
