/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

@file:Suppress("SuspiciousCollectionReassignment")

package org.jetbrains.compose.reload.utils

import org.jetbrains.compose.reload.core.createLogger
import org.jetbrains.compose.reload.core.info
import org.jetbrains.compose.reload.test.gradle.ApplicationLaunchMode
import org.jetbrains.compose.reload.test.gradle.BuildMode
import org.jetbrains.compose.reload.test.gradle.ComposeVersion
import org.jetbrains.compose.reload.test.gradle.Headless
import org.jetbrains.compose.reload.test.gradle.HotReloadTestDimensionExtension
import org.jetbrains.compose.reload.test.gradle.AndroidHotReloadTest
import org.jetbrains.compose.reload.test.gradle.HotReloadTestInvocationContext
import org.jetbrains.compose.reload.test.gradle.TestedAndroidVersion
import org.jetbrains.compose.reload.test.gradle.MinComposeVersion
import org.jetbrains.compose.reload.test.gradle.ProjectMode
import org.jetbrains.compose.reload.test.gradle.TestedBuildMode
import org.jetbrains.compose.reload.test.gradle.TestedComposeVersion
import org.jetbrains.compose.reload.test.gradle.TestedGradleVersion
import org.jetbrains.compose.reload.test.gradle.TestedKotlinVersion
import org.jetbrains.compose.reload.test.gradle.TestedLaunchMode
import org.jetbrains.compose.reload.test.gradle.copy
import org.jetbrains.compose.reload.test.gradle.findAnnotation
import org.jetbrains.compose.reload.test.gradle.findRepeatableAnnotations
import org.jetbrains.compose.reload.test.gradle.hasAnnotation
import org.jetbrains.kotlin.tooling.core.KotlinToolingVersion
import org.junit.jupiter.api.extension.ExtensionContext
import java.awt.GraphicsEnvironment
import java.security.MessageDigest

private val logger = createLogger()

class HotReloadTestDimensionBuilder : HotReloadTestDimensionExtension {
    override fun transform(
        context: ExtensionContext, tests: List<HotReloadTestInvocationContext>
    ): List<HotReloadTestInvocationContext> {
        val defaultKotlinVersion = repositoryDeclaredTestDimensions.kotlin.single { version ->
            version.isDefault
        }

        val defaultGradleVersion = repositoryDeclaredTestDimensions.gradle.single { version ->
            version.isDefault
        }

        val defaultComposeVersion = repositoryDeclaredTestDimensions.compose.single { version ->
            version.isDefault
        }

        val launchModes = context.findRepeatableAnnotations<TestedLaunchMode>()
            .map { it.mode }.toSet().ifEmpty { ApplicationLaunchMode.entries.toList() }

        val defaultLaunchMode = launchModes.singleOrNull() ?: ApplicationLaunchMode.default

        val buildModes = context.findRepeatableAnnotations<TestedBuildMode>()
            .map { it.mode }.toSet().ifEmpty { listOf(BuildMode.default) }

        val defaultBuildMode = if (BuildMode.default in buildModes) BuildMode.default else buildModes.first()

        val baselineContext = HotReloadTestInvocationContext {
            kotlinVersion = TestedKotlinVersion(KotlinToolingVersion(defaultKotlinVersion.version))
            gradleVersion = TestedGradleVersion(defaultGradleVersion.version)
            composeVersion = TestedComposeVersion(ComposeVersion(defaultComposeVersion.version))
            launchMode = defaultLaunchMode
            buildMode = defaultBuildMode
        }

        var result = setOf(baselineContext)

        /* Expand Kotlin Versions */
        if (!context.hasAnnotation<QuickTest>() && !context.hasAnnotation<TestOnlyDefaultKotlinVersion>()) {
            result += repositoryDeclaredTestDimensions.kotlin.flatMap { declaredKotlinVersion ->
                result.map { context ->
                    context.copy {
                        kotlinVersion = TestedKotlinVersion(KotlinToolingVersion(declaredKotlinVersion.version))
                    }
                }
            }
        }

        if (context.hasAnnotation<GradleIntegrationTest>()) {
            /* Expand Gradle Versions */
            result += repositoryDeclaredTestDimensions.gradle.flatMap { declaredGradleVersion ->
                result.mapNotNull { context ->
                    /* Only expand on the default kotlin versions */
                    if (context.kotlinVersion.version.toString() != defaultKotlinVersion.version) return@mapNotNull null
                    context.copy {
                        gradleVersion = TestedGradleVersion(declaredGradleVersion.version)
                    }
                }
            }

            /* Expand with testing against Kotlin/JVM as well */
            result += result.mapNotNull { context ->
                if (context.kotlinVersion.version.toString() != defaultKotlinVersion.version) return@mapNotNull null
                if (context.gradleVersion.version != defaultGradleVersion.version) return@mapNotNull null
                context.copy { projectMode = ProjectMode.Jvm }
            }

            /* Expand testing against different launch modes */
            if (!context.hasAnnotation<QuickTest>()) {
                result += launchModes.filter { it != ApplicationLaunchMode.default }.map { launchMode ->
                    baselineContext.copy {
                        this.launchMode = launchMode
                    }
                }
            }
        }

        /* Expand build modes */
        result += buildModes.map { buildMode ->
            baselineContext.copy {
                this.buildMode = buildMode
            }
        }

        /* Expand Compose version */
        if (!context.hasAnnotation<QuickTest>() && !context.hasAnnotation<TestOnlyDefaultComposeVersion>()) {
            result += repositoryDeclaredTestDimensions.compose.map { declaredComposeVersion ->
                baselineContext.copy {
                    composeVersion = TestedComposeVersion(ComposeVersion(declaredComposeVersion.version))
                }
            }
        }

        if (context.hasAnnotation<QuickTest>() && context.hasAnnotation<MinComposeVersion>()) {
            val minComposeVersion = ComposeVersion(context.findAnnotation<MinComposeVersion>()?.version!!)
            if (minComposeVersion > ComposeVersion(defaultComposeVersion.version)) {
                // add a Compose version that meets MinComposeVersion requirement
                repositoryDeclaredTestDimensions.compose.find { declaredTestVersion ->
                    ComposeVersion(declaredTestVersion.version) >= minComposeVersion
                }?.let { declaredComposeVersion ->
                    result += baselineContext.copy {
                        composeVersion = TestedComposeVersion(ComposeVersion(declaredComposeVersion.version))
                    }
                }
            }
        }

        /*
         * Expand AGP × Compose combinations: only tests opting into the Android dimension
         * (@AndroidHotReloadTest). The compose axis respects the test's compose pin; each AGP
         * entry only pairs with the Compose, Gradle and Kotlin versions it is compatible with.
         */
        if (context.hasAnnotation<AndroidHotReloadTest>()) {
            result += repositoryDeclaredTestDimensions.agp.flatMap { declaredAgp ->
                /* The AGP's Gradle requirement may exceed the default Gradle: pair it with the lowest
                   declared Gradle that satisfies it (none such → the AGP is not tested) */
                val minGradle = declaredAgp.minGradle
                val gradleForAgp = if (minGradle == null || compareVersions(baselineContext.gradleVersion.version, minGradle) >= 0) {
                    baselineContext.gradleVersion
                } else {
                    repositoryDeclaredTestDimensions.gradle.map { it.version }
                        .filter { compareVersions(it, minGradle) >= 0 }
                        .minWithOrNull { left, right -> compareVersions(left, right) }
                        ?.let { TestedGradleVersion(it) }
                } ?: return@flatMap emptyList()

                val composeAxis = if (
                    context.hasAnnotation<QuickTest>() || context.hasAnnotation<TestOnlyDefaultComposeVersion>()
                ) {
                    listOf(baselineContext.composeVersion.version.toString())
                } else {
                    repositoryDeclaredTestDimensions.compose.map { it.version }
                }.filter { compose ->
                    val minAgp = repositoryDeclaredTestDimensions.compose
                        .find { it.version == compose }?.minAgp
                    minAgp == null || compareVersions(declaredAgp.version, minAgp) >= 0
                }

                val kotlinAxis = if (
                    context.hasAnnotation<QuickTest>() ||
                    context.hasAnnotation<TestOnlyDefaultKotlinVersion>()
                ) {
                    listOf(baselineContext.kotlinVersion.version.toString())
                } else {
                    repositoryDeclaredTestDimensions.kotlin.map { it.version }
                }.filter { kotlin ->
                    val minKotlin = declaredAgp.minKotlin
                    minKotlin == null || KotlinToolingVersion(kotlin) >= KotlinToolingVersion(minKotlin)
                }

                val modesForAgp = buildList {
                    if (declaredAgp.kmpWithAndroidTargetCompatible) add(ProjectMode.Kmp)
                    add(ProjectMode.Android)
                }

                modesForAgp.flatMap { mode ->
                    composeAxis.flatMap { compose ->
                        kotlinAxis.map { kotlin ->
                            baselineContext.copy {
                                androidVersion = TestedAndroidVersion(declaredAgp.version)
                                composeVersion = TestedComposeVersion(ComposeVersion(compose))
                                gradleVersion = gradleForAgp
                                kotlinVersion = TestedKotlinVersion(KotlinToolingVersion(kotlin))
                                if (declaredAgp.androidBuiltInKotlin) androidBuiltInKotlin = true
                                projectMode = mode
                                declaredAgp.androidCompileSdk?.let { androidCompileSdk = it }
                            }
                        }
                    }
                }
            }
        }

        /* Drop combos where the chosen Compose version requires a newer Kotlin than chosen */
        result = result.filter { invocationContext ->
            val composeDecl = repositoryDeclaredTestDimensions.compose.find { declared ->
                declared.version == invocationContext.composeVersion.version.toString()
            } ?: return@filter true
            val minKotlin = composeDecl.minKotlin ?: return@filter true
            invocationContext.kotlinVersion.version >= KotlinToolingVersion(minKotlin)
        }.toSet()

        /* Drop combos where the chosen Kotlin version requires a newer Gradle than chosen */
        result = result.filter { invocationContext ->
            val kotlinDecl = repositoryDeclaredTestDimensions.kotlin.find { declared ->
                declared.version == invocationContext.kotlinVersion.version.toString()
            } ?: return@filter true
            val minGradle = kotlinDecl.minGradle ?: return@filter true
            compareVersions(invocationContext.gradleVersion.version, minGradle) >= 0
        }.toSet()

        return result.sortedWith(
            compareBy(
                { it.kotlinVersion.version },
                { it.gradleVersion.version },
                { it.composeVersion.version },
            )
        )
    }
}

/**
 * Compares dotted numeric versions ("8.14.5" < "9.1"). Missing segments count as zero.
 */
internal fun compareVersions(left: String, right: String): Int {
    val leftParts = left.split('.').map { it.toIntOrNull() ?: 0 }
    val rightParts = right.split('.').map { it.toIntOrNull() ?: 0 }
    for (index in 0..<maxOf(leftParts.size, rightParts.size)) {
        val comparison = (leftParts.getOrElse(index) { 0 }).compareTo(rightParts.getOrElse(index) { 0 })
        if (comparison != 0) return comparison
    }
    return 0
}

class HotReloadTestDimensionFilter : HotReloadTestDimensionExtension {

    override val ordinal: Int = Int.MAX_VALUE

    override fun transform(
        context: ExtensionContext,
        tests: List<HotReloadTestInvocationContext>
    ): List<HotReloadTestInvocationContext> {
        var result = tests.toList()

        if (System.getProperty("hostIntegrationTests") == "true") {
            result = result.filter { context ->
                context.kotlinVersion.version.toString() ==
                    repositoryDeclaredTestDimensions.kotlin.single { it.isDefault }.version
            }.filter { context ->
                context.gradleVersion.version ==
                    repositoryDeclaredTestDimensions.gradle.single { it.isDefault }.version
            }.filter { context ->
                context.composeVersion.version.toString() ==
                    repositoryDeclaredTestDimensions.compose.single { it.isDefault }.version
            }.filter { context ->
                context.compilerOptions.all { option -> option.value == option.key.default }
            }
        }

        if (GraphicsEnvironment.isHeadless()) {
            result = result.filter { _ ->
                context.findAnnotation<Headless>()?.isHeadless ?: true
            }
        }

        if (context.hasAnnotation<TestOnlyAndroid>()) {
            result = result.filter { context -> context.androidVersion != null }
        }

        //  Handle @TestedProjectMode rewrites after ProjectModeHotReloadTestDimensionExtension
        result = result.filter { invocationContext ->
            val agp = invocationContext.androidVersion ?: return@filter true
            val agpDecl = repositoryDeclaredTestDimensions.agp.find { it.version == agp.version }
                ?: return@filter true

            // Filter out Kmp projects for AGP 9+
            invocationContext.projectMode != ProjectMode.Kmp || agpDecl.kmpWithAndroidTargetCompatible
        }

        val bucket = System.getenv("TESTED_BUCKET")?.toInt()
        val bucketsCount = System.getenv("TESTED_BUCKETS_COUNT")?.toInt()
        if (bucket != null && bucketsCount != null && context.requiredTestClass.simpleName != "Warmup") {
            result = result.filter { invocationContext ->
                val testClassifier = "${context.requiredTestClass}.${context.requiredTestMethod.name} " +
                    "(${invocationContext.getDisplayName()})"

                val sha = MessageDigest.getInstance("SHA-256")
                sha.update(testClassifier.encodeToByteArray())
                val reducedHash = sha.digest().fold(0) { a, b -> a + b }.toUInt()
                val currentTestBucket = (reducedHash % bucketsCount.toUInt()) + 1.toUInt()

                logger.info(
                    "Determined test bucket for: $testClassifier, " +
                        "hash: $reducedHash, " +
                        "bucket: $currentTestBucket," +
                        "tested_bucket : $bucket, " +
                        "buckets_count: $bucketsCount"
                )

                return@filter currentTestBucket == bucket.toUInt()
            }
        }

        return result
    }
}
