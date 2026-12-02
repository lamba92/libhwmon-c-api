@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.ktlint)
}

group = "io.github.lamba92.libhwmon"
version =
    System.getenv("RELEASE_VERSION")
        ?: System.getenv("GITHUB_REF_NAME")?.removePrefix("v")
        ?: "1.0.0-SNAPSHOT"

val nativeBinariesDir = layout.buildDirectory.dir("binaries/win-x64")
val libFile = nativeBinariesDir.map { it.file("libhwmon.lib") }

abstract class PublishNativeHwmonTask
    @Inject
    constructor(
        private val execOperations: ExecOperations,
    ) : DefaultTask() {
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val inputFiles: ConfigurableFileCollection

        @get:OutputDirectory
        abstract val outputDir: DirectoryProperty

        @get:OutputFile
        abstract val outputLibFile: RegularFileProperty

        @get:Internal
        abstract val repoDir: DirectoryProperty

        @get:Internal
        abstract val nugetOutDir: DirectoryProperty

        @TaskAction
        fun run() {
            val rootDir = repoDir.get().asFile
            val nugetOut = nugetOutDir.get().asFile
            nugetOut.deleteRecursively()
            nugetOut.mkdirs()

            val userHome = File(System.getProperty("user.home"))
            userHome.resolve(".nuget/packages/diskinfotoolkit/2.2.3").deleteRecursively()
            userHome.resolve(".nuget/packages/librehardwaremonitorlib/0.9.7-local").deleteRecursively()

            val dotnetPath =
                userHome.resolve(".dotnet/dotnet.exe").takeIf { it.exists() }?.absolutePath
                    ?: userHome.resolve(".dotnet/dotnet").takeIf { it.exists() }?.absolutePath
                    ?: "dotnet"

            val nugetConfigPath = rootDir.resolve("NuGet.Config").absolutePath

            fun runDotnet(vararg args: String) {
                execOperations.exec {
                    workingDir = rootDir
                    commandLine(dotnetPath, *args)
                }
            }

            runDotnet(
                "build",
                "deps/dit/DiskInfoToolkit/DiskInfoToolkit.csproj",
                "-c",
                "Release",
                "-p:TargetFrameworks=net8.0",
                "-p:PackageVersion=2.2.3",
                "-p:RestoreConfigFile=$nugetConfigPath",
                "-p:PackageOutputPath=${nugetOut.absolutePath}",
            )
            runDotnet(
                "build",
                "deps/lhm/LibreHardwareMonitorLib/LibreHardwareMonitorLib.csproj",
                "-c",
                "Release",
                "-p:TargetFrameworks=net8.0",
                "-p:Platform=x64",
                "-p:Version=0.9.7-local",
                "-p:PackageVersion=0.9.7-local",
                "-p:RestoreConfigFile=$nugetConfigPath",
                "-p:PackageOutputPath=${nugetOut.absolutePath}",
            )
            runDotnet("restore", "LibHwmon.csproj", "--force")
            runDotnet(
                "publish",
                "LibHwmon.csproj",
                "-c",
                "Release",
                "-r",
                "win-x64",
                "--no-restore",
                "-o",
                outputDir.get().asFile.absolutePath,
            )

            val intermediateLib = rootDir.resolve("bin/Release/net8.0-windows/win-x64/native/libhwmon.lib")
            if (intermediateLib.exists()) {
                intermediateLib.copyTo(outputLibFile.get().asFile, overwrite = true)
            }
        }
    }

val publishNativeHwmonLib by tasks.registering(PublishNativeHwmonTask::class) {
    group = "build"
    description = "Compiles DiskInfoToolkit, LibreHardwareMonitorLib, and LibHwmon NativeAOT libraries using dotnet"
    repoDir.set(layout.projectDirectory)
    nugetOutDir.set(layout.buildDirectory.dir("nuget"))
    outputDir.set(nativeBinariesDir)
    outputLibFile.set(libFile)
    inputFiles.from(
        fileTree("src/mingwMain/csharp"),
        file("LibHwmon.csproj"),
        file("NuGet.Config"),
        fileTree("deps/dit/DiskInfoToolkit") { exclude("bin/**", "obj/**") },
        fileTree("deps/lhm/LibreHardwareMonitorLib") { exclude("bin/**", "obj/**") },
    )
}

kotlin {
    mingwX64 {
        compilations.getByName("main") {
            cinterops {
                create("libhwmon") {
                    defFile(file("src/nativeInterop/cinterop/libhwmon.def"))
                    includeDirs(file("src/nativeInterop/cinterop"))
                }
            }
            compileTaskProvider.configure {
                dependsOn(publishNativeHwmonLib)
            }
            tasks.named("cinteropLibhwmonMingwX64").configure {
                dependsOn(publishNativeHwmonLib)
            }
        }

        binaries {
            all {
                linkerOpts(
                    "-L${nativeBinariesDir.get().asFile.absolutePath}",
                    "-llibhwmon",
                )
            }
        }
    }

    sourceSets {
        all {
            languageSettings {
                optIn("kotlinx.cinterop.ExperimentalForeignApi")
                optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
                optIn("kotlinx.coroutines.DelicateCoroutinesApi")
            }
        }
        mingwMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        mingwTest.dependencies {
            implementation(kotlin("test"))
        }
    }

    val nativeLinkageAttribute = Attribute.of("io.github.lamba92.native.linkage", String::class.java)

    val mingwX64NativeBinariesElements by configurations.consumable("mingwX64NativeBinariesElements") {
        attributes {
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "native-binary"))
            attribute(
                OperatingSystemFamily.OPERATING_SYSTEM_ATTRIBUTE,
                objects.named(
                    OperatingSystemFamily::class.java,
                    OperatingSystemFamily.WINDOWS,
                ),
            )
            attribute(
                MachineArchitecture.ARCHITECTURE_ATTRIBUTE,
                objects.named(
                    MachineArchitecture::class.java,
                    MachineArchitecture.X86_64,
                ),
            )
            attribute(nativeLinkageAttribute, "shared")
        }
    }

    artifacts {
        add(mingwX64NativeBinariesElements.name, nativeBinariesDir.map { it.file("libhwmon.dll") }) {
            builtBy(publishNativeHwmonLib)
        }
        add(mingwX64NativeBinariesElements.name, libFile) {
            builtBy(publishNativeHwmonLib)
        }
    }

    publishing {
        adhocSoftwareComponent {
            addVariantsFromConfiguration(mingwX64NativeBinariesElements) {
                mapToMavenScope("runtime")
            }
        }
    }
}

val testRepoDir = layout.buildDirectory.dir("m2")

publishing {
    repositories {
        maven {
            name = "TestLocal"
            url = uri(testRepoDir)
        }
    }
}

tasks.register("publishToTestLocal") {
    group = "publishing"
    description = "Publishes all publications to build/m2 for inspection"
    dependsOn("publishAllPublicationsToTestLocalRepository")
}

mavenPublishing {
    publishToMavenCentral()
    signAllPublications()

    coordinates(group.toString(), "libhwmon-kotlin-api", version.toString())

    pom {
        name = "libhwmon-kotlin-api"
        description = "Kotlin/Native and C ABI bindings for LibreHardwareMonitor using .NET NativeAOT"
        inceptionYear = "2026"
        url = "https://github.com/lamba92/libhwmon-kotlin-api"
        licenses {
            license {
                name = "The Apache Software License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "lamba92"
                name = "Lamberto Basti"
                url = "https://github.com/lamba92"
            }
        }
        scm {
            url = "https://github.com/lamba92/libhwmon-kotlin-api"
            connection = "scm:git:git://github.com/lamba92/libhwmon-kotlin-api.git"
            developerConnection = "scm:git:ssh://git@github.com/lamba92/libhwmon-kotlin-api.git"
        }
    }
}

ktlint {
    version = libs.versions.ktlint.asProvider()
}
