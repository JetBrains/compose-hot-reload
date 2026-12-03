/*
 * Copyright 2024-2026 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.test.gradle

import org.jetbrains.compose.reload.core.HOT_RELOAD_VERSION
import org.jetbrains.compose.reload.core.Template
import org.jetbrains.compose.reload.core.asTemplateOrThrow
import org.jetbrains.compose.reload.core.getOrThrow
import org.jetbrains.compose.reload.core.renderOrThrow
import org.jetbrains.compose.reload.test.core.InternalHotReloadTestApi
import org.junit.jupiter.api.extension.ExtensionContext
import java.util.ServiceLoader
import kotlin.reflect.KClass

public interface SettingsGradleKtsExtension {
    public fun header(context: ExtensionContext): String? = null
    public fun pluginManagement(context: ExtensionContext): String? = null
    public fun pluginManagementPlugins(context: ExtensionContext): String? = null
    public fun pluginManagementRepositories(context: ExtensionContext): String? = null
    public fun plugins(context: ExtensionContext): String? = null
    public fun dependencyResolutionManagement(context: ExtensionContext): String? = null
    public fun dependencyResolutionManagementRepositories(context: ExtensionContext): String? = null
    public fun footer(context: ExtensionContext): String? = null
}

public interface SettingsGradleKtsRepositoriesExtension {
    public fun repositories(context: ExtensionContext): String? = null
}

@InternalHotReloadTestApi
public fun renderSettingsGradleKts(context: ExtensionContext): String = settingsGradleKtsTemplate.renderOrThrow {
    context.findRepeatableAnnotations<BuildGradleKts>()
        .forEach { buildGradleKts ->
            if (buildGradleKts.path != ":" && buildGradleKts.path.isNotEmpty()) {
                footerKey("""include(":${buildGradleKts.path}")""")
            }
        }

    ServiceLoader.load(SettingsGradleKtsRepositoriesExtension::class.java).toList().forEach { extension ->
        pluginManagementRepositoriesKey(extension.repositories(context))
        dependencyResolutionManagementRepositoriesKey(extension.repositories(context))
    }

    settingsGradleKtsExtensions(context).forEach { extension ->
        headerKey(extension.header(context))
        pluginManagementKey(extension.pluginManagement(context))
        pluginManagementPluginsKey(extension.pluginManagementPlugins(context))
        pluginManagementRepositoriesKey(extension.pluginManagementRepositories(context))
        pluginsKey(extension.plugins(context))
        dependencyResolutionManagementKey(extension.dependencyResolutionManagement(context))
        dependencyResolutionManagementRepositoriesKey(extension.dependencyResolutionManagementRepositories(context))
        footerKey(extension.footer(context))
    }
}

/**
 * Renders the root 'build.gradle.kts' declaring every plugin version with 'apply false'.
 *
 * With versions pinned only in 'pluginManagement.plugins', Gradle resolves each subproject's
 * plugin set independently: subprojects with *different* plugin sets load the Kotlin Gradle plugin
 * into multiple classloaders, which Kotlin 2.5+ rejects with a hard build failure
 * ('checkKotlinGradlePluginConfigurationErrors'). Declaring the versions in the root project instead
 * makes all subprojects share the root's plugin resolution — the layout the README recommends.
 */
@InternalHotReloadTestApi
public fun renderRootBuildGradleKts(context: ExtensionContext): String = buildString {
    appendLine("plugins {")
    settingsGradleKtsExtensions(context).forEach { extension ->
        extension.pluginManagementPlugins(context)?.trim()?.lines()?.forEach { line ->
            if (line.isNotBlank()) appendLine("$line apply false")
        }
    }
    appendLine("}")
}

private fun settingsGradleKtsExtensions(context: ExtensionContext): List<SettingsGradleKtsExtension> {
    val annotationExtensions = context.findRepeatableAnnotations<ExtendSettingsGradleKts>().map { annotation ->
        annotation.extension.newInstance
    }
    return ServiceLoader.load(SettingsGradleKtsExtension::class.java).toList().plus(annotationExtensions)
}

private const val headerKey = "header"
private const val footerKey = "footer"
private const val pluginManagementKey = "pluginManagement"
private const val pluginManagementPluginsKey = "pluginManagement.plugins"
private const val pluginManagementRepositoriesKey = "pluginManagement.repositories"
private const val pluginsKey = "plugins"
private const val dependencyResolutionManagementKey = "dependencyResolutionManagement"
private const val dependencyResolutionManagementRepositoriesKey = "dependencyResolutionManagement.repositories"

private val settingsGradleKtsTemplate = Template(
    """
    {{$headerKey}}
    
    pluginManagement {
        {{$pluginManagementKey}}
        plugins {
            {{$pluginManagementPluginsKey}}
        }
        
        repositories {
            {{$pluginManagementRepositoriesKey}}
        }
    }
    
    plugins {
        {{$pluginsKey}}
    }
    
    dependencyResolutionManagement {
        {{$dependencyResolutionManagementKey}}
        repositories {
            {{$dependencyResolutionManagementRepositoriesKey}}
        }
    }
    
    {{$footerKey}}
    """.trimIndent()
).getOrThrow()

internal class DefaultSettingsGradleKts : SettingsGradleKtsExtension {
    override fun pluginManagementPlugins(context: ExtensionContext): String {
        val kotlinVersion = context.hotReloadTestInvocationContext?.kotlinVersion ?: TestedKotlinVersion.default
        val composeVersion = context.hotReloadTestInvocationContext?.composeVersion ?: TestedComposeVersion.default
        val androidVersion = context.hotReloadTestInvocationContext?.androidVersion
        return """
            kotlin("multiplatform") version "$kotlinVersion"
            kotlin("jvm") version "$kotlinVersion"
            kotlin("android") version "$kotlinVersion"
            kotlin("plugin.compose") version "$kotlinVersion"
            id("org.jetbrains.compose") version "$composeVersion"
            id("org.jetbrains.compose.hot-reload") version "$HOT_RELOAD_VERSION"
            id("com.android.application") version "{{androidVersion}}"
        """.trimIndent().asTemplateOrThrow().renderOrThrow("androidVersion" to androidVersion)
    }

    override fun pluginManagementRepositories(context: ExtensionContext): String {
        return """
            gradlePluginPortal {
                content {
                    includeGroupByRegex("org.gradle.*")
                    includeGroupByRegex("com.gradle.*")
                }
            }
            
            google {
                mavenContent {
                    includeGroupByRegex(".*android.*")
                    includeGroupByRegex(".*androidx.*")
                    includeGroupByRegex(".*google.*")
                }
            }

            mavenCentral {
                setUrl("https://cache-redirector.jetbrains.com/maven-central")
            }
        """.trimIndent()
    }

    override fun plugins(context: ExtensionContext): String {
        return """id("org.jetbrains.compose.hot-reload.test.jbr-resolver-convention") version "$HOT_RELOAD_VERSION""""
    }

    override fun dependencyResolutionManagementRepositories(context: ExtensionContext): String {
        return """
            google {
                mavenContent {
                    includeGroupByRegex(".*android.*")
                    includeGroupByRegex(".*androidx.*")
                    includeGroupByRegex(".*google.*")
                }
            }

            mavenCentral {
                setUrl("https://cache-redirector.jetbrains.com/maven-central")
            }
        """.trimIndent()
    }
}

private val KClass<out SettingsGradleKtsExtension>.newInstance: SettingsGradleKtsExtension
    get() = objectInstance ?: java.getConstructor().newInstance()